package app.smallthingz.alldoc.ui

import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.state.AppTheme
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeActionSheet
import smallthingz.ui.scroll.NativeVerticalViewport

/** Source-only regression until compiled and run on an admitted test device. */
@RunWith(AndroidJUnit4::class)
class ReaderSheetViewportTest {
    @Test fun keyboardAndAccessibilityPagingKeepTheSheetAtItsAnchor() {
        launchReaderTestActivity().use { scenario ->
            fun <T> main(block: () -> T): T {
                var result: Result<T>? = null
                scenario.onActivity { activity ->
                    activity.verifyTestDisplay()
                    result = runCatching(block)
                }
                return requireNotNull(result).getOrThrow()
            }
            fun await(message: String, condition: () -> Boolean) {
                val deadline = SystemClock.uptimeMillis() + 10_000
                while (SystemClock.uptimeMillis() < deadline) {
                    if (main(condition)) return
                    SystemClock.sleep(20)
                }
                fail(message)
            }
            var sheet: NativeActionSheet? = null
            var release: AutoCloseable? = null
            lateinit var body: View
            var bodyHeight = 4000
            var dismissals = 0
            try {
                scenario.onActivity { activity ->
                    activity.verifyTestDisplay()
                    val anchor = FrameLayout(activity)
                    activity.setContentView(anchor)
                    bodyHeight = activity.resources.displayMetrics.heightPixels * 4
                    body = object : View(activity) {
                        override fun onMeasure(w: Int, h: Int) {
                            setMeasuredDimension(MeasureSpec.getSize(w), bodyHeight)
                        }
                    }
                    val palette = NativeReaderTheme.palette(activity, AppTheme.LIGHT)
                    sheet = NativeActionSheet.create(anchor, readerSheetStyle(activity, palette),
                        "Reader paging", { dismissals++ }, readerSheetClose(activity, NativeControlStyle(palette).palette)).also {
                        release = it.installReaderViewport(anchor, body, emptyList())
                        it.show()
                    }
                }
                fun viewport() = descendants(requireNotNull(sheet).contentView)
                    .filterIsInstance<NativeVerticalViewport>().single()
                await("Reader sheet owns a settled, scrollable viewport") {
                    val current = requireNotNull(sheet)
                    val scroll = viewport()
                    current.isShowing && current.canAcceptSensitiveAction &&
                        scroll.isAttachedToWindow && scroll.height > 65 &&
                        !scroll.isLayoutRequested && !body.isLayoutRequested && scroll.state.maxValue > 0
                }
                main {
                    // Less than one viewport of content remains, exposing surplus paging.
                    bodyHeight = viewport().height + 65
                    body.requestLayout()
                }
                await("Short remaining range is measured") {
                    !viewport().isLayoutRequested && !body.isLayoutRequested && viewport().state.maxValue == 65
                }
                fun position() = IntArray(2).also { requireNotNull(sheet).contentView.getLocationOnScreen(it) }
                val anchored = main { position() }
                for (keyboard in listOf(true, false)) {
                    for (forward in listOf(true, false)) {
                        main {
                            val accepted = if (keyboard) viewport().dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN,
                                if (forward) KeyEvent.KEYCODE_PAGE_DOWN else KeyEvent.KEYCODE_PAGE_UP))
                            else viewport().performAccessibilityAction(if (forward)
                                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null)
                            assertTrue("Owned paging action is available", accepted)
                        }
                        await("Paging reaches the content boundary without retaining a mutation") {
                            viewport().state.value == (if (forward) 65 else 0) && !viewport().state.isScrollInProgress &&
                                !viewport().isLayoutRequested && !body.isLayoutRequested
                        }
                        main {
                            assertTrue(requireNotNull(sheet).isShowing)
                            assertEquals(0, dismissals)
                            assertArrayEquals("Paging must not move the sheet dismissal anchor", anchored, position())
                        }
                    }
                }
            } finally {
                main { try { release?.close() } finally { sheet?.dismiss() } }
            }
        }
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }
}
