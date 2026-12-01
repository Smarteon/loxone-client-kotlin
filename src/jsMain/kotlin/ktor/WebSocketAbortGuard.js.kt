package cz.smarteon.loxkt.ktor

import io.ktor.util.PlatformUtils
import kotlinx.coroutines.await
import kotlin.js.Promise

private var guarded = false

/**
 * On Node, patches `close()` of the `ws` WebSocket (the class Ktor's JS engine creates there) so
 * that closing a `CONNECTING` socket first adds a no-op `error` listener: the `error` that `ws`
 * then emits for the aborted handshake is the expected outcome of that close, not a crash. Other
 * listeners still receive it, and no other `error` is affected. Same browser check as Ktor, which
 * uses the native WebSocket there.
 */
internal actual suspend fun guardWebSocketAbort() {
    if (guarded || PlatformUtils.IS_BROWSER) return
    val ws = (js("import('ws')") as Promise<dynamic>).await().default
    installAbortGuard(ws.prototype)
    guarded = true
}

@Suppress("UNUSED_PARAMETER")
private fun installAbortGuard(prototype: dynamic) {
    js(
        """
        if (!prototype.__loxktAbortGuard) {
            var close = prototype.close;
            prototype.close = function () {
                if (this.readyState === 0) this.once('error', function () {});
                return close.apply(this, arguments);
            };
            prototype.__loxktAbortGuard = true;
        }
        """
    )
}
