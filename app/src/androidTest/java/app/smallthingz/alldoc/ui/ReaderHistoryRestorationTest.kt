package app.smallthingz.alldoc.ui

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.MainActivity
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class ReaderHistoryRestorationTest {
    @get:Rule val persistence = ReaderActivityPersistenceRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun failedHistoryRequestSurvivesRecreationWithoutReplayingTheOriginalViewIntent() {
        val directory = File(instrumentation.targetContext.cacheDir, "history-restore-${UUID.randomUUID()}")
        check(directory.mkdir())
        val original = File(directory, "original.pdf")
        val history = File(directory, "history.pdf")
        val originalBytes = pdf("Original ${UUID.randomUUID()}")
        val historyBytes = pdf("History ${UUID.randomUUID()}")
        val originalHash = hash(originalBytes)
        val historyHash = hash(historyBytes)
        try {
            original.writeBytes(originalBytes)
            history.writeBytes(historyBytes)
            val intent = Intent(instrumentation.targetContext, MainActivity::class.java)
                .setAction(Intent.ACTION_VIEW).setDataAndType(Uri.fromFile(original), "application/pdf")
            persistence.run(intent) { scenario ->
                await(scenario, "original VIEW document") { it.documentHash == originalHash && it.bitmap != null && !it.loading }
                model(scenario) { it.open(Uri.fromFile(history), mimeHint = "application/pdf") }
                await(scenario, "history document admission") { it.documentHash == historyHash && it.bitmap != null && !it.loading }
                assertTrue(history.delete())
                model(scenario) { it.reopenDocument(historyHash) }
                await(scenario, "retryable missing history") {
                    it.source == null && it.info == null && !it.loading && it.error != null && it.canRetryOpening
                }
                lateinit var retained: ReaderModel
                var identity = -1L
                var failure: String? = null
                model(scenario) { retained = it; identity = it.documentId; failure = it.error }
                scenario.recreate()
                model(scenario) {
                    assertSame("Ordinary recreation retains the existing request owner", retained, it)
                    assertEquals("Recreation must not launch the older VIEW intent", identity, it.documentId)
                    assertEquals("Keep the current history failure", failure, it.error)
                    assertNull(it.source)
                    assertNull(it.info)
                    assertFalse(it.loading)
                    assertTrue(it.canRetryOpening)
                }
                // Exercise actual Activity saved state with a fresh ViewModel after capture.
                // This is fresh-owner restoration, not a claim of killing/restarting the process.
                recreateAfterSavedState(scenario, historyHash)
                await(scenario, "fresh-owner history error") {
                    it.source == null && it.info == null && !it.loading && it.error != null && it.canRetryOpening
                }
                model(scenario) {
                    assertNotSame(retained, it)
                    assertEquals("Restore the pending history identity", historyHash, it.sourceHashHint)
                    assertNull("The original VIEW document must not be republished", it.documentHash)
                }
                history.writeBytes(historyBytes)
                model(scenario) { it.retryOpening() }
                await(scenario, "retry opens the restored history document") {
                    it.documentHash == historyHash && it.bitmap != null && !it.loading && !it.pageLoading
                }
                model(scenario) { assertNull(it.error); assertFalse(it.canRetryOpening) }
            }
            assertArrayEquals(originalBytes, original.readBytes())
            assertArrayEquals(historyBytes, history.readBytes())
        } finally {
            original.delete()
            history.delete()
            directory.delete()
        }
    }

    private fun recreateAfterSavedState(scenario: ActivityScenario<MainActivity>, expectedHash: String) {
        lateinit var previous: MainActivity
        var cleared = false
        val callback = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityPostSaveInstanceState(activity: Activity, state: Bundle) {
                if (activity !== previous) return
                assertFalse("Discard this owner only after its first complete save", cleared)
                assertEquals("Save the failed history request, not just an admitted document", expectedHash,
                    state.getString("documentHash"))
                previous.viewModelStore.clear()
                cleared = true
            }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        }
        scenario.onActivity { previous = it; it.application.registerActivityLifecycleCallbacks(callback) }
        try {
            scenario.recreate()
            scenario.onActivity { assertTrue(cleared); assertNotSame(previous, it) }
        } finally {
            instrumentation.runOnMainSync { previous.application.unregisterActivityLifecycleCallbacks(callback) }
        }
    }

    private fun model(scenario: ActivityScenario<MainActivity>, action: (ReaderModel) -> Unit) =
        scenario.onActivity { action(ViewModelProvider(it)[ReaderModel::class.java]) }

    private fun await(scenario: ActivityScenario<MainActivity>, description: String, ready: (ReaderModel) -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < deadline) {
            var done = false
            model(scenario) { done = ready(it) }
            if (done) return
            SystemClock.sleep(25)
        }
        model(scenario) { fail("Did not reach $description: hash=${it.documentHash}, loading=${it.loading}, error=${it.error}") }
    }

    private fun hash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
    private fun pdf(label: String): ByteArray {
        val document = android.graphics.pdf.PdfDocument()
        return try {
            val page = document.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(300, 400, 1).create())
            page.canvas.drawColor(Color.WHITE)
            page.canvas.drawText(label, 10f, 40f, android.graphics.Paint().apply { color = Color.BLACK; textSize = 12f })
            document.finishPage(page)
            ByteArrayOutputStream().also(document::writeTo).toByteArray()
        } finally { document.close() }
    }
}
