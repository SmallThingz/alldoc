package app.smallthingz.alldoc.ui

import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.MainActivity
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class ReaderPasswordErrorTest {
    @get:Rule val persistence = ReaderActivityPersistenceRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private fun fixture(name: String) = Uri.parse("content://app.smallthingz.alldoc.test.reader-fixtures/$name")

    @Test fun providerErrorMentioningPasswordKeepsOrdinaryRetryAndCannotAcceptPasswordInput() {
        val intent = Intent(instrumentation.targetContext, MainActivity::class.java)
            .setAction(Intent.ACTION_VIEW).setDataAndType(fixture("one"), "application/x-fictionbook+xml")
        persistence.run(intent) { scenario ->
            ReaderActivityWindows(scenario).use { windows ->
                await { state(scenario) { it.info != null && it.bitmap != null && !it.loading } }
                model(scenario) { it.open(fixture("password-filename"), mimeHint = "application/x-fictionbook+xml") }
                await { state(scenario) { !it.loading && it.error?.contains("password-notes.pdf") == true } }
                var failedIdentity = -1L
                var displayed: String? = null
                model(scenario) {
                    assertNull(it.info)
                    assertTrue(it.canRetryOpening)
                    assertFalse("A provider filename is not a PDF password challenge", it.passwordRequired)
                    failedIdentity = it.documentId
                    displayed = it.error
                    it.retryWithPassword("irrelevant input", failedIdentity, displayed)
                    assertEquals("Generic failure must not accept password retry", failedIdentity, it.documentId)
                    assertFalse(it.loading)
                }
                await { visible(windows, "Couldn’t open document") && visible(windows, "Retry") }
                assertFalse("No password field/title for a filename", visible(windows, "Password"))
                assertFalse("No misleading password Open action", visible(windows, "Open"))
                await { windows.visitRoot { clickLabel(it, "Retry") } }
                await { state(scenario) {
                    it.documentId > failedIdentity && !it.loading && it.error == displayed && it.canRetryOpening
                } }
                await { visible(windows, "Retry") }
                assertFalse(visible(windows, "Password"))
                model(scenario) { it.open(fixture("two"), mimeHint = "application/x-fictionbook+xml") }
                await { state(scenario) { !it.loading && it.info?.title == "two.fb2" && it.bitmap != null } }
                var replacementIdentity = -1L
                model(scenario) {
                    replacementIdentity = it.documentId
                    assertNull(it.error)
                    assertFalse(it.passwordRequired)
                    it.retryWithPassword("stale input", failedIdentity, displayed)
                    assertEquals(replacementIdentity, it.documentId)
                    assertFalse(it.loading)
                    it.showError("Could not read password-notes.pdf")
                }
                await { visible(windows, "Error") && visible(windows, "Close") }
                assertFalse("Other document errors must not create a password challenge", visible(windows, "Password"))
                windows.back()
                await { state(scenario) { it.error == null } }
                model(scenario) {
                    assertEquals("Dismissing the error keeps the replacement open", replacementIdentity, it.documentId)
                    assertEquals("two.fb2", it.info?.title)
                }
            }
        }
    }

    private fun model(scenario: ActivityScenario<MainActivity>, action: (ReaderModel) -> Unit) =
        scenario.onActivity { action(ViewModelProvider(it)[ReaderModel::class.java]) }
    private fun state(scenario: ActivityScenario<MainActivity>, test: (ReaderModel) -> Boolean): Boolean {
        var result = false
        model(scenario) { result = test(it) }
        return result
    }
    private fun visible(windows: ReaderActivityWindows, label: String): Boolean = windows.visitRoot { root ->
        visit(root) { it.isVisibleToUser && (it.text?.toString() == label || it.contentDescription?.toString() == label) }
    }
    private fun clickLabel(root: AccessibilityNodeInfo, label: String): Boolean = visit(root) {
        it.isVisibleToUser && (it.text?.toString() == label || it.contentDescription?.toString() == label) && click(it)
    }
    @Suppress("DEPRECATION")
    private fun visit(node: AccessibilityNodeInfo, test: (AccessibilityNodeInfo) -> Boolean): Boolean {
        if (test(node)) return true
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            try { if (visit(child, test)) return true } finally { child.recycle() }
        }
        return false
    }
    @Suppress("DEPRECATION")
    private fun click(node: AccessibilityNodeInfo): Boolean {
        if (node.isClickable) return node.isEnabled && node.isVisibleToUser &&
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        val parent = node.parent ?: return false
        return try { click(parent) } finally { parent.recycle() }
    }
    private fun await(ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (ready()) return
            SystemClock.sleep(25)
        }
        fail("Password/error UI did not reach its expected state")
    }
}
