package app.smallthingz.alldoc.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.ScrollView
import androidx.core.graphics.ColorUtils
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppTheme
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.animation.ColorTransition
import smallthingz.ui.animation.view.ViewColorTransition
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.components.NativeSurface
import smallthingz.ui.components.NativeText
import smallthingz.ui.controls.textSurfaceForeground

@RunWith(AndroidJUnit4::class)
class NativeReaderNoticesTest {
    @Test fun retainedMessagePaintsReadableInkAcrossLightAndDarkTransitions() = withNotices { model, host, notices ->
        val light = AppAppearance(AppTheme.LIGHT, tint = false)
        val dark = light.copy(theme = AppTheme.DARK)
        model.updateAppAppearance(light)
        val message = "MMMM"
        seedNotice(model, message)
        notices.bind(true)
        val bar = surface(host, message)
        val label = descendants(bar).filterIsInstance<NativeText>().single { it.text.toString() == message }
        val closeButton = close(bar)
        host.measure(View.MeasureSpec.makeMeasureSpec(host.context.readerDp(420), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(host.context.readerDp(180), View.MeasureSpec.EXACTLY))
        host.layout(0, 0, host.measuredWidth, host.measuredHeight)
        val bounds = Rect(0, 0, label.width, label.height)
        assertFalse("The real notice message must have a drawable area", bounds.isEmpty)
        bar.offsetDescendantRectToMyCoords(label, bounds)
        val bitmap = Bitmap.createBitmap(bounds.width() * 2, bounds.height() * 2, Bitmap.Config.ARGB_8888)
        try {
            val pixels = IntArray(bitmap.width * bitmap.height)
            val canvas = Canvas(bitmap).apply {
                scale(2f, 2f)
                translate(-bounds.left.toFloat(), -bounds.top.toFloat())
            }
            // Use the pinned surface publisher as in NativeDocumentChromeTest. Advance only its fill;
            // the retained notice supplies the label ink and draws the complete view into the crop.
            val publisher = NativeSurface::class.java.getDeclaredField("colorMotion")
                .apply { isAccessible = true }.get(bar) as ViewColorTransition
            for ((from, to) in listOf(light to dark, dark to light)) {
                val start = NativeReaderTheme.palette(host.context, from).inverseSurface
                val target = NativeReaderTheme.palette(host.context, to)
                model.updateAppAppearance(to)
                notices.bind(true)
                assertSame(bar, surface(host, message))
                assertSame(label, descendants(bar).filterIsInstance<NativeText>().single { it.text.toString() == message })
                assertSame(closeButton, close(bar))
                val timeline = ColorTransition(intArrayOf(start))
                timeline.retarget(intArrayOf(target.inverseSurface), 0L)
                var correctedIntermediate = false
                for (ms in listOf(0, 32, 48, 64, 96, 160)) {
                    timeline.frame(ms * 1_000_000L)
                    val fill = timeline.color(0)
                    publisher.snap(fill, Color.TRANSPARENT, Color.TRANSPARENT)
                    bitmap.eraseColor(Color.TRANSPARENT)
                    bar.draw(canvas)
                    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                    val range = bar.paintedTextSurface
                    val ink = textSurfaceForeground(range, target.inverseOnSurface)
                    val phase = "${from.theme} to ${to.theme} at ${ms}ms"
                    assertEquals(phase, fill, bar.paintedFillColor)
                    assertEquals(phase, ink, label.currentTextColor)
                    assertTrue("$phase must draw opaque message strokes", pixels.count { it == ink } >= 8)
                    // The top padding inside the message rectangle exposes actual bar paint, including grain.
                    val paper = bitmap.getPixel(bitmap.width / 2, 1)
                    assertEquals(phase, 255, Color.alpha(paper))
                    val darkest = ColorUtils.calculateLuminance((range ushr 32).toInt())
                    val lightest = ColorUtils.calculateLuminance(range.toInt())
                    assertTrue("$phase must draw the sampled surface behind the message",
                        ColorUtils.calculateLuminance(paper) in darkest..lightest)
                    if (fill != start && fill != target.inverseSurface && ink != target.inverseOnSurface)
                        correctedIntermediate = true
                }
                assertTrue("The transition must exercise a corrected interior frame", correctedIntermediate)
                assertEquals("Settled notice ink", target.inverseOnSurface, label.currentTextColor)
            }
            assertEquals(message, model.notice)
            assertTrue(closeButton.performClick())
            assertNull(model.notice)
        } finally { bitmap.recycle() }
    }

    @Test fun retainedCloseCannotDismissAReplacementEvenWhenItsMessageIsRepeated() = withNotices { model, host, notices ->
        val firstMessage = "First retained notice"
        seedNotice(model, firstMessage)
        notices.bind(true)
        val first = surface(host, firstMessage)
        val retainedClose = close(first)

        val replacementMessage = "A newer notice must remain available"
        seedNotice(model, replacementMessage)
        notices.bind(true)
        val replacement = surface(host, replacementMessage)
        assertNotSame(first, replacement)
        assertFalse("Replacement retires the old notice surface", first.isAttachedToWindow)
        assertTrue("The retained listener is exercised", retainedClose.performClick())
        assertEquals(replacementMessage, model.notice)
        assertSame("A stale Close cannot clear the replacement view", replacement, surface(host, replacementMessage))

        // Equal message values must not make an older surface own a newly presented receipt.
        val repeatedMessage = String(firstMessage.toCharArray())
        seedNotice(model, repeatedMessage)
        notices.bind(true)
        val repeated = surface(host, repeatedMessage)
        assertNotSame(first, repeated)
        assertTrue("The old equal-message listener is exercised", retainedClose.performClick())
        assertEquals(repeatedMessage, model.notice)
        assertSame(repeated, surface(host, repeatedMessage))

        assertTrue(close(repeated).performClick())
        assertNull("The current Close still consumes its own notice", model.notice)
        assertEquals(0, host.childCount)
    }

    @Test fun inactiveAndDisposedNoticeControlsCannotConsumeRetainedModelReceipts() = withNotices { model, host, notices ->
        val message = "Keep this notice for the next active presentation"
        seedNotice(model, message)
        notices.bind(true)
        val initialClose = close(surface(host, message))

        notices.bind(false)
        assertEquals("Inactivity removes the surface without consuming the receipt", 0, host.childCount)
        assertEquals(message, model.notice)
        assertTrue("The inactive retained listener is exercised", initialClose.performClick())
        assertEquals(message, model.notice)
        assertEquals(0, host.childCount)

        notices.bind(true)
        val restored = surface(host, message)
        assertTrue(initialClose.performClick())
        assertEquals(message, model.notice)
        assertSame("A control from before inactivity cannot clear the restored surface", restored, surface(host, message))
        val restoredClose = close(restored)

        notices.dispose()
        assertEquals(0, host.childCount)
        assertEquals("Disposal leaves an unconsumed notice in the model", message, model.notice)
        assertTrue("The disposed retained listener is exercised", restoredClose.performClick())
        assertEquals(message, model.notice)
        assertEquals(0, host.childCount)
    }

    @Test fun openingAnExactExportReceiptCannotClearAReplacementBoundDuringItsCallback() {
        var open: (Intent) -> Unit = { fail("Export callback is not installed") }
        withNotices(wrapContext = { context ->
            object : ContextWrapper(context) {
                override fun startActivity(intent: Intent) { open(intent) }
            }
        }) { model, host, notices ->
            model.setAppVisible(true)
            val destination = Uri.parse("content://app.smallthingz.alldoc.notice-fixture/export.txt")
            val receipt = ReaderModel.ExportResult(model.documentId, destination, "text/plain")
            seedNotice(model, "Export saved.")
            ReaderModel::class.java.getDeclaredMethod("setExportResult", ReaderModel.ExportResult::class.java).apply {
                isAccessible = true
            }.invoke(model, receipt)
            assertSame(receipt, model.exportResult)
            notices.bind(true)
            val original = surface(host, "Export saved.")
            val retainedOpen = descendants(original).filterIsInstance<NativeMaterialButtonView>().single { it.label.getText() == "Open" }
            var opens = 0
            var replacement: NativeSurface? = null
            val replacementMessage = "A replacement published during Open must remain visible"
            open = { intent ->
                opens++
                assertEquals(Intent.ACTION_VIEW, intent.action)
                assertEquals(destination, intent.data)
                assertEquals("text/plain", intent.type)
                assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
                assertEquals(destination, requireNotNull(intent.clipData).getItemAt(0).uri)
                seedNotice(model, replacementMessage)
                notices.bind(true)
                replacement = surface(host, replacementMessage)
            }

            assertTrue(retainedOpen.performClick())
            assertEquals("Open is consumed once without launching an external Activity", 1, opens)
            assertNull(model.exportResult)
            assertEquals(replacementMessage, model.notice)
            assertSame(requireNotNull(replacement), surface(host, replacementMessage))
            assertTrue("The retired Open listener is exercised", retainedOpen.performClick())
            assertEquals(1, opens)
            assertEquals(replacementMessage, model.notice)
            assertSame(replacement, surface(host, replacementMessage))
        }
    }

    @Test fun longNoticesKeepCloseVisibleAndFullTextScrollableInShortViewportsAtNormalAndLargeFonts() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            fixture.await { it.compoundSettingsReady && !it.recentLoading }
            launchReaderTestActivity().use { scenario ->
                var host: FrameLayout? = null
                var notices: NativeReaderNotices? = null
                var failure: Throwable? = null
                val message = "Every word of this long notice remains available while Close stays reachable. ".repeat(50)
                fun await(description: String, condition: () -> Boolean) {
                    val deadline = SystemClock.uptimeMillis() + 5_000
                    while (SystemClock.uptimeMillis() < deadline) {
                        var ready = false
                        scenario.onActivity { activity -> activity.verifyTestDisplay(); ready = condition() }
                        if (ready) return
                        SystemClock.sleep(16)
                    }
                    fail(description)
                }
                try {
                    for ((requestedFontScale, widthDp, heightDp) in listOf(Triple(2f, 180, 160), Triple(1f, 180, 96))) {
                        scenario.onActivity { activity ->
                            activity.verifyTestDisplay()
                            notices?.dispose()
                            val scaled = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply {
                                fontScale = requestedFontScale
                            })
                            val context = object : ContextWrapper(activity) {
                                override fun getResources(): Resources = scaled.resources
                            }
                            val currentHost = FrameLayout(context)
                            host = currentHost
                            activity.setContentView(currentHost, ViewGroup.LayoutParams(context.readerDp(widthDp), context.readerDp(heightDp)))
                        }
                        for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
                            scenario.onActivity { activity ->
                                activity.verifyTestDisplay()
                                notices?.dispose()
                                val currentHost = requireNotNull(host)
                                currentHost.layoutDirection = direction
                                seedNotice(fixture.reader, message)
                                notices = NativeReaderNotices(currentHost, fixture.reader).also { it.bind(true) }
                            }
                            await("The short notice viewport did not finish layout") {
                                val currentHost = requireNotNull(host)
                                val current = descendants(currentHost).filterIsInstance<NativeSurface>().singleOrNull()
                                currentHost.width == currentHost.context.readerDp(widthDp) &&
                                    currentHost.height == currentHost.context.readerDp(heightDp) &&
                                    current != null && current.width > 0 && current.height > 0 &&
                                    !current.isLayoutRequested && close(current).height > 0
                            }
                            var messageScroll: ScrollView? = null
                            scenario.onActivity { activity ->
                                activity.verifyTestDisplay()
                                val current = surface(requireNotNull(host), message)
                                assertEquals(requestedFontScale, current.resources.configuration.fontScale, 0f)
                                assertEquals(direction, current.layoutDirection)
                                assertEquals("The long notice exercises the full bounded height after its 12dp margins",
                                    requireNotNull(host).height - 2 * current.context.readerDp(12), current.height)
                                assertCloseReachable(current)
                                val label = descendants(current).filterIsInstance<NativeText>().single { it.text.toString() == message }
                                assertNull("Full notice text is not replaced by ellipsis", label.ellipsize)
                                val scroll = enclosingScroll(label)
                                messageScroll = scroll
                                assertTrue("The long message has a nonempty scroll viewport", scroll.height > 0)
                                val messagePosition = IntArray(2).also(scroll::getLocationInWindow)
                                val closePosition = IntArray(2).also(close(current)::getLocationInWindow)
                                assertTrue("This narrow case puts actions below the message",
                                    messagePosition[1] + scroll.height <= closePosition[1])
                                assertTrue("The complete message extends beyond the short viewport", scroll.canScrollVertically(1))
                                assertTrue("The owned message accepts an accessibility scroll",
                                    scroll.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
                            }
                            await("The owned message did not scroll forward") { requireNotNull(messageScroll).scrollY > 0 }
                            scenario.onActivity { activity ->
                                activity.verifyTestDisplay()
                                assertTrue("The remaining text can be reached through the same scroll owner",
                                    requireNotNull(messageScroll).fullScroll(View.FOCUS_DOWN))
                            }
                            await("The end of the full notice did not become reachable") {
                                requireNotNull(messageScroll).let { it.scrollY > 0 && !it.canScrollVertically(1) }
                            }
                            scenario.onActivity { activity ->
                                activity.verifyTestDisplay()
                                val current = surface(requireNotNull(host), message)
                                assertCloseReachable(current)
                                assertTrue(close(current).performClick())
                                assertNull(fixture.reader.notice)
                                assertEquals(0, requireNotNull(host).childCount)
                            }
                        }
                    }
                } catch (error: Throwable) {
                    failure = error
                    throw error
                } finally {
                    try {
                        scenario.onActivity { activity -> activity.verifyTestDisplay(); notices?.dispose() }
                    } catch (cleanup: Throwable) {
                        val original = failure
                        if (original != null) original.addSuppressed(cleanup) else throw cleanup
                    }
                }
            }
        }
    }

    private fun withNotices(
        wrapContext: (Context) -> Context = { it },
        action: (ReaderModel, FrameLayout, NativeReaderNotices) -> Unit,
    ) {
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            fixture.await { it.compoundSettingsReady && !it.recentLoading }
            launchReaderTestActivity().use { scenario ->
                var notices: NativeReaderNotices? = null
                var failure: Throwable? = null
                try {
                    scenario.onActivity { activity ->
                        activity.verifyTestDisplay()
                        val host = FrameLayout(wrapContext(activity))
                        activity.setContentView(host)
                        val current = NativeReaderNotices(host, fixture.reader)
                        notices = current
                        action(fixture.reader, host, current)
                    }
                } catch (error: Throwable) {
                    failure = error
                    throw error
                } finally {
                    try {
                        scenario.onActivity { activity ->
                            activity.verifyTestDisplay()
                            notices?.dispose()
                        }
                    } catch (cleanup: Throwable) {
                        val original = failure
                        if (original != null) original.addSuppressed(cleanup) else throw cleanup
                    }
                }
            }
        }
    }

    private fun seedNotice(model: ReaderModel, message: String) {
        // This isolated view fixture supplies receipts without invoking unrelated storage or export work.
        ReaderModel::class.java.getDeclaredMethod("setNotice", String::class.java).apply {
            isAccessible = true
        }.invoke(model, message)
        assertEquals(message, model.notice)
    }

    private fun surface(host: FrameLayout, message: String): NativeSurface {
        val surface = descendants(host).filterIsInstance<NativeSurface>().single()
        assertTrue("The current notice is attached to its owned fixture window", surface.isAttachedToWindow)
        assertTrue("The notice keeps a polite announcement region", descendants(surface).any {
            it.accessibilityLiveRegion == View.ACCESSIBILITY_LIVE_REGION_POLITE
        })
        assertTrue("The notice retains its complete text", descendants(surface).filterIsInstance<NativeText>().any {
            it.text.toString() == message
        })
        return surface
    }

    private fun close(surface: NativeSurface): NativeMaterialButtonView = descendants(surface).filterIsInstance<NativeMaterialButtonView>()
        .single { it.label.getText() == "Close" }.also {
            assertTrue(it.isEnabled)
            assertTrue(it.hasOnClickListeners())
        }

    private fun assertCloseReachable(surface: NativeSurface) {
        val button = close(surface)
        val minimum = button.context.readerDp(48)
        assertTrue("Close retains its minimum touch width", button.width >= minimum)
        assertTrue("Close retains its minimum touch height", button.height >= minimum)
        val surfacePosition = IntArray(2).also(surface::getLocationInWindow)
        val buttonPosition = IntArray(2).also(button::getLocationInWindow)
        val bounds = Rect(buttonPosition[0] - surfacePosition[0], buttonPosition[1] - surfacePosition[1],
            buttonPosition[0] - surfacePosition[0] + button.width, buttonPosition[1] - surfacePosition[1] + button.height)
        assertTrue("The whole Close target stays inside the notice surface", Rect(0, 0, surface.width, surface.height).contains(bounds))
        val visible = Rect()
        assertTrue(button.getLocalVisibleRect(visible))
        assertEquals("No ancestor clips the Close target", Rect(0, 0, button.width, button.height), visible)
    }

    private fun enclosingScroll(view: View): ScrollView {
        var parent = view.parent
        while (parent is View) {
            if (parent is ScrollView) return parent
            parent = parent.parent
        }
        error("The full notice text must have an owned vertical scroll viewport")
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }
}
