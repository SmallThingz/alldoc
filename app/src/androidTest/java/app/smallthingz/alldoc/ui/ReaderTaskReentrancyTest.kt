package app.smallthingz.alldoc.ui

import android.os.CancellationSignal
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Actual ReaderModel.Task, controlled suspend blocks only: no document/native/render backend. */
@RunWith(AndroidJUnit4::class)
class ReaderTaskReentrancyTest {
    private class TaskAccess(reader: ReaderModel) {
        private val task = reader.javaClass.getDeclaredField("rendering").apply { isAccessible = true }.get(reader)
        private val type = task.javaClass
        private val start = type.getDeclaredMethod("start", Function2::class.java).apply { isAccessible = true }
        private val cancel = type.getDeclaredMethod("cancel").apply { isAccessible = true }
        private val jobField = type.getDeclaredField("job").apply { isAccessible = true }
        private val signalField = type.getDeclaredField("signal").apply { isAccessible = true }
        val job get() = jobField.get(task) as Job?
        val signal get() = signalField.get(task) as CancellationSignal?
        fun start(block: suspend (CancellationSignal) -> Unit) { start.invoke(task, block) }
        fun cancel() { cancel.invoke(task) }
    }

    @Test(timeout = 20_000) fun synchronousNestedStartCannotOverwriteReplacementJobWithRetiredJob() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            val release = CompletableDeferred<Unit>()
            var older: Job? = null
            var replacement: Job? = null
            var replacementSignal: CancellationSignal? = null
            var task: TaskAccess? = null
            try {
                fixture.act { reader ->
                    val active = TaskAccess(reader).also { task = it }
                    active.start { signal ->
                        older = requireNotNull(currentCoroutineContext()[Job])
                        // Deterministic synchronous re-entry before the outer launch expression returns.
                        active.start { next ->
                            replacement = requireNotNull(currentCoroutineContext()[Job])
                            replacementSignal = next
                            release.await()
                        }
                        signal.throwIfCanceled()
                    }
                    assertNotNull("Replacement must enter before inspecting ownership", replacement)
                    assertSame("Outer return overwrote the replacement Job", replacement, active.job)
                    assertSame(replacementSignal, active.signal)
                    assertTrue(requireNotNull(replacement).isActive)
                    assertFalse(requireNotNull(replacementSignal).isCanceled)
                    assertTrue("Older work must be retired", requireNotNull(older).isCancelled)
                }
            } finally {
                fixture.act {
                    release.complete(Unit)
                    replacement?.cancel(); older?.cancel()
                    task?.cancel()
                }
            }
        }
    }

    @Test(timeout = 20_000) fun synchronousCancelListenerReplacementSurvivesRetiredCleanup() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            val release = CompletableDeferred<Unit>()
            var older: Job? = null
            var replacement: Job? = null
            var replacementSignal: CancellationSignal? = null
            var task: TaskAccess? = null
            try {
                fixture.act { reader ->
                    val active = TaskAccess(reader).also { task = it }
                    active.start { signal ->
                        older = requireNotNull(currentCoroutineContext()[Job])
                        signal.setOnCancelListener {
                            active.start { next ->
                                replacement = requireNotNull(currentCoroutineContext()[Job])
                                replacementSignal = next
                                release.await()
                            }
                        }
                        release.await()
                    }
                    active.cancel()
                    assertNotNull("Cancel callback must synchronously create replacement", replacement)
                    assertSame("Retired cancel cleared the replacement Job", replacement, active.job)
                    assertSame(replacementSignal, active.signal)
                    assertTrue("Retired cancel cancelled replacement work", requireNotNull(replacement).isActive)
                    assertFalse(requireNotNull(replacementSignal).isCanceled)
                    assertTrue(requireNotNull(older).isCancelled)
                }
            } finally {
                fixture.act {
                    release.complete(Unit)
                    replacement?.cancel(); older?.cancel()
                    task?.cancel()
                }
            }
        }
    }
    @Test(timeout = 20_000) fun replacementDuringRetirementWinsAndSupersededBodyStillCleansUp() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            val release = CompletableDeferred<Unit>()
            var task: TaskAccess? = null
            var older: Job? = null
            var superseded: Job? = null
            var latest: Job? = null
            var latestSignal: CancellationSignal? = null
            var entered = false
            var continued = false
            var cleaned = false
            try {
                fixture.act { reader ->
                    val active = TaskAccess(reader).also { task = it }
                    active.start { signal ->
                        older = requireNotNull(currentCoroutineContext()[Job])
                        signal.setOnCancelListener {
                            active.start { next ->
                                latest = requireNotNull(currentCoroutineContext()[Job])
                                latestSignal = next
                                release.await()
                            }
                        }
                        release.await()
                    }
                    active.start { signal ->
                        superseded = requireNotNull(currentCoroutineContext()[Job])
                        try {
                            entered = true
                            signal.throwIfCanceled()
                            continued = true
                        } finally { cleaned = true }
                    }
                    assertTrue("UND must enter even a synchronously superseded body", entered)
                    assertTrue("Borrowed-resource finally must run", cleaned)
                    assertFalse("Retirement replacement must cancel this startup", continued)
                    assertSame(latest, active.job)
                    assertSame(latestSignal, active.signal)
                    assertTrue(requireNotNull(latest).isActive)
                    assertFalse(requireNotNull(latestSignal).isCanceled)
                    assertTrue(requireNotNull(superseded).isCancelled)
                    assertTrue(requireNotNull(older).isCancelled)
                }
            } finally {
                fixture.act {
                    release.complete(Unit)
                    latest?.cancel(); superseded?.cancel(); older?.cancel()
                    task?.cancel()
                }
            }
        }
    }

}
