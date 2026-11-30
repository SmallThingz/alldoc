package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import androidx.core.graphics.ColorUtils
import android.view.View
import android.os.SystemClock
import android.view.KeyEvent
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.state.AppTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.alldoc.AllDocHomeGroupGrain
import smallthingz.ui.components.NativeGrainPreset
import smallthingz.ui.components.NativeMaterialButtonView
import kotlin.math.roundToInt
import kotlin.math.ceil

@RunWith(AndroidJUnit4::class)
class NativeHomeCollectionLayoutTest {
    @get:Rule val persistence = ReaderActivityPersistenceRule()

    @Test fun documentPreviewsKeepWhitePagePixelsWithoutAFrameOrLetterbox() {
        launchReaderTestActivity().use { scenario -> scenario.onActivity { activity ->
            val preview = Bitmap.createBitmap(80, 40, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
            val colors = NativeHomeColors(Color.BLACK, Color.GRAY, Color.BLUE,
                Color.BLACK, Color.DKGRAY, Color.WHITE, Color.WHITE)
            try {
                for (kind in listOf(NativeHomeKind.RECENT, NativeHomeKind.COVER)) {
                    val collection = NativeHomeCollectionView(activity, kind == NativeHomeKind.COVER)
                    try {
                        val item = NativeHomeItem("paper", "Report.pdf", kind, bitmap = preview, featured = true)
                        collection.bind(listOf(item), true, { true }, colors, 0, { _, _ -> true }, {}, { false })
                        @Suppress("UNCHECKED_CAST")
                        val adapter = requireNotNull(collection.adapter) as RecyclerView.Adapter<RecyclerView.ViewHolder>
                        val holder = adapter.createViewHolder(collection, adapter.getItemViewType(0))
                        adapter.bindViewHolder(holder, 0)
                        val row = holder.itemView
                        row.measure(View.MeasureSpec.makeMeasureSpec(activity.readerDp(200), View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                        row.layout(0, 0, row.measuredWidth, row.measuredHeight)
                        val cover = requireNotNull(row.findViewWithTag<View>("document-cover"))
                        val rendered = Bitmap.createBitmap(cover.width, cover.height, Bitmap.Config.ARGB_8888)
                        try {
                            cover.draw(Canvas(rendered))
                            assertEquals(Color.WHITE, rendered.getPixel(rendered.width / 2, rendered.height / 2))
                            assertEquals(Color.TRANSPARENT, rendered.getPixel(rendered.width / 2, 0))
                            assertEquals(Color.TRANSPARENT, rendered.getPixel(0, 0))
                        } finally { rendered.recycle() }
                    } finally { collection.release() }
                }
            } finally { preview.recycle() }
        } }
    }

    @Test fun retainedCoverGrainsOnlyFolderAndFormatInkAndPreservesAuthoredPreview() {
        awaitReaderArtworkTexture()
        launchReaderTestActivity().use { scenario -> scenario.onActivity { activity ->
            val controls = NativeControlStyle(NativeReaderTheme.palette(activity, AppTheme.DARK)).palette
            val colors = NativeHomeColors(Color.WHITE, Color.GRAY, Color.rgb(220, 195, 120),
                Color.BLACK, Color.rgb(38, 51, 66), Color.GRAY, Color.BLACK, basePalette = controls)
            val flat = colors.copy(basePalette = controls.copy(surfacePreset = null))
            val metrics = nativeHomeMetrics(activity).copy(body = 22f)
            val preview = Bitmap.createBitmap(48, 24, Bitmap.Config.ARGB_8888)
            val authored = IntArray(48 * 24) { i -> if (i % 48 < 24) Color.CYAN else Color.RED }
            preview.setPixels(authored, 0, 48, 0, 0, 48, 24)
            val items = listOf(
                NativeHomeItem("folder", "Books", NativeHomeKind.RECENT, folder = true),
                NativeHomeItem("file", "Report.pdf", NativeHomeKind.RECENT),
                NativeHomeItem("preview", "Cover.pdf", NativeHomeKind.RECENT, bitmap = preview))
            val collection = NativeHomeCollectionView(activity, false)
            try {
                fun bindColors(value: NativeHomeColors) =
                    collection.bind(items, true, { true }, value, 0, { _, _ -> true }, {}, { false }, metrics)
                bindColors(flat)
                @Suppress("UNCHECKED_CAST")
                val adapter = requireNotNull(collection.adapter) as RecyclerView.Adapter<RecyclerView.ViewHolder>
                val holder = adapter.createViewHolder(collection, adapter.getItemViewType(0))
                val row = holder.itemView
                activity.setContentView(row)
                val cover = requireNotNull(row.findViewWithTag<ViewGroup>("document-cover"))
                val artwork = requireNotNull(cover.getChildAt(0))
                val badge = requireNotNull(cover.findViewWithTag<View>("document-type"))
                assertSame(badge, cover.getChildAt(1))
                assertNotSame(badge, artwork)
                fun bind(index: Int, palette: NativeHomeColors) {
                    bindColors(palette)
                    adapter.bindViewHolder(holder, index)
                    row.measure(View.MeasureSpec.makeMeasureSpec(activity.readerDp(240), View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                    row.layout(0, 0, row.measuredWidth, row.measuredHeight)
                    assertSame(cover, row.findViewWithTag<ViewGroup>("document-cover"))
                    assertSame(artwork, cover.getChildAt(0))
                    assertSame(cover, artwork.parent)
                    assertTrue(artwork.isAttachedToWindow && artwork.width > 0 && artwork.height > 0)
                    assertEquals(0, artwork.left)
                    assertEquals(0, artwork.top)
                    assertEquals(cover.width, artwork.width)
                    assertEquals(cover.height, artwork.height)
                }
                fun pixels(draw: (Canvas) -> Unit): IntArray {
                    val bitmap = Bitmap.createBitmap(artwork.width, artwork.height, Bitmap.Config.ARGB_8888)
                    return try {
                        draw(Canvas(bitmap))
                        IntArray(bitmap.width * bitmap.height).also {
                            bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                        }
                    } finally { bitmap.recycle() }
                }
                for (index in 0..1) {
                    val folder = index == 0
                    bind(index, flat)
                    val plain = pixels(artwork::draw)
                    val tint = if (folder) colors.accent else NativeHomeFormat.PDF.tint(colors.surface)
                    val interior = plain.indices.filter { i -> plain[i] == tint &&
                        i / artwork.width in artwork.height / 4 until 3 * artwork.height / 4 }
                    assertTrue("Original folder or PDF ink has opaque interior pixels", interior.size >= 12)
                    bind(index, colors)
                    val noisy = pixels(artwork::draw)
                    val shades = interior.map { noisy[it] }.toSet()
                    assertTrue("Foreground itself is textured, folder=$folder", shades.size > 1)
                    assertTrue(shades.all { pixel -> Color.alpha(pixel) == 255 && listOf(0, 8, 16).all { shift ->
                        kotlin.math.abs((pixel ushr shift and 255) - (tint ushr shift and 255)) <= 17
                    } })

                    // Render just the existing backing. Compare inside the icon and text voids too.
                    val fill = if (folder) colors.field else ColorUtils.blendARGB(colors.placeholder, tint, .12f)
                    val background = pixels { canvas ->
                        val grain = AllDocHomeGroupGrain().apply { bind(controls) }
                        val bounds = RectF(0f, 0f, artwork.width.toFloat(), artwork.height.toFloat())
                        canvas.drawColor(fill)
                        grain.draw(canvas, artwork, bounds, 0f, fill)
                        if (!folder) {
                            bounds.bottom = 3f * artwork.resources.displayMetrics.density
                            canvas.drawRect(bounds, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = tint })
                            grain.draw(canvas, artwork, bounds, 0f, tint)
                        }
                    }
                    // Use an independent alpha mask so antialiased glyph edges aren't counted as background.
                    val mask = pixels { canvas ->
                        if (folder) {
                            val icon = requireNotNull(activity.getDrawable(app.smallthingz.alldoc.R.drawable.ic_reader_folder_open)).mutate()
                            icon.setTint(Color.WHITE)
                            icon.setBounds(0, 0, artwork.width, artwork.height) // Folder preview is square.
                            icon.draw(canvas)
                        } else {
                            val ink = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                                color = Color.WHITE; textSize = minOf(metrics.body, artwork.width / 3f)
                            }
                            val text = NativeHomeFormat.PDF.glyph
                            canvas.drawText(text, (artwork.width - ink.measureText(text)) / 2,
                                (artwork.height - ink.ascent() - ink.descent()) / 2, ink)
                        }
                    }
                    assertTrue("Uncovered pixels retain exactly the original backing, folder=$folder",
                        mask.indices.all { Color.alpha(mask[it]) != 0 || background[it] == noisy[it] })
                    bind(index, colors.copy(paperTexture = true))
                    assertArrayEquals("Paper is independent of cover ink", noisy, pixels(artwork::draw))
                    bind(index, flat)
                    assertArrayEquals("Rebinding the retained cover restores flat ink", plain, pixels(artwork::draw))
                }

                bind(2, colors)
                val scale = minOf(artwork.width / 48f, artwork.height / 24f)
                val w = 48 * scale
                val h = 24 * scale
                val target = RectF((artwork.width - w) / 2, (artwork.height - h) / 2,
                    (artwork.width + w) / 2, (artwork.height + h) / 2)
                val expected = pixels { it.drawBitmap(preview, null, target, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)) }
                assertArrayEquals("Authored colors and transparent letterbox survive holder reuse", expected, pixels(artwork::draw))
                val original = IntArray(authored.size)
                preview.getPixels(original, 0, 48, 0, 0, 48, 24)
                assertArrayEquals(authored, original)
            } finally {
                activity.setContentView(FrameLayout(activity))
                collection.release()
                preview.recycle()
            }
        } }
    }

    @Test fun narrowHyphenatedCoverTitleKeepsTheLastWordTogether() {
        for (scale in listOf(1f, 2f)) launchReaderTestActivity().use { scenario ->
            lateinit var collection: NativeHomeCollectionView
            lateinit var row: android.view.View
            lateinit var title: TextView
            lateinit var adapter: RecyclerView.Adapter<RecyclerView.ViewHolder>
            lateinit var holder: RecyclerView.ViewHolder
            var narrowTitleHeight = 0
            var collectionCreated = false
            var narrowWidth = 0
            val deadline = SystemClock.uptimeMillis() + 10_000
            fun awaitLayout() {
                var ready: Boolean
                do {
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    ready = false
                    scenario.onActivity { ready = row.width > 0 && !row.isLayoutRequested && title.layout != null }
                    if (!ready) SystemClock.sleep(16)
                } while (!ready && SystemClock.uptimeMillis() < deadline)
                assertTrue("The native caption must settle within the original layout deadline", ready)
            }
            try {
                scenario.onActivity { activity ->
                    val configuration = android.content.res.Configuration(activity.resources.configuration).apply { fontScale = scale }
                    collection = NativeHomeCollectionView(activity.createConfigurationContext(configuration), true)
                    collectionCreated = true
                    collection.bind(listOf(
                        NativeHomeItem("caption", "gradient-shadow.pptx", NativeHomeKind.COVER),
                        NativeHomeItem("short-caption", "A.pdf", NativeHomeKind.COVER),
                        NativeHomeItem("measurement-caption", "measurements-240.xlsx", NativeHomeKind.COVER),
                        NativeHomeItem("reading-caption", "reading-text-size-c008cf8b.md", NativeHomeKind.COVER),
                        NativeHomeItem("rebound-caption", "reading-text-size-c008cf8d.md", NativeHomeKind.COVER),
                        NativeHomeItem("long-caption", "alldoc-qa-single-line-dollar-5476d1fcd539.md", NativeHomeKind.COVER)),
                        true, { true }, NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                            Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE), 0, { _, _ -> true }, {}, { false })
                    @Suppress("UNCHECKED_CAST")
                    val rows = requireNotNull(collection.adapter) as RecyclerView.Adapter<RecyclerView.ViewHolder>
                    adapter = rows
                    holder = adapter.createViewHolder(collection, adapter.getItemViewType(0))
                    adapter.bindViewHolder(holder, 0)
                    row = holder.itemView
                    title = requireNotNull(row.findViewWithTag<TextView>("document-title"))
                    narrowWidth = ceil(title.paint.measureText("gradient-shado")).toInt() +
                        title.compoundPaddingLeft + title.compoundPaddingRight
                    assertTrue("The fixture must require wrapping the complete basename",
                        title.paint.measureText("gradient-shadow") > narrowWidth - title.compoundPaddingLeft - title.compoundPaddingRight)
                    activity.setContentView(FrameLayout(activity).apply {
                        addView(row, FrameLayout.LayoutParams(narrowWidth, ViewGroup.LayoutParams.WRAP_CONTENT))
                    })
                }
                awaitLayout()
                scenario.onActivity {
                    assertEquals(narrowWidth, row.width)
                    assertCoverFilenameLines(title as NativeHomeTitle, "gradient-", "shadow")
                    narrowTitleHeight = title.height
                    assertEquals("gradient-shadow", title.text.toString())
                    assertEquals("gradient-shadow.pptx, Presentation", row.contentDescription.toString())
                    assertEquals("gradient-shadow.pptx", row.tooltipText.toString())
                    row.layoutParams = row.layoutParams.apply {
                        width = ceil(title.paint.measureText("gradient-shadow")).toInt() +
                            title.compoundPaddingLeft + title.compoundPaddingRight + 2
                    }
                }
                awaitLayout()
                scenario.onActivity {
                    assertEquals("Wider covers must return to a single unmodified line", 1, title.layout.lineCount)
                    assertTrue("A single-line caption must release its unused second line", title.height < narrowTitleHeight)
                    assertEquals("gradient-shadow", title.text.toString())
                    assertNull((title as NativeHomeTitle).displayFilenameLayout)
                    adapter.bindViewHolder(holder, 1)
                }
                awaitLayout()
                scenario.onActivity {
                    assertEquals("A", title.text.toString())
                    assertEquals(1, title.layout.lineCount)
                    assertTrue(title.height < narrowTitleHeight)
                    assertEquals("A.pdf, PDF document", row.contentDescription.toString())
                    adapter.bindViewHolder(holder, 0)
                    row.layoutParams = row.layoutParams.apply { width = narrowWidth }
                }
                awaitLayout()
                scenario.onActivity {
                    assertEquals("A reused narrow caption must wrap again", 2, title.layout.lineCount)
                    assertEquals(narrowTitleHeight, title.height)
                    assertEquals("gradient-shadow", title.text.toString())
                    assertCoverFilenameLines(title as NativeHomeTitle, "gradient-", "shadow")
                    assertEquals("gradient-shadow.pptx, Presentation", row.contentDescription.toString())
                    adapter.bindViewHolder(holder, 2)
                    row.layoutParams = row.layoutParams.apply {
                        width = ceil(title.paint.measureText("measurements-")).toInt() +
                            title.compoundPaddingLeft + title.compoundPaddingRight + 2
                    }
                }
                awaitLayout()
                scenario.onActivity {
                    assertEquals("measurements-240", title.text.toString())
                    assertEquals("measurements-240.xlsx", row.tooltipText.toString())
                    assertEquals("measurements-240.xlsx, Spreadsheet", row.contentDescription.toString())
                    assertCoverFilenameLines(title as NativeHomeTitle, "measurements-", "240")
                    adapter.bindViewHolder(holder, 3)
                }
                // Select a width where the native text really breaks inside the name and
                // the separator-aware layout can recover the two complete pieces.
                val coverTitle = title as NativeHomeTitle
                var placed: android.text.Layout? = null
                var retainedCaptionHeight = 0
                for (prefix in listOf("reading-text-s", "reading-text-si", "reading-text-siz")) {
                    scenario.onActivity {
                        row.layoutParams = row.layoutParams.apply {
                            width = ceil(title.paint.measureText(prefix)).toInt() +
                                title.compoundPaddingLeft + title.compoundPaddingRight + 1
                        }
                    }
                    awaitLayout()
                    scenario.onActivity {
                        val native = coverTitle.layout
                        if (native.lineCount == 2 && native.getLineEnd(0) in 14..16)
                            placed = coverTitle.displayFilenameLayout
                    }
                    if (placed != null) break
                }
                scenario.onActivity {
                    val separatorLayout = requireNotNull(placed) { "Fixture must require the separator layout" }
                    val native = requireNotNull(coverTitle.layout)
                    assertEquals(2, native.lineCount)
                    assertTrue("Native line must split the word size", native.getLineEnd(0) in 14..16)
                    assertCoverFilenameLines(coverTitle, "reading-text-", "size-c008cf8b")
                    adapter.onViewRecycled(holder)
                    adapter.bindViewHolder(holder, 3)
                    assertSame("Same-size rebind must retain its line breaks without a new measure", separatorLayout, coverTitle.displayFilenameLayout)
                    assertCoverFilenameLines(coverTitle, "reading-text-", "size-c008cf8b")
                    assertFalse(coverTitle.isLayoutRequested)
                    retainedCaptionHeight = coverTitle.height
                    adapter.onViewRecycled(holder)
                    adapter.bindViewHolder(holder, 4)
                    val rebound = requireNotNull(coverTitle.layout)
                    assertEquals(native.width, rebound.width)
                    assertEquals(native.height, rebound.height)
                    assertTrue("Platform layout must still split inside size", rebound.getLineEnd(0) in 14..16)
                    assertTrue("A changed two-line caption needs a new measurement", coverTitle.isLayoutRequested)
                    assertNull("The old caption cannot paint after rebinding", coverTitle.displayFilenameLayout)
                }
                awaitLayout()
                scenario.onActivity {
                    assertEquals(retainedCaptionHeight, coverTitle.height)
                    assertCoverFilenameLines(coverTitle, "reading-text-", "size-c008cf8d")
                    adapter.onViewRecycled(holder)
                    adapter.bindViewHolder(holder, 1)
                    assertEquals("A", coverTitle.text.toString())
                    assertNull("A different title must not draw the previous filename", coverTitle.displayFilenameLayout)
                }
                // Exercise actual long captions at a width which natively splits the first word.
                scenario.onActivity { adapter.bindViewHolder(holder, 5) }
                var abbreviated: android.text.Layout? = null
                for (prefix in listOf("alldoc-qa-sing", "alldoc-qa-singl")) {
                    scenario.onActivity {
                        row.layoutParams = row.layoutParams.apply {
                            width = ceil(title.paint.measureText(prefix)).toInt() +
                                title.compoundPaddingLeft + title.compoundPaddingRight + 1
                        }
                    }
                    awaitLayout()
                    scenario.onActivity {
                        val native = coverTitle.layout
                        if (native.lineCount == 2 && native.getEllipsisCount(1) > 0 && native.getLineEnd(0) in 11..15)
                            abbreviated = coverTitle.displayFilenameLayout
                    }
                    if (abbreviated != null) break
                }
                scenario.onActivity {
                    val shown = requireNotNull(abbreviated) { "Fixture must abbreviate without splitting single" }
                    assertEquals(2, shown.lineCount)
                    assertEquals("alldoc-qa-", shown.text.subSequence(0, shown.getLineEnd(0)).trimEnd('\n').toString())
                    assertEquals(0, shown.getEllipsisCount(0))
                    assertTrue(shown.getEllipsisCount(1) > 0)
                    val start = shown.getLineStart(1)
                    assertTrue(shown.text.subSequence(start, start + shown.getEllipsisStart(1)).startsWith("single-line-"))
                    assertEquals("alldoc-qa-single-line-dollar-5476d1fcd539", coverTitle.text.toString())
                    assertEquals("alldoc-qa-single-line-dollar-5476d1fcd539.md", row.tooltipText.toString())
                }
            } finally {
                scenario.onActivity { if (collectionCreated) collection.release() }
            }
        }
    }

    private fun assertCoverFilenameLines(title: NativeHomeTitle, first: String, second: String) {
        val displayed = title.displayFilenameLayout ?: requireNotNull(title.layout)
        assertEquals(2, displayed.lineCount)
        for ((line, expected) in listOf(first, second).withIndex()) {
            assertEquals(0, displayed.getEllipsisCount(line))
            val text = displayed.text.subSequence(displayed.getLineStart(line), displayed.getLineEnd(line)).toString()
            assertEquals(expected, text.trimEnd('\n'))
        }
    }

    @Test fun recentFilenameKeepsFullWidthAndReadableDetectedType() {
        data class Sample(val filename: String, val mime: String, val expectedSubtitle: String,
            val spoken: String, val featured: Boolean = false,
            val progress: Float? = null, val progressLabel: String? = null,
            val sourceHash: String? = null)
        val samples = listOf(
            Sample("AI-Dev-AllDoc75-office-c3f95d82.pdf", "application/pdf", "541 KiB", "PDF document"),
            Sample("input.bin", "application/vnd.ms-excel", "541 KiB · XLS", "Spreadsheet",
                featured = true, progress = 8f / 12f, progressLabel = "8 / 12"),
            Sample("budget.XLSX", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "541 KiB", "Spreadsheet"),
            Sample("Budget", "application/vnd.ms-excel", "541 KiB · XLS", "Spreadsheet"),
            Sample("template.dot", "application/msword", "541 KiB · DOC", "Word processing document"),
            Sample("literal.pdf", "text/plain", "541 KiB · TXT", "Plain text document", sourceHash = "verified-raw-view"),
        )
        for (sample in samples) launchReaderTestActivity().use { scenario ->
            lateinit var collection: NativeHomeCollectionView
            var collectionCreated = false
            lateinit var row: android.view.View
            lateinit var title: TextView
            lateinit var metadata: TextView
            lateinit var readingProgress: TextView
            val filename = sample.filename
            val deadline = SystemClock.uptimeMillis() + 10_000
            try {
                scenario.onActivity { activity ->
                    collection = NativeHomeCollectionView(activity, false)
                    collectionCreated = true
                    collection.bind(listOf(NativeHomeItem("recent-caption", filename, NativeHomeKind.RECENT,
                        subtitle = "541 KiB", mimeType = sample.mime, featured = sample.featured,
                        progress = sample.progress, progressLabel = sample.progressLabel, sourceHash = sample.sourceHash)),
                        true, { true }, NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                            Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE), 0, { _, _ -> true }, {}, { false })
                    @Suppress("UNCHECKED_CAST")
                    val adapter = requireNotNull(collection.adapter) as RecyclerView.Adapter<RecyclerView.ViewHolder>
                    val holder = adapter.createViewHolder(collection, adapter.getItemViewType(0))
                    adapter.bindViewHolder(holder, 0)
                    row = holder.itemView
                    title = requireNotNull(row.findViewWithTag<TextView>("document-title"))
                    metadata = requireNotNull(row.findViewWithTag<TextView>("document-subtitle"))
                    readingProgress = requireNotNull(row.findViewWithTag<TextView>("document-progress"))
                    assertNull("The full title column has no trailing extension badge",
                        (title.parent as ViewGroup).findViewWithTag<TextView>("document-type"))
                    assertEquals(if (sample.featured) 600 else 500, title.typeface.weight)
                    activity.setContentView(FrameLayout(activity).apply {
                        addView(row, FrameLayout.LayoutParams((260 * resources.displayMetrics.density).roundToInt(),
                            ViewGroup.LayoutParams.WRAP_CONTENT))
                    })
                }
                val fitCases = listOf(1f, 2f).flatMap { scale ->
                    listOf(android.view.View.LAYOUT_DIRECTION_LTR, android.view.View.LAYOUT_DIRECTION_RTL).flatMap { direction ->
                        listOf(360, 260, 360).map { width -> Triple(scale, width, direction) }
                    }
                }
                for ((scale, widthDp, direction) in fitCases) {
                    scenario.onActivity {
                        row.layoutDirection = direction
                        row.layoutParams = row.layoutParams.apply {
                            width = (widthDp * row.resources.displayMetrics.density).roundToInt()
                        }
                        title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16f * scale)
                        title.setLineHeight((24f * title.resources.displayMetrics.scaledDensity * scale).roundToInt())
                        metadata.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f * scale)
                        metadata.setLineHeight((17f * metadata.resources.displayMetrics.scaledDensity * scale).roundToInt())
                        readingProgress.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11f * scale)
                    }
                    var ready = false
                    do {
                        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                        scenario.onActivity {
                            ready = !row.isLayoutRequested && title.layout != null && metadata.layout != null &&
                                (sample.progressLabel == null || readingProgress.layout != null)
                        }
                        if (!ready) SystemClock.sleep(16)
                    } while (!ready && SystemClock.uptimeMillis() < deadline)
                    var diagnostic = ""
                    if (!ready) scenario.onActivity {
                        diagnostic = "row[attached=${row.isAttachedToWindow},shown=${row.isShown}," +
                            "size=${row.width}x${row.height},layoutRequested=${row.isLayoutRequested}]; " +
                            "title[text=${title.text},visibility=${title.visibility},size=${title.width}x${title.height},layout=${title.layout != null}]; " +
                            "metadata[text=${metadata.text},visibility=${metadata.visibility},size=${metadata.width}x${metadata.height}," +
                            "layout=${metadata.layout != null},parent=${metadata.parent.javaClass.simpleName}]; " +
                            "progress[text=${readingProgress.text},visibility=${readingProgress.visibility}," +
                            "size=${readingProgress.width}x${readingProgress.height},layout=${readingProgress.layout != null}]"
                    }
                    assertTrue("The real Recents caption must settle within its original layout deadline: $diagnostic", ready)
                    scenario.onActivity {
                        assertEquals((widthDp * row.resources.displayMetrics.density).roundToInt(), row.width)
                        assertEquals(filename, title.text.toString())
                        assertTrue("The filename keeps its two-line budget", title.layout.lineCount in 1..2)
                        assertEquals("The filename uses the full text column", (title.parent as ViewGroup).width, title.width)
                        assertEquals(sample.expectedSubtitle, metadata.text.toString())
                        assertEquals(1, metadata.layout.lineCount)
                        assertEquals(0, metadata.layout.getEllipsisCount(0))
                        assertEquals(metadata.text.length, metadata.layout.getLineVisibleEnd(0))
                        assertTrue("Size and detected-type glyphs must fit their measured line",
                            metadata.layout.getLineWidth(0) <= metadata.width - metadata.compoundPaddingLeft - metadata.compoundPaddingRight + 1f)
                        val rowBounds = requireNotNull(nativeHomeBounds(row))
                        for (text in listOf(title, metadata)) {
                            val bounds = requireNotNull(nativeHomeBounds(text))
                            assertTrue(bounds.left >= rowBounds.left && bounds.right <= rowBounds.right + 1f)
                            assertTrue(bounds.top >= rowBounds.top && bounds.bottom <= rowBounds.bottom + 1f)
                        }
                        if (sample.progressLabel != null) {
                            assertTrue("Featured reading progress must remain visible", readingProgress.isShown)
                            assertEquals(sample.progressLabel, readingProgress.text.toString())
                            assertEquals(1, readingProgress.layout.lineCount)
                            assertEquals(0, readingProgress.layout.getEllipsisCount(0))
                            assertEquals(readingProgress.text.length, readingProgress.layout.getLineVisibleEnd(0))
                            assertTrue("Reading progress glyphs must fit completely beside or below the metadata",
                                readingProgress.layout.getLineWidth(0) <= readingProgress.width -
                                    readingProgress.compoundPaddingLeft - readingProgress.compoundPaddingRight + 1f)
                            val bounds = requireNotNull(nativeHomeBounds(readingProgress))
                            val full = requireNotNull(nativeHomeBounds(readingProgress, clipped = false))
                            assertEquals("Progress width must not be clipped", full.width(), bounds.width(), 1f)
                            assertEquals("Progress height must not be clipped", full.height(), bounds.height(), 1f)
                            assertTrue(bounds.left >= rowBounds.left && bounds.right <= rowBounds.right + 1f)
                            assertTrue(bounds.top >= rowBounds.top && bounds.bottom <= rowBounds.bottom + 1f)
                            assertFalse("Reading progress must not overlap size or detected type",
                                android.graphics.RectF.intersects(bounds, requireNotNull(nativeHomeBounds(metadata))))
                            val metadataBounds = requireNotNull(nativeHomeBounds(metadata))
                            val pair = metadata.parent as ViewGroup
                            val pairBounds = requireNotNull(nativeHomeBounds(pair))
                            val requiredWidth = ceil(android.text.Layout.getDesiredWidth(metadata.text, metadata.paint)).toInt() +
                                metadata.compoundPaddingLeft + metadata.compoundPaddingRight +
                                ceil(android.text.Layout.getDesiredWidth(readingProgress.text, readingProgress.paint)).toInt() +
                                readingProgress.compoundPaddingLeft + readingProgress.compoundPaddingRight +
                                (8 * row.resources.displayMetrics.density).roundToInt()
                            if (requiredWidth > pair.width) {
                                assertTrue("A narrow pair must put progress below complete metadata", bounds.top >= metadataBounds.bottom)
                                assertEquals("Stacked metadata gets the whole text column", pair.width, metadata.width)
                            } else {
                                assertEquals("A fitting pair keeps the original horizontal alignment",
                                    metadataBounds.centerY(), bounds.centerY(), 1f)
                            }
                            if (direction == android.view.View.LAYOUT_DIRECTION_RTL)
                                assertEquals("Progress stays at logical end in RTL", pairBounds.left, bounds.left, 1f)
                            else assertEquals("Progress stays at logical end in LTR", pairBounds.right, bounds.right, 1f)
                            assertFalse("Reading progress adds no keyboard stop", readingProgress.isFocusable)
                            assertEquals(android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO,
                                readingProgress.importantForAccessibility)
                        }
                        if (sample.progressLabel == null) {
                            assertEquals(android.view.View.GONE, readingProgress.visibility)
                            val pair = metadata.parent as ViewGroup
                            assertEquals("Hidden progress reserves no width or gap", pair.width, metadata.width)
                            assertEquals("Hidden progress reserves no height or gap", metadata.height, pair.height)
                        }
                        assertFalse("Metadata adds no keyboard stop", metadata.isFocusable)
                        assertEquals(android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO, metadata.importantForAccessibility)
                        val label = "$filename, ${sample.spoken}"
                        val indicator = row.findViewWithTag<View>("document-reading-progress")
                        if (sample.progress != null) {
                            val rangeView = requireNotNull(indicator)
                            assertEquals("$label, ${sample.progressLabel}", row.contentDescription.toString())
                            assertEquals(rangeView.id, row.labelFor)
                            val node = requireNotNull(rangeView.createAccessibilityNodeInfo())
                            try { assertEquals(sample.progress, requireNotNull(node.rangeInfo).current, .001f) }
                            finally { node.recycle() }
                        } else {
                            assertEquals(label, row.contentDescription.toString())
                            assertEquals(View.NO_ID, row.labelFor)
                        }
                        assertEquals(filename, row.tooltipText.toString())
                    }
                }
            } finally {
                scenario.onActivity { if (collectionCreated) collection.release() }
            }
        }
    }

    @Test fun recentFilenamePartsPreserveNativeFallbackAndRecycledText() = verifyFilenameParts(compactLibrary = false)

    @Test fun compactLibraryFilenamePartsPreserveUnlimitedNativeWrapping() = verifyFilenameParts(compactLibrary = true)

    @android.annotation.SuppressLint("InlinedApi")
    private fun verifyFilenameParts(compactLibrary: Boolean) {
        data class Sample(val name: String, val prefix: String, val word: String, val spoken: String,
            val requiredIncidentRepair: Boolean = false)
        val samples = (if (compactLibrary) listOf(
            Sample("alldoc-qa-single-line-dollar-5476d1fcd539.md", "alldoc-qa-single-line-", "dollar", "Markdown document", requiredIncidentRepair = true),
        ) else emptyList()) + listOf(
            Sample("alldoc-qa-dollar-aligned-ecfcc7ffd36b.md", "alldoc-qa-dollar-", "aligned", "Markdown document", requiredIncidentRepair = true),
            Sample("alldoc-qa-timeline-four-sections-33c5c4480392.mmd", "alldoc-qa-timeline-four-", "sections", "Mermaid diagram", requiredIncidentRepair = true),
            Sample("legacy-slides-owned-dd2b-20261109.ppt", "legacy-slides-owned-", "owned", "Presentation"),
            Sample("report-e\u0301tude-\uD83D\uDC69\u200D\uD83D\uDCBB.md", "report-e\u0301tude-", "e\u0301tude", "Markdown document"),
            Sample("report-\u05e9\u05dc\u05d5\u05dd-\u05e2\u05d5\u05dc\u05dd.md", "report-\u05e9\u05dc\u05d5\u05dd-", "\u05e9\u05dc\u05d5\u05dd", "Markdown document"),
            Sample("prefix-\u0301letters-tail.md", "prefix-\u0301letters-", "letters", "Markdown document"),
        )
        for (scale in listOf(1f, 2f)) launchReaderTestActivity().use { scenario ->
            lateinit var collection: NativeHomeCollectionView
            lateinit var row: android.view.View
            lateinit var title: smallthingz.ui.components.NativeText
            lateinit var metadata: TextView
            lateinit var adapter: RecyclerView.Adapter<RecyclerView.ViewHolder>
            lateinit var holder: RecyclerView.ViewHolder
            var created = false
            val kind = if (compactLibrary) NativeHomeKind.COVER else NativeHomeKind.RECENT
            val items = samples.mapIndexed { index, sample ->
                NativeHomeItem("parts:$index", sample.name, kind, subtitle = "541 KiB")
            } + listOf(
                NativeHomeItem("unbroken", "a".repeat(96) + ".md", kind, subtitle = "541 KiB"),
                NativeHomeItem("no-fitting-pair", "a".repeat(96) + "-suffix.md", kind, subtitle = "541 KiB"),
                NativeHomeItem("short", "A.pdf", kind, subtitle = "541 KiB"),
                NativeHomeItem("folder", samples.first().name, kind, subtitle = "541 KiB", folder = true),
            )
            try {
                scenario.onActivity { activity ->
                    val configuration = android.content.res.Configuration(activity.resources.configuration).apply {
                        fontScale = scale
                        setLocales(android.os.LocaleList(java.util.Locale.US))
                    }
                    collection = NativeHomeCollectionView(activity.createConfigurationContext(configuration), compactLibrary)
                    if (compactLibrary) collection.setCompactLibraryRows(true)
                    created = true
                    collection.bind(items, true, { true }, NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                        Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE), 0, { _, _ -> true }, {}, { false })
                    @Suppress("UNCHECKED_CAST")
                    val rows = requireNotNull(collection.adapter) as RecyclerView.Adapter<RecyclerView.ViewHolder>
                    adapter = rows
                    holder = adapter.createViewHolder(collection, adapter.getItemViewType(0))
                    adapter.bindViewHolder(holder, 0)
                    row = holder.itemView
                    title = requireNotNull(row.findViewWithTag("document-title"))
                    metadata = requireNotNull(row.findViewWithTag("document-subtitle"))
                    activity.setContentView(FrameLayout(activity).apply {
                        addView(row, FrameLayout.LayoutParams((360 * resources.displayMetrics.density).roundToInt(),
                            ViewGroup.LayoutParams.WRAP_CONTENT))
                    })
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity {
                    assertTrue("The production row is mounted in the owned Activity", row.isAttachedToWindow)
                    fun measureRow(width: Int) {
                        row.layoutParams = row.layoutParams.apply { this.width = width }
                        row.measure(android.view.View.MeasureSpec.makeMeasureSpec(width, android.view.View.MeasureSpec.EXACTLY),
                            android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED))
                        row.layout(0, 0, row.measuredWidth, row.measuredHeight)
                    }
                    measureRow((360 * row.resources.displayMetrics.density).roundToInt())
                    assertEquals(if (compactLibrary) Int.MAX_VALUE else 2, title.maxLines)
                    if (compactLibrary) assertNull(title.ellipsize)
                    fun measureColumn(width: Int) {
                        measureRow(row.width)
                        val chromeWidth = row.width - requireNotNull(title.layout).width
                        measureRow(width + chromeWidth)
                        assertEquals("Measure the real filename column, not an estimated card width", width, title.layout.width)
                    }
                    fun reference(name: String, width: Int,
                        strategy: Int = android.graphics.text.LineBreaker.BREAK_STRATEGY_BALANCED): android.text.Layout =
                        android.text.StaticLayout.Builder.obtain(name, 0, name.length, title.paint, width)
                            .setTextDirection(title.textMetricsParams.textDirection)
                            .setBreakStrategy(strategy)
                            .setHyphenationFrequency(android.text.Layout.HYPHENATION_FREQUENCY_NONE)
                            .setIncludePad(title.includeFontPadding)
                            .setLineSpacing(title.lineSpacingExtra, title.lineSpacingMultiplier)
                            .apply {
                                if (!compactLibrary) setMaxLines(2).setEllipsize(android.text.TextUtils.TruncateAt.END)
                                    .setEllipsizedWidth(width)
                            }.build()
                    fun displayLayout(): android.text.Layout =
                        (title as NativeHomeTitle).displayFilenameLayout ?: requireNotNull(title.layout)
                    fun complete(layout: android.text.Layout, name: String): Boolean =
                        layout.getLineEnd(layout.lineCount - 1) == name.length &&
                            (0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 }
                    fun assertNativeLayout(expected: android.text.Layout) {
                        val actual = requireNotNull(title.layout)
                        assertEquals(expected.lineCount, actual.lineCount)
                        for (line in 0 until expected.lineCount) {
                            assertEquals(expected.getLineEnd(line), actual.getLineEnd(line))
                            assertEquals(expected.getEllipsisStart(line), actual.getEllipsisStart(line))
                            assertEquals(expected.getEllipsisCount(line), actual.getEllipsisCount(line))
                        }
                    }
                    fun assertSemantics(name: String, spoken: String) {
                        assertEquals(name, title.text.toString())
                        assertEquals(name, row.tooltipText.toString())
                        assertEquals("$name, $spoken", row.contentDescription.toString())
                        assertEquals("541 KiB", metadata.text.toString())
                        assertTrue(row.isEnabled && row.isClickable && row.isFocusable)
                        assertEquals(android.text.Layout.HYPHENATION_FREQUENCY_NONE, title.hyphenationFrequency)
                        assertEquals(android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO, title.importantForAccessibility)
                        val characters = android.icu.text.BreakIterator.getCharacterInstance(title.textLocale).apply { setText(name) }
                        for (line in 0 until title.layout.lineCount) {
                            assertTrue("A visual line must end at a whole grapheme", characters.isBoundary(title.layout.getLineEnd(line)))
                        }
                    }
                    fun exercise(sample: Sample) {
                        val name = sample.name
                        val wordStart = name.indexOf(sample.word)
                        val wordEnd = wordStart + sample.word.length
                        fun asciiWordCut(end: Int): Boolean = end in 1 until name.length &&
                            name.all { it in '!'..'~' } && name[end - 1].isLetterOrDigit() && name[end].isLetterOrDigit()
                        // These explicit alternatives come from the document names, not the production candidate selector.
                        val minimumPairWidth = ceil(maxOf(
                            android.text.Layout.getDesiredWidth(sample.prefix, title.paint),
                            android.text.Layout.getDesiredWidth(name.removePrefix(sample.prefix), title.paint))).toInt() + 2
                        val fullWidth = ceil(android.text.Layout.getDesiredWidth(name, title.paint)).toInt() + 2
                        val observedRecentColumn = (271 * row.resources.displayMetrics.density).roundToInt()
                        val widths = (listOf(observedRecentColumn, minimumPairWidth) +
                            (70..95 step 5).map { fullWidth * it / 100 } +
                            (wordStart + 1 until wordEnd).map { end ->
                                ceil(android.text.Layout.getDesiredWidth(name.substring(0, end), title.paint)).toInt() + 1
                            }).distinct().filter { it in minimumPairWidth until fullWidth }
                        val witness = widths.firstOrNull { width ->
                            val plain = reference(name, width)
                            plain.lineCount == 2 && plain.getLineEnd(0) in wordStart + 1 until wordEnd &&
                                asciiWordCut(plain.getLineEnd(0))
                        }
                        val width = witness ?: minimumPairWidth
                        val plain = reference(name, width)
                        measureColumn(width)
                        assertSemantics(name, sample.spoken)
                        val displayed = displayLayout()
                        if (witness != null && sample.requiredIncidentRepair) {
                            val displayText = displayed.text.toString()
                            assertNotSame("Use the verified two-line placement for a fitting whole filename", title.layout, displayed)
                            assertEquals(2, displayed.lineCount)
                            assertEquals(name, displayText.replace("\n", ""))
                            assertTrue(complete(displayed, displayText))
                            assertTrue(displayText[displayed.getLineEnd(0) - 2] == '-')
                            assertFalse(displayed.getLineEnd(0) - 1 in wordStart + 1 until wordEnd)
                        } else if (!asciiWordCut(plain.getLineEnd(0))) {
                            assertSame(title.layout, displayed)
                            assertNativeLayout(plain)
                        }
                        val narrowDisplay = displayLayout().text.toString()
                        val narrowEnd = title.layout.getLineEnd(0)
                        val narrowEllipsis = title.layout.getEllipsisCount(title.layout.lineCount - 1)
                        measureColumn(fullWidth)
                        assertEquals("The same title releases its second line when the full name fits", 1, title.layout.lineCount)
                        assertTrue(complete(title.layout, name))
                        assertNativeLayout(reference(name, fullWidth))
                        assertSemantics(name, sample.spoken)
                        measureColumn(width)
                        assertEquals("Returning to the same width must restore the actual break", narrowEnd, title.layout.getLineEnd(0))
                        assertEquals(narrowEllipsis, title.layout.getEllipsisCount(title.layout.lineCount - 1))
                        assertEquals(narrowDisplay, displayLayout().text.toString())
                        val unchangedLayout = title.layout
                        val unchangedDisplay = displayLayout()
                        val unchangedStrategy = title.breakStrategy
                        title.forceLayout()
                        measureRow(row.width)
                        assertSame("Same text and width must not rebuild the accepted native layout", unchangedLayout, title.layout)
                        assertEquals(unchangedStrategy, title.breakStrategy)
                        assertSame(unchangedDisplay, displayLayout())
                    }
                    for (direction in listOf(android.view.View.LAYOUT_DIRECTION_LTR, android.view.View.LAYOUT_DIRECTION_RTL)) {
                        row.layoutDirection = direction
                        for ((index, sample) in samples.withIndex()) {
                            adapter.bindViewHolder(holder, index)
                            for (sizeSp in listOf(16f, 20f, 16f)) {
                                title.applyStyle(smallthingz.ui.components.NativeTextStyle(sizeSp, sizeSp * 1.5f, weight = 500))
                                measureRow((360 * row.resources.displayMetrics.density).roundToInt())
                                exercise(sample)
                            }
                        }
                        for (index in samples.size..samples.size + 1) {
                            adapter.bindViewHolder(holder, index)
                            measureColumn((48 * row.resources.displayMetrics.density).roundToInt())
                            assertNativeLayout(reference(items[index].title, title.layout.width))
                            assertSame(title.layout, displayLayout())
                            if (compactLibrary) {
                                assertTrue(title.layout.lineCount > 2)
                                assertTrue(complete(title.layout, items[index].title))
                            }
                            assertSemantics(items[index].title, "Markdown document")
                        }
                        adapter.bindViewHolder(holder, samples.size + 2)
                        measureColumn(ceil(title.paint.measureText("A.pdf")).toInt() + 2)
                        assertEquals(1, title.layout.lineCount)
                        assertTrue(complete(title.layout, "A.pdf"))
                        assertSemantics("A.pdf", "PDF document")
                        adapter.bindViewHolder(holder, 0)
                        measureRow((360 * row.resources.displayMetrics.density).roundToInt())
                        exercise(samples.first())
                        // Same text, width and holder, but a folder must use ordinary wrapping.
                        val unchangedColumn = title.layout.width
                        adapter.bindViewHolder(holder, samples.size + 3)
                        measureColumn(unchangedColumn)
                        assertNativeLayout(reference(samples.first().name, title.layout.width))
                        assertSemantics(samples.first().name, "Folder")
                        assertSame(title.layout, displayLayout())
                    }
                    if (compactLibrary) {
                        val compactType = adapter.getItemViewType(0)
                        collection.setCompactLibraryRows(false)
                        val coverType = adapter.getItemViewType(0)
                        assertEquals(NativeHomeKind.COVER.ordinal, coverType)
                        assertNotEquals("A large preview cannot reuse the compact filename row", compactType, coverType)
                        val coverHolder = adapter.createViewHolder(collection, coverType)
                        adapter.bindViewHolder(coverHolder, 0)
                        val coverTitle = requireNotNull(coverHolder.itemView.findViewWithTag<TextView>("document-title"))
                        assertEquals(2, coverTitle.maxLines)
                        assertEquals(samples.first().name.substringBeforeLast('.'), coverTitle.text.toString())
                        assertEquals(samples.first().name, coverHolder.itemView.tooltipText.toString())
                    }
                }
            } finally {
                scenario.onActivity { if (created) collection.release() }
            }
        }
    }

    @Test fun rebindingAFocusedActionPreservesItsCollectionAndExternalFocusOwner() {
        launchReaderTestActivity().use { scenario ->
            lateinit var collection: NativeHomeCollectionView
            lateinit var outside: android.widget.Button
            var created = false
            val deadline = SystemClock.uptimeMillis() + 10_000
            val action = java.util.concurrent.atomic.AtomicInteger(-1)
            val inputAllowed = java.util.concurrent.atomic.AtomicBoolean(true)
            val childFocusGains = java.util.concurrent.atomic.AtomicInteger()
            val focusDuringUpdate = java.util.concurrent.atomic.AtomicInteger()
            val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)
            fun bind(primary: String?, secondary: String, revision: Long = 0, enabled: Boolean = true,
                palette: NativeHomeColors = colors) = collection.bind(listOf(
                NativeHomeItem("owned-message", "Document access", NativeHomeKind.MESSAGE,
                    revision = revision, enabled = enabled, actionLabel = primary, secondActionLabel = secondary)),
                true, { inputAllowed.get() }, palette, 0, { _, requested -> action.set(requested); true }, {}, { false })
            fun await(phase: String, predicate: () -> Boolean) {
                var ready = false
                do {
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    scenario.onActivity { ready = predicate() }
                    if (!ready) SystemClock.sleep(16)
                } while (!ready && SystemClock.uptimeMillis() < deadline)
                assertTrue("The mounted native collection must settle: $phase", ready)
            }
            fun button(tag: String): NativeMaterialButtonView? = collection.findViewHolderForAdapterPosition(0)
                ?.itemView?.findViewWithTag(tag)
            try {
                scenario.onActivity { activity ->
                    collection = NativeHomeCollectionView(activity, false)
                    created = true
                    outside = android.widget.Button(activity).apply { text = "Outside collection" }
                    bind("Retry", "Browse")
                    activity.setContentView(LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(outside, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                        addView(collection, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                            (240 * resources.displayMetrics.density).roundToInt()))
                    })
                }
                await("initial actions") { button("document-primary-action")?.isShown == true &&
                    button("document-secondary-action")?.isShown == true && !collection.isLayoutRequested }
                var policy = 0
                scenario.onActivity {
                    policy = collection.descendantFocusability
                    val observeFocus = android.view.View.OnFocusChangeListener { _, focused ->
                        if (focused) {
                            childFocusGains.incrementAndGet()
                            if (collection.isComputingLayout) focusDuringUpdate.incrementAndGet()
                        }
                    }
                    requireNotNull(button("document-primary-action")).onFocusChangeListener = observeFocus
                    requireNotNull(button("document-secondary-action")).onFocusChangeListener = observeFocus
                    assertTrue(requireNotNull(button("document-primary-action")).requestFocusFromTouch())
                    bind(null, "Browse")
                }
                await("focused primary hidden") {
                    button("document-primary-action")?.visibility == android.view.View.GONE &&
                        button("document-secondary-action")?.hasFocus() == true
                }
                scenario.onActivity {
                    assertEquals("The exact descendant focus policy must be restored", policy, collection.descendantFocusability)
                    assertTrue(requireNotNull(button("document-secondary-action")).performClick())
                    assertEquals(NativeHomeCollectionView.SECONDARY, action.get())
                    bind(null, "Open location")
                }
                await("same subcontrol rebound") { button("document-secondary-action")?.let {
                    it.label.getText() == "Open location" && it.hasFocus()
                } == true }
                scenario.onActivity {
                    inputAllowed.set(false)
                    bind(null, "Waiting for input")
                }
                await("temporary input gate") {
                    button("document-secondary-action")?.label?.getText() == "Waiting for input" && collection.isFocused
                }
                scenario.onActivity {
                    assertFalse(requireNotNull(button("document-secondary-action")).hasFocus())
                    inputAllowed.set(true)
                    bind(null, "Open location")
                }
                await("same owner resumes input") {
                    button("document-secondary-action")?.let { it.label.getText() == "Open location" && it.hasFocus() } == true
                }
                scenario.onActivity {
                    assertTrue(outside.requestFocusFromTouch())
                    assertTrue(outside.hasFocus())
                    bind("Retry", "Browse")
                }
                await("external owner retained") {
                    button("document-primary-action")?.isShown == true &&
                        button("document-secondary-action")?.label?.getText() == "Browse" && !collection.isLayoutRequested
                }
                scenario.onActivity {
                    assertTrue("Rebinding must not take focus from another owner", outside.hasFocus())
                    assertFalse(collection.hasFocus())
                    assertEquals(policy, collection.descendantFocusability)
                    assertTrue("The test must observe both primary and replacement action focus", childFocusGains.get() >= 2)
                    assertEquals("Descendant focus must recover after RecyclerView updates finish", 0, focusDuringUpdate.get())
                }
                lateinit var held: NativeMaterialButtonView
                var downTime = 0L
                fun pressDown() {
                    held = requireNotNull(button("document-primary-action"))
                    assertTrue(held.requestFocusFromTouch())
                    downTime = SystemClock.uptimeMillis()
                    action.set(-1)
                    assertTrue(held.dispatchKeyEvent(KeyEvent(downTime, downTime, KeyEvent.ACTION_DOWN,
                        KeyEvent.KEYCODE_ENTER, 0)))
                }
                fun releaseKey() = held.dispatchKeyEvent(KeyEvent(downTime, SystemClock.uptimeMillis(),
                    KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 0))
                scenario.onActivity {
                    pressDown()
                    bind("Open", "Browse")
                }
                await("changed action label") { button("document-primary-action")?.label?.getText() == "Open" }
                scenario.onActivity {
                    assertSame("A changed label retains the physical control", held, button("document-primary-action"))
                    releaseKey()
                    assertEquals("Retry's pending key cannot activate the new Open command", -1, action.get())
                    pressDown()
                    bind("Open", "Browse", revision = 1)
                }
                await("changed action revision") { collection.committedItems.singleOrNull()?.revision == 1L &&
                    !collection.isLayoutRequested && !collection.hasPendingAdapterUpdates() }
                scenario.onActivity {
                    releaseKey()
                    assertEquals("An old press cannot cross document action revisions", -1, action.get())
                    pressDown()
                    bind("Open", "Browse", revision = 1, palette = colors.copy(accent = Color.MAGENTA))
                }
                await("palette-only update") { !collection.isLayoutRequested && !collection.hasPendingAdapterUpdates() }
                scenario.onActivity {
                    releaseKey()
                    assertEquals("A palette update preserves the current command's key sequence",
                        NativeHomeCollectionView.OPEN, action.get())
                    bind("Open", "Browse", revision = 1, enabled = false)
                }
                await("disabled actions") { button("document-primary-action")?.isEnabled == false }
                scenario.onActivity {
                    assertFalse(requireNotNull(button("document-primary-action")).isFocusable)
                    assertFalse(requireNotNull(button("document-secondary-action")).isFocusable)
                }
            } finally {
                scenario.onActivity { if (created) collection.release() }
            }
        }
    }

    @Test fun libraryColumnsFollowTheActualCaptionTextSize() {
        launchReaderTestActivity().use { scenario ->
            val state = NativeLibraryScrollState()
            val items = listOf("gradient-shadow.pptx", "B.pptx", "C.pptx").map {
                NativeHomeItem(it, it, NativeHomeKind.COVER)
            }
            var actualTextPixels = 0f
            var appliedScale = 0f
            var baselineColumns = 0
            var baselineCellWidth = 0
            lateinit var collection: NativeHomeCollectionView
            val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)
            val deadline = SystemClock.uptimeMillis() + 10_000
            scenario.onActivity { activity ->
                collection = NativeHomeCollectionView(activity, true)
                collection.bindLibrary(state)
                activity.setContentView(FrameLayout(activity).apply {
                    val density = resources.displayMetrics.density
                    addView(collection, FrameLayout.LayoutParams((360 * density).roundToInt(), (640 * density).roundToInt()))
                })
            }
            try {
                for (scale in listOf(1f, 2f)) {
                    scenario.onActivity {
                        val pixels = collection.resources.displayMetrics.density * scale
                        actualTextPixels = 14 * pixels
                        appliedScale = scale
                        val metrics = NativeHomeMetrics(actualTextPixels, 16 * pixels, 12 * pixels, 11 * pixels,
                            (20 * pixels).roundToInt(), (24 * pixels).roundToInt())
                        collection.bind(items, true, { true }, colors, 0, { _, _ -> true }, {}, { false }, metrics)
                    }
                    var ready = false
                    do {
                        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                        scenario.onActivity { activity ->
                            val collection = activity.nativeHomeCollection(true)
                            val row = activity.nativeHomeRow("gradient-shadow.pptx", true)
                            val text = row?.findViewWithTag<TextView>("document-title")
                            ready = appliedScale == scale && collection != null && !collection.isLayoutRequested &&
                                row != null && !row.isLayoutRequested && text?.layout != null &&
                                kotlin.math.abs(text.textSize - actualTextPixels) <= .01f
                        }
                        if (!ready) SystemClock.sleep(16)
                    } while (!ready && SystemClock.uptimeMillis() < deadline)
                    assertTrue("The caption-scaled Library must settle within its original deadline", ready)
                    scenario.onActivity { activity ->
                        val collection = requireNotNull(activity.nativeHomeCollection(true))
                        val row = requireNotNull(activity.nativeHomeRow("gradient-shadow.pptx", true))
                        val text = requireNotNull(row.findViewWithTag<TextView>("document-title"))
                        val columns = (collection.layoutManager as StaggeredGridLayoutManager).spanCount
                        if (scale == 1f) { baselineColumns = columns; baselineCellWidth = row.width }
                        else {
                            assertTrue("Large captions require fewer columns", columns < baselineColumns)
                            assertTrue("Large captions retain their full font in wider cards", row.width > baselineCellWidth)
                        }
                        assertEquals("gradient-shadow", text.text.toString())
                        assertEquals(actualTextPixels, text.textSize, .01f)
                        assertTrue(text.layout.lineCount in 1..2)
                        assertEquals(0, text.layout.getEllipsisCount(text.layout.lineCount - 1))
                        assertEquals(text.text.length, text.layout.getLineVisibleEnd(text.layout.lineCount - 1))
                        val available = text.width - text.compoundPaddingLeft - text.compoundPaddingRight
                        for (line in 0 until text.layout.lineCount) {
                            assertTrue(text.layout.getLineLeft(line) >= -1f)
                            assertTrue(text.layout.getLineRight(line) <= available + 1f)
                        }
                        val density = collection.resources.displayMetrics.density
                        assertEquals("Resize projection must match the measured card width",
                            nativeLibraryCellWidth(collection.width, density, 0, actualTextPixels).toFloat(), row.width.toFloat(), 1f)
                        val steps = (0..2).map { nativeLibraryColumns(collection.width, density, it, actualTextPixels) }
                        assertTrue("Larger cover steps cannot add columns", steps.zipWithNext().all { (a, b) -> b <= a })
                    }
                }
            } finally {
                scenario.onActivity { activity -> activity.nativeHomeCollection(true, false)?.release() }
            }
        }
    }

    @Test fun restoringClippedRowFocusPreservesTheViewportButGenuineFocusStillRevealsItsRow() {
        launchReaderTestActivity().use { scenario ->
            lateinit var collection: NativeHomeCollectionView
            var created = false
            val items = (0 until 24).map { NativeHomeItem("document:$it", "Doc$it.pdf", NativeHomeKind.COVER) }
            val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)
            val deadline = SystemClock.uptimeMillis() + 10_000
            fun bind(value: List<NativeHomeItem>) = collection.bind(value, true, { true }, colors, 0,
                { _, _ -> true }, {}, { false })
            fun row(position: Int) = collection.findViewHolderForAdapterPosition(position)?.itemView
            fun await(phase: String, predicate: () -> Boolean) {
                var ready = false
                do {
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    scenario.onActivity { ready = predicate() }
                    if (!ready) SystemClock.sleep(16)
                } while (!ready && SystemClock.uptimeMillis() < deadline)
                assertTrue("The mounted viewport fixture must settle: $phase", ready)
            }
            fun settled() = !collection.isComputingLayout && !collection.isLayoutRequested &&
                collection.scrollState == RecyclerView.SCROLL_STATE_IDLE
            try {
                scenario.onActivity { activity ->
                    collection = NativeHomeCollectionView(activity, true)
                    created = true
                    bind(items)
                    activity.setContentView(FrameLayout(activity).apply {
                        val size = (360 * resources.displayMetrics.density).roundToInt()
                        addView(collection, FrameLayout.LayoutParams(size, size))
                    })
                }
                await("initial rows") { settled() && row(0)?.width?.let { it > 0 } == true }
                scenario.onActivity {
                    val owned = requireNotNull(row(0))
                    assertTrue("A real attached document establishes owned input focus", owned.requestFocusFromTouch())
                    assertTrue(owned.hasFocus())
                    assertTrue("The row must fit inside the fixture's content viewport",
                        owned.height < collection.height - collection.paddingTop - collection.paddingBottom)
                    collection.scrollBy(0, owned.top + owned.height / 3)
                }
                await("partially clipped owned row") { settled() && row(0) != null }
                var beforeOffset = 0
                var beforeTop = 0
                var beforeHeight = 0
                var beforeWidth = 0
                var policy = 0
                scenario.onActivity {
                    val owned = requireNotNull(row(0))
                    assertTrue(owned.parent === collection && owned.isAttachedToWindow && owned.hasFocus())
                    assertTrue("The focused row must be partly above the native viewport", owned.top < 0 && owned.bottom > 0)
                    val visible = requireNotNull(nativeHomeBounds(owned))
                    assertTrue("The fixture must exercise actual clipping", visible.height() + 1f < owned.height)
                    beforeOffset = nativeHomeScrollPosition(collection)
                    beforeTop = owned.top
                    beforeHeight = owned.height
                    beforeWidth = owned.width
                    policy = collection.descendantFocusability
                    // Same keys, basenames and cover aspects: the new extension witnesses
                    // an actual adapter rebind without changing the row's geometry.
                    bind(items.mapIndexed { index, item -> item.copy(title = "Doc$index.doc", revision = 1) })
                    collection.requestLayout()
                }
                await("current rebound row") { settled() && row(0)?.tooltipText?.toString() == "Doc0.doc" }
                scenario.onActivity {
                    val owned = requireNotNull(row(0))
                    assertEquals("document:0", owned.tag)
                    assertTrue("Restoration must retain the same focused document", owned.hasFocus())
                    assertEquals(beforeWidth, owned.width)
                    assertEquals(beforeHeight, owned.height)
                    assertEquals("Rebinding must not reveal the clipped part of the owned row", beforeTop, owned.top)
                    assertEquals("Focus restoration must preserve the user's viewport", beforeOffset, nativeHomeScrollPosition(collection))
                    assertEquals(policy, collection.descendantFocusability)
                }
                var genuinePosition = -1
                var offsetBeforeGenuineFocus = 0
                scenario.onActivity {
                    val end = collection.height - collection.paddingBottom
                    val target = (0 until collection.childCount).map(collection::getChildAt).firstOrNull {
                        it.tag != "document:0" && it.top < end && it.bottom > end &&
                            it.height <= end - collection.paddingTop && it.isFocusable
                    }
                    val clipped = requireNotNull(target) { "A second attached row must need genuine focus reveal" }
                    genuinePosition = collection.getChildAdapterPosition(clipped)
                    assertTrue(genuinePosition > 0)
                    offsetBeforeGenuineFocus = nativeHomeScrollPosition(collection)
                    assertTrue("A different attached row must accept ordinary focus", clipped.requestFocus())
                }
                await("genuine focus reveal") { settled() && row(genuinePosition) != null }
                scenario.onActivity {
                    val focused = requireNotNull(row(genuinePosition))
                    assertTrue("Ordinary focus must reach the requested different row", focused.hasFocus())
                    assertTrue("Ordinary focus must still scroll its row into view",
                        nativeHomeScrollPosition(collection) > offsetBeforeGenuineFocus)
                    assertTrue(focused.top >= collection.paddingTop - 1)
                    assertTrue(focused.bottom <= collection.height - collection.paddingBottom + 1)
                    assertEquals(policy, collection.descendantFocusability)
                }
            } finally {
                scenario.onActivity { if (created) collection.release() }
            }
        }
    }

    @Test fun removingClippedFocusedRowRevealsTheFallbackFocus() {
        launchReaderTestActivity().use { scenario ->
            lateinit var collection: NativeHomeCollectionView
            val items = (0 until 24).map { NativeHomeItem("document:$it", "Doc$it.pdf", NativeHomeKind.COVER) }
            val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)
            val deadline = SystemClock.uptimeMillis() + 10_000
            fun bind(value: List<NativeHomeItem>) = collection.bind(value, true, { true }, colors, 0,
                { _, _ -> true }, {}, { false })
            fun await(phase: String, predicate: () -> Boolean) {
                var ready = false
                do {
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    scenario.onActivity { ready = predicate() }
                    if (!ready) SystemClock.sleep(16)
                } while (!ready && SystemClock.uptimeMillis() < deadline)
                assertTrue("The mounted viewport fixture must settle: $phase", ready)
            }
            try {
                scenario.onActivity { activity ->
                    collection = NativeHomeCollectionView(activity, true)
                    bind(items)
                    activity.setContentView(FrameLayout(activity).apply {
                        val size = (360 * resources.displayMetrics.density).roundToInt()
                        addView(collection, FrameLayout.LayoutParams(size, size))
                    })
                }
                await("initial rows") {
                    !collection.isLayoutRequested && collection.findViewHolderForAdapterPosition(0)?.itemView?.width?.let { it > 0 } == true
                }
                scenario.onActivity {
                    val row = requireNotNull(collection.findViewHolderForAdapterPosition(0)).itemView
                    assertTrue(row.requestFocusFromTouch())
                    collection.scrollBy(0, row.top + row.height / 3)
                }
                await("clipped row") {
                    collection.scrollState == RecyclerView.SCROLL_STATE_IDLE && !collection.isLayoutRequested
                }
                scenario.onActivity {
                    val row = requireNotNull(collection.findViewHolderForAdapterPosition(0)).itemView
                    assertTrue(row.hasFocus() && row.top < 0 && row.bottom > 0)
                    bind(items.drop(1))
                }
                await("fallback focus") {
                    collection.scrollState == RecyclerView.SCROLL_STATE_IDLE && !collection.isLayoutRequested &&
                        collection.focusedChild?.tag != null && collection.focusedChild?.tag != "document:0"
                }
                scenario.onActivity {
                    val fallback = requireNotNull(collection.focusedChild)
                    assertTrue("The replacement row must be focused", fallback.hasFocus())
                    assertTrue("Fallback focus must reveal the replacement row", fallback.top >= collection.paddingTop - 1)
                    assertTrue(fallback.bottom <= collection.height - collection.paddingBottom + 1)
                }
            } finally {
                scenario.onActivity { collection.release() }
            }
        }
    }

    @Test fun categoryHeaderIsFullSpanBeforeFirstBindingAndAcrossUnevenCovers() {
        launchReaderTestActivity().use { scenario ->
            lateinit var collection: NativeHomeCollectionView
            val state = NativeLibraryScrollState()
            scenario.onActivity { activity ->
                collection = NativeHomeCollectionView(activity, true)
                collection.bindLibrary(state)
                collection.bind(listOf(
                    NativeHomeItem("tall", "Tall.pdf", NativeHomeKind.COVER, aspect = .5f),
                    NativeHomeItem("wide", "Wide.pptx", NativeHomeKind.COVER, aspect = 2f),
                    NativeHomeItem("category", "Sheets", NativeHomeKind.HEADER),
                    NativeHomeItem("sheet", "Budget.xlsx", NativeHomeKind.COVER),
                ), true, { true }, NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                    Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE), 0, { _, _ -> true }, {}, { false })
                @Suppress("UNCHECKED_CAST")
                val adapter = requireNotNull(collection.adapter) as RecyclerView.Adapter<RecyclerView.ViewHolder>
                val unbound = adapter.createViewHolder(collection, adapter.getItemViewType(2)).itemView
                assertTrue("The layout manager needs full-span authority before it chooses a span",
                    (unbound.layoutParams as? StaggeredGridLayoutManager.LayoutParams)?.isFullSpan == true)
                activity.setContentView(collection)
            }
            val deadline = SystemClock.uptimeMillis() + 10_000
            var ready = false
            do {
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity {
                    ready = collection.findViewHolderForAdapterPosition(2)?.itemView?.width?.let { it > 0 } == true &&
                        !collection.isLayoutRequested
                }
                if (!ready) SystemClock.sleep(16)
            } while (!ready && SystemClock.uptimeMillis() < deadline)
            assertTrue("The real native collection must lay out its category header", ready)
            scenario.onActivity {
                val manager = collection.layoutManager as StaggeredGridLayoutManager
                assertTrue("Fixture needs multiple spans", manager.spanCount >= 2)
                val header = requireNotNull(collection.findViewHolderForAdapterPosition(2)).itemView
                val tall = requireNotNull(collection.findViewHolderForAdapterPosition(0)).itemView
                val wide = requireNotNull(collection.findViewHolderForAdapterPosition(1)).itemView
                val decoration = (6 * collection.resources.displayMetrics.density).roundToInt()
                assertEquals(collection.paddingLeft + decoration, header.left)
                assertEquals(collection.width - collection.paddingRight - decoration, header.right)
                assertTrue(header.top >= maxOf(tall.bottom, wide.bottom))
                assertTrue((header.layoutParams as StaggeredGridLayoutManager.LayoutParams).isFullSpan)
                collection.release()
            }
        }
    }

    @Test fun compactWideRecentsPairCardsWithoutNarrowingFeaturedOrStatusRows() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val base = instrumentation.targetContext
            val context = base.createConfigurationContext(android.content.res.Configuration(base.resources.configuration).apply {
                fontScale = 1f
            })
            val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)
            val items = listOf(
                NativeHomeItem("heading", "Recent documents", NativeHomeKind.HEADER),
                NativeHomeItem("featured", "Continue reading.md", NativeHomeKind.RECENT, featured = true),
                NativeHomeItem("pair-a", "A.md", NativeHomeKind.RECENT, subtitle = "12 KiB"),
                NativeHomeItem("pair-b", "Research notes on accessible document navigation.md", NativeHomeKind.RECENT, subtitle = "12 KiB"),
                NativeHomeItem("status", "Some files are unavailable", NativeHomeKind.MESSAGE, actionLabel = "Retry"),
                NativeHomeItem("tail-a", "C.md", NativeHomeKind.RECENT, subtitle = "12 KiB"),
                NativeHomeItem("tail-b", "Reading notes for the next research meeting.md", NativeHomeKind.RECENT, subtitle = "12 KiB"),
            )
            for (direction in listOf(android.view.View.LAYOUT_DIRECTION_LTR, android.view.View.LAYOUT_DIRECTION_RTL)) {
                val collection = NativeHomeCollectionView(context, false)
                try {
                    collection.layoutDirection = direction
                    collection.setCompactRecentRows(true)
                    collection.bind(items, true, { true }, colors, 0, { _, _ -> true }, {}, { false })
                    measureRecentCollection(collection, 800, 900)
                    val manager = collection.layoutManager as androidx.recyclerview.widget.GridLayoutManager
                    assertEquals("A short, wide collection must use the available second column", 2, manager.spanCount)
                    fun row(position: Int) = requireNotNull(collection.findViewHolderForAdapterPosition(position)).itemView
                    for (position in listOf(0, 1, 4)) {
                        val full = row(position)
                        assertEquals("Headings, featured reading and recovery keep the full row",
                            manager.spanCount, (full.layoutParams as androidx.recyclerview.widget.GridLayoutManager.LayoutParams).spanSize)
                        if (position == 1) {
                            assertTrue("Featured content leaves room for the common enclosure", full.left > collection.paddingLeft)
                            assertEquals(full.left - collection.paddingLeft,
                                collection.width - collection.paddingRight - full.right)
                        } else {
                            assertEquals(collection.paddingLeft, full.left)
                            assertEquals(collection.width - collection.paddingRight, full.right)
                        }
                    }
                    for ((start, end) in listOf(2 to 3, 5 to 6)) {
                        val first = row(start)
                        val second = row(end)
                        assertEquals("Paired cards start together", first.top, second.top)
                        assertEquals("Different caption heights must still form an even paired row", first.bottom, second.bottom)
                        assertEquals(first.width.toFloat(), second.width.toFloat(), 1f)
                        val physicalLeft = if (first.left < second.left) first else second
                        val physicalRight = if (first.left < second.left) second else first
                        assertTrue("Joined pairs leave an outer enclosure band", physicalLeft.left > collection.paddingLeft)
                        assertEquals(physicalLeft.left - collection.paddingLeft,
                            collection.width - collection.paddingRight - physicalRight.right)
                        assertTrue("Paired surfaces need a real internal gutter", physicalLeft.right < physicalRight.left)
                        assertEquals("Adapter order must follow the logical reading direction",
                            direction == android.view.View.LAYOUT_DIRECTION_RTL, first.left > second.left)
                        val leftInsets = android.graphics.Rect()
                        val rightInsets = android.graphics.Rect()
                        manager.calculateItemDecorationsForChild(physicalLeft, leftInsets)
                        manager.calculateItemDecorationsForChild(physicalRight, rightInsets)
                        assertTrue(leftInsets.left > 0)
                        assertEquals("Outer enclosure insets remain symmetric", leftInsets.left, rightInsets.right)
                        assertTrue(leftInsets.right > 0)
                        assertEquals("Both halves contribute equally to the gutter", leftInsets.right, rightInsets.left)
                        assertEquals("The final adapter item needs the same row decoration as its partner",
                            leftInsets.bottom, rightInsets.bottom)
                        assertTrue(leftInsets.bottom > 0)
                        assertEquals(manager.getDecoratedBottom(first), manager.getDecoratedBottom(second))
                    }
                    val shortTitle = requireNotNull(row(2).findViewWithTag<TextView>("document-title"))
                    val longTitle = requireNotNull(row(3).findViewWithTag<TextView>("document-title"))
                    assertTrue("The fixture must exercise unequal natural caption heights",
                        longTitle.layout.lineCount > shortTitle.layout.lineCount)
                    assertTrue(row(2).top >= row(1).bottom)
                    assertTrue(row(4).top >= maxOf(row(2).bottom, row(3).bottom))
                    assertTrue(row(5).top >= row(4).bottom)
                    assertEquals(items.map { it.key }, collection.committedItems.map { it.key })
                } finally {
                    collection.release()
                }
            }
        }
    }

    @Test fun recentDividerAndGroupOutlineUseForegroundPaletteOnRebind() {
        awaitReaderArtworkTexture()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val base = instrumentation.targetContext
            val context = base.createConfigurationContext(android.content.res.Configuration(base.resources.configuration).apply {
                densityDpi = 160
                fontScale = 1f
            })
            val ink = Color.rgb(164, 96, 52)
            val palette = nativeSystemControlPalette(context).copy(outline = ink, surfacePreset = null)
            val flat = NativeHomeColors(Color.WHITE, Color.GRAY, Color.BLUE, Color.BLACK, Color.BLACK,
                ink, Color.WHITE, field = Color.TRANSPARENT, basePalette = palette)
            val noisy = flat.copy(basePalette = palette.copy(surfacePreset = NativeGrainPreset(0f, .5f)))
            val items = nativeHomeItemsWithRecentGroups(listOf(
                NativeHomeItem("a", "A.pdf", NativeHomeKind.RECENT),
                NativeHomeItem("b", "B.pdf", NativeHomeKind.RECENT)))
            for (columns in 1..2) {
                val collection = NativeHomeCollectionView(context, false)
                try {
                    collection.setCompactRecentRows(true)
                    collection.setBackgroundColor(Color.MAGENTA)
                    fun inkRun(colors: NativeHomeColors): List<Int> {
                        collection.bind(items, true, { true }, colors, 0, { _, _ -> true }, {}, { false })
                        measureRecentCollection(collection, if (columns == 1) 360 else 800, 320)
                        assertEquals(columns, (collection.layoutManager as androidx.recyclerview.widget.GridLayoutManager).spanCount)
                        val row = requireNotNull(collection.findViewHolderForAdapterPosition(0)).itemView as ViewGroup
                        val bounds = android.graphics.Rect()
                        val y = if (columns == 1) {
                            val title = requireNotNull(row.findViewWithTag<View>("document-title"))
                            val column = title.parent as View
                            bounds.set(0, 0, column.width, column.height)
                            collection.offsetDescendantRectToMyCoords(column, bounds)
                            row.bottom - 1
                        } else {
                            collection.getDecoratedBoundsWithMargins(row, bounds)
                            assertTrue(bounds.top < row.top)
                            bounds.top
                        }
                        val x = bounds.centerX() - 32
                        assertTrue(x >= bounds.left && x + 64 <= bounds.right)
                        val strip = Bitmap.createBitmap(64, 1, Bitmap.Config.ARGB_8888)
                        try {
                            val canvas = Canvas(strip)
                            canvas.translate(-x.toFloat(), -y.toFloat())
                            collection.draw(canvas)
                            return List(64) { strip.getPixel(it, 0) }
                        } finally { strip.recycle() }
                    }
                    val before = inkRun(flat)
                    assertEquals("Original opaque ink in the mounted strip", setOf(ink), before.toSet())
                    val textured = inkRun(noisy)
                    assertTrue("Grain reaches the ink on the $columns-column route", textured.distinct().size > 1)
                    assertEquals(before, inkRun(flat))
                } finally { collection.release() }
            }
        }
    }

    @Test fun recentDividerAndOutlineRetainNativeAlphaAndBacking() {
        awaitReaderArtworkTexture()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val owner = View(instrumentation.targetContext)
            val grain = AllDocHomeGroupGrain()
            val palette = nativeSystemControlPalette(owner.context)
            val ink = Color.argb(153, 170, 92, 54)
            val fill = Paint().apply { color = ink }
            val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 2.5f
                color = ink
            }
            val bounds = RectF(8.25f, 7.5f, 91.75f, 83.5f)
            val width = 100
            val height = 96
            fun raster(backing: Int, nativeReference: Boolean): IntArray {
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                try {
                    bitmap.eraseColor(backing)
                    val canvas = Canvas(bitmap)
                    if (nativeReference) {
                        canvas.drawRect(20f, 91f, 80f, 92f, fill)
                        canvas.drawRoundRect(bounds, 12f, 12f, stroke)
                    } else {
                        grain.drawDivider(canvas, owner, 20f, 91f, 80f, 92f, fill)
                        grain.drawOutline(canvas, owner, bounds, 12f, stroke)
                    }
                    return IntArray(width * height).also { bitmap.getPixels(it, 0, width, 0, 0, width, height) }
                } finally { bitmap.recycle() }
            }
            val reference = raster(Color.TRANSPARENT, true)
            assertTrue("Fractional native corner coverage", reference.any { Color.alpha(it) in 1 until Color.alpha(ink) })
            val texturedPalette = palette.copy(surfacePreset = NativeGrainPreset(0f, .5f))
            grain.bind(texturedPalette)
            val source = raster(Color.TRANSPARENT, false)
            for (backing in listOf(Color.TRANSPARENT, Color.MAGENTA)) {
                val original = raster(backing, true)
                grain.bind(texturedPalette)
                val textured = raster(backing, false)
                for (i in reference.indices) {
                    if (Color.alpha(reference[i]) == 0) assertEquals("Outside ink at pixel $i", backing, textured[i])
                    if (backing == Color.TRANSPARENT) assertEquals("Stroke or divider alpha at pixel $i",
                        Color.alpha(reference[i]), Color.alpha(textured[i]))
                    else {
                        val expected = ColorUtils.compositeColors(source[i], backing)
                        // Allow integer rounding when premultiplied source pixels round-trip through getPixels.
                        assertTrue("Source over backing at pixel $i",
                            kotlin.math.abs(Color.red(expected) - Color.red(textured[i])) <= 2 &&
                                kotlin.math.abs(Color.green(expected) - Color.green(textured[i])) <= 2 &&
                                kotlin.math.abs(Color.blue(expected) - Color.blue(textured[i])) <= 2)
                    }
                }
                for (indices in listOf((20 until 80).map { 91 * width + it },
                    (25 until 75).map { 8 * width + it }, (25 until 75).map { 83 * width + it },
                    (24 until 67).map { it * width + 8 }, (24 until 67).map { it * width + 91 })) {
                    assertEquals(1, indices.map { original[it] }.distinct().size)
                    assertTrue(indices.map { textured[it] }.distinct().size > 1)
                }
                grain.bind(palette.copy(surfacePreset = null))
                assertArrayEquals(original, raster(backing, false))
            }
        }
    }

    @Test fun joinedDocumentPerimetersRemainVisibleAfterRowsDraw() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val base = instrumentation.targetContext
            val context = base.createConfigurationContext(android.content.res.Configuration(base.resources.configuration).apply {
                fontScale = 1f
            })
            // Distinct background/fill make an absent enclosure or a bridged group break observable.
            val outside = Color.MAGENTA
            val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.WHITE, Color.GRAY, Color.WHITE, field = Color.WHITE)
            data class Case(val name: String, val items: List<NativeHomeItem>,
                val groups: List<IntRange>, val breaks: List<Int>)
            val cases = listOf(
                // The only document is also the final adapter item. A row drawn over its bottom
                // border must fail this witness; a following row's spacing cannot rescue it.
                Case("sole featured", listOf(
                    NativeHomeItem("continue", "Continue reading.md", NativeHomeKind.RECENT, featured = true),
                ), listOf(0..0), emptyList()),
                Case("paired Recents", listOf(
                    NativeHomeItem("a", "A.md", NativeHomeKind.RECENT),
                    NativeHomeItem("b", "Research notes on accessible document navigation.md", NativeHomeKind.RECENT),
                    NativeHomeItem("break", "More documents", NativeHomeKind.HEADER),
                    NativeHomeItem("c", "C.md", NativeHomeKind.RECENT),
                    NativeHomeItem("d", "D.md", NativeHomeKind.RECENT),
                ), listOf(0..1, 3..4), listOf(2)),
                // Joined enclosures belong to the non-grid Recents route. Library's
                // staggered cover grid deliberately has no group enclosure/top inset.
                // Keep a final one-card group so another row cannot hide its bottom edge.
                Case("paired Recents with trailing singleton", listOf(
                    NativeHomeItem("a", "A.pdf", NativeHomeKind.RECENT),
                    NativeHomeItem("b", "B.pdf", NativeHomeKind.RECENT),
                    NativeHomeItem("break", "Presentations", NativeHomeKind.HEADER),
                    NativeHomeItem("c", "C.pptx", NativeHomeKind.RECENT),
                ), listOf(0..1, 3..3), listOf(2)),
            )
            for (case in cases) for (direction in listOf(android.view.View.LAYOUT_DIRECTION_LTR,
                android.view.View.LAYOUT_DIRECTION_RTL)) {
                val collection = NativeHomeCollectionView(context, false)
                try {
                    collection.layoutDirection = direction
                    collection.setBackgroundColor(outside)
                    collection.setCompactRecentRows(true)
                    collection.bind(case.items, true, { true }, colors, 0, { _, _ -> true }, {}, { false })
                    measureRecentCollection(collection, 800, 1100)
                    val manager = requireNotNull(collection.layoutManager)
                    assertEquals("The perimeter witness must use the supported paired Recents route", 2,
                        (manager as androidx.recyclerview.widget.GridLayoutManager).spanCount)
                    fun row(position: Int) = requireNotNull(collection.findViewHolderForAdapterPosition(position)) {
                        "${case.name}: every tested row must actually be laid out"
                    }.itemView
                    val image = android.graphics.Bitmap.createBitmap(collection.width, collection.height,
                        android.graphics.Bitmap.Config.ARGB_8888)
                    try {
                        // Draw the real recycler INCLUDING children, not the decoration in isolation.
                        collection.draw(android.graphics.Canvas(image))
                        for (positions in case.groups) {
                            val bounds = android.graphics.Rect()
                            positions.forEach { position ->
                                val decorated = android.graphics.Rect()
                                collection.getDecoratedBoundsWithMargins(row(position), decorated)
                                if (bounds.isEmpty) bounds.set(decorated) else bounds.union(decorated)
                            }
                            val top = positions.minOf { row(it).top }
                            val bottom = positions.maxOf { row(it).bottom }
                            assertTrue("${case.name}: top enclosure remains outside the painted child", bounds.top < top)
                            assertTrue("${case.name}: bottom enclosure remains outside the painted child", bottom < bounds.bottom)
                            assertTrue(bounds.top >= collection.paddingTop)
                            assertTrue(bounds.bottom < collection.height - collection.paddingBottom)
                            val left = collection.paddingLeft
                            val right = collection.width - collection.paddingRight
                            // Both white fill and magenta outside have fully red/blue channels.
                            // Only the black outline lowers those channels, including an antialiased
                            // edge straddling fill/outside on a low-density screen.
                            fun hasOutline(x: Int, ys: IntRange) = ys.any { y ->
                                val color = image.getPixel(x, y)
                                Color.alpha(color) == 255 &&
                                    Color.red(color) < Color.red(colors.field) && Color.blue(color) < Color.blue(colors.field)
                            }
                            for (fraction in listOf(1, 2, 3)) {
                                val x = left + (right - left) * fraction / 4
                                assertTrue("${case.name}: top perimeter survives child drawing",
                                    hasOutline(x, bounds.top until top))
                                assertTrue("${case.name}: bottom perimeter survives child drawing",
                                    hasOutline(x, bottom until bounds.bottom))
                            }
                            assertEquals("${case.name}: outer corner is rounded, not a rectangular child fill",
                                outside, image.getPixel(left, bounds.top))
                            positions.forEach { position ->
                                val child = row(position)
                                assertTrue(child.left > left && child.right < right)
                                val title = requireNotNull(child.findViewWithTag<TextView>("document-title"))
                                val titleBounds = android.graphics.Rect(0, 0, title.width, title.height)
                                (child as ViewGroup).offsetDescendantRectToMyCoords(title, titleBounds)
                                assertTrue("${case.name}: caption fits its independently bound row",
                                    titleBounds.left >= 0 && titleBounds.right <= child.width &&
                                        titleBounds.top >= 0 && titleBounds.bottom <= child.height)
                                assertEquals(0, title.layout.getEllipsisCount(title.layout.lineCount - 1))
                            }
                        }
                        for (position in case.breaks) {
                            val separator = row(position)
                            assertEquals("${case.name}: enclosure must stop across a heading break", outside,
                                image.getPixel(collection.paddingLeft, separator.top + separator.height / 2))
                        }
                        // These witnesses are ABOVE the child rows: only the real group
                        // decoration can paint them, so row rebinding cannot hide stale group colors.
                        val witnesses = case.groups.map { positions ->
                            val bounds = android.graphics.Rect()
                            positions.forEach { position ->
                                val decorated = android.graphics.Rect()
                                collection.getDecoratedBoundsWithMargins(row(position), decorated)
                                if (bounds.isEmpty) bounds.set(decorated) else bounds.union(decorated)
                            }
                            val childTop = positions.minOf { row(it).top }
                            val x = collection.width / 2
                            val fillY = (bounds.top + childTop) / 2
                            assertTrue(fillY < childTop)
                            assertEquals("${case.name}: initial decoration-only fill", Color.WHITE, image.getPixel(x, fillY))
                            Triple(x, fillY, bounds.top until childTop)
                        }
                        val recolored = colors.copy(field = Color.CYAN,
                            basePalette = NativeControlStyle(colors).palette.copy(outline = Color.RED))
                        val foreground = collection.foreground
                        val adapter = collection.adapter
                        collection.bind(case.items, true, { true }, recolored, 0, { _, _ -> true }, {}, { false })
                        measureRecentCollection(collection, 800, 1100)
                        assertSame("Palette rebinding retains collection foreground", foreground, collection.foreground)
                        assertSame("Palette rebinding retains rows adapter", adapter, collection.adapter)
                        collection.draw(android.graphics.Canvas(image))
                        for ((x, fillY, outlineYs) in witnesses) {
                            assertEquals("${case.name}: group fill updates independently of focus rim", Color.CYAN,
                                image.getPixel(x, fillY))
                            assertTrue("${case.name}: group outline updates independently of focus rim", outlineYs.any { y ->
                                val pixel = image.getPixel(x, y)
                                Color.red(pixel) > Color.green(pixel) && Color.red(pixel) > Color.blue(pixel)
                            })
                        }
                    } finally {
                        image.recycle()
                    }
                } finally {
                    collection.release()
                }
            }
        }
    }

    @Test fun libraryGroupEnclosureFollowsVerticalViewportPadding() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val base = instrumentation.targetContext
            val context = base.createConfigurationContext(android.content.res.Configuration(base.resources.configuration).apply {
                fontScale = 1f
            })
            val density = context.resources.displayMetrics.density
            fun dp(value: Int) = (value * density).roundToInt()
            val outside = Color.MAGENTA
            val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.WHITE, Color.GRAY, Color.WHITE, field = Color.WHITE)
            for ((clipsPadding, itemCount) in listOf(false to 24, true to 24, false to 1)) {
                val collection = NativeHomeCollectionView(context, true)
                try {
                    assertFalse("Library normally lets rows draw into padding", collection.clipToPadding)
                    collection.clipToPadding = clipsPadding
                    collection.setCompactLibraryRows(true)
                    collection.setPadding(dp(16), dp(32), dp(16), dp(32))
                    collection.setBackgroundColor(outside)
                    val items = List(itemCount) { NativeHomeItem("doc:$it", "Document $it.pdf", NativeHomeKind.COVER) }
                    collection.bind(items, true, { false }, colors, 0, { _, _ -> false }, {}, { false })
                    measureRecentCollection(collection, 360, 264)
                    val continues = itemCount > 1
                    if (continues) {
                        collection.scrollBy(0, dp(480))
                        val positions = (0 until collection.childCount).map {
                            collection.getChildAdapterPosition(collection.getChildAt(it))
                        }
                        assertTrue("The viewport must lie inside a group that continues in both directions",
                            positions.isNotEmpty() && positions.all { it in 1 until items.lastIndex })
                    } else {
                        val first = requireNotNull(collection.findViewHolderForAdapterPosition(0)).itemView
                        val bounds = android.graphics.Rect()
                        collection.getDecoratedBoundsWithMargins(first, bounds)
                        assertTrue("The complete group must fit between the sampled padding strips",
                            bounds.top >= collection.paddingTop && bounds.bottom <= collection.height - collection.paddingBottom)
                    }

                    val left = collection.paddingLeft
                    val right = collection.width - collection.paddingRight
                    val image = android.graphics.Bitmap.createBitmap(collection.width, collection.height,
                        android.graphics.Bitmap.Config.ARGB_8888)
                    try {
                        collection.draw(android.graphics.Canvas(image))
                        val fillX = left + dp(4)
                        fun hasOutline(y: Int) = (left until left + dp(2).coerceAtLeast(1)).any { x ->
                            val pixel = image.getPixel(x, y)
                            // The translucent outline darkens both white fill and magenta background.
                            Color.red(pixel) < 255 && Color.blue(pixel) < 255
                        }
                        for (y in listOf(collection.paddingTop / 2, collection.height - collection.paddingBottom / 2)) {
                            assertEquals("Horizontal padding stays outside the enclosure", outside, image.getPixel(left - 1, y))
                            assertEquals("Horizontal padding stays outside the enclosure", outside, image.getPixel(right, y))
                            if (continues && !clipsPadding) {
                                assertEquals("The enclosure fill continues into the vertical padding at y=$y",
                                    colors.field, image.getPixel(fillX, y))
                                assertTrue("The enclosure side continues into the vertical padding at y=$y", hasOutline(y))
                            } else {
                                assertEquals("Clipped or completed groups leave the vertical strip clear at y=$y",
                                    outside, image.getPixel(fillX, y))
                                assertFalse("Clipped or completed groups leave no outline in the vertical strip at y=$y", hasOutline(y))
                            }
                        }
                        if (continues) {
                            val centerY = collection.height / 2
                            assertEquals(colors.field, image.getPixel(fillX, centerY))
                            assertTrue("The side enclosure draws inside the padded viewport", hasOutline(centerY))
                        }
                    } finally {
                        image.recycle()
                    }
                } finally {
                    collection.release()
                }
            }
        }
    }

    @Test fun recentColumnReflowRetainsLeadingAnchorFocusAndCommittedActivation() {
        launchReaderTestActivity().use { scenario ->
            lateinit var collection: NativeHomeCollectionView
            lateinit var outside: android.widget.Button
            lateinit var manager: androidx.recyclerview.widget.GridLayoutManager
            lateinit var adapter: RecyclerView.Adapter<*>
            var created = false
            val state = NativeRecentScrollState()
            val items = listOf(
                NativeHomeItem("heading", "Recent documents", NativeHomeKind.HEADER),
                NativeHomeItem("featured", "Continue.md", NativeHomeKind.RECENT, featured = true),
            ) + List(32) { NativeHomeItem("recent:$it", "Document $it.md", NativeHomeKind.RECENT, removable = true) }
            val focusedPosition = 11 // This ordinary document becomes the second cell of its pair.
            val focusedKey = items[focusedPosition].key
            val actions = mutableListOf<Pair<NativeHomeItem, Int>>()
            val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)
            fun bind(value: List<NativeHomeItem>) = collection.bind(value, true, { true }, colors, 0,
                { item, action -> actions.add(item to action); true }, {}, { false })
            fun row(key: String) = (0 until collection.childCount).map(collection::getChildAt).singleOrNull { it.tag == key }
            fun settled() = !collection.isComputingLayout && !collection.isLayoutRequested &&
                collection.scrollState == RecyclerView.SCROLL_STATE_IDLE &&
                state.layoutInfo.viewportSize.width == collection.width &&
                state.layoutInfo.viewportSize.height == collection.height
            fun await(phase: String, predicate: () -> Boolean) {
                val deadline = SystemClock.uptimeMillis() + 10_000
                var ready = false
                do {
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    scenario.onActivity { ready = predicate() }
                    if (!ready) SystemClock.sleep(16)
                } while (!ready && SystemClock.uptimeMillis() < deadline)
                assertTrue("The mounted Recents reflow must settle: $phase", ready)
            }
            fun leadingAnchor(): Pair<String, Int> {
                val first = requireNotNull(state.layoutInfo.visibleItemsInfo.firstOrNull())
                return first.key.toString() to first.offset
            }
            try {
                scenario.onActivity { activity ->
                    val context = activity.createConfigurationContext(android.content.res.Configuration(activity.resources.configuration).apply {
                        fontScale = 1f
                    })
                    collection = NativeHomeCollectionView(context, false)
                    created = true
                    collection.setCompactRecentRows(true)
                    collection.bindRecent(state)
                    bind(items)
                    manager = collection.layoutManager as androidx.recyclerview.widget.GridLayoutManager
                    adapter = requireNotNull(collection.adapter)
                    outside = android.widget.Button(activity).apply { text = "Outside collection" }
                    activity.setContentView(LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(outside, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                        val density = resources.displayMetrics.density
                        addView(collection, LinearLayout.LayoutParams((400 * density).roundToInt(), (320 * density).roundToInt()))
                    })
                    state.requestScrollToItem(focusedPosition)
                }
                await("initial owned document") { settled() && row(focusedKey) != null && manager.spanCount == 1 }
                scenario.onActivity {
                    assertTrue(requireNotNull(row(focusedKey)).requestFocusFromTouch())
                    state.requestScrollToItem(focusedPosition, (12 * collection.resources.displayMetrics.density).roundToInt())
                }
                await("partly clipped leading document") { settled() && row(focusedKey)?.hasFocus() == true &&
                    state.layoutInfo.visibleItemsInfo.firstOrNull()?.let { it.key == focusedKey && it.offset < 0 } == true }
                for (widthDp in listOf(800, 400)) {
                    lateinit var beforeAnchor: Pair<String, Int>
                    scenario.onActivity {
                        beforeAnchor = leadingAnchor()
                        collection.layoutParams = collection.layoutParams.apply {
                            width = (widthDp * collection.resources.displayMetrics.density).roundToInt()
                        }
                    }
                    await("${widthDp}dp reflow") {
                        settled() && manager.spanCount == (if (widthDp == 800) 2 else 1) &&
                            row(beforeAnchor.first) != null && row(focusedKey)?.hasFocus() == true
                    }
                    scenario.onActivity {
                        assertSame(manager, collection.layoutManager)
                        assertSame(adapter, collection.adapter)
                        assertEquals(items.map { it.key }, collection.committedItems.map { it.key })
                        val retained = requireNotNull(state.layoutInfo.visibleItemsInfo.singleOrNull { it.key == beforeAnchor.first })
                        assertEquals("Preserve the current leading document's viewport offset", beforeAnchor.second, retained.offset)
                        val focused = requireNotNull(row(focusedKey))
                        assertTrue("Keyboard ownership remains on the same document", focused.hasFocus())
                        assertEquals("The joined surface must not merge individual row focus ownership", 1,
                            (0 until collection.childCount).count { collection.getChildAt(it).hasFocus() })
                        val title = requireNotNull(focused.findViewWithTag<TextView>("document-title"))
                        val caption = android.graphics.Rect(0, 0, title.width, title.height)
                        (focused as ViewGroup).offsetDescendantRectToMyCoords(title, caption)
                        assertTrue("Reused rows fit their caption after either span transition",
                            caption.left >= 0 && caption.right <= focused.width &&
                                caption.top >= 0 && caption.bottom <= focused.height)
                        assertTrue("The focused document remains within the collection's vertical viewport",
                            focused.bottom > collection.paddingTop && focused.top < collection.height - collection.paddingBottom)
                        if (widthDp == 800) assertEquals(1,
                            (focused.layoutParams as androidx.recyclerview.widget.GridLayoutManager.LayoutParams).spanIndex)
                        assertTrue("Measurement and focus restoration must not activate a document", actions.isEmpty())
                    }
                }
                val replacement = items.mapIndexed { index, item ->
                    if (index == focusedPosition) item.copy(title = "Updated reading notes.md", revision = 7) else item
                }
                scenario.onActivity {
                    bind(replacement)
                }
                await("committed replacement with admitted input") { settled() && collection.hasWindowFocus() &&
                    collection.isPointerInputAdmitted && collection.committedItems[focusedPosition].revision == 7L &&
                    row(focusedKey)?.tooltipText?.toString() == "Updated reading notes.md" }
                scenario.onActivity {
                    assertTrue(actions.isEmpty())
                    val current = requireNotNull(row(focusedKey))
                    current.performClick()
                    assertEquals(1, actions.size)
                    assertEquals(focusedKey, actions.single().first.key)
                    assertEquals(7L, actions.single().first.revision)
                    assertEquals(NativeHomeCollectionView.OPEN, actions.single().second)
                    assertTrue(outside.requestFocusFromTouch())
                    collection.layoutParams = collection.layoutParams.apply {
                        width = (800 * collection.resources.displayMetrics.density).roundToInt()
                    }
                }
                await("external focus during reflow") { settled() && manager.spanCount == 2 }
                scenario.onActivity {
                    assertTrue("Reflow cannot take keyboard ownership from another control", outside.hasFocus())
                    assertFalse(collection.hasFocus())
                    assertEquals(1, actions.size)
                    assertSame(manager, collection.layoutManager)
                    assertSame(adapter, collection.adapter)
                }
            } finally {
                scenario.onActivity { if (created) collection.release() }
            }
        }
    }

    @Test fun recentPairingUsesRealFontMetricsAndLeavesTallLayoutsSingleColumn() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val base = instrumentation.targetContext
            val originalScale = base.resources.configuration.fontScale
            for (fontScale in listOf(1f, 2f)) {
                val context = base.createConfigurationContext(android.content.res.Configuration(base.resources.configuration).apply {
                    this.fontScale = fontScale
                })
                val reference = smallthingz.ui.components.NativeText(context, nativeSystemControlPalette(context),
                    smallthingz.ui.components.NativeTextStyle(16f, 24f))
                for (direction in listOf(android.view.View.LAYOUT_DIRECTION_LTR, android.view.View.LAYOUT_DIRECTION_RTL)) {
                    val collection = NativeHomeCollectionView(context, false)
                    try {
                        collection.layoutDirection = direction
                        collection.bind(List(4) { NativeHomeItem("scaled:$it", "Reading notes.md", NativeHomeKind.RECENT, subtitle = "12 KiB") },
                            true, { true }, NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE), 0, { _, _ -> true }, {}, { false })
                        val manager = collection.layoutManager as androidx.recyclerview.widget.GridLayoutManager
                        measureRecentCollection(collection, 800, 700)
                        assertEquals("Wide layouts keep the document-first list unless short mode is active", 1, manager.spanCount)
                        collection.setCompactRecentRows(true)
                        measureRecentCollection(collection, 800, 360)
                        assertSame(manager, collection.layoutManager)
                        assertEquals("Large native typography must receive a readable full-width row",
                            if (fontScale == 1f) 2 else 1, manager.spanCount)
                        val row = requireNotNull(collection.findViewHolderForAdapterPosition(0)).itemView
                        val title = requireNotNull(row.findViewWithTag<TextView>("document-title"))
                        assertEquals("Pairing cannot shrink shared native typography", reference.textSize, title.textSize, .001f)
                        assertEquals("Reading notes.md", title.text.toString())
                        val layout = requireNotNull(title.layout)
                        assertEquals(0, layout.getEllipsisCount(layout.lineCount - 1))
                        assertEquals(title.text.length, layout.getLineVisibleEnd(layout.lineCount - 1))
                        val bounds = android.graphics.Rect(0, 0, title.width, title.height)
                        (row as ViewGroup).offsetDescendantRectToMyCoords(title, bounds)
                        assertTrue(bounds.left >= 0 && bounds.right <= row.width)
                        assertTrue(bounds.top >= 0 && bounds.bottom <= row.height)
                        collection.setCompactRecentRows(false)
                        measureRecentCollection(collection, 800, 700)
                        assertSame(manager, collection.layoutManager)
                        assertEquals(1, manager.spanCount)
                    } finally {
                        collection.release()
                    }
                }
            }
            assertEquals("The fixture never changes the application's font configuration",
                originalScale, base.resources.configuration.fontScale, 0f)
        }
    }

    @Test fun folderRowsUseCompactIconsAndRestoreDocumentGeometryOnReuse() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val base = instrumentation.targetContext
            val originalScale = base.resources.configuration.fontScale
            val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)
            for (scale in listOf(1f, 2f)) {
                val context = base.createConfigurationContext(android.content.res.Configuration(base.resources.configuration).apply {
                    fontScale = scale
                })
                val collection = NativeHomeCollectionView(context, false)
                try {
                    val items = listOf(
                        NativeHomeItem("folder", "Books.pdf", NativeHomeKind.RECENT,
                            subtitle = "864 indexed documents", folder = true),
                        NativeHomeItem("document", "Report.pdf", NativeHomeKind.RECENT, subtitle = "12 KiB"),
                        NativeHomeItem("long-folder", "Research and reference documents", NativeHomeKind.RECENT,
                            subtitle = "content://owned-folders/document/a-long-opaque-location-identifier", folder = true),
                        NativeHomeItem("simple-folder", "Download", NativeHomeKind.RECENT, folder = true),
                    )
                    collection.bind(items, true, { true }, colors, 0, { _, _ -> true }, {}, { false })
                    @Suppress("UNCHECKED_CAST")
                    val adapter = requireNotNull(collection.adapter) as RecyclerView.Adapter<RecyclerView.ViewHolder>
                    val holder = adapter.createViewHolder(collection, adapter.getItemViewType(0))
                    val row = holder.itemView as ViewGroup
                    fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()
                    fun bind(index: Int, compact: Boolean = false, widthDp: Int = 280) {
                        collection.setCompactRecentRows(compact)
                        adapter.bindViewHolder(holder, index)
                        row.measure(android.view.View.MeasureSpec.makeMeasureSpec(dp(widthDp), android.view.View.MeasureSpec.EXACTLY),
                            android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED))
                        row.layout(0, 0, row.measuredWidth, row.measuredHeight)
                    }
                    fun cover() = requireNotNull(row.findViewWithTag<android.view.View>("document-cover"))
                    fun assertTextFits() {
                        val texts = listOf("document-title", "document-subtitle").map {
                            requireNotNull(row.findViewWithTag<TextView>(it))
                        }
                        for (text in texts) {
                            val bounds = android.graphics.Rect(0, 0, text.width, text.height)
                            row.offsetDescendantRectToMyCoords(text, bounds)
                            assertTrue("Folder text remains inside its naturally measured row", bounds.left >= 0 && bounds.right <= row.width &&
                                bounds.top >= 0 && bounds.bottom <= row.height)
                            val layout = requireNotNull(text.layout)
                            for (line in 0 until layout.lineCount) {
                                assertTrue(layout.getLineRight(line) <= text.width - text.compoundPaddingLeft - text.compoundPaddingRight + 1f)
                            }
                        }
                    }
                    bind(1)
                    val documentHeight = row.height
                    assertEquals(dp(72), cover().width)
                    assertEquals(dp(96), cover().height)
                    bind(0)
                    assertEquals("A folder gets a square icon, not a page-shaped cover", cover().width, cover().height)
                    assertEquals(dp(48), cover().width)
                    assertEquals(dp(64), row.minimumHeight)
                    assertEquals(dp(8), row.paddingTop)
                    assertEquals(row.paddingTop, row.paddingBottom)
                    assertTrue(row.height >= row.minimumHeight)
                    if (scale == 1f) assertTrue("The ordinary folder row should be shorter than the document preview row", row.height < documentHeight)
                    assertEquals("Books.pdf, Folder", row.contentDescription.toString())
                    assertEquals("864 indexed documents", row.findViewWithTag<TextView>("document-subtitle").text.toString())
                    assertTextFits()
                    bind(1)
                    assertEquals("Rebinding the same holder restores the document preview width", dp(72), cover().width)
                    assertEquals(dp(96), cover().height)
                    assertEquals(documentHeight, row.height)
                    bind(1, compact = true)
                    assertEquals(dp(60), cover().width)
                    assertEquals(dp(80), cover().height)
                    bind(0, compact = true)
                    assertEquals(dp(48), cover().width)
                    assertEquals(dp(48), cover().height)
                    bind(2, widthDp = 220)
                    assertTrue("Long location metadata grows the row instead of clipping it to the icon", row.height > dp(72))
                    assertTextFits()
                    val metadata = row.findViewWithTag<TextView>("document-subtitle")
                    assertEquals(0, metadata.layout.getEllipsisCount(metadata.layout.lineCount - 1))
                    assertEquals(metadata.text.length, metadata.layout.getLineVisibleEnd(metadata.layout.lineCount - 1))
                    assertEquals(items[2].title, row.tooltipText.toString())
                    bind(3)
                    if (scale == 1f) assertEquals(maxOf(dp(64), dp(48) + 2 * dp(8)), row.height)
                    assertEquals("Download, Folder", row.contentDescription.toString())
                } finally { collection.release() }
            }
            assertEquals("The fixture does not change the application's font scale", originalScale,
                base.resources.configuration.fontScale, 0f)
        }
    }

    private fun measureRecentCollection(collection: NativeHomeCollectionView, widthDp: Int, heightDp: Int) {
        val density = collection.resources.displayMetrics.density
        val width = (widthDp * density).roundToInt()
        val height = (heightDp * density).roundToInt()
        repeat(2) {
            collection.measure(android.view.View.MeasureSpec.makeMeasureSpec(width, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(height, android.view.View.MeasureSpec.EXACTLY))
            collection.layout(0, 0, width, height)
        }
    }
}
