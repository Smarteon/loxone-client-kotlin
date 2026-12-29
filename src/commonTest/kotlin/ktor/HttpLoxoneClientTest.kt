package cz.smarteon.loxkt.ktor

import cz.smarteon.loxkt.Codec
import cz.smarteon.loxkt.InMemoryTokenRepository
import cz.smarteon.loxkt.LoxoneAuth
import cz.smarteon.loxkt.LoxoneCommands
import cz.smarteon.loxkt.LoxoneCredentials
import cz.smarteon.loxkt.LoxoneCrypto
import cz.smarteon.loxkt.LoxoneEndpoint
import cz.smarteon.loxkt.LoxoneEndpoint.Companion.local
import cz.smarteon.loxkt.LoxoneProfile
import cz.smarteon.loxkt.LoxoneTokenAuthenticator
import cz.smarteon.loxkt.TimeUtils
import cz.smarteon.loxkt.callForMsg
import cz.smarteon.loxkt.message.ApiInfo
import cz.smarteon.loxkt.message.Hashing
import cz.smarteon.loxkt.message.LoxoneMsgVal
import cz.smarteon.loxkt.message.TestingLoxValues.API_INFO_MSG_VAL
import cz.smarteon.loxkt.message.TestingLoxValues.HASHING
import cz.smarteon.loxkt.message.TestingLoxValues.token
import cz.smarteon.loxkt.message.TestingLoxValues.tokenRefreshResponse
import cz.smarteon.loxkt.message.TestingMessages.htmlError
import cz.smarteon.loxkt.message.TestingMessages.okMsg
import cz.smarteon.loxkt.message.Token
import cz.smarteon.loxkt.message.TokenPermission
import cz.smarteon.loxkt.message.sysCommand
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.WordSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.*
import io.ktor.http.*
import io.ktor.utils.io.core.*
import io.ktor.utils.io.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class HttpLoxoneClientTest : WordSpec({

    val mockEngine = MockEngine { request ->
        fun respondJson(body: String) = respond(body, headers = headersOf("Content-Type", "application/json"))
        fun respondHtmlError(status: HttpStatusCode) =
            respondError(status, htmlError(status), headersOf("Content-Type", "text/html"))

        val path = request.url.encodedPath
        when {
            path == "/jdev/cfg/api" -> respondJson(okMsg("dev/cfg/api", API_INFO_MSG_VAL))

            path == "/jdev/sys/tokenAuthTest" -> {
                if (request.url.encodedQuery.contains("autht")) {
                    respondJson(okMsg("dev/sys/tokenAuthTest", "authenticated"))
                } else {
                    respondHtmlError(HttpStatusCode.Unauthorized)
                }
            }

            path == "/jdev/sys/basicAuthTest" -> {
                if (request.headers.contains("Authorization")) {
                    respondJson(okMsg("dev/sys/basicAuthTest", "authenticated"))
                } else {
                    respondHtmlError(HttpStatusCode.Unauthorized)
                }
            }

            path == "/jdev/sys/getkey2/user" -> respondJson(okMsg("dev/sys/getkey2/user", HASHING))

            path.startsWith("/jdev/sys/getjwt") -> {
                val validUntil = TimeUtils.currentLoxoneSeconds().plus(60)
                respondJson(okMsg(path.substring(1), token(validUntil)))
            }

            request.method == HttpMethod.Post && path.startsWith("/dev/fsput") -> {
                val payloadSize = request.body.toByteArray().size
                respondJson(okMsg(path.substring(1), payloadSize.toString()))
            }

            path == "/jdev/fsget/test" -> respond("success".toByteArray(), status = HttpStatusCode.OK)

            path.startsWith("/testRedirect") -> {
                respondRedirect("http://test.xyz/${path.substringAfter("Redirect/")}")
            }

            else -> respondHtmlError(HttpStatusCode.NotFound)
        }
    }

    "not authenticated client" should {
        val client = KtorHttpLoxoneClient(local("10.0.1.77"), LoxoneAuth.None, mockEngine)

        "call raw" {
            client.callRaw("jdev/cfg/api") shouldBe okMsg("dev/cfg/api", API_INFO_MSG_VAL)
        }

        "call" {
            val response = client.call(ApiInfo.command)
            response.code shouldBe "200"
            response.value shouldBe API_INFO_MSG_VAL
            response.control shouldBe "dev/cfg/api"
        }

        "fail call authenticated" {
            shouldThrow<ClientRequestException> {
                client.call(sysCommand<LoxoneMsgVal>("authTest"))
            }
        }

        client.close()
    }

    "authenticated client" should {
        val endpoint = local("10.0.1.77")
        val profile = LoxoneProfile(endpoint, LoxoneCredentials("user", "pass"))

        suspend fun withClient(
            auth: LoxoneAuth = LoxoneAuth.Basic(profile),
            block: suspend KtorHttpLoxoneClient.() -> Unit
        ) {
            val client = KtorHttpLoxoneClient(endpoint, auth, mockEngine)
            client.block()
            client.close()
        }

        "call authenticated by token" {
            withClient(LoxoneAuth.Token(LoxoneTokenAuthenticator(profile))) {
                val response = call(sysCommand<LoxoneMsgVal>("tokenAuthTest"))
                response.code shouldBe "200"
            }
        }

        "refresh and kill a token with autht" {
            val engine = MockEngine { request ->
                val path = request.url.encodedPath
                val signed = request.url.parameters.contains("autht")
                fun ok(value: String) =
                    respond(okMsg(path.substring(1), value), headers = headersOf("Content-Type", "application/json"))
                when {
                    path == "/jdev/sys/getkey2/user" -> ok(HASHING)
                    path.startsWith("/jdev/sys/refreshjwt/") && signed ->
                        ok(tokenRefreshResponse(TimeUtils.currentLoxoneSeconds().plus(1000)))
                    path.startsWith("/jdev/sys/killtoken/") && signed -> ok("\"\"")
                    path == "/jdev/sys/tokenAuthTest" && signed -> ok("\"authenticated\"")
                    else -> respondError(HttpStatusCode.Unauthorized)
                }
            }
            val repository = InMemoryTokenRepository()
            repository.putToken(profile, Token("old", byteArrayOf(1), TimeUtils.currentLoxoneSeconds().plus(200), 4, false))
            val authenticator = LoxoneTokenAuthenticator(profile, repository)
            val client = KtorHttpLoxoneClient(endpoint, LoxoneAuth.Token(authenticator), engine)
            try {
                withTimeout(10.seconds) { client.call(sysCommand<LoxoneMsgVal>("tokenAuthTest")) }.code shouldBe "200"
                repository.getToken(profile)?.token shouldBe "REFRESHED_TOKEN_VALUE"

                authenticator.killToken(client)
                repository.getToken(profile) shouldBe null
            } finally {
                client.close()
            }
            engine.requestHistory.map { it.url.encodedPath.split('/')[3] }.filter { it != "getkey2" } shouldBe
                listOf("refreshjwt", "tokenAuthTest", "killtoken")
        }

        "sign concurrent requests with keys the Miniserver still holds" {
            val miniserver = KeyPoolMiniserver()
            withKeyPoolClient(miniserver) { client, _ ->
                coroutineScope { List(10) { async { client.callRaw("jdev/sys/tokenAuthTest") } }.awaitAll() }
            }
            miniserver.refused shouldBe 0
            miniserver.mostKeysWaiting shouldBe 2
        }

        "leave a key to other clients while refreshing the token over HTTP" {
            val miniserver = KeyPoolMiniserver()
            withKeyPoolClient(miniserver) { client, authenticator ->
                coroutineScope {
                    val requests = List(6) { async { client.callRaw("jdev/sys/tokenAuthTest") } }
                    authenticator.refreshToken(client)
                    requests.awaitAll()
                }
            }
            miniserver.refused shouldBe 0
            miniserver.mostKeysWaiting shouldBe 2
        }

        "sign other requests while a large answer is still coming" {
            val bodies = CompletableDeferred<Unit>()
            val miniserver = KeyPoolMiniserver(slowBody = bodies)
            withKeyPoolClient(miniserver) { client, _ ->
                coroutineScope {
                    val downloads = List(2) { async { client.callRawForData("jdev/fsget/large") } }
                    repeat(2) { miniserver.answered.receive() }
                    client.callRaw("jdev/sys/tokenAuthTest")
                    bodies.complete(Unit)
                    downloads.awaitAll().forEach { it.size shouldBe 4 }
                }
            }
            miniserver.refused shouldBe 0
        }

        "log requests without autht, tokens and password hashes" {
            redactSecrets("REQUEST: https://ms/jdev/sps/LoxAPPversion3?user=u&autht=0A1B2C3D") shouldBe
                "REQUEST: https://ms/jdev/sps/LoxAPPversion3?user=u&autht=***"
            redactSecrets("""{"LL": {"value": {"token": "eyJ0.eyJ1.c2ln", "key": "4142", "validUntil": 1}}}""") shouldBe
                """{"LL": {"value": {"token": "***", "key": "***", "validUntil": 1}}}"""
            redactSecrets("REQUEST: https://ms/jdev/sps/updateuserpwdh/1a-2b/75C4C904?user=u&autht=0A") shouldBe
                "REQUEST: https://ms/jdev/sps/updateuserpwdh/1a-2b/***?user=u&autht=***"
            redactSecrets("REQUEST: https://ms/jdev/sps/ios/05f9baa8/c-1/set/1?user=u&autht=0A") shouldBe
                "REQUEST: https://ms/jdev/sps/ios/***/c-1/set/1?user=u&autht=***"
            redactSecrets("""{"LL": { "control": "dev/sps/ios/05f9baa8/c-1/on", "value": "1", "Code": "200"}}""") shouldBe
                """{"LL": { "control": "dev/sps/ios/***/c-1/on", "value": "1", "Code": "200"}}"""
            redactSecrets("REQUEST: https://ms/jdev/sys/getjwt/h/u/4/id/info?method=totp&otp=639c8b03") shouldBe
                "REQUEST: https://ms/jdev/sys/getjwt/h/u/4/id/info?method=totp&otp=***"
        }

        "log the answer to a password change without the hash it echoes" {
            // As Ktor's Logging hands a response to the client's logger (AT log, firmware 17.3).
            val response = """RESPONSE: 200 OK
                |METHOD: GET
                |FROM: https://ms/jdev/sps/updateuserpwdh/1a-2b/$HASH?user=u&autht=0A
                |BODY START
                |{"LL": { "control": "dev/sps/updateuserpwdh/1a-2b/$HASH", "value": "$HASH", "Code": "200"}}
                |
                |BODY END
            """.trimMargin()
            redactSecrets(response) shouldBe """RESPONSE: 200 OK
                |METHOD: GET
                |FROM: https://ms/jdev/sps/updateuserpwdh/1a-2b/***?user=u&autht=***
                |BODY START
                |{"LL": { "control": "dev/sps/updateuserpwdh/1a-2b/***", "value": "***", "Code": "200"}}
                |
                |BODY END
            """.trimMargin()
        }

        "log the answer to an encrypted WebSocket command without its value" {
            // As the WebSocket client logs an incoming message (AT log, firmware 17.3).
            val cipher = "jdev/sys/enc/Q2lw%2BaGVy%3D"
            redactSecrets("""{"LL": { "control": "$cipher", "value": "$HASH", "Code": "200"}}""") shouldBe
                """{"LL": { "control": "$cipher", "value": "***", "Code": "200"}}"""
            redactSecrets("""{"LL": {"control": "$cipher", "Code": "200", "value": "{\"a\": \"b\"}"}}""") shouldBe
                """{"LL": {"control": "$cipher", "Code": "200", "value": "***"}}"""
            redactSecrets("""{"LL": { "control": "jdev/sps/io/x/on", "value": "1", "Code": "200"}}""") shouldBe
                """{"LL": { "control": "jdev/sps/io/x/on", "value": "1", "Code": "200"}}"""
        }

        "send a command's query parameters" {
            val engine = MockEngine { request ->
                if (request.url.parameters["tokenHash"] == "true") {
                    respond(
                        okMsg("dev/sys/getjwt", token(TimeUtils.currentLoxoneSeconds().plus(43200))),
                        headers = headersOf("Content-Type", "application/json")
                    )
                } else {
                    respondError(HttpStatusCode.PreconditionFailed)
                }
            }
            val client = KtorHttpLoxoneClient(endpoint, LoxoneAuth.None, engine)
            try {
                client.callForMsg(LoxoneCommands.Tokens.getWithToken("hash", "user", TokenPermission.WEB))
                    .token shouldBe "8E2AA590E996B321C0E17C3FA9F7A3C17BD376CC"
            } finally {
                client.close()
            }
        }

        "call authenticated by basic auth" {
            withClient {
                val response = call(sysCommand<LoxoneMsgVal>("basicAuthTest"))
                response.code shouldBe "200"
            }
        }

        suspend fun requestsToLogIn(at: LoxoneEndpoint): Int {
            val engine = MockEngine { request ->
                if (request.headers.contains("Authorization")) {
                    respond(
                        okMsg("dev/sys/basicAuthTest", "authenticated"),
                        headers = headersOf("Content-Type", "application/json")
                    )
                } else {
                    respondError(
                        HttpStatusCode.Unauthorized,
                        headers = headersOf("WWW-Authenticate", "Basic realm=\"Loxone\"")
                    )
                }
            }
            val client = KtorHttpLoxoneClient(at, LoxoneAuth.Basic(profile), engine)
            try {
                client.callRaw("jdev/sys/basicAuthTest")
            } finally {
                client.close()
            }
            return engine.requestHistory.size
        }

        "send basic auth on the first request over https" {
            requestsToLogIn(LoxoneEndpoint("miniserver.example")) shouldBe 1
        }

        "send basic auth only when asked over plain http" {
            requestsToLogIn(endpoint) shouldBe 2
        }

        "send basic auth on the first request after a redirect to https" {
            val engine = MockEngine { request ->
                when {
                    !request.url.protocol.isSecure() ->
                        respondRedirect("https://miniserver.example${request.url.encodedPath}")
                    request.headers.contains("Authorization") -> respond(
                        okMsg("dev/sys/basicAuthTest", "authenticated"),
                        headers = headersOf("Content-Type", "application/json")
                    )
                    else -> respondError(
                        HttpStatusCode.Unauthorized,
                        headers = headersOf("WWW-Authenticate", "Basic realm=\"Loxone\"")
                    )
                }
            }
            val client = KtorHttpLoxoneClient(endpoint, LoxoneAuth.Basic(profile), engine)
            try {
                client.callRaw("jdev/sys/basicAuthTest")
            } finally {
                client.close()
            }
            engine.requestHistory.map { it.url.host to it.headers.contains("Authorization") } shouldBe listOf(
                "10.0.1.77" to false,
                "miniserver.example" to true,
            )
        }

        "try a wrong password no more times than before" {
            val engine = MockEngine {
                respondError(
                    HttpStatusCode.Unauthorized,
                    headers = headersOf("WWW-Authenticate", "Basic realm=\"Loxone\"")
                )
            }
            val client = KtorHttpLoxoneClient(LoxoneEndpoint("miniserver.example"), LoxoneAuth.Basic(profile), engine)
            try {
                shouldThrow<ClientRequestException> { client.callRaw("jdev/sys/basicAuthTest") }
            } finally {
                client.close()
            }
            engine.requestHistory.size shouldBe 2
        }

        "call basic auth with redirect" {
            withClient {
                val response = callRaw("testRedirect/jdev/sys/basicAuthTest")
                response shouldBe okMsg("dev/sys/basicAuthTest", "authenticated")
            }
        }

        "call post" {
            withClient {
                val response = postRaw("dev/fsput/test", "test".toByteArray())
                response shouldBe okMsg("dev/fsput/test", "4")
            }
        }

        "call raw for data" {
            withClient {
                val response = callRawForData("jdev/fsget/test")
                response shouldBe "success".toByteArray()
            }
        }
    }

})

/**
 * [block] with an HTTP client of [profile] whose token signs requests to [miniserver], under a timeout: a
 * request waiting for a permit to sign that never comes would otherwise hang the test.
 */
private suspend fun withKeyPoolClient(
    miniserver: KeyPoolMiniserver,
    block: suspend (KtorHttpLoxoneClient, LoxoneTokenAuthenticator) -> Unit
) {
    val profile = LoxoneProfile(local("10.0.1.77"), LoxoneCredentials("user", "pass"))
    val repository = InMemoryTokenRepository()
    repository.putToken(profile, Token(KeyPoolMiniserver.TOKEN, byteArrayOf(1), TimeUtils.currentLoxoneSeconds().plus(9000), 4, false))
    val authenticator = LoxoneTokenAuthenticator(profile, repository)
    val client = KtorHttpLoxoneClient(profile.endpoint, LoxoneAuth.Token(authenticator), miniserver.engine)
    try {
        withTimeout(10.seconds) { block(client, authenticator) }
    } finally {
        client.close()
    }
}

/**
 * Signs requests as a Gen1 Miniserver on firmware 17.3.11.23 checks them: every `getkey2` answers a new key, which
 * signs one request only, and of the keys not used yet it holds the last [POOL] (a fourth evicts the oldest). A
 * request with a hash of a key it doesn't hold, in `autht` or in the path of `refreshjwt`, is refused with 401,
 * counted in [refused]. [mostKeysWaiting] is the most keys issued and not used yet at once, evicted ones included.
 * With [slowBody], `fsget` answers at once, but its body only once [slowBody] completes; each such answer goes to
 * [answered].
 */
private class KeyPoolMiniserver(private val slowBody: CompletableDeferred<Unit>? = null) {
    private val lock = Mutex()
    private val keys = ArrayDeque<ByteArray>()
    private var waiting = 0
    private val tokens = mutableSetOf(TOKEN)
    var refused = 0
        private set
    var mostKeysWaiting = 0
        private set
    val answered = Channel<Unit>(Channel.UNLIMITED)

    val engine = MockEngine { request ->
        val path = request.url.encodedPath
        fun ok(value: String) =
            respond(okMsg(path.substring(1), value), headers = headersOf("Content-Type", "application/json"))
        if (path.startsWith("/jdev/sys/getkey2/")) {
            val key = Random.nextBytes(20)
            lock.withLock {
                keys.addLast(key)
                if (keys.size > POOL) keys.removeFirst()
                waiting++
                mostKeysWaiting = maxOf(mostKeysWaiting, waiting)
            }
            // Lets the other requests ask for their keys before this one signs with its own.
            delay(20.milliseconds)
            ok("""{"key": "${Codec.bytesToHex(key)}", "salt": "73", "hashAlg": "SHA1"}""")
        } else {
            val refresh = path.startsWith("/jdev/sys/refreshjwt/")
            val hashes = listOfNotNull(request.url.parameters["autht"], if (refresh) path.split('/')[4] else null)
            val accepted = lock.withLock { hashes.all { use(it) }.also { if (!it) refused++ } }
            when {
                !accepted -> respondError(HttpStatusCode.Unauthorized)
                refresh -> {
                    lock.withLock { tokens += "REFRESHED_TOKEN_VALUE" }
                    ok(tokenRefreshResponse(TimeUtils.currentLoxoneSeconds().plus(9000)))
                }
                path.startsWith("/jdev/fsget/") -> {
                    answered.send(Unit)
                    respond(
                        CoroutineScope(Dispatchers.Default).writer {
                            slowBody?.await()
                            channel.writeFully(byteArrayOf(1, 2, 3, 4))
                        }.channel,
                        HttpStatusCode.OK
                    )
                }
                else -> ok("\"authenticated\"")
            }
        }
    }

    /** Uses up the held key [hash] was made with, by one of [tokens]; false when there is none. */
    private fun use(hash: String): Boolean {
        val key = keys.firstOrNull { key ->
            tokens.any { LoxoneCrypto.loxoneHmac(it, Hashing(key, "", "SHA1"), "test") == hash }
        } ?: return false
        keys.remove(key)
        waiting--
        return true
    }

    companion object {
        const val TOKEN = "tok"
        private const val POOL = 3
    }
}

/** A SHA256 password hash as `updateuserpwdh` carries it. */
private const val HASH = "CB6EE76C8E5403AA303D353C4F2883700BEF489BDB8412D522C80507DF9394E4"
