package cz.smarteon.loxkt.js

import cz.smarteon.loxkt.LoxoneEndpoint
import cz.smarteon.loxkt.LoxoneException
import cz.smarteon.loxkt.ktor.KtorWebsocketLoxoneClient
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.*
import io.ktor.client.plugins.websocket.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.await
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.js.Promise
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A WebSocket whose open is given up must be closed by the JS engine, not left `CONNECTING`:
 * browsers queue every later WebSocket to the same host behind such a socket (RFC 6455, 4.1), so
 * the client could never reconnect. Runs against a Node TCP server that accepts the connection but
 * never answers the handshake, and checks from its side that the client closed the connection.
 * Flat [StringSpec]: Kotest nesting is unsupported on the JS runner (AGENTS.md).
 *
 * On Node, Ktor's JS engine uses the `ws` package. Closing a `CONNECTING` socket makes `ws` emit
 * `error` on the next tick, after Ktor already removed its listeners, so Node would throw it as
 * uncaught. A browser ignores an `error` event nobody listens to; [BrowserLikeWsErrors] makes `ws`
 * do the same while these tests run.
 *
 * Node only (it needs a TCP server): in the browser runner it registers no tests.
 */
class WebsocketOpenJsTest : StringSpec({

    if (isNode()) {
        beforeSpec { BrowserLikeWsErrors.install() }
        afterSpec { BrowserLikeWsErrors.uninstall() }

        "closes the opening socket when the open times out" {
            val server = SilentServer.start()
            val http = HttpClient { install(WebSockets) }
            val client = KtorWebsocketLoxoneClient(
                http,
                LoxoneEndpoint.local("127.0.0.1", server.port),
                dispatcher = Dispatchers.Default,
                wsOpenTimeout = 500.milliseconds
            )
            try {
                shouldThrow<LoxoneException> { client.callRaw("jdev/cfg/api") }
                withTimeout(2.seconds) { server.accepted.await() }

                withTimeout(3.seconds) { server.closedByClient.await() }
                server.closedByClient.isCompleted shouldBe true
            } finally {
                client.close()
                http.close()
                server.close()
            }
        }

        "closes the opening socket when closed while connecting" {
            val server = SilentServer.start()
            val http = HttpClient { install(WebSockets) }
            val client = KtorWebsocketLoxoneClient(
                http,
                LoxoneEndpoint.local("127.0.0.1", server.port),
                dispatcher = Dispatchers.Default
            )
            try {
                val attempt = async { runCatching { client.callRaw("jdev/cfg/api") } }
                withTimeout(2.seconds) { server.accepted.await() }

                withTimeout(2.seconds) { client.close() }

                withTimeout(2.seconds) { attempt.await() }.isFailure shouldBe true
                withTimeout(3.seconds) { server.closedByClient.await() }
                server.closedByClient.isCompleted shouldBe true
            } finally {
                http.close()
                server.close()
            }
        }
    }
})

private fun isNode(): Boolean =
    js("typeof process !== 'undefined' && process.versions != null && process.versions.node != null") as Boolean

/** While installed, `ws` drops an `error` event that has no listener, as a browser would. */
private object BrowserLikeWsErrors {
    private var prototype: dynamic = null
    private var originalEmit: dynamic = null

    suspend fun install() {
        val ws = (js("import('ws')") as Promise<dynamic>).await()
        val proto = ws.default.prototype
        val original = proto.emit
        prototype = proto
        originalEmit = original
        proto.emit = js(
            "(function (original) { return function (event) {" +
                " if (event === 'error' && this.listenerCount('error') === 0) return false;" +
                " return original.apply(this, arguments); }; })"
        )(original)
    }

    fun uninstall() {
        if (prototype != null) prototype.emit = originalEmit
    }
}

/** Node `net` server that accepts one connection, reads it and never answers. */
private class SilentServer private constructor(private val server: dynamic, val port: Int) {

    val accepted = CompletableDeferred<Unit>()
    val closedByClient = CompletableDeferred<Unit>()

    fun close() {
        server.close()
    }

    companion object {
        suspend fun start(): SilentServer {
            val net = (js("import('node:net')") as Promise<dynamic>).await()
            lateinit var silent: SilentServer
            val server = net.createServer { socket: dynamic ->
                silent.accepted.complete(Unit)
                socket.on("data") { _: dynamic -> }
                socket.on("error") { _: dynamic -> }
                socket.on("close") { _: dynamic -> silent.closedByClient.complete(Unit) }
            }
            suspendCoroutine { continuation ->
                server.listen(0, "127.0.0.1") { continuation.resume(Unit) }
            }
            silent = SilentServer(server, server.address().port as Int)
            return silent
        }
    }
}
