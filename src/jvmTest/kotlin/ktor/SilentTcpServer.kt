package cz.smarteon.loxkt.ktor

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import kotlin.concurrent.thread
import kotlin.time.Duration

/**
 * A TCP server that accepts connections and reads what arrives, but never answers: a WebSocket
 * handshake to it neither opens nor fails, like one whose replies are lost on a dead network.
 * Lets a test see from the server side whether the client ever closes such a connection.
 */
class SilentTcpServer : Closeable {

    private val server = ServerSocket(0, 0, InetAddress.getLoopbackAddress())

    /** Connections accepted so far, in order. */
    val accepted = Channel<Socket>(Channel.UNLIMITED)

    val port: Int get() = server.localPort

    init {
        thread(isDaemon = true, name = "silent-tcp-server") {
            try {
                while (true) {
                    accepted.trySend(server.accept())
                }
            } catch (_: SocketException) {
                // closed
            }
        }
    }

    /**
     * Reads from [socket] until the client closes it and returns true, or returns false when it
     * is still open after [within].
     */
    suspend fun awaitClosedByClient(socket: Socket, within: Duration): Boolean = withContext(Dispatchers.IO) {
        socket.soTimeout = within.inWholeMilliseconds.toInt()
        val buffer = ByteArray(BUFFER_SIZE)
        try {
            while (socket.getInputStream().read(buffer) >= 0) {
                // drain the handshake request; a silent server never answers it
            }
            true
        } catch (_: SocketTimeoutException) {
            false
        } catch (_: SocketException) {
            true // reset by the client
        }
    }

    override fun close() {
        server.close()
    }

    private companion object {
        const val BUFFER_SIZE = 1024
    }
}
