package app.smallthingz.alldoc.clienttest

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.api.AllDocClient
import app.smallthingz.alldoc.api.IAllDocCallback
import app.smallthingz.alldoc.api.IAllDocService
import app.smallthingz.alldoc.api.IAllDocSession
import app.smallthingz.alldoc.sources.OwnedHeadlessGuard
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TestName
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.zip.ZipInputStream

@RunWith(AndroidJUnit4::class)
class DocumentApiTest {
    @get:Rule val ownedMethod = TestName()
    private var setupAdmitted = false
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val connections = ArrayList<ServiceConnection>()
    private val sessions = ArrayList<IAllDocSession>()
    private lateinit var service: IAllDocService

    private fun bind(component: ComponentName): IBinder {
        val ready = CountDownLatch(1)
        var binder: IBinder? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, value: IBinder) { binder = value; ready.countDown() }
            override fun onServiceDisconnected(name: ComponentName) { }
        }
        check(context.bindService(Intent().setComponent(component), connection, Context.BIND_AUTO_CREATE))
        connections += connection
        check(ready.await(10, TimeUnit.SECONDS))
        return checkNotNull(binder)
    }
    @Before fun connect() {
        OwnedHeadlessGuard.admitIfRequested("app.smallthingz.alldoc.clienttest.DocumentApiTest#" + ownedMethod.methodName)
        setupAdmitted = true
        service = IAllDocService.Stub.asInterface(bind(ComponentName(AllDocClient.PACKAGE, AllDocClient.SERVICE)))
        assertEquals(AllDocClient.VERSION, service.version())
        assertNotEquals(context.applicationInfo.uid, context.packageManager.getApplicationInfo(AllDocClient.PACKAGE, 0).uid)
    }
    @After fun cleanup() {
        if (!setupAdmitted) return
        sessions.forEach { runCatching { it.close() } }
        connections.forEach { context.unbindService(it) }
        File(context.cacheDir, "api-fixture.html").delete()
        File(context.cacheDir, "api-fixture.md").delete()
    }
    private fun open(text: String = "Hello AllDoc\nA second line\n", offset: Long = 0, markdown: Boolean = false): IAllDocSession {
        val source = File(context.cacheDir, if (markdown) "api-fixture.md" else "api-fixture.html").apply {
            writeText(if (markdown) text else "<html><body><pre>" + text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;") + "</pre></body></html>")
        }
        val ready = CountDownLatch(1)
        var state = Bundle()
        val callback = object : IAllDocCallback.Stub() {
            override fun onState(value: Bundle) { state = value; ready.countDown() }
        }
        val session = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY).use {
            if (offset != 0L) Os.lseek(it.fileDescriptor, offset, OsConstants.SEEK_SET)
            service.open(it, source.name, if (markdown) "text/markdown" else "text/html", "", callback)
        }
        sessions += session
        assertTrue("Document did not open", ready.await(20, TimeUnit.SECONDS))
        assertEquals(state.getString("error"), "ready", state.getString("state"))
        return session
    }
    private fun read(session: IAllDocSession, id: Long, format: String): ByteArray =
        ParcelFileDescriptor.AutoCloseInputStream(session.read(id, format, 0, 480, "original", "keep")).use { it.readBytes() }

    @Test fun textHierarchyAndImageAcrossUid() {
        val content = "a".repeat(8191) + "😀".repeat(5000) + "b" + "😀".repeat(5000) + " café, क्षि, 🇦🇺"
        val document = open(content)
        assertArrayEquals(content.toByteArray(Charsets.UTF_8), read(document, 1, "text"))
        val json = String(read(document, 2, "json"), Charsets.UTF_8)
        assertTrue("JSON must split a supplementary scalar at a writer boundary",
            (8192 until json.length step 8192).any { json[it - 1].isHighSurrogate() && json[it].isLowSurrogate() })
        assertEquals(content, JSONObject(json).getJSONArray("sections").getJSONObject(0)
            .getJSONArray("blocks").getJSONObject(0).getString("text"))
        val image = read(document, 3, "png")
        val bitmap = BitmapFactory.decodeByteArray(image, 0, image.size)
        assertNotNull(bitmap)
        assertEquals(480, bitmap.width)
        bitmap.recycle()
    }

    @Test fun markdownHasOneContinuousLogicalPageAcrossUid() {
        val document = open("# Document title\n\n**Readable** Markdown body.", markdown = true)
        assertEquals(1, document.status().getInt("pageCount"))
        assertTrue(document.status().getBoolean("continuous"))
        assertTrue(String(read(document, 1, "text"), Charsets.UTF_8).contains("Readable Markdown body."))
        val image = read(document, 2, "png")
        val bitmap = checkNotNull(BitmapFactory.decodeByteArray(image, 0, image.size))
        try { assertEquals(480, bitmap.width); assertTrue(bitmap.height > 0) } finally { bitmap.recycle() }
        val invalid = document.read(3, "png", 1, 480, "original", "keep")
        assertThrows(IOException::class.java) { ParcelFileDescriptor.AutoCloseInputStream(invalid).use { it.readBytes() } }
        assertEquals(1, document.status().getInt("pageCount"))
    }

    @Suppress("DEPRECATION")
    @Test fun previewSdkRendersSparseWorksheetsWithoutPrintPaginationAcrossUid() {
        val source = File.createTempFile("api-sparse-", ".xlsx", context.cacheDir)
        writeSparseWorkbook(source)
        val connected = CountDownLatch(1)
        val ready = CountDownLatch(1)
        val state = AtomicReference<Bundle>()
        try {
            AllDocClient.connect(context, Executor { it.run() }, onConnected = { connected.countDown() }).use { client ->
                assertTrue(connected.await(10, TimeUnit.SECONDS))
                client.openForPreview(ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY), source.name,
                    onState = { _, value -> state.set(value); ready.countDown() }).use { document ->
                    assertTrue("Sparse workbook did not settle", ready.await(30, TimeUnit.SECONDS))
                    val status = checkNotNull(state.get())
                    assertEquals(status.getString("error"), "ready", status.getString("state"))
                    assertEquals("worksheet", status.getString("view"))
                    assertFalse(status.getBoolean("paginationKnown"))
                    assertFalse("An unpaginated worksheet must not claim zero pages", status.containsKey("pageCount"))
                    val sheets = checkNotNull(status.getParcelableArrayList<Bundle>("sheets"))
                    val active = status.getInt("activeSheet")
                    val sheet = sheets.single { it.getInt("index") == active }
                    assertEquals(12000, sheet.getInt("usedRows"))
                    assertEquals(52, sheet.getInt("usedColumns"))
                    val images = ArrayList<android.graphics.Bitmap>()
                    try {
                        for (theme in listOf("original", "adaptive")) {
                            val bytes = document.readSheet(active, width = 192, height = 128, theme = theme).use {
                                it.inputStream().use { input -> input.readBytes() }
                            }
                            images += checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
                        }
                        assertTrue(images.all { it.width == 192 && it.height == 128 })
                        assertFalse("Adaptive worksheet rendering must apply its theme", images[0].sameAs(images[1]))
                    } finally { images.forEach { it.recycle() } }
                    val text = document.read("text").use { it.inputStream().use { input -> input.readBytes().toString(Charsets.UTF_8) } }
                    val json = document.read("json").use { it.inputStream().use { input -> input.readBytes().toString(Charsets.UTF_8) } }
                    assertTrue(text.contains("Origin")); assertTrue(text.contains("Far cell"))
                    assertTrue(json.contains("Far cell"))
                    assertFalse(document.status().containsKey("pageCount"))
                    for (x in listOf(Double.NaN, Double.POSITIVE_INFINITY, -1.0)) {
                        assertThrows(IllegalArgumentException::class.java) { document.readSheet(active, x = x).close() }
                    }
                    assertThrows(IllegalArgumentException::class.java) { document.readSheet(active, width = 2049).close() }
                    assertThrows(IllegalArgumentException::class.java) { document.readSheet(active, scale = 0.0).close() }
                    assertThrows(IllegalArgumentException::class.java) { document.readSheet(active, imageTreatment = "unknown").close() }
                    assertThrows(IOException::class.java) {
                        document.readSheet(1023, width = 64, height = 64).use { it.inputStream().use { input -> input.readBytes() } }
                    }
                    assertTrue(document.read("text").use { it.inputStream().use { input -> input.readBytes().isNotEmpty() } })
                }
            }
        } finally { source.delete() }
    }

    @Test fun laterSlideGradientWarningIsVisibleInSdkStatusImmediatelyAfterPngEof() {
        val note = "Some path gradient geometry is approximated"
        val source = File.createTempFile("api-gradient-notes-", ".pptx", context.cacheDir)
        InstrumentationRegistry.getInstrumentation().context.assets.open("office/path-gradient-notes.pptx").use { input ->
            source.outputStream().use { input.copyTo(it) }
        }
        val connected = CountDownLatch(1)
        val ready = CountDownLatch(1)
        val warned = CountDownLatch(1)
        val initial = AtomicReference<Bundle>()
        val updated = AtomicReference<Bundle>()
        try {
            AllDocClient.connect(context, Executor { it.run() }, onConnected = { connected.countDown() }).use { client ->
                assertTrue(connected.await(10, TimeUnit.SECONDS))
                client.openForPreview(ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY), source.name,
                    onState = { _, value ->
                        if (initial.compareAndSet(null, Bundle(value))) ready.countDown()
                        if (value.getStringArrayList("warnings").orEmpty().contains(note)) {
                            updated.set(Bundle(value)); warned.countDown()
                        }
                    }).use { document ->
                    assertTrue("PPTX did not settle", ready.await(30, TimeUnit.SECONDS))
                    val first = checkNotNull(initial.get())
                    assertEquals(first.getString("error"), "ready", first.getString("state"))
                    assertEquals(2, first.getInt("pageCount"))
                    assertFalse("An ordinary initial slide must not claim an unused path approximation",
                        first.getStringArrayList("warnings").orEmpty().contains(note))
                    val bytes = document.read("png", page = 1, width = 192, theme = "original").use { result ->
                        result.inputStream().use { it.readBytes() } // consume actual successful reliable-pipe EOF
                    }
                    // Do not wait for onState here: callbacks are asynchronous across UID boundaries.
                    val status = document.status()
                    assertTrue(status.getStringArrayList("warnings").orEmpty().contains(note))
                    assertEquals(first.getInt("pageCount"), status.getInt("pageCount"))
                    assertEquals(first.getString("fidelity"), status.getString("fidelity"))
                    assertEquals(first.getString("textFidelity"), status.getString("textFidelity"))
                    assertEquals(first.getStringArrayList("textWarnings"), status.getStringArrayList("textWarnings"))
                    val bitmap = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
                    try {
                        assertTrue(bitmap.width > 0 && bitmap.height > 0)
                        val pixels = IntArray(bitmap.width * bitmap.height)
                        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                        assertTrue("Unsupported finite geometry must remain visibly rendered", pixels.any {
                            kotlin.math.abs(((it ushr 16) and 255) - (it and 255)) > 30
                        })
                    } finally { bitmap.recycle() }
                    assertTrue("Updated ready callback did not arrive", warned.await(10, TimeUnit.SECONDS))
                    assertEquals("ready", updated.get().getString("state"))
                }
            }
        } finally { source.delete() }
    }

    @Test fun pageAutoPolicyPreservesPhotoAndAdaptsVectorPaperAcrossUid() {
        assertEquals("The Boolean PAGE wire must not be negotiated", 4, service.version())
        val source = File.createTempFile("api-page-images-", ".pptx", context.cacheDir)
        val connected = CountDownLatch(1)
        val ready = CountDownLatch(1)
        val state = AtomicReference<Bundle>()
        try {
            writePageImagePolicyDeck(source)
            AllDocClient.connect(context, Executor { it.run() }, onConnected = { connected.countDown() }).use { client ->
                assertTrue(connected.await(10, TimeUnit.SECONDS))
                client.openForPreview(ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY), source.name,
                    onState = { _, value -> state.set(value); ready.countDown() }).use { document ->
                    assertTrue("PPTX did not settle", ready.await(10, TimeUnit.SECONDS))
                    val status = checkNotNull(state.get())
                    assertEquals(status.getString("error"), "ready", status.getString("state"))
                    assertEquals(4, status.getInt("version"))
                    fun pixels(theme: String, policy: String? = null): IntArray {
                        // Null deliberately exercises the public SDK's AUTO default across Binder.
                        val result = if (policy == null) document.read("png", width = 480, theme = theme)
                            else document.read("png", width = 480, theme = theme, imageTreatment = policy)
                        val bytes = result.use { it.inputStream().use { input -> input.readBytes() } }
                        val bitmap = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
                        try {
                            assertEquals(480, bitmap.width); assertEquals(360, bitmap.height)
                            return IntArray(480 * 360).also { bitmap.getPixels(it, 0, 480, 0, 0, 480, 360) }
                        } finally { bitmap.recycle() }
                    }
                    val original = pixels("original")
                    assertArrayEquals("Original KEEP", original, pixels("original", "keep"))
                    assertArrayEquals("Original RECOLOR", original, pixels("original", "all"))
                    val automatic = pixels("adaptive")
                    val kept = pixels("adaptive", "keep")
                    val recolored = pixels("adaptive", "all")
                    val paper = automatic[350 * 480 + 470]
                    assertNotEquals("AUTO must adapt page paper", Color.WHITE, paper)
                    var paperSamples = 0; var photoSamples = 0; var recoloredPhoto = 0
                    for (y in 0 until 360) for (x in 0 until 480) {
                        val at = y * 480 + x
                        // Independently authored bounds, with a two-pixel AA exclusion around objects.
                        if (!(x in 22..313 && y in 30..161) && !(x in 358..457 && y in 190..289)) {
                            assertEquals("Authored paper $x,$y", Color.WHITE, original[at])
                            assertEquals("Continuous AUTO paper $x,$y", paper, automatic[at]); paperSamples++
                        }
                        if (x in 362..453 && y in 194..285) {
                            assertEquals("Authored image including its white rim $x,$y", original[at], automatic[at])
                            photoSamples++
                            if (original[at] != recolored[at]) recoloredPhoto++
                        }
                    }
                    assertTrue(paperSamples > 100000); assertTrue(photoSamples > 8000)
                    assertTrue("RECOLOR must still recolor image pixels", recoloredPhoto > 1000)
                    assertEquals("Authored green remains green", 0xff18a303.toInt(), original[50 * 480 + 40])
                    assertEquals("AUTO preserves the colored plate", original[50 * 480 + 40], automatic[50 * 480 + 40])
                    assertEquals("Explicit KEEP retains photographic interior", original[240 * 480 + 408], kept[240 * 480 + 408])
                    assertEquals("Original authored white image rim", Color.WHITE, original[240 * 480 + 364])
                    assertEquals("AUTO keeps the image rim, not surrounding paper", Color.WHITE, automatic[240 * 480 + 364])
                    for (value in listOf("", "true", "dim", " auto", "a".repeat(9))) {
                        assertThrows(IllegalArgumentException::class.java) {
                            document.read("png", width = 480, theme = "original", imageTreatment = value).close()
                        }
                    }
                    assertEquals("ready", document.status().getString("state"))
                }
            }
        } finally { source.delete() }
    }

    @Test fun pageRegionMatchesAuthoredPresentationAndPreservesPhotoAcrossUid() {
        withRegionDocument(".pptx", ::writePageImagePolicyDeck) { document ->
            val full = decodeRegionResult(document.read("png", width = 480, theme = "original"), 480, 360)
            fun region(theme: String, policy: String = "auto") = decodeRegionResult(
                document.readPageRegion(0, .5f, .25f, 1f, 1f, 480, 540, theme, policy), 480, 540)
            val original = region("original")
            assertArrayEquals("Original region KEEP", original, region("original", "keep"))
            assertArrayEquals("Original region ALL", original, region("original", "all"))
            // Compare native detail with independently authored flat interiors in the bounded full-page reference.
            // The region is x=240..480,y=90..360 at exactly two pixels per authored unit.
            var flat = 0; var green = 0
            for (y in 4 until 536 step 7) for (x in 4 until 476 step 7) {
                val px = 240 + x / 2; val py = 90 + y / 2
                val color = full[py * 480 + px]
                if (color !in setOf(Color.WHITE, 0xff18a303.toInt())) continue
                if ((py - 1..py + 1).all { yy -> (px - 1..px + 1).all { xx -> full[yy * 480 + xx] == color } }) {
                    assertEquals("Authored full-page crop at $px,$py", color, original[y * 480 + x])
                    flat++; if (color == 0xff18a303.toInt()) green++
                }
            }
            assertTrue("Nonempty paper/shape reference", flat > 500)
            assertTrue("Translated green shape is present", green > 10)
            val themedFull = decodeRegionResult(document.read("png", width = 480, theme = "adaptive"), 480, 360)
            val automatic = region("adaptive") // Uses the same retained page/theme context.
            val kept = region("adaptive", "keep")
            val recolored = region("adaptive", "all")
            assertEquals("Region paper shares full-page theme context", themedFull[350 * 480 + 470], automatic[530 * 480 + 470])
            assertNotEquals(Color.WHITE, automatic[530 * 480 + 470])
            var altered = 0
            for (y in 208..390 step 2) for (x in 244..426 step 2) {
                val at = y * 480 + x
                assertEquals("Region image including its white rim $x,$y", original[at], automatic[at])
                assertEquals("Explicit KEEP retains the region image $x,$y", original[at], kept[at])
                if (recolored[at] != original[at]) altered++
            }
            assertTrue("Explicit ALL continues to recolor the photo", altered > 1000)
            assertEquals("Authored white image rim", Color.WHITE, automatic[300 * 480 + 248])
            assertArrayEquals("Region dimensions never replace the full-page geometry", full,
                decodeRegionResult(document.read("png", width = 480, theme = "original"), 480, 360))
            assertTrue(document.status().getBoolean("supportsPageRegions"))
            assertThrows(IllegalArgumentException::class.java) {
                document.readPageRegion(0, Float.NaN, 0f, 1f, 1f, 64, 64).close()
            }
            assertThrows(IllegalArgumentException::class.java) {
                document.readPageRegion(0, 0f, 0f, 1f, 1f, 2048, 2048).close()
            }
        }
    }

    @Test fun wordPageRegionRendersDetailAtTwoAndAHalfTimesBaseAcrossUid() {
        withRegionDocument(".docx", ::writeRegionWordDocument) { document ->
            val baseBytes = document.read("png", width = 400, theme = "original").use { it.inputStream().use { input -> input.readBytes() } }
            val base = checkNotNull(BitmapFactory.decodeByteArray(baseBytes, 0, baseBytes.size))
            try {
                assertEquals(400, base.width)
                assertEquals("Authored 480x640 page aspect", 4.0 / 3.0, base.height.toDouble() / base.width, .003)
                val fullBytes = document.read("png", width = 1000, theme = "original").use { it.inputStream().use { input -> input.readBytes() } }
                val full = checkNotNull(BitmapFactory.decodeByteArray(fullBytes, 0, fullBytes.size))
                try {
                    assertEquals(1000, full.width)
                    assertTrue("Reference stays within the agreed output budget", full.width.toLong() * full.height <= 2_000_000)
                    val pixels = decodeRegionResult(document.readPageRegion(0, .1f, .1f, .7f, .7f,
                        600, 800, "original", "auto"), 600, 800)
                    var ink = 0; var checked = 0; var matching = 0
                    // Compare only stable 3x3 interiors: the normal full-page raster is filtered down
                    // from its native tier, whereas detail is rendered at the requested sample scale.
                    for (y in 2 until 798 step 3) for (x in 2 until 598 step 3) {
                        val fx = (full.width * (.1 + .6 * (x + .5) / 600)).toInt()
                        val fy = (full.height * (.1 + .6 * (y + .5) / 800)).toInt()
                        val color = full.getPixel(fx, fy)
                        if ((fy - 1..fy + 1).all { yy -> (fx - 1..fx + 1).all { xx -> full.getPixel(xx, yy) == color } }) {
                            checked++; if (pixels[y * 600 + x] == color) matching++
                            if (color != Color.WHITE) ink++
                        }
                    }
                    assertTrue("Reference must contain authored text/shading", ink > 500)
                    assertTrue("Region samples the same authored page rectangle: $matching/$checked", checked > 10000 && matching.toDouble() / checked > .98)
                    val enlarged = Bitmap.createScaledBitmap(base, 1000, 1333, true)
                    try {
                        var different = 0
                        for (y in 2 until 798) for (x in 2 until 598) {
                            val fx = (1000 * (.1 + .6 * (x + .5) / 600)).toInt()
                            val fy = (1333 * (.1 + .6 * (y + .5) / 800)).toInt()
                            if (pixels[y * 600 + x] != enlarged.getPixel(fx, fy)) different++
                        }
                        assertTrue("2.5x detail must rerender text/edges, not enlarge the base", different > 1000)
                    } finally { enlarged.recycle() }
                    val after = document.status()
                    assertEquals("ready", after.getString("state")); assertEquals(1, after.getInt("pageCount"))
                } finally { full.recycle() }
            } finally { base.recycle() }
        }
    }

    private fun decodeRegionResult(result: AllDocClient.Result, width: Int, height: Int): IntArray {
        val bytes = result.use { it.inputStream().use { input -> input.readBytes() } }
        val image = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        try {
            assertEquals(width, image.width); assertEquals(height, image.height)
            return IntArray(width * height).also { image.getPixels(it, 0, width, 0, 0, width, height) }
        } finally { image.recycle() }
    }

    private fun withRegionDocument(suffix: String, write: (File) -> Unit, work: (AllDocClient.Document) -> Unit) {
        assertEquals(4, service.version())
        val source = File.createTempFile("api-page-region-", suffix, context.cacheDir)
        val connected = CountDownLatch(1); val ready = CountDownLatch(1)
        val state = AtomicReference<Bundle>()
        try {
            write(source)
            AllDocClient.connect(context, Executor { it.run() }, onConnected = { connected.countDown() }).use { client ->
                assertTrue(connected.await(10, TimeUnit.SECONDS))
                client.openForPreview(ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY), source.name,
                    onState = { _, value -> state.set(value); ready.countDown() }).use { document ->
                    assertTrue("Region fixture did not settle", ready.await(10, TimeUnit.SECONDS))
                    val opened = checkNotNull(state.get())
                    assertEquals(opened.getString("error"), "ready", opened.getString("state"))
                    assertEquals(4, opened.getInt("version"))
                    assertEquals("page", opened.getString("view"))
                    assertTrue("Direct PAGE regions must be advertised", opened.getBoolean("supportsPageRegions"))
                    work(document)
                }
            }
        } finally { source.delete() }
    }

    private fun writeRegionWordDocument(file: File) {
        // One inert authored 480x640 page (7200x9600 twips), with fine text and solid table shading.
        // The bounded full-page reference and crop both use this same source; no golden renderer output is embedded.
        val paragraphs = (1..8).joinToString("") { row ->
            """<w:p><w:pPr><w:spacing w:before="0" w:after="120"/></w:pPr><w:r><w:rPr><w:rFonts w:ascii="Arial" w:hAnsi="Arial"/><w:sz w:val="20"/><w:color w:val="172635"/></w:rPr><w:t>Region detail $row: thin strokes 0123456789 ABC xyz.</w:t></w:r></w:p>"""
        }
        val parts = linkedMapOf(
            "[Content_Types].xml" to """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>""",
            "_rels/.rels" to """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>""",
            "word/document.xml" to """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:tbl><w:tblPr><w:tblW w:w="5760" w:type="dxa"/><w:tblLayout w:type="fixed"/></w:tblPr><w:tblGrid><w:gridCol w:w="5760"/></w:tblGrid><w:tr><w:trPr><w:trHeight w:val="720" w:hRule="exact"/></w:trPr><w:tc><w:tcPr><w:tcW w:w="5760" w:type="dxa"/><w:shd w:val="clear" w:fill="2457A6"/></w:tcPr><w:p><w:r><w:rPr><w:color w:val="FFFFFF"/><w:sz w:val="28"/></w:rPr><w:t>Authored region reference</w:t></w:r></w:p></w:tc></w:tr></w:tbl>$paragraphs<w:sectPr><w:pgSz w:w="7200" w:h="9600"/><w:pgMar w:top="720" w:right="720" w:bottom="720" w:left="720"/></w:sectPr></w:body></w:document>"""
        )
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((name, text) in parts) { zip.putNextEntry(ZipEntry(name).apply { time = 0L }); zip.write(text.toByteArray()); zip.closeEntry() }
        }
    }

    private fun writePageImagePolicyDeck(file: File) {
        // Reuse the owned PPTX package. Replace only slide 1 with explicit authored 480x360 geometry.
        // One raster has a white rim; vector paper and the green text plate are not raster images.
        val parts = linkedMapOf<String, ByteArray>()
        ZipInputStream(InstrumentationRegistry.getInstrumentation().context.assets.open("office/path-gradient-notes.pptx")).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.isDirectory) parts[entry.name] = zip.readBytes()
            }
        }
        val photo = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        try {
            val pixels = IntArray(64 * 64) { at ->
                val x = at % 64; val y = at / 64
                if (x < 8 || x >= 56 || y < 8 || y >= 56) Color.WHITE
                else Color.rgb((x * 37 + y * 17) and 255, (x * 11 + y * 53) and 255, (x * 71 + y * 7) and 255)
            }
            photo.setPixels(pixels, 0, 64, 0, 0, 64, 64)
            parts["ppt/media/policy-photo.png"] = ByteArrayOutputStream().use { bytes ->
                check(photo.compress(Bitmap.CompressFormat.PNG, 100, bytes)); bytes.toByteArray()
            }
        } finally { photo.recycle() }
        fun update(name: String, transform: (String) -> String) {
            parts[name] = transform(checkNotNull(parts[name]).toString(Charsets.UTF_8)).toByteArray(Charsets.UTF_8)
        }
        update("[Content_Types].xml") { it.replace("</Types>", """<Default Extension="png" ContentType="image/png"/></Types>""") }
        update("ppt/slides/_rels/slide1.xml.rels") { it.replace("</Relationships>", """<Relationship Id="rIdPhoto" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="../media/policy-photo.png"/></Relationships>""") }
        parts["ppt/slides/slide1.xml"] = """<p:sld xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" showMasterSp="0"><p:cSld><p:bg><p:bgPr><a:solidFill><a:srgbClr val="FFFFFF"/></a:solidFill></p:bgPr></p:bg><p:spTree><p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/>
          <p:sp><p:nvSpPr><p:cNvPr id="2" name="Authored green text plate"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr><p:spPr><a:xfrm><a:off x="457200" y="609600"/><a:ext cx="5486400" cy="2438400"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:solidFill><a:srgbClr val="18A303"/></a:solidFill><a:ln><a:noFill/></a:ln></p:spPr><p:txBody><a:bodyPr lIns="152400" tIns="609600"/><a:lstStyle/><a:p><a:r><a:rPr sz="2600"><a:solidFill><a:srgbClr val="FFFFFF"/></a:solidFill><a:latin typeface="Arial"/></a:rPr><a:t>Authored green plate</a:t></a:r></a:p></p:txBody></p:sp>
          <p:pic><p:nvPicPr><p:cNvPr id="3" name="Authored photo with white rim"/><p:cNvPicPr/><p:nvPr/></p:nvPicPr><p:blipFill><a:blip r:embed="rIdPhoto"/><a:stretch><a:fillRect/></a:stretch></p:blipFill><p:spPr><a:xfrm><a:off x="6858000" y="3657600"/><a:ext cx="1828800" cy="1828800"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:ln><a:noFill/></a:ln></p:spPr></p:pic>
          </p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sld>""".toByteArray(Charsets.UTF_8)
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((name, bytes) in parts) {
                zip.putNextEntry(ZipEntry(name).apply { time = 0L }); zip.write(bytes); zip.closeEntry()
            }
        }
    }

    @Test fun sdkRejectsUnsupportedProtocolBeforeOpeningAndConsumesInput() {
        val source = File.createTempFile("api-protocol-", ".md", context.cacheDir).apply { writeText("Protocol fixture") }
        var serverVersion = 0
        var opens = 0
        var discoveries = 0
        val unsupported = object : IAllDocService.Stub() {
            override fun version() = serverVersion
            override fun capabilities(): Bundle { discoveries++; error("Unsupported protocol must not discover") }
            override fun open(input: ParcelFileDescriptor?, name: String?, mime: String?, password: String?,
                              callback: IAllDocCallback?): IAllDocSession {
                opens++
                throw AssertionError("Unsupported protocol must be rejected before opening")
            }
            override fun openForPreview(input: ParcelFileDescriptor?, name: String?, mime: String?, password: String?,
                                        callback: IAllDocCallback?): IAllDocSession {
                opens++
                throw AssertionError("Unsupported protocol must be rejected before preview opening")
            }
        }
        val fake = object : ContextWrapper(context) {
            lateinit var connection: ServiceConnection
            override fun getApplicationContext(): Context = this
            override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
                this.connection = connection; return true
            }
            override fun unbindService(connection: ServiceConnection) = Unit
        }
        try {
            AllDocClient.connect(fake, Executor { it.run() }, onConnected = {}).use { client ->
                fake.connection.onServiceConnected(ComponentName(AllDocClient.PACKAGE, AllDocClient.SERVICE), unsupported)
                for (protocol in listOf(0, 1, 2, 3, 5)) {
                    serverVersion = protocol
                    val discovery = assertThrows(IllegalStateException::class.java) { client.capabilities() }
                    assertEquals("This AllDoc version is incompatible", discovery.message)
                    for (preview in listOf(false, true)) {
                        val input = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)
                        val fd = input.fileDescriptor
                        val failure = assertThrows(IllegalStateException::class.java) {
                            if (preview) client.openForPreview(input, source.name, onState = { _, _ -> })
                            else client.open(input, source.name, onState = { _, _ -> })
                        }
                        assertEquals("This AllDoc version is incompatible", failure.message)
                        assertFalse("Rejected opening must consume its source descriptor", fd.valid())
                    }
                }
                assertEquals("Version rejection must precede either opening transaction", 0, opens)
                assertEquals("Version rejection must precede discovery", 0, discoveries)
            }
        } finally { source.delete() }
    }

    @Test fun sdkRechecksRequestAfterVersionReplyBeforeOpening() {
        val source = File.createTempFile("api-open-check-", ".md", context.cacheDir).apply { writeText("Owned request") }
        try {
            for (preview in listOf(false, true)) {
                val versionEntered = CountDownLatch(1)
                val releaseVersion = CountDownLatch(1)
                val current = AtomicBoolean(true)
                val opens = AtomicInteger()
                val delayed = object : IAllDocService.Stub() {
                    override fun capabilities(): Bundle = error("Opening must not require discovery")
                    override fun version(): Int {
                        versionEntered.countDown()
                        check(releaseVersion.await(5, TimeUnit.SECONDS)) { "Fixture version reply was not released" }
                        return AllDocClient.VERSION
                    }
                    override fun open(input: ParcelFileDescriptor?, name: String?, mime: String?, password: String?,
                                      callback: IAllDocCallback?): IAllDocSession {
                        opens.incrementAndGet()
                        throw AssertionError("Cancelled request must not open a session")
                    }
                    override fun openForPreview(input: ParcelFileDescriptor?, name: String?, mime: String?, password: String?,
                                                callback: IAllDocCallback?): IAllDocSession {
                        opens.incrementAndGet()
                        throw AssertionError("Cancelled request must not open a preview session")
                    }
                }
                val fake = object : ContextWrapper(context) {
                    lateinit var connection: ServiceConnection
                    override fun getApplicationContext(): Context = this
                    override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
                        this.connection = connection
                        return true
                    }
                    override fun unbindService(connection: ServiceConnection) = Unit
                }
                val worker = Executors.newSingleThreadExecutor()
                try {
                    AllDocClient.connect(fake, Executor { it.run() }, onConnected = {}).use { client ->
                        fake.connection.onServiceConnected(ComponentName(AllDocClient.PACKAGE, AllDocClient.SERVICE), delayed)
                        val input = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)
                        val descriptor = input.fileDescriptor
                        val checkOpen = { if (!current.get()) throw InterruptedIOException("Request cancelled") }
                        val opening = worker.submit<AllDocClient.Document> {
                            if (preview) client.openForPreview(input, source.name, checkOpen = checkOpen, onState = { _, _ -> })
                            else client.open(input, source.name, checkOpen = checkOpen, onState = { _, _ -> })
                        }
                        try {
                            assertTrue("Opening did not reach version negotiation", versionEntered.await(5, TimeUnit.SECONDS))
                            current.set(false)
                            releaseVersion.countDown()
                            val failure = assertThrows(ExecutionException::class.java) { opening.get(5, TimeUnit.SECONDS) }
                            assertTrue(failure.cause is InterruptedIOException)
                            assertEquals("Request cancelled", failure.cause?.message)
                            assertEquals("A late version reply must not open a cancelled request", 0, opens.get())
                            assertFalse("Rejected opening must consume its source descriptor", descriptor.valid())
                        } finally {
                            current.set(false)
                            releaseVersion.countDown()
                            opening.cancel(true)
                            input.close()
                        }
                    }
                } finally {
                    releaseVersion.countDown()
                    worker.shutdownNow()
                    assertTrue("Fixture worker must retire", worker.awaitTermination(5, TimeUnit.SECONDS))
                }
            }
        } finally { source.delete() }
    }

    @Test fun capabilityDiscoveryRejectsStaleAndMalformedRepliesWithoutOpening() {
        var versionCalls = 0
        var discoveries = 0
        var onVersion: () -> Unit = {}
        var response: () -> Bundle = { service.capabilities() }
        val remote = object : IAllDocService.Stub() {
            override fun version(): Int { versionCalls++; onVersion(); return AllDocClient.VERSION }
            override fun capabilities(): Bundle { discoveries++; return response() }
            override fun open(input: ParcelFileDescriptor?, name: String?, mime: String?, password: String?,
                              callback: IAllDocCallback?): IAllDocSession = error("Discovery must not open a document")
            override fun openForPreview(input: ParcelFileDescriptor?, name: String?, mime: String?, password: String?,
                                        callback: IAllDocCallback?): IAllDocSession = error("Discovery must not open a preview")
        }
        val fake = object : ContextWrapper(context) {
            lateinit var connection: ServiceConnection
            override fun getApplicationContext(): Context = this
            override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
                this.connection = connection; return true
            }
            override fun unbindService(connection: ServiceConnection) = Unit
        }
        val component = ComponentName(AllDocClient.PACKAGE, AllDocClient.SERVICE)
        AllDocClient.connect(fake, Executor { it.run() }, onConnected = {}).use { client ->
            fake.connection.onServiceConnected(component, remote)
            var current = false
            val checkRequest = { if (!current) throw InterruptedIOException("Request cancelled") }
            assertThrows(InterruptedIOException::class.java) { client.capabilities(checkRequest) }
            assertEquals(0, versionCalls)
            assertEquals(0, discoveries)
            current = true
            onVersion = { current = false }
            assertThrows(InterruptedIOException::class.java) { client.capabilities(checkRequest) }
            assertEquals("A late version reply must not start discovery", 0, discoveries)
            onVersion = {}
            current = true
            response = { current = false; service.capabilities() }
            assertThrows(InterruptedIOException::class.java) { client.capabilities(checkRequest) }
            assertEquals(1, discoveries)
            response = { fake.connection.onServiceDisconnected(component); service.capabilities() }
            assertEquals("AllDoc connection changed",
                assertThrows(IllegalStateException::class.java) { client.capabilities() }.message)
            fake.connection.onServiceConnected(component, remote)
            fun legacyReply(): Bundle = service.capabilities().apply {
                putInt("schemaVersion", 3)
                putBundle("plainTextReader", Bundle().apply {
                    putInt("version", 1)
                    putString("viewExtra", AllDocClient.EXTRA_RAW_TEXT)
                    putBoolean("completeRead", true)
                    putBoolean("completeFind", true)
                    putString("searchMode", "literal")
                    putStringArrayList("encodings", arrayListOf("UTF-8", "UTF-16LE", "UTF-16BE", "UTF-32LE", "UTF-32BE"))
                })
                checkNotNull(getParcelableArrayList<Bundle>("formats")).single { it.getString("id") == "tex" }.apply {
                    putString("id", "plain_text")
                    putStringArrayList("extensions", arrayListOf("txt", "log", "tex"))
                    putStringArrayList("mimeTypes", arrayListOf("text/plain", "application/x-tex", "text/x-tex"))
                }
            }
            val corruptions: List<(Bundle) -> Unit> = listOf(
                { it.putInt("protocolVersion", 3) },
                { it.putInt("schemaVersion", 2) },
                { it.putInt("schemaVersion", 5) },
                { it.putParcelableArrayList("formats", ArrayList(List(17) { Bundle() })) },
                { checkNotNull(it.getParcelableArrayList<Bundle>("formats"))[0]
                    .putStringArrayList("outputs", arrayListOf("edit")) },
                { checkNotNull(it.getParcelableArrayList<Bundle>("formats"))[0]
                    .putStringArrayList("extensions", arrayListOf("x".repeat(17))) },
                { checkNotNull(it.getParcelableArrayList<Bundle>("formats"))[0]
                    .putStringArrayList("mimeTypes", arrayListOf("image/*")) },
                { checkNotNull(it.getBundle("limits")).putDouble("sheetMaxScale", Double.NaN) },
                { checkNotNull(it.getBundle("limits")).putInt("pageRegionMaxDimension", 2049) },
                { checkNotNull(it.getBundle("limits")).putLong("pageRegionMaxPixels", 2_000_001L) },
                { checkNotNull(it.getBundle("limits")).remove("pageRegionMinDimension") },
                { it.remove("plainTextReader") },
                { it.putBundle("plainTextReader", null) },
            )
            val currentCorruptions: List<(Bundle) -> Unit> = listOf(
                { it.putInt("schemaVersion", 3) },
                { it.putBoolean("plainTextReader", true) },
                { it.putString("plainTextReader", "false") },
                { it.putInt("plainTextReader", 0) },
                { it.putBundle("plainTextReader", legacyReply().getBundle("plainTextReader")) },
                { checkNotNull(it.getParcelableArrayList<Bundle>("formats"))[0].putString("id", "plain_text") },
                { checkNotNull(it.getParcelableArrayList<Bundle>("formats"))[0].putStringArrayList("extensions", arrayListOf("txt")) },
                { checkNotNull(it.getParcelableArrayList<Bundle>("formats"))[0].putStringArrayList("extensions", arrayListOf("log")) },
                { checkNotNull(it.getParcelableArrayList<Bundle>("formats"))[0].putStringArrayList("mimeTypes", arrayListOf("text/plain")) },
            )
            val legacyCorruptions: List<(Bundle) -> Unit> = listOf(
                { it.putInt("schemaVersion", 4) },
                { it.putBoolean("plainTextReader", false) },
                { checkNotNull(it.getBundle("plainTextReader")).putInt("version", 2) },
                { checkNotNull(it.getBundle("plainTextReader")).putString("viewExtra", "other.extra.RAW_TEXT") },
                { checkNotNull(it.getBundle("plainTextReader")).putBoolean("completeRead", false) },
                { checkNotNull(it.getBundle("plainTextReader")).putBoolean("completeFind", false) },
                { checkNotNull(it.getBundle("plainTextReader")).putString("searchMode", "regex") },
                { checkNotNull(it.getBundle("plainTextReader")).remove("completeRead") },
                { checkNotNull(it.getBundle("plainTextReader")).putBoolean("unlimitedBinderText", true) },
                { checkNotNull(it.getBundle("plainTextReader")).putStringArrayList("encodings", arrayListOf("UTF-8")) },
                { checkNotNull(it.getBundle("plainTextReader")).putStringArrayList("encodings",
                    arrayListOf("UTF-8", "UTF-16LE", "UTF-16BE", "UTF-32LE", "UTF-8")) },
                { checkNotNull(it.getBundle("plainTextReader")).putStringArrayList("encodings",
                    arrayListOf("UTF-8", "UTF-16LE", "UTF-16BE", "UTF-32LE", "ISO-8859-1")) },
            )
            fun rejects(reply: () -> Bundle, cases: List<(Bundle) -> Unit>) {
                for (corrupt in cases) {
                    response = { reply().also(corrupt) }
                    assertEquals("Invalid AllDoc capabilities",
                        assertThrows(IllegalStateException::class.java) { client.capabilities() }.message)
                }
            }
            rejects({ service.capabilities() }, corruptions + currentCorruptions)
            rejects(::legacyReply, corruptions + legacyCorruptions)
            response = ::legacyReply
            val historical = client.capabilities()
            val reader = checkNotNull(historical.getBundle("plainTextReader"))
            assertTrue(reader.getBoolean("completeRead") && reader.getBoolean("completeFind"))
            assertTrue(checkNotNull(historical.getParcelableArrayList<Bundle>("formats")).any { it.getString("id") == "plain_text" })
            response = { service.capabilities() }
            val valid = client.capabilities()
            assertEquals(4, valid.getInt("protocolVersion"))
            assertEquals(4, valid.getInt("schemaVersion"))
            assertFalse(valid.getBoolean("plainTextReader", true))
            val formats = checkNotNull(valid.getParcelableArrayList<Bundle>("formats"))
            assertEquals(16, formats.size)
            val tex = formats.single { it.getString("id") == "tex" }
            assertEquals(listOf("tex"), tex.getStringArrayList("extensions"))
            assertEquals(setOf("application/x-tex", "text/x-tex"), tex.getStringArrayList("mimeTypes")?.toSet())
            assertTrue(formats.none { it.getString("id") == "plain_text" })
        }
    }

    private fun writeSparseWorkbook(file: File) {
        val parts = mapOf(
            "[Content_Types].xml" to """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/></Types>""",
            "_rels/.rels" to """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>""",
            "xl/workbook.xml" to """<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="Sparse" sheetId="1" r:id="rId1"/></sheets></workbook>""",
            "xl/_rels/workbook.xml.rels" to """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/></Relationships>""",
            "xl/worksheets/sheet1.xml" to """<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><dimension ref="A1:AZ12000"/><sheetData><row r="1"><c r="A1" t="inlineStr"><is><t>Origin</t></is></c></row><row r="12000"><c r="AZ12000" t="inlineStr"><is><t>Far cell</t></is></c></row></sheetData></worksheet>"""
        )
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((name, xml) in parts) { zip.putNextEntry(ZipEntry(name)); zip.write(xml.toByteArray(Charsets.UTF_8)); zip.closeEntry() }
        }
    }

    @Test fun nonemptyWhitespacePasswordIsPassedLiterally() {
        val source = File.createTempFile("api-password-", ".pdf", context.cacheDir)
        try {
            InstrumentationRegistry.getInstrumentation().context.assets.open("space-password.pdf").use { input ->
                source.outputStream().use { output -> input.copyTo(output) }
            }
            for (password in listOf("", "incorrect", "   ")) {
                val ready = CountDownLatch(1)
                val state = AtomicReference<Bundle>()
                val callback = object : IAllDocCallback.Stub() {
                    override fun onState(value: Bundle) { state.set(value); ready.countDown() }
                }
                val document = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY).use {
                    service.open(it, "space-password.pdf", "application/pdf", password, callback)
                }
                sessions += document
                try {
                    assertTrue("Encrypted document did not settle", ready.await(20, TimeUnit.SECONDS))
                    val status = checkNotNull(state.get())
                    if (Build.VERSION.SDK_INT >= 35 && password == "   ") {
                        assertEquals(status.getString("error"), "ready", status.getString("state"))
                        assertEquals(1, status.getInt("pageCount"))
                        val png = read(document, 1, "png")
                        val bitmap = checkNotNull(BitmapFactory.decodeByteArray(png, 0, png.size)) { "Expected a rendered PNG" }
                        try { assertEquals(480, bitmap.width); assertEquals(320, bitmap.height) }
                        finally { bitmap.recycle() }
                    } else {
                        assertEquals("error", status.getString("state"))
                        val expected = if (Build.VERSION.SDK_INT < 35 && password.isNotEmpty()) "Android 15" else "password"
                        assertTrue(status.getString("error").orEmpty().contains(expected, ignoreCase = true))
                    }
                } finally { document.close() }
            }
        } finally { source.delete() }
    }

    @Test fun descriptorOffsetDoesNotSkipDocumentBeginning() {
        val document = open(offset = 6)
        assertEquals("Hello AllDoc\nA second line", String(read(document, 1, "text")).trim())
    }

    @Test fun sdkCallbackCarriesItsUsableDocument() {
        val source = File(context.cacheDir, "api-fixture.html").apply { writeText("<html><body><p>Callback owner</p></body></html>") }
        val connected = CountDownLatch(1)
        val completed = CountDownLatch(1)
        val observed = AtomicReference<AllDocClient.Document>()
        val failure = AtomicReference<Throwable>()
        AllDocClient.connect(context, Executor { it.run() }, onConnected = { connected.countDown() }).use { client ->
            assertTrue(connected.await(10, TimeUnit.SECONDS))
            client.open(ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY), "fixture.html",
                onState = { owner, state ->
                    try {
                        check(state.getString("state") == "ready")
                        observed.set(owner)
                        owner.read("text").use { result ->
                            result.inputStream().use { check(String(it.readBytes()) == "Callback owner") }
                        }
                    } catch (error: Throwable) { failure.set(error) }
                    finally { completed.countDown() }
                }).use { document ->
                assertTrue(completed.await(20, TimeUnit.SECONDS))
                assertNull(failure.get())
                assertSame(document, observed.get())
            }
        }
    }

    @Test fun sdkDiscardsStaleConnectionCallbacks() {
        val queued = java.util.ArrayDeque<Runnable>()
        val events = ArrayList<String>()
        var unbound = 0
        val fake = object : ContextWrapper(context) {
            lateinit var connection: ServiceConnection
            override fun getApplicationContext(): Context = this
            override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
                this.connection = connection
                return true
            }
            override fun unbindService(connection: ServiceConnection) { unbound++ }
        }
        val component = ComponentName(AllDocClient.PACKAGE, AllDocClient.SERVICE)
        fun drain() { while (queued.isNotEmpty()) queued.removeFirst().run() }
        fun connectClient() = AllDocClient.connect(fake, Executor { queued.add(it) },
            onDisconnected = { events += "disconnected" }, onConnected = { events += "connected" })
        connectClient().use { client ->
            fake.connection.onServiceConnected(component, Binder())
            fake.connection.onServiceDisconnected(component)
            fake.connection.onServiceConnected(component, Binder())
            drain()
            assertEquals(listOf("connected"), events)
            fake.connection.onServiceDisconnected(component)
            client.close()
            drain()
            assertEquals(listOf("connected"), events)
        }
        connectClient().use {
            fake.connection.onBindingDied(component)
            drain()
            assertEquals(listOf("connected", "disconnected"), events)
        }
        connectClient().use { client ->
            fake.connection.onNullBinding(component)
            client.close()
            drain()
            assertEquals(listOf("connected", "disconnected"), events)
        }
        assertEquals(3, unbound)
    }

    @Test fun sdkTerminalCallbackDefersUnbindAndRetiresInputWithoutRevival() {
        val queued = java.util.ArrayDeque<Runnable>()
        var unbound = 0
        var remoteClosed = 0
        val session = object : IAllDocSession.Stub() {
            override fun status() = Bundle().apply { putString("state", "opening") }
            override fun read(id: Long, format: String?, page: Int, width: Int, theme: String?, treatment: String?): ParcelFileDescriptor = error("No read expected")
            override fun readSheet(id: Long, sheet: Int, x: Double, y: Double, scale: Double, width: Int, height: Int, theme: String?, treatment: String?): ParcelFileDescriptor = error("No sheet expected")
            override fun readPageRegion(id: Long, page: Int, left: Float, top: Float, right: Float, bottom: Float, width: Int, height: Int, theme: String?, treatment: String?): ParcelFileDescriptor = error("No region expected")
            override fun cancel(id: Long) = Unit
            override fun close() { remoteClosed++ }
        }
        val opening = object : IAllDocService.Stub() {
            override fun version() = AllDocClient.VERSION
            override fun capabilities(): Bundle = error("Opening must not discover")
            override fun open(input: ParcelFileDescriptor?, name: String?, mime: String?, password: String?, callback: IAllDocCallback?) = session
            override fun openForPreview(input: ParcelFileDescriptor?, name: String?, mime: String?, password: String?, callback: IAllDocCallback?): IAllDocSession = error("Ordinary opening must not preview")
        }
        val fake = object : ContextWrapper(context) {
            lateinit var connection: ServiceConnection
            override fun getApplicationContext(): Context = this
            override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
                this.connection = connection
                return true
            }
            override fun unbindService(connection: ServiceConnection) { unbound++ }
        }
        val component = ComponentName(AllDocClient.PACKAGE, AllDocClient.SERVICE)
        val pipe = ParcelFileDescriptor.createReliablePipe()
        val inputFd = pipe[0].fileDescriptor
        lateinit var client: AllDocClient
        client = AllDocClient.connect(fake, Executor { queued.add(it) },
            onDisconnected = { client.close() }, onConnected = {})
        try {
            fake.connection.onServiceConnected(component, opening)
            while (queued.isNotEmpty()) queued.removeFirst().run()
            client.open(pipe[0], "pending.txt", onState = { _, _ -> error("No state expected") }).use {
                assertTrue("Opening must retain its reliable source until completion", inputFd.valid())
                // Model the platform callback separately from the owner's RPC executor.
                fake.connection.onNullBinding(component)
                assertEquals("The platform callback must not unbind", 0, unbound)
                fake.connection.onServiceConnected(component, opening)
                assertThrows(IllegalStateException::class.java) { client.capabilities() }
                while (queued.isNotEmpty()) queued.removeFirst().run()
                assertEquals(1, unbound)
                assertFalse("Owner retirement must release its pending source", inputFd.valid())
            }
            assertEquals(1, remoteClosed)
            client.close()
            assertEquals(1, unbound)
        } finally {
            client.close()
            pipe.forEach { it.close() }
        }
    }

    @Test fun forwardedBinderDoesNotTransferOwnership() {
        val document = open()
        val probe = ISessionProbe.Stub.asInterface(bind(ComponentName(context, IsolatedProbeService::class.java)))
        assertTrue(probe.rejects(document.asBinder()))
    }

    @Test fun boundedSessionsAndClosedHandle() {
        val first = open()
        open()
        val source = File(context.cacheDir, "api-fixture.html")
        val callback = object : IAllDocCallback.Stub() { override fun onState(status: Bundle) {} }
        try {
            ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY).use {
                service.open(it, "fixture.html", "text/html", "", callback)
            }
            fail("Third session must be rejected")
        } catch (_: IllegalStateException) {}
        first.close()
        assertEquals("closed", first.status().getString("state"))
        try { first.read(1, "text", 0, 480, "original", "keep"); fail("Closed session read") }
        catch (_: IllegalStateException) {}
    }

    @Test fun stalledInputCanBeCancelled() {
        val pipe = ParcelFileDescriptor.createPipe()
        try {
            val callback = object : IAllDocCallback.Stub() { override fun onState(status: Bundle) {} }
            val document = service.open(pipe[0], "fixture.html", "text/html", "", callback)
            sessions += document
            document.close()
            assertEquals("closed", document.status().getString("state"))
        } finally { pipe.forEach { it.close() } }
        val document = open()
        assertTrue(String(read(document, 1, "text")).contains("Hello AllDoc"))
    }

    @Test fun outputBackpressureDoesNotBlockOtherReadsOrCancellation() {
        val text = "AllDoc output backpressure.\n".repeat(16000).trimEnd()
        val document = open(text)
        val blocked = document.read(1, "text", 0, 480, "original", "keep")
        val reader = Executors.newSingleThreadExecutor()
        try {
            ParcelFileDescriptor.AutoCloseInputStream(blocked).use { input ->
                // Linux F_GETPIPE_SZ: prove this payload exceeds the actual output pipe.
                val capacity = Os.fcntlInt(blocked.fileDescriptor, 1032, 0)
                assertTrue("Fixture must exceed pipe capacity ($capacity)", capacity > 0 && text.length - 1 > capacity)
                assertEquals('A'.code, reader.submit<Int> { input.read() }.get(10, TimeUnit.SECONDS))
                // A is producing but remains unread; B must finish before A is cancelled.
                val image = reader.submit<ByteArray> { read(document, 2, "png") }.get(10, TimeUnit.SECONDS)
                val bitmap = checkNotNull(BitmapFactory.decodeByteArray(image, 0, image.size))
                try { assertEquals(480, bitmap.width) } finally { bitmap.recycle() }
                document.cancel(1)
                try {
                    input.readBytes()
                    fail("Cancelled export should end with an error")
                } catch (_: IOException) {}
            }
            assertEquals(text, String(read(document, 3, "text"), Charsets.UTF_8))
        } finally {
            runCatching { document.cancel(1) }
            runCatching { document.cancel(2) }
            runCatching { blocked.close() }
            reader.shutdownNow()
            assertTrue("Output reader must stop after cleanup", reader.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun completedRequestIdCanBeReusedAfterSuccessAndError() {
        val document = open("Reusable output")
        val id = 23L
        val pageCount = document.status().getInt("pageCount")
        assertEquals("Reusable output", String(read(document, id, "text")))
        val failed = document.read(id, "png", pageCount, 480, "original", "keep")
        try {
            ParcelFileDescriptor.AutoCloseInputStream(failed).use { it.readBytes() }
            fail("Out-of-range page must end with an error")
        } catch (_: IOException) {}
        assertEquals("Reusable output", String(read(document, id, "text")))
        assertTrue(JSONObject(String(read(document, id, "json"))).getJSONArray("sections").length() > 0)
    }

    @Test fun unknownOutputAndInvalidDimensionsAreRejected() {
        val document = open()
        for ((format, width) in listOf("unknown" to 480, "png" to Int.MAX_VALUE)) {
            try { document.read(1, format, 0, width, "original", "keep"); fail("Invalid request accepted") }
            catch (_: IllegalArgumentException) {}
        }
        assertTrue(read(document, 2, "text").isNotEmpty())
    }
}

