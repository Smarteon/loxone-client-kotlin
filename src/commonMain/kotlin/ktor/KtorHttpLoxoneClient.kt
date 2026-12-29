package cz.smarteon.loxkt.ktor

import cz.smarteon.loxkt.Codec
import cz.smarteon.loxkt.Command
import cz.smarteon.loxkt.HttpLoxoneClient
import cz.smarteon.loxkt.LoxoneAuth
import cz.smarteon.loxkt.LoxoneEndpoint
import cz.smarteon.loxkt.LoxoneResponse
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.api.*
import io.ktor.client.plugins.auth.*
import io.ktor.client.plugins.auth.providers.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.plugins.logging.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.util.*
import kotlin.jvm.JvmOverloads
import kotlin.time.Duration.Companion.seconds

class KtorHttpLoxoneClient internal constructor(
    private val endpoint: LoxoneEndpoint,
    private val authentication: LoxoneAuth = LoxoneAuth.None,
    httpClientEngine: HttpClientEngine? = null
) : HttpLoxoneClient {

    @JvmOverloads constructor(
        endpoint: LoxoneEndpoint,
        authentication: LoxoneAuth = LoxoneAuth.None,
    ) : this(endpoint, authentication, null)

    private val logger = KotlinLogging.logger {}

    private val httpClient = httpClientEngine?.let { HttpClient(it) { configure() } } ?: HttpClient { configure() }

    private fun HttpClientConfig<*>.configure() {
        expectSuccess = true
        install(ContentNegotiation) {
            json(Codec.loxJson)
        }
        install(Logging) {
            logger = object : Logger {
                override fun log(message: String) {
                    this@KtorHttpLoxoneClient.logger.debug { redactSecrets(message) }
                }
            }
            level = LogLevel.ALL
            sanitizeHeader { it == HttpHeaders.Authorization }
        }
        if (authentication is LoxoneAuth.Basic) {
            install(Auth) {
                basic {
                    credentials { BasicAuthCredentials(authentication.username, authentication.password) }
                }
            }
            install(PreemptiveBasicAuth) {
                username = authentication.username
                password = authentication.password
            }
        }
        install(HttpRedirect) {
            checkHttpMethod = false
        }
        // A request the Miniserver never answers would otherwise hang the caller forever. Generous
        // enough for the structure file (LoxAPP3.json) of a large installation on a slow link.
        install(HttpTimeout) {
            requestTimeoutMillis = REQUEST_TIMEOUT.inWholeMilliseconds
        }
    }

    override suspend fun <RESPONSE : LoxoneResponse> call(command: Command<RESPONSE>): RESPONSE {
        if (command.authenticated) {
            authentication.tokenAuthenticator?.ensureAuthenticated(this)
        }

        return request(
            addAuth = command.authenticated,
            path = {
                appendPathSegments(command.pathSegments)
                command.query.forEach { (name, value) -> parameters.append(name, value) }
            }
        ) { it.body(command.responseType.typeInfo) }
    }

    override suspend fun callRaw(command: String): String =
        callRawForResponse(command) { it.body() }

    override suspend fun callRawForData(command: String): ByteArray =
        callRawForResponse(command) { it.body() }

    private suspend fun <T> callRawForResponse(command: String, read: suspend (HttpResponse) -> T): T {
        authentication.tokenAuthenticator?.ensureAuthenticated(this)
        return request(path = { appendEncodedPathSegments(command) }, read = read)
    }

    override suspend fun postRaw(command: String, payload: ByteArray): String {
        authentication.tokenAuthenticator?.ensureAuthenticated(this)
        return request(
            method = HttpMethod.Post,
            path = { appendPathSegments(command) },
            body = { setBody(payload) }
        ) { it.bodyAsText() }
    }

    @Suppress("TooGenericExceptionCaught")
    override suspend fun close() {
        try {
            logger.debug { "Closing authenticator" }
            authentication.tokenAuthenticator?.close(this@KtorHttpLoxoneClient)
        } catch (e: Exception) {
            logger.error(e) { "Error closing authenticator" }
        }
        logger.debug { "Closing http client" }
        httpClient.close()
    }

    /**
     * Sends a [method] request to [path] of the endpoint and [read]s its answer. With [addAuth] and a token, it is
     * signed with `autht` of a key of its own ([LoxoneTokenAuthenticator.signed]); the permit to sign goes back once
     * the answer comes, before its body is read, so a large download doesn't hold up other requests.
     */
    @Suppress("LongParameterList")
    private suspend fun <T> request(
        method: HttpMethod = HttpMethod.Get,
        addAuth: Boolean = true,
        path: URLBuilder.() -> Unit,
        body: HttpRequestBuilder.() -> Unit = {},
        read: suspend (HttpResponse) -> T
    ): T {
        suspend fun send(autht: String?, sent: () -> Unit) = httpClient.prepareRequest {
            this.method = method
            url {
                protocol = if (endpoint.useSsl) URLProtocol.HTTPS else URLProtocol.HTTP
                host = endpoint.host
                port = endpoint.port
                appendEncodedPathSegments(endpoint.path)
                path()
                if (autht != null && authentication is LoxoneAuth.Token) {
                    parameters.append("user", authentication.authenticator.user)
                    parameters.append("autht", autht)
                }
            }
            body()
        }.execute { response ->
            sent()
            read(response)
        }

        return if (addAuth && authentication is LoxoneAuth.Token) {
            authentication.authenticator.signed(this, ::send)
        } else {
            send(null) {}
        }
    }
}

private val REQUEST_TIMEOUT = 60.seconds

private val SECRETS = Regex("""(autht=|otp=|"token"\s*:\s*"|"key"\s*:\s*"|updateuserpwdh/[^/\s"]+/)[^&"\s?]+""")

/** The hash of the visualization password in a secured command, the control and its command stay readable. */
private val VISU_HASH = Regex("""(sps/ios/)[^/&"\s?]+""")

/** The string `value` of an answer to `updateuserpwdh` or to an encrypted command: it may echo a secret. */
private val ECHOED_SECRET =
    Regex("""("control"\s*:\s*"[^"]*(?:updateuserpwdh|sys/enc/)[^"]*"[^{}]*?"value"\s*:\s*")(?:[^"\\]|\\.)*""")

/**
 * [text] without `autht` and `otp` values, the `token` and `key` of token responses, the password hash of
 * `updateuserpwdh`, the hash of the visualization password in secured commands and the `value` the Miniserver answers
 * to `updateuserpwdh` or to an encrypted command, for the client's own logging of requests and messages. Ktor's own
 * loggers and the message of a `ClientRequestException` still carry the whole URL.
 */
internal fun redactSecrets(text: String): String =
    text.replace(SECRETS, "\$1***").replace(VISU_HASH, "\$1***").replace(ECHOED_SECRET, "\$1***")

private class PreemptiveBasicAuthConfig {
    var username: String = ""
    var password: String = ""
}

/**
 * Sends Basic credentials with the first request instead of waiting for a 401. Unlike Ktor's
 * `sendWithoutRequest`, a [Send] hook also covers requests made by [HttpRedirect]. Never over plain
 * http, as the Miniserver only redirects it.
 */
private val PreemptiveBasicAuth = createClientPlugin("PreemptiveBasicAuth", ::PreemptiveBasicAuthConfig) {
    val header = "Basic " + "${pluginConfig.username}:${pluginConfig.password}".encodeBase64()
    on(Send) { request ->
        if (request.url.protocol.isSecure() && !request.headers.contains(HttpHeaders.Authorization)) {
            request.headers[HttpHeaders.Authorization] = header
        }
        proceed(request)
    }
}
