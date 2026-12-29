package cz.smarteon.loxkt.ktor

import cz.smarteon.loxkt.LoxoneEndpoint
import cz.smarteon.loxkt.LoxoneException
import cz.smarteon.loxkt.message.ApiInfo
import cz.smarteon.loxkt.message.TestingLoxValues.API_INFO_MSG_VAL
import cz.smarteon.loxkt.message.TestingMessages.okMsg
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.*
import io.ktor.client.plugins.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class WebsocketLoxoneClientIT : StringSpec({

    "should call simple command" {
        val ctx = startTestWebSocketServer(
            "jdev/cfg/api" to { _ -> sendLoxoneResponse(okMsg("dev/cfg/api", API_INFO_MSG_VAL)) }
        )
        val bgDispatcher = UnconfinedTestDispatcher()
        val client = KtorWebsocketLoxoneClient(ctx.testedClient, dispatcher = bgDispatcher)

        client.callRaw("jdev/cfg/api") shouldBe okMsg("dev/cfg/api", API_INFO_MSG_VAL)
        ctx.received.receive() shouldBe "jdev/cfg/api"

        val response = client.call(ApiInfo.command)
        response.code shouldBe "200"
        response.value shouldBe API_INFO_MSG_VAL
        response.control shouldBe "dev/cfg/api"
        ctx.received.receive() shouldBe "jdev/cfg/api"

        // keepalive is sent every 4 minutes
        bgDispatcher.scheduler.advanceTimeBy(245.seconds)
        ctx.received.receive() shouldBe "keepalive"

        client.close()
    }

    "should tell when the Miniserver ends the session" {
        val ctx = startTestWebSocketServer("jdev/cfg/api" to { _ -> send(Frame.Close()) })
        val client = KtorWebsocketLoxoneClient(ctx.testedClient)
        val lost = async(start = CoroutineStart.UNDISPATCHED) { client.sessionLost.first() }

        val call = async { runCatching { client.callRaw("jdev/cfg/api") } }
        withTimeout(5.seconds) { lost.await() }

        call.cancel()
        client.close()
    }

    "should not open a session once closed" {
        val ctx = startTestWebSocketServer(
            "jdev/cfg/api" to { _ -> sendLoxoneResponse(okMsg("dev/cfg/api", API_INFO_MSG_VAL)) }
        )
        val client = KtorWebsocketLoxoneClient(ctx.testedClient, dispatcher = UnconfinedTestDispatcher())

        client.close()

        shouldThrow<LoxoneException> { client.callRaw("jdev/cfg/api") }
        ctx.received.tryReceive().isSuccess shouldBe false
    }

    "can be constructed via the public endpoint constructor and closed without connecting" {
        // exercises the public constructor (builds its own HttpClient); no session is opened
        val client = KtorWebsocketLoxoneClient(LoxoneEndpoint.local("127.0.0.1"))
        client.close()
    }

    // A socket left CONNECTING after its open is given up holds the server's slot and, in browsers,
    // blocks every later WebSocket to that host (RFC 6455, 4.1): it must be closed, not just abandoned.
    "should close the opening socket when the open times out" {
        SilentTcpServer().use { server ->
            val http = HttpClient { install(WebSockets) }
            val client = KtorWebsocketLoxoneClient(
                http,
                LoxoneEndpoint.local("127.0.0.1", server.port),
                dispatcher = Dispatchers.Default,
                wsOpenTimeout = 500.milliseconds
            )

            shouldThrow<LoxoneException> { client.callRaw("jdev/cfg/api") }
            val socket = withTimeout(2.seconds) { server.accepted.receive() }

            server.awaitClosedByClient(socket, within = 3.seconds) shouldBe true

            client.close()
            http.close()
        }
    }

    "should close the opening socket when closed while connecting" {
        SilentTcpServer().use { server ->
            val http = HttpClient { install(WebSockets) }
            val client = KtorWebsocketLoxoneClient(
                http,
                LoxoneEndpoint.local("127.0.0.1", server.port),
                dispatcher = Dispatchers.Default
            )

            val attempt = async { runCatching { client.callRaw("jdev/cfg/api") } }
            val socket = withTimeout(2.seconds) { server.accepted.receive() }

            withTimeout(2.seconds) { client.close() }

            withTimeout(2.seconds) { attempt.await() }.isFailure shouldBe true
            server.awaitClosedByClient(socket, within = 3.seconds) shouldBe true

            http.close()
        }
    }
})
