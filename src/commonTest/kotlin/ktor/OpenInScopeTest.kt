package cz.smarteon.loxkt.ktor

import cz.smarteon.loxkt.LoxoneException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class OpenInScopeTest : StringSpec({

    // Far longer than any assertion below waits: a test that hits it would time out.
    val longOpenTimeout = 60.seconds

    "returns the handed-over value and keeps the job running" {
        val scope = CoroutineScope(Job() + Dispatchers.Default)
        val released = CompletableDeferred<Unit>()
        try {
            val value = withTimeout(5.seconds) {
                openInScope<String>(scope, longOpenTimeout) { opened ->
                    opened.complete("session")
                    released.await()
                }
            }
            value shouldBe "session"
            scope.coroutineContext[Job]!!.children.count { it.isActive } shouldBe 1
        } finally {
            scope.cancel()
        }
    }

    "fails right away when the scope was cancelled before the job started" {
        // A concurrent close() cancels the client's scope between ensureSession()'s closed check
        // and the launch: the job never runs, so nothing would ever complete the deferred.
        val scope = CoroutineScope(Job() + Dispatchers.Default)
        scope.cancel("Closing the connection")
        var started = false

        val error = shouldThrow<LoxoneException> {
            withTimeout(5.seconds) {
                openInScope<String>(scope, longOpenTimeout) { started = true }
            }
        }

        error.message shouldContain "cancelled"
        started shouldBe false
    }

    "fails right away when the job ends without handing over a value" {
        val scope = CoroutineScope(Job() + Dispatchers.Default)
        try {
            shouldThrow<LoxoneException> {
                withTimeout(5.seconds) { openInScope<String>(scope, longOpenTimeout) { } }
            }.message shouldContain "ended before it opened"
        } finally {
            scope.cancel()
        }
    }

    "cancels the job when nothing is handed over in time" {
        val scope = CoroutineScope(Job() + Dispatchers.Default)
        val jobCancelled = CompletableDeferred<Unit>()
        try {
            shouldThrow<LoxoneException> {
                openInScope<String>(scope, 200.milliseconds) {
                    try {
                        awaitCancellation()
                    } finally {
                        jobCancelled.complete(Unit)
                    }
                }
            }.message shouldContain "not opened within"
            withTimeout(5.seconds) { jobCancelled.await() }
        } finally {
            scope.cancel()
        }
    }
})
