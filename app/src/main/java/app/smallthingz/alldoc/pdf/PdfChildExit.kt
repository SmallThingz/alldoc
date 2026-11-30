package app.smallthingz.alldoc.pdf

import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Exit wakes the caller. The timeout exists to check cancellation, pipes and output budgets. */
internal fun awaitPdfChildExit(
    exit: Future<Int>, stdout: Future<*>, stderr: Future<*>,
    check: () -> Unit, checkOutputSizes: () -> Unit,
): Int {
    while (true) {
        val status = try { exit.get(20, TimeUnit.MILLISECONDS) }
        catch (_: TimeoutException) {
            check()
            if (stdout.isDone) stdout.get()
            if (stderr.isDone) stderr.get()
            checkOutputSizes()
            continue
        }
        check()
        return status
    }
}
