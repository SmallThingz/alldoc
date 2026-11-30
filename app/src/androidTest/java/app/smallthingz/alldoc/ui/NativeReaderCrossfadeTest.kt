package app.smallthingz.alldoc.ui

import android.animation.ValueAnimator
import android.graphics.Paint
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class NativeReaderCrossfadeTest {
    @Test fun pageToTextCrossfadeRetainsPixelsAndBlocksOutgoingInputUntilSettled() =
        ReaderPersistenceTest().Fixture().use { fixture ->
            assumeTrue(ValueAnimator.areAnimatorsEnabled())
            val source = File(fixture.context.root, "crossfade.pdf")
            val pdf = PdfDocument()
            try {
                val page = pdf.startPage(PdfDocument.PageInfo.Builder(320, 480, 1).create())
                page.canvas.drawText("Readable crossfade document", 32f, 64f, Paint().apply { textSize = 20f })
                pdf.finishPage(page)
                source.outputStream().use(pdf::writeTo)
            } finally { pdf.close() }
            fixture.launch(width = 720)
            fixture.act { it.open(Uri.fromFile(source)) }
            fixture.await { !it.loading && it.info != null && it.pageImages.isNotEmpty() }
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                var collector: Job? = null
                var beforePixels = 0L
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        activity.setContentView(route.view)
                        collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(true) } }
                        route.bind(true)
                    }
                    scenario.onActivity { beforePixels = pixelDigest(route.view) }
                    fixture.act { it.setTextMode(true) }
                    val oldField = NativeReaderDocumentRoute::class.java.getDeclaredField("transitionOld").apply { isAccessible = true }
                    val currentField = NativeReaderDocumentRoute::class.java.getDeclaredField("currentSurface").apply { isAccessible = true }
                    val deadline = SystemClock.uptimeMillis() + 20_000
                    var sampled = false
                    val frames = AtomicInteger()
                    val frameFinished = CountDownLatch(1)
                    while (!sampled && SystemClock.uptimeMillis() < deadline) {
                        scenario.onActivity {
                            val old = oldField.get(route) as? View
                            val current = currentField.get(route) as? View
                            if (old != null && current != null && current.alpha > 0f && current.alpha < 1f) {
                                assertNotNull("Outgoing page remains attached during the fade", old.parent)
                                assertNotEquals("The intermediate frame must change rendered pixels", beforePixels, pixelDigest(route.view))
                                assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, old.importantForAccessibility)
                                val now = SystemClock.uptimeMillis()
                                val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 20f, 20f, 0)
                                try { assertTrue("Transition consumes touch", route.view.dispatchTouchEvent(event)) }
                                finally { event.recycle() }
                                assertTrue("Transition consumes keyboard input", route.view.dispatchKeyEvent(
                                    KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, 0)))
                                assertTrue("Back is consumed during ownership handoff", route.handleBack())
                                assertTrue("Back must not leave text mode during ownership handoff", fixture.reader.textMode)
                                val frameProbe = object : Runnable {
                                    override fun run() {
                                        if (oldField.get(route) === old && old.parent != null &&
                                            old.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS) {
                                            frames.incrementAndGet()
                                            if (frames.get() < 2) route.view.postOnAnimation(this) else frameFinished.countDown()
                                        } else frameFinished.countDown()
                                    }
                                }
                                route.view.postOnAnimation(frameProbe)
                                sampled = true
                            }
                        }
                        if (!sampled) SystemClock.sleep(5)
                    }
                    assertTrue("An intermediate crossfade frame must be observable", sampled)
                    assertTrue("Additional transition frames must complete", frameFinished.await(5, TimeUnit.SECONDS))
                    assertEquals("Outgoing page stays attached and inaccessible over consecutive frames", 2, frames.get())
                    fixture.await { it.textMode && it.text != null && !it.textLoading }
                    val settleDeadline = SystemClock.uptimeMillis() + 5000
                    var settled = false
                    while (!settled && SystemClock.uptimeMillis() < settleDeadline) {
                        scenario.onActivity { settled = oldField.get(route) == null }
                        if (!settled) SystemClock.sleep(10)
                    }
                    assertTrue("Outgoing page must be released after the fade", settled)
                } finally {
                    scenario.onActivity { collector?.cancel(); route.dispose() }
                }
            }
        }

    private fun pixelDigest(view: View): Long {
        val bitmap = Bitmap.createBitmap(view.width.coerceAtLeast(1), view.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        try {
            view.draw(Canvas(bitmap))
            var digest = 17L
            for (y in 0 until bitmap.height step 4) for (x in 0 until bitmap.width step 4)
                digest = digest * 31 + bitmap.getPixel(x, y)
            return digest
        } finally { bitmap.recycle() }
    }
}
