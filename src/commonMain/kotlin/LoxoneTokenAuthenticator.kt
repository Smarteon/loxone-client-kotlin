package cz.smarteon.loxkt

import cz.smarteon.loxkt.LoxoneCommands.Tokens
import cz.smarteon.loxkt.LoxoneCrypto.loxoneHashing
import cz.smarteon.loxkt.message.EmptyLoxoneMsgVal
import cz.smarteon.loxkt.message.Hashing
import cz.smarteon.loxkt.message.Hashing.Companion.commandForUser
import cz.smarteon.loxkt.message.LoginCode
import cz.smarteon.loxkt.message.LoxoneMsg
import cz.smarteon.loxkt.message.Token
import cz.smarteon.loxkt.message.TokenPermission
import cz.smarteon.loxkt.message.TokenState
import cz.smarteon.loxkt.message.sysCommand
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.jvm.JvmOverloads
import kotlin.properties.Delegates

/**
 * Authenticates [profile]'s user with a Miniserver token: gets one with the password, refreshes it before it
 * expires and authenticates WebSockets with it; HTTP clients sign each request with it (`autht`).
 *
 * Without a password ([LoxoneCredentials.password] null) it works with the token in [repository] only: it uses
 * the token until it expires and never asks for a new one (a missing or expired token throws [LoxoneException]
 * before anything is sent). It doesn't refresh it on its own either, only on request ([refreshToken]): whoever
 * handed the token over keeps it, and would never learn of a token refreshed here. [close] kills only a token
 * this authenticator got with the password itself, never one it was handed in [repository].
 */
class LoxoneTokenAuthenticator @JvmOverloads constructor(
    private val profile: LoxoneProfile,
    private val repository: TokenRepository = DEFAULT_TOKEN_REPO,
    private val settings: LoxoneClientSettings = LoxoneClientSettings()
) {

    private val logger = KotlinLogging.logger {}

    val user: String = requireNotNull(profile.credentials) {
        "Credentials can't be null for authenticator"
    }.username

    private val password: String? = profile.credentials?.password

    private val mutex = Mutex()

    private val keys = Semaphore(CONCURRENT_KEYS)

    private var token: Token? by Delegates.observable(repository.getToken(profile)) { _, _, newValue ->
        if (newValue != null) {
            logger.info {
                "Got loxone token, valid until: ${newValue.validUntil}, " +
                    "seconds to expire: ${newValue.secondsToExpireFromNow()}"
            }
            repository.putToken(profile, newValue)
        } else {
            repository.removeToken(profile)
        }
    }

    // Websockets that are authenticated; a flow for its atomic update, as closing a client doesn't take the lock
    private val authWebsockets = MutableStateFlow(emptySet<WebsocketLoxoneClient>())

    // Whether this authenticator got the token with the password, rather than from the repository
    private var gotToken = false

    suspend fun ensureAuthenticated(client: LoxoneClient) = ensureAuthenticated(client, null, null)

    /**
     * [ensureAuthenticated] for a user with MFA (firmware 17.3), who gets a new token only with the second factor:
     * [method] is the one to use ([LoginCode.TOTP], [LoginCode.EMAIL], see [Tokens.get]) and [loginCode] the code
     * the user got by it, sent as HMAC-SHA256 keyed with the same `getkey2` as the password. Both are used only
     * when a new token is needed, and also for a user without MFA, who logs in as without them.
     *
     * Refused with [LoxoneLoginCodeException]: asked with a method and no code, it tells the user's methods
     * (460), and [LoginCode.EMAIL] e-mails a code. Every wrong code counts towards a lock of the login, so send a
     * code only once. Over a WebSocket the Miniserver closes the session after refusing (firmware 17.3.11.23): ask
     * again on a new client.
     */
    suspend fun ensureAuthenticated(client: LoxoneClient, method: String?, loginCode: String?) =
        execConditionalWithMutex({
            !TokenState(token).isUsable ||
                (client is WebsocketLoxoneClient && client !in authWebsockets.value)
        }) {
            val state = TokenState(token)
            val password = password
            if (state.isExpired && password == null) {
                throw LoxoneException("No valid token of $user and no password to get a new one")
            }
            when {
                state.isExpired && password != null -> {
                    logger.debug { "Token expired, requesting new one" }
                    val hashing = client.callForMsg(commandForUser(user))
                    token = client.callForMsg(
                        Tokens.get(
                            loxoneHashing(password, hashing, "getttoken", user),
                            user,
                            settings.tokenPermission,
                            settings.clientId,
                            settings.clientInfo,
                            method,
                            loginCode?.let { LoxoneCrypto.loxoneHmac(it, hashing.copy(hashAlg = "SHA256"), "otp") }
                        )
                    )
                    gotToken = true
                    logger.debug { "Received token: $token" }
                    if (client is WebsocketLoxoneClient) {
                        authWebsockets.update { it + client }
                    }
                }

                state.needsRefresh && password != null -> {
                    logger.debug { "Token needs refresh, sending refreshjwt" }
                    val hashing = client.callForMsg(commandForUser(user))
                    refresh(client, checkNotNull(token) { "Token must be present to refresh" }, hashing)
                    if (client is WebsocketLoxoneClient) {
                        logger.debug { "Authenticating websocket with refreshed token" }
                        val authResponse = client.callForMsg(Tokens.auth(tokenHash(client, "authenticate"), user))
                        token = checkNotNull(token).merge(authResponse)
                        authWebsockets.update { it + client }
                    }
                }

                else -> {
                    if (client is WebsocketLoxoneClient) {
                        logger.debug { "Authenticating websocket with token $token" }
                        val authResponse = client.callForMsg(Tokens.auth(tokenHash(client, "authenticate"), user))
                        token = token!!.merge(authResponse)
                        authWebsockets.update { it + client }
                    }
                }
            }
        }

    /**
     * Refreshes the token now, without the password: the Miniserver issues a new token with a new validity and
     * the same rights, which goes to the repository. On firmware 17.2 the previous token stays valid until it
     * expires or the new one is killed; on 17.3.11.23 it dies within about 2.5 minutes (401), so whoever still
     * holds it must take the new one by then.
     *
     * @return the new token
     * @throws LoxoneException when there's no valid token to refresh
     */
    suspend fun refreshToken(client: LoxoneClient): Token {
        execConditionalWithMutex({ true }) {
            val current = token?.takeIf { it.filled && it.secondsToExpireFromNow() > 0 }
                ?: throw LoxoneException("No valid token of $user to refresh")
            refresh(client, current, client.callForMsg(commandForUser(user)))
        }
        return checkNotNull(token) { "Token of $user missing after refresh" }
    }

    /**
     * Gets a new token with [permission], signed with this authenticator's token instead of the password, e.g.
     * a short [TokenPermission.WEB] token to hand to a browser. It isn't kept here, and killing it leaves this
     * token alive (firmware 17.2).
     *
     * Only over a WebSocket, as the Loxone app does it: over HTTP the Miniserver accepts it only on a connection
     * this token already authenticated a request on (412 otherwise), which an HTTP client can't promise.
     *
     * The Miniserver issues only rights this token has: it refuses more with [LoxoneException] code 412, and that
     * isn't retried.
     */
    suspend fun mintToken(
        client: WebsocketLoxoneClient,
        permission: TokenPermission,
        clientInfo: String = settings.clientInfo
    ): Token {
        ensureAuthenticated(client)
        val current = checkNotNull(token) { "Token must be present to mint another" }
        // Keyed with jdev/sys/getkey: a getkey2-keyed hash is refused with 412.
        val key = Codec.hexToBytes(Codec.loxJson.decodeFromString<String>(client.call(ONE_TIME_KEY).value))
        val tokenHash = LoxoneCrypto.loxoneHmac(current, Hashing(key, "", "SHA256"), "getjwt-tokenHash")
        return client.callForMsg(Tokens.getWithToken(tokenHash, user, permission, settings.clientId, clientInfo))
    }

    /**
     * E-mails the user another login code ([Tokens.resendLoginCode]), signed with the password.
     *
     * @return `sent`, or `wait` with [LoginCode.resendIn] seconds when asked too early or during a lock
     * @throws LoxoneException without a password
     */
    suspend fun resendLoginCode(client: LoxoneClient): LoginCode {
        val password = password ?: throw LoxoneException("No password of $user to ask for a login code with")
        return withKeys(1) {
            val hashing = client.callForMsg(commandForUser(user))
            client.callForMsg(Tokens.resendLoginCode(loxoneHashing(password, hashing, "otpresend", user), user))
        }
    }

    private suspend fun refresh(client: LoxoneClient, current: Token, hashing: Hashing) {
        val refreshed = client.callForMsg(Tokens.refresh(LoxoneCrypto.loxoneHmac(current, hashing, "refreshjwt"), user))
        token = current.merge(refreshed)
    }

    /**
     * Kills the token on the Miniserver, over a WebSocket or HTTP, with the tokens it was refreshed from. Over
     * HTTP the request is signed with the killed token's `autht` and answered 200, which is no failed login
     * (firmware 17.2); any request with one of those tokens afterwards is, so nothing may use them any more.
     * The token is forgotten even when no answer comes: over a WebSocket the Miniserver may close the session
     * instead. Does nothing when the token is missing or expires within five minutes.
     */
    suspend fun killToken(client: LoxoneClient) = execConditionalWithMutex({ TokenState(token).isUsable }) {
        logger.debug { "Going to kill token $token" }
        try {
            val code = client.call(Tokens.kill(tokenHash(client, "killtoken"), user)).code
            if (code != LoxoneMsg.CODE_AUTH_FAIL && code != LoxoneMsg.CODE_OK) {
                throw LoxoneException("Miniserver answered killtoken with $code", code = code)
            }
            logger.info { "Token killed" }
        } finally {
            token = null
            gotToken = false
            authWebsockets.update { sockets -> sockets.filterTo(mutableSetOf()) { it !== client } }
        }
    }

    /**
     * Kills the token on close ([LoxoneClientSettings.killTokenOnClose]) — only over a WebSocket.
     *
     * The HTTP kill used to run whenever the WebSocket kill failed, i.e. exactly when the connection
     * was lost, and a flaky connection then collected failed logins until the Miniserver blocked the
     * client IP (WebSocket closed with 4003 right after opening) — for every client behind the same
     * NAT. A token that can't be killed over its WebSocket is left to expire instead; [killToken]
     * kills it over HTTP when the caller knows it's no longer needed. Only a token this authenticator got
     * with the password: one handed in through the repository may be held by others too (and without a
     * password there would be no way to get a new one).
     *
     * Only over a WebSocket this authenticator authenticated: one that never got that far (a
     * connect abandoned midway) has no session to kill the token in, and the kill would only wait
     * for a reply that never comes.
     */
    suspend fun close(client: LoxoneClient) {
        if (client !is WebsocketLoxoneClient || client !in authWebsockets.value) return
        try {
            if (settings.killTokenOnClose && gotToken) {
                killToken(client)
            }
        } finally {
            authWebsockets.update { it - client }
        }
    }

    /**
     * HMAC of the token for [operation], keyed with a new `getkey2`. The key signs one request only, and of the keys
     * of a user not used yet the Miniserver holds just the last three (a Gen1 on firmware 17.3.11.23; keys of other
     * users don't count): send the hash right away, and not alongside more than two other requests signed so, or
     * the oldest are refused with 401, each a failed login.
     *
     * This authenticator and the HTTP client keep their own requests to [CONCURRENT_KEYS] keys at once; a hash got
     * here is outside that count, so whoever sends it alongside them leaves the Miniserver fewer keys to spare.
     */
    suspend fun tokenHash(client: LoxoneClient, operation: String) =
        LoxoneCrypto.loxoneHmac(
            checkNotNull(token) { "Token must be present for hashing" },
            client.callForMsg(commandForUser(user)),
            operation
        )

    /**
     * Hash of the user's visualization password ([LoxoneCredentials.visuPassword]) for one secured command
     * ([LoxoneCommands.Controls.secured]), made with a new key and salt from [client].
     *
     * @throws LoxoneException without a visualization password
     */
    suspend fun visuHash(client: LoxoneClient): String {
        val visuPassword = profile.credentials?.visuPassword
            ?: throw LoxoneException("No visualization password of $user to operate a secured control with")
        return loxoneHashing(visuPassword, client.callForMsg(Hashing.visuCommandForUser(user)), "secured command")
    }

    /**
     * Runs [request] with the `autht` of a new key ([tokenHash]), under one of [CONCURRENT_KEYS] permits, which
     * [request] returns by calling `sent` as soon as the Miniserver answers (it has used the key by then), or
     * by finishing. Nested in a block that holds the permits already (a `refreshjwt` or `killtoken` over HTTP
     * while authenticating), it takes none.
     */
    internal suspend fun <T> signed(client: LoxoneClient, request: suspend (autht: String, sent: () -> Unit) -> T): T {
        if (holdsKeys()) return request(tokenHash(client, "http-autht")) {}
        keys.acquire()
        var held = true
        val release = {
            if (held) {
                held = false
                keys.release()
            }
        }
        try {
            return withContext(SigningKeys(this)) { request(tokenHash(client, "http-autht"), release) }
        } finally {
            release()
        }
    }

    /**
     * Runs [block], which gets `getkey2` keys and sends the requests they sign, holding [count] of the
     * [CONCURRENT_KEYS] permits, so that the keys of this authenticator's requests stay among those the
     * Miniserver holds ([tokenHash]). Nested in a block that holds permits already, it takes none.
     */
    private suspend fun <T> withKeys(count: Int, block: suspend () -> T): T {
        if (holdsKeys()) return block()
        var acquired = 0
        try {
            // Taken one by one: only the block under [mutex] takes more than one, so no two wait for each other.
            repeat(count) {
                keys.acquire()
                acquired++
            }
            return withContext(SigningKeys(this)) { block() }
        } finally {
            repeat(acquired) { keys.release() }
        }
    }

    private suspend fun holdsKeys() = currentCoroutineContext()[SigningKeys]?.authenticator === this

    private suspend fun execConditionalWithMutex(condition: () -> Boolean, block: suspend () -> Unit) {
        // The block's own refreshjwt and killtoken are authenticated: over HTTP the client signs them with
        // `autht` and asks for authentication first, which must not wait for the lock the block holds.
        if (currentCoroutineContext()[Authenticating]?.authenticator === this) return
        if (condition()) {
            mutex.withLock {
                if (condition()) {
                    // All permits: refreshjwt and killtoken over HTTP take two keys at once, one hashing the token
                    // in the path and one for `autht`.
                    withContext(Authenticating(this)) { withKeys(CONCURRENT_KEYS) { block() } }
                }
            }
        }
    }

    private companion object {
        val ONE_TIME_KEY = sysCommand<EmptyLoxoneMsgVal>("getkey", authenticated = false)

        /**
         * Keys of this authenticator's requests not used yet at once: one short of the three the Miniserver holds
         * for a user, left to other clients of the same user.
         */
        const val CONCURRENT_KEYS = 2
    }

    private class Authenticating(val authenticator: LoxoneTokenAuthenticator) :
        AbstractCoroutineContextElement(Authenticating) {
        companion object Key : CoroutineContext.Key<Authenticating>
    }

    private class SigningKeys(val authenticator: LoxoneTokenAuthenticator) :
        AbstractCoroutineContextElement(SigningKeys) {
        companion object Key : CoroutineContext.Key<SigningKeys>
    }
}
