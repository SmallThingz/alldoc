package app.smallthingz.alldoc.render

import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** Wake on handoff while retaining bounded cancellation/deadline checks. */
internal fun acquireRenderSlot(slot: Semaphore, check: () -> Unit) {
    while (true) {
        check()
        if (slot.tryAcquire(10, TimeUnit.MILLISECONDS)) return
    }
}

/** Exact owned child only; paths and slots remain owned until terminal exit is observed. */
internal fun retireRenderChild(child: Process, primary: Throwable? = null): Throwable? {
    var interrupted = Thread.interrupted()
    var destroyFailure: Throwable? = null
    var forceFailure: Throwable? = null
    var stdoutFailure: Throwable? = null
    var stderrFailure: Throwable? = null
    var stdinFailure: Throwable? = null
    var waitFailure: Throwable? = null
    var exitFailure: Throwable? = null
    var backoffFailure: Throwable? = null
    var interruptFailure: Throwable? = null
    try { child.destroy() } catch (error: Throwable) {
        destroyFailure = error
        if (error is InterruptedException) interrupted = true
    }
    try { child.destroyForcibly() } catch (error: Throwable) {
        forceFailure = error
        if (error is InterruptedException) interrupted = true
    }
    try { child.inputStream.close() } catch (error: Throwable) {
        stdoutFailure = error
        if (error is InterruptedException) interrupted = true
    }
    try { child.errorStream.close() } catch (error: Throwable) {
        stderrFailure = error
        if (error is InterruptedException) interrupted = true
    }
    try { child.outputStream.close() } catch (error: Throwable) {
        stdinFailure = error
        if (error is InterruptedException) interrupted = true
    }
    while (true) {
        try {
            child.waitFor()
            break
        } catch (_: InterruptedException) {
            interrupted = true
        } catch (error: Throwable) {
            // Keep bounded references until retirement; even suppression can allocate and fail.
            if (waitFailure == null) waitFailure = error
            try {
                child.exitValue()
                break
            } catch (_: IllegalThreadStateException) {
                // The same child remains live.
            } catch (error: Throwable) {
                if (error is InterruptedException) interrupted = true
                if (exitFailure == null) exitFailure = error
            }
            // Only unexpected Process API failures take this backoff; normal waitFor blocks.
            try { TimeUnit.MILLISECONDS.sleep(10) }
            catch (_: InterruptedException) { interrupted = true }
            catch (error: Throwable) { if (backoffFailure == null) backoffFailure = error }
        }
    }
    if (interrupted) try { Thread.currentThread().interrupt() }
    catch (error: Throwable) { interruptFailure = error }
    val failure = primary ?: destroyFailure ?: forceFailure ?: stdoutFailure ?: stderrFailure
        ?: stdinFailure ?: waitFailure ?: exitFailure ?: backoffFailure ?: interruptFailure
    if (failure != null) {
        // Any failure here is post-terminal; callers must still attempt their own cleanup.
        try {
            arrayOf(destroyFailure, forceFailure, stdoutFailure, stderrFailure, stdinFailure,
                waitFailure, exitFailure, backoffFailure, interruptFailure).forEach { cleanup ->
                if (cleanup != null && cleanup !== failure) failure.addSuppressed(cleanup)
            }
        } catch (_: Throwable) { throw failure }
    }
    return failure
}
