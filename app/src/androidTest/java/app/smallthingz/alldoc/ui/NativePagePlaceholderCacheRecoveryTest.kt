package app.smallthingz.alldoc.ui

import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.text.StaticLayout
import android.text.TextPaint
import android.util.DisplayMetrics
import android.view.View
import androidx.recyclerview.widget.RecyclerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.state.ViewportState
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeMaterialButtonView

/** Offscreen cache-state fixture. Compile-only until instrumentation execution is separately allowed. */
@RunWith(AndroidJUnit4::class)
class NativePagePlaceholderCacheRecoveryTest {
    @Test fun shortPaneFontChangeRebuildsBothNewAndReturningFontGeometry() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val base = instrumentation.targetContext
            val configured = base.createConfigurationContext(Configuration(base.resources.configuration).apply {
                densityDpi = 160
                fontScale = 2f
            })
            // Only this fixture's metrics change; no shared Resources or device font setting does.
            val metrics = DisplayMetrics().apply { setTo(configured.resources.displayMetrics) }
            @Suppress("DEPRECATION")
            val fixtureResources = object : Resources(configured.assets, metrics, configured.resources.configuration) {
                override fun getDisplayMetrics(): DisplayMetrics = metrics
            }
            val context = object : ContextWrapper(configured) {
                override fun getResources(): Resources = fixtureResources
            }
            val pages = NativeReaderPages(context, NativeReaderPagesCallbacks(
                allowed = { false }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
                viewport = { _, _ -> }, gestureEnd = {}, zoomAnimation = { _, _ -> },
                currentPage = { _, _ -> }, navigationSettled = {}, scrollDirection = { _, _ -> },
                tap = {}, revealControls = { false }, retryPage = { _, _ -> }, readText = null,
                requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> },
            ))
            val bitmap = Bitmap.createBitmap(320, 300, Bitmap.Config.ARGB_8888)
            var retry: NativeMaterialButtonView? = null
            try {
                @Suppress("UNCHECKED_CAST")
                val adapter = pages.adapter as RecyclerView.Adapter<RecyclerView.ViewHolder>
                val row = adapter.createViewHolder(pages, 0).itemView
                fun field(name: String) = row.javaClass.getDeclaredField(name).apply { isAccessible = true }
                retry = field("retry").get(row) as NativeMaterialButtonView
                retry?.visibility = View.GONE
                val state = NativeReaderPagesState(identity = 9081L, count = 1, page = 0, fraction = 0f,
                    viewport = ViewportState(), positionRevision = 0L, images = emptyMap(),
                    aspects = mapOf(0 to 1f), details = emptyMap(), text = emptyMap(),
                    failedPages = emptySet(), searchHighlight = null, horizontal = true, active = true,
                    accessiblePageText = false, retainInactiveRegions = false, paper = Color.WHITE,
                    leadingInset = 0, trailingInset = 0, selectionInsets = ReaderSelectionToolbarInsets())
                val draw = row.javaClass.getDeclaredMethod("drawPlaceholder", Canvas::class.java,
                    NativeReaderPagesState::class.java).apply { isAccessible = true }
                val canvas = Canvas(bitmap)
                fun drawAtHeight(height: Int) {
                    val widthSpec = View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY)
                    val heightSpec = View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
                    pages.measure(widthSpec, heightSpec)
                    pages.layout(0, 0, 320, height)
                    row.measure(widthSpec, heightSpec)
                    row.layout(0, 0, 320, height)
                    draw.invoke(row, canvas, state)
                }
                drawAtHeight(300)
                val paint = field("placeholderPaint").get(row) as TextPaint
                val targetSize = 16f * context.resources.displayMetrics.scaledDensity
                val previousSize = targetSize / 2f
                // Seed a legitimate prior-scale layout while retaining the current locale/direction.
                // No global font setting or shared Resources mutation is needed for this recovery fixture.
                paint.textSize = previousSize
                val message = "Loading page"
                val previous = StaticLayout.Builder.obtain(message, 0, message.length, paint,
                    nativePagePlaceholderWidth(320, context.resources.displayMetrics.density))
                    .setIncludePad(false).build()
                field("placeholderLayout").set(row, previous)
                field("placeholderTextSize").setFloat(row, previousSize)

                drawAtHeight(1) // Typography updates, but no complete line fits: no layout commit.
                assertEquals(targetSize, paint.textSize, 0f)
                assertEquals(previousSize, field("placeholderTextSize").getFloat(row), 0f)
                assertNull("Typography mutation retires geometry even without a new layout commit",
                    field("placeholderLayout").get(row))

                drawAtHeight(300)
                val restored = field("placeholderLayout").get(row) as StaticLayout
                assertNotSame("Mutable paint must not validate prior-scale layout geometry", previous, restored)
                assertEquals(targetSize, field("placeholderTextSize").getFloat(row), 0f)
                assertTrue("Restoration rebuilds the actual larger font geometry", restored.height > previous.height)

                drawAtHeight(299)
                assertSame("A complete layout that still fits survives pixel-height changes",
                    restored, field("placeholderLayout").get(row))

                metrics.scaledDensity = previousSize / 16f
                drawAtHeight(300)
                val initialA = field("placeholderLayout").get(row) as StaticLayout
                assertEquals(previousSize, paint.textSize, 0f)

                metrics.scaledDensity = targetSize / 16f
                drawAtHeight(1) // A -> B, with no room to commit B's layout.
                assertNull(field("placeholderLayout").get(row))
                assertEquals(targetSize, paint.textSize, 0f)
                assertEquals(previousSize, field("placeholderTextSize").getFloat(row), 0f)

                metrics.scaledDensity = previousSize / 16f
                drawAtHeight(300) // B -> A must restore paint as well as A's measured geometry.
                val returnedA = field("placeholderLayout").get(row) as StaticLayout
                assertNotSame("Returning to A must not reuse geometry paired with B's paint", initialA, returnedA)
                assertEquals(previousSize, paint.textSize, 0f)
                assertEquals(previousSize, field("placeholderTextSize").getFloat(row), 0f)
                assertEquals(initialA.height, returnedA.height)
                assertEquals(initialA.lineCount, returnedA.lineCount)
            } finally {
                retry?.close()
                pages.dispose()
                bitmap.recycle()
            }
        }
    }
}
