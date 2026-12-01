package cz.smarteon.loxkt.ktor

/**
 * Makes closing a WebSocket that is still opening safe on the current platform. Called before
 * every open; cheap after the first call.
 *
 * Needed on Node only: there Ktor's JS engine uses the `ws` package, and when an open is given up
 * Ktor removes its listeners and then closes the `CONNECTING` socket. `ws` reports that close as an
 * `error` event on the next tick, and Node throws an `error` event nobody listens to as an uncaught
 * exception, which ends the process. Browsers, the JVM and native need nothing.
 */
internal expect suspend fun guardWebSocketAbort()
