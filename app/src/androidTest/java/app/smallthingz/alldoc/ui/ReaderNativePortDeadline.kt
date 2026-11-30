package app.smallthingz.alldoc.ui

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement
import kotlin.math.min

/** Honor an explicitly supplied run deadline; each asynchronous condition gets its own finite wait. */
class ReaderNativePortDeadline : TestRule {
    private var end = Long.MAX_VALUE
    override fun apply(base: Statement, description: Description): Statement = object : Statement() {
        override fun evaluate() {
            val supplied = InstrumentationRegistry.getArguments().getString("alldocDeadlineElapsedMs")?.let {
                requireNotNull(it.toLongOrNull()) { "alldocDeadlineElapsedMs must be an elapsed-time deadline" }
            }
            end = supplied ?: Long.MAX_VALUE
            check()
            base.evaluate()
            check()
        }
    }
    fun check() {
        assertTrue("Native reader case exceeded the explicitly supplied elapsed-time deadline", SystemClock.elapsedRealtime() < end)
    }

    fun conditionDeadline(timeoutMillis: Long = 10_000L): Long {
        require(timeoutMillis > 0)
        check()
        return min(SystemClock.elapsedRealtime() + timeoutMillis, end)
    }

    fun check(conditionEnd: Long) {
        check()
        assertTrue("Native reader condition did not settle within its bounded wait", SystemClock.elapsedRealtime() < conditionEnd)
    }

    internal fun awaitModel(fixture: ReaderPersistenceTest.Fixture, ready: (ReaderModel) -> Boolean) {
        val conditionEnd = conditionDeadline(20_000L)
        while (true) {
            check(conditionEnd)
            var complete = false
            fixture.act { assertNull(it.error); complete = ready(it) }
            check(conditionEnd)
            if (complete) return
            SystemClock.sleep(20)
        }
    }
}
