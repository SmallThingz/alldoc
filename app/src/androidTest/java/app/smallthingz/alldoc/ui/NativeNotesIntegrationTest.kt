package app.smallthingz.alldoc.ui

import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Rect
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import app.smallthingz.alldoc.BuildConfig
import android.net.Uri
import androidx.lifecycle.ViewModelProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.smallthingz.alldoc.MainActivity
import java.io.File
import java.util.UUID
import android.content.res.Configuration
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.DocumentNote
import app.smallthingz.alldoc.engine.DocumentNotes
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CountDownLatch
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeNotesIntegrationTest {
    @get:Rule val persistence = ReaderActivityPersistenceRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private var ownedWindows: ReaderActivityWindows? = null
    private var workDeadline: Long? = null
    private val fixtureNotes = listOf(
        "Speaker note 1: Five pages. Two ways to read.",
        "Speaker note 2: Normal view scrolls from top to bottom.",
        "Speaker note 3: Present view snaps to a single page.",
        "Speaker note 4: Notes and comments stay beside the document.",
        "Speaker note 5: Return to any page and carry on reading.",
    )

    @SdkSuppress(minSdkVersion = 30)
    @Test fun actualNotesUseTheToolbarToggleAndEmptyDocumentsHideNotesAndContents() {
        val context = instrumentation.targetContext
        val args = InstrumentationRegistry.getArguments()
        val ordinary = args.getString("alldocOrdinaryFullscreen") == "true"
        val evidence = if (ordinary) {
            OrdinaryMainActivityScope.checkAdmission()
            check(args.getString("captureNotes") == "true")
            val nonce = requireNotNull(args.getString("alldocEvidenceNonce"))
            require(nonce.matches(Regex("[0-9a-f]{32}")))
            val directory = File(context.cacheDir, "notes-evidence-$nonce").also { check(it.mkdir()) }
            NotesEvidence(directory, nonce)
        } else null
        workDeadline = evidence?.let { SystemClock.uptimeMillis() + 40_000 }
        var failure: Throwable? = null
        try {
            withReader(ordinary) { scenario ->
                val cache = if (ordinary) persistence.context.cacheDir else context.cacheDir
                val slides = File(cache, "notes-access-${UUID.randomUUID()}.pptx")
                val plain = File(cache, "notes-empty-${UUID.randomUUID()}.pdf")
                try {
                    context.assets.open(NOTES_ASSET).use { source -> slides.outputStream().use { source.copyTo(it) } }
                    writeReaderPdf(plain)
                    val captures = evidence?.directory ?: if (args.getString("captureNotes") == "true")
                        File(context.cacheDir, "notes-evidence-${UUID.randomUUID()}").also { check(it.mkdir()) } else null
                    val plainHash = evidence?.let { sha256(plain) }
                    if (evidence != null) assertEquals(NOTES_SOURCE_SHA, sha256(slides))
                    var flowFailure: Throwable? = null
                    try { exerciseNotes(scenario, slides, plain, plainHash, captures, evidence) }
                    catch (caught: Throwable) { flowFailure = caught; throw caught }
                    finally {
                        if (evidence != null) try {
                            val unchanged = sha256(slides) == NOTES_SOURCE_SHA && sha256(plain) == plainHash
                            evidence.receipt.put("fixtureBytesPreserved", unchanged)
                            check(unchanged) { "Notes fixture source bytes changed" }
                        } catch (cleanup: Throwable) { flowFailure?.addSuppressed(cleanup) ?: throw cleanup }
                    }
                    if (evidence == null && captures != null) instrumentation.addResults(Bundle().apply {
                        putString("alldoc.notes.captures", "cache/${captures.name}")
                    })
                } finally { slides.delete(); plain.delete() }
            }
            evidence?.let {
                check(it.captures.length() == 2)
                it.receipt.put("captureStatus", "captured")
            }
        } catch (caught: Throwable) {
            failure = caught
            evidence?.receipt?.put("failureType", caught.javaClass.name)
            throw caught
        } finally {
            workDeadline = null
            if (evidence != null) try {
                val receipt = File(evidence.directory, "receipt.json")
                check(receipt.createNewFile())
                receipt.writeText(evidence.receipt.toString(2))
                instrumentation.addResults(Bundle().apply {
                    putString("alldoc.notes.captures", "cache/${evidence.directory.name}")
                    putString("alldoc.notes.receipt", "cache/${evidence.directory.name}/receipt.json")
                })
            } catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup }
        }
    }

    private fun exerciseNotes(scenario: ActivityScenario<MainActivity>, slides: File, plain: File,
        plainHash: String?, captures: File?, evidence: NotesEvidence?) {
        checkWorkTime()
        scenario.onActivity { ViewModelProvider(it)[ReaderModel::class.java].open(Uri.fromFile(plain)) }
        await { var ready = false
            scenario.onActivity { val model = ViewModelProvider(it)[ReaderModel::class.java]
                assertNull(model.error); ready = model.info != null && !model.loading && !model.notesLoading &&
                    !model.contentsLoading && (plainHash == null || model.documentHash == plainHash) }
            ready && readingControlsVisible()
        }
        assertFalse("Empty PDF notes must not expose an action", visible("Notes"))
        assertFalse("Empty PDF outline must not expose an action", visible("Contents"))
        checkWorkTime()
        scenario.onActivity { ViewModelProvider(it)[ReaderModel::class.java].open(Uri.fromFile(slides)) }
        await {
            var exactSource = evidence == null
            if (evidence != null) scenario.onActivity { exactSource =
                ViewModelProvider(it)[ReaderModel::class.java].documentHash == NOTES_SOURCE_SHA }
            exactSource && readingControlsVisible() && visible("Notes")
        }
        scenario.onActivity { ViewModelProvider(it)[ReaderModel::class.java].apply {
            choosePageView(false); updateViewport(app.smallthingz.alldoc.state.ViewportState()); goToPage(0); setNotesVisible(false)
        } }
        var originalRequest = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        if (evidence == null) scenario.onActivity { originalRequest = it.requestedOrientation }
        var ordinaryEntry: NotesOrientation? = null
        var rotationFailure: Throwable? = null
        try { for (orientation in listOf(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)) {
            val landscape = orientation == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            val expected = if (landscape) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
            checkWorkTime()
            val rotationDeadline = workDeadline?.let { minOf(SystemClock.uptimeMillis() + 10_000, it) } ?: Long.MAX_VALUE
            scenario.onActivity {
                if (evidence == null) {
                    it.requestedOrientation = orientation
                } else {
                    if (ordinaryEntry == null) {
                        OrdinaryMainActivityScope.verify(it)
                        val decor = it.window.decorView
                        val focused = decor.hasWindowFocus()
                        val entry = notesOrientation(it)
                        val observation = entry.json().put("hasWindowFocus", focused)
                        evidence.receipt.put("orientationEntry", observation)
                        check(focused && entry.configuration == Configuration.ORIENTATION_PORTRAIT &&
                            entry.displayRotation == Surface.ROTATION_0 &&
                            entry.decorWidth > 0 && entry.decorHeight > entry.decorWidth) {
                            "Ordinary Notes requires a focused portrait entry at display rotation 0: $observation"
                        }
                        ordinaryEntry = entry
                    }
                    OrdinaryMainActivityScope.requestNotesOrientation(it, orientation, expected, rotationDeadline)
                }
            }
            await(limit = rotationDeadline, detail = { "requested Notes orientation $expected" }) {
                var ready = false
                scenario.onActivity {
                    ready = if (evidence == null) it.resources.configuration.orientation == expected
                    else OrdinaryMainActivityScope.notesOrientationReady(it, orientation, expected)
                }
                ready && readingControlsVisible() && visible("Notes")
            }
            clickLabel("Notes")
            var displayed = -1
            var previous = -1
            var stable = 0
            await(detail = { "orientation=$orientation, displayedPage=${displayed + 1}, note=${fixtureNotes.getOrNull(displayed)}" }) {
                var ready = false
                scenario.onActivity { val model = ViewModelProvider(it)[ReaderModel::class.java]
                    assertNull(model.error)
                    assertEquals(fixtureNotes.size, model.info?.pageCount)
                    assertFalse(model.horizontalPages); assertFalse(model.textMode)
                    displayed = model.page
                    ready = model.notesVisible && !model.notesLoading && !model.pageLoading && model.bitmap != null
                }
                val shown = ready && fixtureNotes.getOrNull(displayed)?.let(::visible) == true
                stable = if (shown && displayed == previous) stable + 1 else 0
                previous = displayed
                stable >= 3
            }
            fixtureNotes.forEachIndexed { index, note ->
                if (index != displayed) assertFalse("Only the displayed page's speaker note belongs in this view", visible(note))
            }
            assertFalse("Notes need no repeated header", visit { it.isVisibleToUser && it.text?.toString() == "Notes and comments" })
            assertFalse("Notes close through the existing toolbar toggle", visible("Hide notes and comments"))
            assertFalse("Current page is already shown in the toolbar", visible("Page ${displayed + 1} · Current page"))
            assertFalse("Current slide label must not be repeated", visible("Slide ${displayed + 1}"))
            captures?.let { captureNotes(scenario, slides, it, landscape, evidence) }
            if (!visible("Notes")) visit { node ->
                node.actionList.firstOrNull { it.label?.toString() == "Show reading controls" }?.let {
                    node.performAction(it.id)
                } ?: false
            }
            clickLabel("Notes")
            await {
                var closed = false
                scenario.onActivity { closed = !ViewModelProvider(it)[ReaderModel::class.java].notesVisible }
                closed && fixtureNotes.none(::visible)
            }
            assertTrue("Closing notes keeps reading controls available", visible("Reading appearance"))
        } } catch (failure: Throwable) {
            rotationFailure = failure
            throw failure
        } finally {
            try {
                if (evidence == null) scenario.onActivity { it.requestedOrientation = originalRequest }
                else ordinaryEntry?.let { restoreOrdinaryNotesOrientation(scenario, it, evidence) }
            } catch (cleanup: Throwable) {
                rotationFailure?.addSuppressed(cleanup) ?: throw cleanup
            }
        }
    }

    /** Independent terminal-content case: no credit inherited from the short page-2 Notes capture. */
    @SdkSuppress(minSdkVersion = 30)
    @Test fun ordinaryFinalSlideArtworkAndLongNoteClearShownLandscapeDockAcrossHideShow() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("alldocOrdinaryFullscreen") == "true")
        OrdinaryMainActivityScope.checkAdmission()
        val nonce = requireNotNull(args.getString("alldocEvidenceNonce"))
        require(nonce.matches(Regex("[0-9a-f]{32}")))
        val directory = File(instrumentation.targetContext.cacheDir, "notes-terminal-evidence-$nonce")
        check(directory.mkdir())
        val evidence = NotesEvidence(directory, nonce,
            "app.smallthingz.alldoc.ui.NativeNotesIntegrationTest#ordinaryFinalSlideArtworkAndLongNoteClearShownLandscapeDockAcrossHideShow")
        evidence.receipt.put("parentSourceSha256", NOTES_SOURCE_SHA).put("sourceSha256", JSONObject.NULL)
            .put("fixture", "derived-office-guide-terminal.pptx")
        var failure: Throwable? = null
        workDeadline = SystemClock.uptimeMillis() + 45_000
        try {
            withReader(ordinary = true) { scenario ->
                // Persistence scope owns the file until workers and the Activity have closed.
                val file = File(persistence.context.cacheDir, "notes-terminal-$nonce.pptx")
                writeTerminalNotesFixture(file, evidence)
                val hash = sha256(file)
                evidence.receipt.put("sourceSha256", hash)
                var entry: NotesOrientation? = null
                var bodyFailure: Throwable? = null
                try {
                    scenario.onActivity { activity ->
                        OrdinaryMainActivityScope.verify(activity)
                        ViewModelProvider(activity)[ReaderModel::class.java].open(Uri.fromFile(file))
                    }
                    await(detail = { "Real derived PPTX and long final note must load" }) {
                        var ready = false
                        scenario.onActivity { activity ->
                            val model = ViewModelProvider(activity)[ReaderModel::class.java]
                            assertNull(model.error)
                            ready = model.documentHash == hash && model.info?.pageCount == 5 && !model.loading &&
                                !model.notesLoading && model.notes.entries.any { it.includesPage(4) && it.text == terminalNoteText() }
                        }
                        ready && readingControlsVisible() && visible("Notes")
                    }
                    scenario.onActivity { activity -> ViewModelProvider(activity)[ReaderModel::class.java].apply {
                        setAppearance(app.smallthingz.alldoc.theme.ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ORIGINAL))
                        choosePageView(false)
                        updateViewport(app.smallthingz.alldoc.state.ViewportState())
                        goToPage(3)
                    } }
                    val until = minOf(checkNotNull(workDeadline), SystemClock.uptimeMillis() + 10_000)
                    scenario.onActivity { activity ->
                        OrdinaryMainActivityScope.verify(activity)
                        val observed = notesOrientation(activity)
                        val focused = activity.window.decorView.hasWindowFocus()
                        evidence.receipt.put("orientationEntry", observed.json().put("hasWindowFocus", focused))
                        check(focused && observed.configuration == Configuration.ORIENTATION_PORTRAIT &&
                            observed.displayRotation == Surface.ROTATION_0 && observed.decorWidth > 0 &&
                            observed.decorHeight > observed.decorWidth) { "Expected focused portrait/rotation0 before rotation" }
                        entry = observed
                        OrdinaryMainActivityScope.requestNotesOrientation(activity, ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
                            Configuration.ORIENTATION_LANDSCAPE, until)
                    }
                    await(limit = until, detail = { "Owned landscape recreation" }) {
                        var ready = false
                        scenario.onActivity { ready = OrdinaryMainActivityScope.notesOrientationReady(it,
                            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, Configuration.ORIENTATION_LANDSCAPE) }
                        ready && readingControlsVisible() && visible("Notes")
                    }
                    clickLabel("Notes")
                    await(detail = { "Penultimate slide and shown Notes before positive document scrolling" }) {
                        var ready = false
                        scenario.onActivity { activity ->
                            val model = ViewModelProvider(activity)[ReaderModel::class.java]
                            ready = model.documentHash == hash && model.page == 3 && model.notesVisible && !model.notesLoading &&
                                !model.pageLoading && model.bitmap != null &&
                                nativeTestViews(activity.window.decorView).filterIsInstance<NativeReaderNotesPane>().any { it.isShown }
                        }
                        ready
                    }
                    scrollTerminalPane(scenario, notesPane = false, evidence = evidence)
                    await(detail = { "Final slide must select its real long note after document scroll" }) {
                        var ready = false
                        scenario.onActivity { activity ->
                            val model = ViewModelProvider(activity)[ReaderModel::class.java]
                            ready = model.page == 4 && !model.pageLoading && !model.notesLoading && terminalNoteView(activity) != null
                        }
                        ready
                    }
                    scrollTerminalPane(scenario, notesPane = true, evidence = evidence)
                    val shown = captureTerminalNotes(scenario, hash, "shown-terminal", true, evidence)
                    assertEquals(1f, shown.pose.zoom, 0f)
                    assertEquals(0, shown.pose.rotation)
                    check(visit { node -> node.isVisibleToUser && node.actionList.firstOrNull {
                        it.label?.toString() == "Hide reading controls"
                    }?.let { node.performAction(it.id) } == true })
                    val hidden = captureTerminalNotes(scenario, hash, "hidden-terminal", false, evidence)
                    assertTerminalDimensions(shown, hidden)
                    check(visit { node -> node.isVisibleToUser && node.actionList.firstOrNull {
                        it.label?.toString() == "Show reading controls"
                    }?.let { node.performAction(it.id) } == true })
                    val reshown = captureTerminalNotes(scenario, hash, "reshown-terminal", true, evidence)
                    assertTerminalDimensions(shown, reshown)
                    // Re-show must preserve both actual terminal witnesses without another scroll.
                    assertEquals(shown.marker, reshown.marker)
                    assertEquals(shown.glyphs, reshown.glyphs)
                } catch (caught: Throwable) { bodyFailure = caught; throw caught }
                finally {
                    var primary = bodyFailure
                    fun cleanup(action: () -> Unit) {
                        try { action() } catch (caught: Throwable) {
                            val existing = primary
                            if (existing == null) primary = caught else if (existing !== caught) existing.addSuppressed(caught)
                        }
                    }
                    cleanup { entry?.let { restoreOrdinaryNotesOrientation(scenario, it, evidence) } }
                    cleanup {
                        val unchanged = sha256(file) == hash
                        evidence.receipt.put("fixtureBytesPreserved", unchanged)
                        check(unchanged)
                    }
                    if (bodyFailure == null) primary?.let { throw it }
                }
            }
            check(evidence.captures.length() == 3)
            evidence.receipt.put("captureStatus", "captured")
        } catch (caught: Throwable) {
            failure = caught
            evidence.receipt.put("failure", "${caught.javaClass.name}: ${caught.message}")
            throw caught
        } finally {
            workDeadline = null
            try {
                val receipt = File(directory, "receipt.json")
                check(receipt.createNewFile()); receipt.writeText(evidence.receipt.toString(2))
                instrumentation.addResults(Bundle().apply {
                    putString("alldoc.notes.terminal.captures", "cache/${directory.name}")
                    putString("alldoc.notes.terminal.receipt", "cache/${directory.name}/receipt.json")
                })
            } catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup }
        }
    }

    private fun terminalNoteText() = (1..24).joinToString(" ") {
        "Final note paragraph $it keeps the actual reader scrolling through the authored explanation."
    } + " END_NOTE_145"

    /** Only two XML members change; all other decompressed source members remain exact. */
    private fun writeTerminalNotesFixture(file: File, evidence: NotesEvidence) {
        val original = instrumentation.targetContext.assets.open(NOTES_ASSET).use { it.readBytes() }
        fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        check(digest(original) == NOTES_SOURCE_SHA)
        val members = linkedMapOf<String, ByteArray>()
        java.util.zip.ZipInputStream(original.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                check(members.put(entry.name, zip.readBytes()) == null)
                zip.closeEntry()
            }
        }
        val factory = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        fun xml(bytes: ByteArray) = factory.newDocumentBuilder().parse(bytes.inputStream())
        fun encoded(document: org.w3c.dom.Document): ByteArray {
            val output = java.io.ByteArrayOutputStream()
            javax.xml.transform.TransformerFactory.newInstance().newTransformer().transform(
                javax.xml.transform.dom.DOMSource(document), javax.xml.transform.stream.StreamResult(output))
            return output.toByteArray()
        }
        val p = "http://schemas.openxmlformats.org/presentationml/2006/main"
        val a = "http://schemas.openxmlformats.org/drawingml/2006/main"
        val size = xml(members.getValue("ppt/presentation.xml")).getElementsByTagNameNS(p, "sldSz")
        check(size.length == 1)
        val dimensions = size.item(0) as org.w3c.dom.Element
        val width = dimensions.getAttribute("cx").toLong(); val height = dimensions.getAttribute("cy").toLong()
        check(width > 0 && height > 0)
        val slideName = "ppt/slides/slide5.xml"
        val noteName = "ppt/notesSlides/notesSlide5.xml"
        val presentation = xml(members.getValue("ppt/presentation.xml"))
        val slideIds = presentation.getElementsByTagNameNS(p, "sldId"); check(slideIds.length == 5)
        val lastId = (slideIds.item(4) as org.w3c.dom.Element).getAttributeNS(
            "http://schemas.openxmlformats.org/officeDocument/2006/relationships", "id")
        fun relationships(name: String): List<org.w3c.dom.Element> {
            val nodes = xml(members.getValue(name)).getElementsByTagNameNS(
                "http://schemas.openxmlformats.org/package/2006/relationships", "Relationship")
            return (0 until nodes.length).map { nodes.item(it) as org.w3c.dom.Element }
        }
        check(relationships("ppt/_rels/presentation.xml.rels").single { it.getAttribute("Id") == lastId }
            .getAttribute("Target") in setOf("slides/slide5.xml", "/ppt/slides/slide5.xml"))
        check(relationships("ppt/slides/_rels/slide5.xml.rels").single { it.getAttribute("Type").endsWith("/notesSlide") }
            .getAttribute("Target") in setOf("../notesSlides/notesSlide5.xml", "/ppt/notesSlides/notesSlide5.xml"))
        val slide = xml(members.getValue(slideName))
        val ids = slide.getElementsByTagNameNS(p, "cNvPr")
        val id = (0 until ids.length).maxOf { (ids.item(it) as org.w3c.dom.Element).getAttribute("id").toInt() } + 1
        val x = width / 10; val y = height * 94 / 100
        val w = width * 8 / 10; val h = height * 5 / 100
        val shape = xml(("""<p:sp xmlns:p="$p" xmlns:a="$a"><p:nvSpPr><p:cNvPr id="$id" name="Terminal artwork 145"/>""" +
            """<p:cNvSpPr/><p:nvPr/></p:nvSpPr><p:spPr><a:xfrm><a:off x="$x" y="$y"/><a:ext cx="$w" cy="$h"/>""" +
            """</a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:solidFill><a:srgbClr val="D020A0"/>""" +
            """</a:solidFill><a:ln><a:noFill/></a:ln></p:spPr></p:sp>""").toByteArray(Charsets.UTF_8))
        val trees = slide.getElementsByTagNameNS(p, "spTree"); check(trees.length == 1)
        trees.item(0).appendChild(slide.importNode(shape.documentElement, true))
        val note = xml(members.getValue(noteName))
        val texts = note.getElementsByTagNameNS(a, "t")
        val target = (0 until texts.length).map(texts::item).single { it.textContent == fixtureNotes.last() }
        target.textContent = terminalNoteText()
        val replacements = mapOf(slideName to encoded(slide), noteName to encoded(note))
        check(file.createNewFile())
        java.util.zip.ZipOutputStream(file.outputStream()).use { zip ->
            for ((name, bytes) in members) {
                zip.putNextEntry(java.util.zip.ZipEntry(name).apply { time = 0L })
                zip.write(replacements[name] ?: bytes); zip.closeEntry()
            }
        }
        val verified = linkedMapOf<String, ByteArray>()
        java.util.zip.ZipInputStream(file.inputStream()).use { zip ->
            while (true) { val entry = zip.nextEntry ?: break
                check(verified.put(entry.name, zip.readBytes()) == null); zip.closeEntry() }
        }
        check(verified.keys == members.keys)
        for ((name, bytes) in members) check(verified.getValue(name).contentEquals(replacements[name] ?: bytes))
        evidence.receipt.put("fixtureDerivation", JSONObject().put("changedMembers", JSONArray(replacements.keys.toList()))
            .put("slideXmlSha256", digest(replacements.getValue(slideName))).put("noteXmlSha256", digest(replacements.getValue(noteName)))
            .put("unchangedMembers", members.size - 2).put("slideWidthEmu", width).put("slideHeightEmu", height)
            .put("markerEmu", JSONArray(listOf(x, y, w, h))).put("markerRgb", "D020A0")
            .put("terminalTextSha256", digest(terminalNoteText().toByteArray(Charsets.UTF_8))))
    }

    private fun terminalNoteView(activity: MainActivity): TextView? = nativeTestViews(activity.window.decorView)
        .filterIsInstance<NativeReaderNotesPane>().singleOrNull { it.isShown }?.let { pane ->
            nativeTestViews(pane).filterIsInstance<TextView>().singleOrNull { it.isShown && it.text.toString() == terminalNoteText() }
        }

    private fun terminalList(activity: MainActivity, notesPane: Boolean): androidx.recyclerview.widget.RecyclerView {
        OrdinaryMainActivityScope.verify(activity)
        val root = activity.window.decorView
        check(root.hasWindowFocus())
        return if (notesPane) nativeTestViews(nativeTestViews(root).filterIsInstance<NativeReaderNotesPane>().single { it.isShown })
            .filterIsInstance<androidx.recyclerview.widget.RecyclerView>().single { it.isShown }
        else nativeTestViews(root).filterIsInstance<NativeReaderPages>().single { it.isShown }
    }

    private fun scrollTerminalPane(scenario: ActivityScenario<MainActivity>, notesPane: Boolean, evidence: NotesEvidence) {
        var moved = 0
        var done = false
        val until = minOf(checkNotNull(workDeadline), SystemClock.uptimeMillis() + 10_000)
        var scrollSteps = 0
        while (!done && scrollSteps < 64 && SystemClock.uptimeMillis() < until) {
            run {
                checkWorkTime()
                var layoutPending = false
                scenario.onActivity { activity ->
                    val list = terminalList(activity, notesPane)
                    layoutPending = list.isLayoutRequested || list.isComputingLayout || list.hasPendingAdapterUpdates()
                    if (!layoutPending) {
                        if (!list.canScrollVertically(1)) done = true
                        else {
                            val listener = object : androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
                                override fun onScrolled(view: androidx.recyclerview.widget.RecyclerView, dx: Int, dy: Int) { if (dy > 0) moved += dy }
                            }
                            list.addOnScrollListener(listener)
                            scrollSteps++
                            try { list.scrollBy(0, (list.height / 2).coerceAtLeast(1)) }
                            finally { list.removeOnScrollListener(listener) }
                        }
                    }
                }
                if (!done) { instrumentation.waitForIdleSync(); SystemClock.sleep(40) }
            }
        }
        check(done && moved > 0) { "${if (notesPane) "Notes" else "Pages"} must positively scroll to its real terminal edge: moved=$moved" }
        evidence.receipt.put(if (notesPane) "notesScrollPixels" else "documentScrollPixels", moved)
    }

    private data class TerminalFrame(
        val bounds: Rect, val task: Int, val document: Long, val page: Int, val image: Bitmap, val generation: Int,
        val pages: NativeReaderPages, val row: View, val rowBounds: Rect, val geometry: NativePageGeometry,
        val pose: app.smallthingz.alldoc.state.ViewportState, val pane: NativeReaderNotesPane, val paneBounds: Rect,
        val note: TextView, val noteBounds: Rect, val glyphs: List<Rect>, val ink: Int, val marker: Rect,
        val dock: Rect?, val list: androidx.recyclerview.widget.RecyclerView, val listBounds: Rect,
    )

    private fun terminalFrame(activity: MainActivity, hash: String, shown: Boolean): TerminalFrame? {
        OrdinaryMainActivityScope.verify(activity)
        val decor = activity.window.decorView
        if (!decor.isAttachedToWindow || !decor.hasWindowFocus() || !decor.isHardwareAccelerated || decor.isLayoutRequested ||
            activity.resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE) return null
        val origin = IntArray(2).also(decor::getLocationOnScreen)
        fun bounds(view: View): Rect { val at = IntArray(2).also(view::getLocationInWindow)
            return Rect(at[0], at[1], at[0] + view.width, at[1] + view.height) }
        fun exposed(view: View): Rect? = Rect().takeIf { view.isShown && !view.isLayoutRequested && view.getGlobalVisibleRect(it) && !it.isEmpty }
            ?.apply { offset(-origin[0], -origin[1]) }
        val bars = ViewCompat.getRootWindowInsets(decor) ?: return null
        if (bars.isVisible(WindowInsetsCompat.Type.systemBars())) return null
        if (nativeTestViews(decor).any { it.isShown && it.animation?.hasEnded() == false }) return null
        val model = ViewModelProvider(activity)[ReaderModel::class.java]
        assertNull(model.error)
        val image = model.bitmap ?: return null
        if (image.isRecycled || model.documentHash != hash || model.page != 4 || model.loading || model.pageLoading ||
            model.notesLoading || !model.notesVisible || model.horizontalPages || model.textMode) return null
        val pages = terminalList(activity, false) as NativeReaderPages
        val list = terminalList(activity, true)
        if (list.isLayoutRequested || list.isComputingLayout || list.hasPendingAdapterUpdates() || list.canScrollVertically(1) ||
            pages.isLayoutRequested || pages.isComputingLayout || pages.hasPendingAdapterUpdates() || pages.canScrollVertically(1) ||
            pages.displayedPageBitmap(4) !== image) return null
        val row = pages.layoutManager?.findViewByPosition(4) ?: return null
        if (row.parent !== pages || row.windowToken !== decor.windowToken || pages.getChildAdapterPosition(row) != 4) return null
        val geometry = pages.pageGeometry(4) ?: return null
        val pose = pages.displayedPagePose(4) ?: return null
        if (pose != model.viewport || pose.rotation != 0 || geometry.rotation != 0 ||
            geometry.source != android.graphics.RectF(0f, 0f, 1f, geometry.fullHeight)) return null
        val pane = nativeTestViews(decor).filterIsInstance<NativeReaderNotesPane>().single { it.isShown }
        val note = terminalNoteView(activity) ?: return null
        val layout = note.layout ?: return null
        val markerText = "END_NOTE_145"
        val start = note.text.length - markerText.length
        val line = layout.getLineForOffset(start)
        if (line != layout.lineCount - 1 || layout.getLineForOffset(note.text.length - 1) != line) return null
        val noteRect = bounds(note)
        val glyphs = markerText.indices.filter { !markerText[it].isWhitespace() }.map { characterIndex ->
            val x1 = layout.getPrimaryHorizontal(start + characterIndex); val x2 = layout.getPrimaryHorizontal(start + characterIndex + 1)
            Rect(kotlin.math.floor(minOf(x1, x2)).toInt(), layout.getLineTop(line),
                kotlin.math.ceil(maxOf(x1, x2)).toInt(), layout.getLineBottom(line)).apply {
                offset(noteRect.left + note.totalPaddingLeft - note.scrollX, noteRect.top + note.totalPaddingTop - note.scrollY)
            }
        }
        val rowRect = bounds(row)
        val a = geometry.itemAt(.1f, geometry.fullHeight * .94f)
        val b = geometry.itemAt(.9f, geometry.fullHeight * .99f)
        val marker = Rect(kotlin.math.ceil(a.x).toInt() + rowRect.left, kotlin.math.ceil(a.y).toInt() + rowRect.top,
            kotlin.math.floor(b.x).toInt() + rowRect.left, kotlin.math.floor(b.y).toInt() + rowRect.top)
        val chrome = nativeTestViews(decor).filterIsInstance<NativeDocumentChrome>().single { it.isShown }
        val dock = Rect().takeIf(chrome::visibleDockBounds)?.apply { offset(-origin[0], -origin[1]) }
        if ((dock != null) != shown) return null
        val pageVisible = exposed(pages) ?: return null
        val noteVisible = exposed(note) ?: return null
        val listVisible = exposed(list) ?: return null
        val paneRect = bounds(pane)
        if (paneRect.left < bounds(pages).right || marker.width() < 20 || marker.height() < 8 ||
            !pageVisible.contains(marker) || glyphs.any { it.isEmpty || !noteVisible.contains(it) || !listVisible.contains(it) }) return null
        if (dock != null && (marker.bottom >= dock.top || glyphs.any { it.bottom >= dock.top })) return null
        // Fixed header/dock clearances, independent of screenshot bookkeeping rectangles.
        val clearTop = maxOf(bounds(pages).top + pages.paddingTop, paneRect.top + pane.paddingTop)
        if (marker.top < clearTop || glyphs.any { it.top < clearTop }) return null
        return TerminalFrame(Rect(0, 0, decor.width, decor.height), activity.taskId, model.documentId, model.page,
            image, image.generationId, pages, row, rowRect, geometry, pose, pane, paneRect, note, noteRect,
            glyphs, note.currentTextColor, marker, dock, list, bounds(list))
    }

    private fun captureTerminalNotes(scenario: ActivityScenario<MainActivity>, hash: String, phase: String,
        shown: Boolean, evidence: NotesEvidence): TerminalFrame {
        var settled: TerminalFrame? = null
        var stable = 0
        await(detail = { "$phase actual final slide and last note line above chrome; stable=$stable" }) {
            var current: TerminalFrame? = null
            scenario.onActivity { current = terminalFrame(it, hash, shown) }
            stable = if (current != null && current == settled) stable + 1 else 0
            settled = current
            stable >= 3
        }
        val expected = checkNotNull(settled)
        lateinit var decor: View
        scenario.onActivity { decor = it.window.decorView }
        val image = copyOwnedCommittedWindow(scenario, decor, phase, TerminalFrame::bounds,
            minOf(checkNotNull(workDeadline), SystemClock.uptimeMillis() + 3_000), { OrdinaryMainActivityScope.verify(it) }) {
            terminalFrame(it, hash, shown)?.also { observed -> check(observed == expected) { "$phase geometry changed before committed capture" } }
        }
        try {
            fun near(actual: Int, color: Int, tolerance: Int): Boolean =
                kotlin.math.abs(android.graphics.Color.red(actual) - android.graphics.Color.red(color)) <= tolerance &&
                kotlin.math.abs(android.graphics.Color.green(actual) - android.graphics.Color.green(color)) <= tolerance &&
                kotlin.math.abs(android.graphics.Color.blue(actual) - android.graphics.Color.blue(color)) <= tolerance
            val patch = Rect(expected.marker).apply { inset(3, 3) }
            var authored = 0; var samples = 0
            for (y in patch.top until patch.bottom step 2) for (x in patch.left until patch.right step 2) {
                samples++; if (near(image.getPixel(x, y), 0xffd020a0.toInt(), 3)) authored++
            }
            check(samples >= 20 && authored * 100 >= samples * 95) { "$phase missing authored terminal artwork $authored/$samples" }
            val glyphInk = expected.glyphs.map { rect ->
                var ink = 0; var background = 0
                for (y in rect.top until rect.bottom) for (x in rect.left until rect.right) {
                    val pixel = image.getPixel(x, y)
                    if (near(pixel, expected.ink, 24)) ink++ else if (!near(pixel, expected.ink, 80)) background++
                }
                check(ink >= 3 && background >= 3) { "$phase final note glyph lacks rendered contrasting ink: $rect ink=$ink background=$background" }
                ink
            }
            val png = File(evidence.directory, "$phase.png"); check(png.createNewFile())
            png.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            fun rect(value: Rect) = JSONArray(listOf(value.left, value.top, value.right, value.bottom))
            evidence.captures.put(JSONObject().put("phase", phase).put("method", "Window PixelCopy after frame commit")
                .put("png", png.name).put("pngBytes", png.length()).put("pngSha256", sha256(png))
                .put("width", image.width).put("height", image.height).put("sourceSha256", hash)
                .put("page", 5).put("mode", "Normal").put("dock", expected.dock?.let(::rect) ?: JSONObject.NULL)
                .put("row", rect(expected.rowBounds)).put("pane", rect(expected.paneBounds))
                .put("marker", rect(expected.marker)).put("markerMatched", authored).put("markerSamples", samples)
                .put("terminalGlyphRects", JSONArray(expected.glyphs.map(::rect))).put("terminalGlyphInk", JSONArray(glyphInk))
                .put("zoom", expected.pose.zoom).put("rotation", expected.pose.rotation).put("scale", expected.geometry.scale)
                .put("pageWidth", expected.rowBounds.width()).put("pageHeight", expected.rowBounds.height()))
            return expected
        } finally { image.recycle() }
    }

    private fun assertTerminalDimensions(before: TerminalFrame, after: TerminalFrame) {
        assertEquals(before.document, after.document); assertEquals(before.page, after.page)
        assertEquals(before.pose, after.pose)
        assertEquals(before.rowBounds.width(), after.rowBounds.width()); assertEquals(before.rowBounds.height(), after.rowBounds.height())
        assertEquals(before.geometry.source, after.geometry.source)
        assertEquals(before.geometry.scale, after.geometry.scale, 0f)
        assertEquals(before.geometry.rotation, after.geometry.rotation)
        assertEquals(before.paneBounds, after.paneBounds)
    }

    private data class NotesOrientation(
        val requestedOrientation: Int, val configuration: Int, val displayRotation: Int,
        val decorWidth: Int, val decorHeight: Int,
    ) {
        fun sameGeometryAs(other: NotesOrientation) = configuration == other.configuration &&
            displayRotation == other.displayRotation && decorWidth == other.decorWidth && decorHeight == other.decorHeight

        fun json() = JSONObject().put("requestedOrientation", requestedOrientation).put("configuration", configuration)
            .put("displayRotation", displayRotation).put("decorWidth", decorWidth).put("decorHeight", decorHeight)
    }

    private fun notesOrientation(activity: MainActivity): NotesOrientation {
        val decor = activity.window.decorView
        val display = checkNotNull(decor.display) { "Owned Notes decor has no display" }
        return NotesOrientation(activity.requestedOrientation, activity.resources.configuration.orientation,
            display.rotation, decor.width, decor.height)
    }

    private fun restoreOrdinaryNotesOrientation(
        scenario: ActivityScenario<MainActivity>, original: NotesOrientation, evidence: NotesEvidence,
    ) {
        // Releasing an UNSPECIFIED request can leave the display at the last forced angle.
        // Hold the explicit portrait request on the owned Activity until its task closes.
        val request = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        val restoration = JSONObject().put("baseline", original.json()).put("restoreRequest", request)
            .put("status", "incomplete")
        evidence.receipt.put("orientationRestore", restoration)
        val until = SystemClock.uptimeMillis() + 3_000
        var failure: Throwable? = null
        try {
            OrdinaryMainActivityScope.retireNotesOrientation()
            scenario.onActivity {
                OrdinaryMainActivityScope.requestNotesOrientation(it, request, original.configuration, until)
            }
            var stable = 0
            while (stable < 2 && SystemClock.uptimeMillis() < until) {
                scenario.onActivity {
                    val observed = notesOrientation(it)
                    val ready = OrdinaryMainActivityScope.notesOrientationReady(it, request, original.configuration)
                    restoration.put("lastObserved", observed.json()).put("ownedActivityReady", ready)
                    stable = if (SystemClock.uptimeMillis() < until && ready && observed.sameGeometryAs(original)) {
                        stable + 1
                    } else 0
                }
                if (stable < 2) SystemClock.sleep(40)
            }
            assertTrue("Original physical Notes orientation did not settle: $restoration", stable == 2)
        } catch (caught: Throwable) {
            failure = caught
            throw caught
        } finally {
            try { OrdinaryMainActivityScope.retireNotesOrientation() }
            catch (retirement: Throwable) {
                failure?.addSuppressed(retirement) ?: throw retirement
            }
        }
        restoration.put("status", "settled")
    }

    @SdkSuppress(minSdkVersion = 30)
    @Test fun warningOnlyAndTruncatedNotesRemainReachableButEmptySuccessStaysHidden() {
        val context = instrumentation.targetContext
        val file = File(context.cacheDir, "notes-warning-${UUID.randomUUID()}.pdf")
        writeReaderPdf(file)
        try {
            withReader { scenario ->
                scenario.onActivity { ViewModelProvider(it)[ReaderModel::class.java].open(Uri.fromFile(file)) }
                await {
                    var ready = false
                    scenario.onActivity { val model = ViewModelProvider(it)[ReaderModel::class.java]
                        assertNull(model.error)
                        ready = model.bitmap != null && !model.notesLoading && !model.contentsLoading
                    }
                    ready && readingControlsVisible()
                }
                assertFalse(visible("Notes"))
                fun publish(value: DocumentNotes) = scenario.onActivity {
                    val model = ViewModelProvider(it)[ReaderModel::class.java]
                    assertTrue(requireNotNull(model.info).supportsNotes)
                    ReaderModel::class.java.getDeclaredMethod("setNotes", DocumentNotes::class.java)
                        .apply { isAccessible = true }.invoke(model, value)
                }
                publish(DocumentNotes(warnings = listOf("Controlled notes failure.")))
                await { visible("Notes") }
                clickLabel("Notes")
                await { visible("Controlled notes failure.") }
                publish(DocumentNotes(truncated = true))
                await { visible("Some note content was omitted.") && !visible("Retained note.") && !visible("Controlled notes failure.") }
                publish(DocumentNotes(listOf(DocumentNote("Retained note.")), truncated = true,
                    warnings = listOf("Some note authors or locations were shortened.")))
                await { visible("Retained note.") && visible("Some note content was omitted.") &&
                    visible("Some note authors or locations were shortened.") && !visible("Controlled notes failure.") }
                clickLabel("Notes")
                await { !visible("Some note content was omitted.") && visible("Notes") }
                publish(DocumentNotes())
                await { !visible("Notes") }
            }
        } finally { file.delete() }
    }

    @SdkSuppress(minSdkVersion = 30)
    @Test fun failedContentsDiscoveryStaysReachableUntilAnExplicitSuccessfulRetry() {
        val context = instrumentation.targetContext
        val file = File(context.cacheDir, "contents-retry-${UUID.randomUUID()}.pdf")
        writeReaderPdf(file, marker = file.name)
        val loaded = ReaderModel::class.java.getDeclaredField("contentsLoaded").apply { isAccessible = true }
        val failure = "Controlled contents failure."
        try {
            withReader { scenario ->
                scenario.onActivity { ViewModelProvider(it)[ReaderModel::class.java].open(Uri.fromFile(file)) }
                await {
                    var ready = false
                    scenario.onActivity { val model = ViewModelProvider(it)[ReaderModel::class.java]
                        assertNull(model.error)
                        ready = model.bitmap != null && loaded.getBoolean(model) && !model.contentsLoading
                    }
                    ready && readingControlsVisible()
                }
                assertFalse("Confirmed empty contents must remain hidden", visible("Contents"))
                // Inject only the failed-discovery state. Retry still calls the real PDF session.
                scenario.onActivity {
                    val model = ViewModelProvider(it)[ReaderModel::class.java]
                    assertTrue(requireNotNull(model.info).supportsOutline)
                    assertTrue(model.outline.isEmpty())
                    loaded.setBoolean(model, false)
                    ReaderModel::class.java.getDeclaredMethod("setContentsError", String::class.java)
                        .apply { isAccessible = true }.invoke(model, failure)
                }
                fun assertFailureRetained() = scenario.onActivity { val model = ViewModelProvider(it)[ReaderModel::class.java]
                    assertEquals("Returning to the reader must preserve the failure", failure, model.contentsError)
                    assertFalse("Returning must not silently retry contents", loaded.getBoolean(model))
                    assertFalse(model.contentsLoading)
                }
                clickLabel("Home")
                await { visible("Recents") && visible(file.name) }
                clickLabel(file.name)
                await { readingControlsVisible() }
                assertFailureRetained()
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
                await { readingControlsVisible() }
                assertFailureRetained()
                clickLabel("Contents")
                await { visible(failure) && visible("Retry") }
                scenario.onActivity { val model = ViewModelProvider(it)[ReaderModel::class.java]
                    assertEquals("Opening the panel must preserve the failure", failure, model.contentsError)
                    assertFalse("Opening the panel must not silently retry", loaded.getBoolean(model))
                }
                clickLabel("Retry")
                await {
                    var finished = false
                    scenario.onActivity { val model = ViewModelProvider(it)[ReaderModel::class.java]
                        finished = loaded.getBoolean(model) && !model.contentsLoading && model.contentsError == null
                    }
                    finished && visible("No contents") && !visible(failure) && !visible("Retry")
                }
                val windows = checkNotNull(ownedWindows)
                assertNotNull("Back must reach the focused Contents dialog", windows.dispatcher(dialog = true))
                windows.back()
                await(detail = { "readingControls=${visible("Reading appearance")}, emptyPanel=${visible("No contents")}, contents=${visible("Contents")}" }) {
                    visible("Reading appearance") && !visible("No contents") && !visible("Contents")
                }
                scenario.onActivity { val model = ViewModelProvider(it)[ReaderModel::class.java]
                    assertTrue("Dismissing Contents must keep the reader open", model.readerVisible)
                    assertEquals(file.name, model.currentTitle)
                    assertTrue(loaded.getBoolean(model))
                    assertNull(model.contentsError)
                }
            }
        } finally { file.delete() }
    }

    @SdkSuppress(minSdkVersion = 30)
    @Test fun notesKeyboardTraversalKeepsItsSuccessorAcrossTheChromeTimeout() {
        val context = instrumentation.targetContext
        val slides = File(context.cacheDir, "notes-keyboard-${UUID.randomUUID()}.pptx")
        context.assets.open("examples/office/office-guide.pptx").use { source ->
            slides.outputStream().use { source.copyTo(it) }
        }
        try { withReader { scenario ->
            scenario.onActivity { activity -> ViewModelProvider(activity)[ReaderModel::class.java].apply {
                open(Uri.fromFile(slides))
            } }
            await {
                var ready = false
                scenario.onActivity { activity -> val model = ViewModelProvider(activity)[ReaderModel::class.java]
                    assertNull(model.error)
                    ready = model.info != null && !model.loading && !model.notesLoading && model.bitmap != null
                }
                ready && readingControlsVisible() && visible("Notes")
            }
            scenario.onActivity { activity -> ViewModelProvider(activity)[ReaderModel::class.java].apply {
                choosePageView(false)
                updateViewport(app.smallthingz.alldoc.state.ViewportState())
                goToPage(0)
                setNotesVisible(false)
            } }
            clickLabel("Notes")
            clickLabel("Show all notes")
            await { visible("Page 2") && visible("Speaker note 2: Normal view scrolls from top to bottom.") }

            data class Focus(val id: Any, val label: String, val notes: Boolean)
            fun focus(): Focus? {
                var result: Focus? = null
                scenario.onActivity { activity ->
                    ReaderActivityDisplayScope.verify(activity)
                    val decor = activity.window.decorView
                    val nativeFocus = decor.findFocus()
                    if (nativeFocus != null && nativeFocus !== decor &&
                        nativeFocus.isAttachedToWindow) {
                        val visible = Rect()
                        if (!nativeFocus.isAttachedToWindow || !nativeFocus.isShown ||
                            !nativeFocus.getGlobalVisibleRect(visible) || visible.isEmpty) return@onActivity
                        var ancestor: View? = nativeFocus
                        var notes = false
                        var depth = 0
                        while (ancestor != null && ancestor !== decor) {
                            check(++depth <= 128) { "Owned Notes focus ancestry exceeded its bound" }
                            notes = notes || ancestor is NativeReaderNoteView
                            ancestor = ancestor.parent as? View
                        }
                        check(ancestor === decor) { "Keyboard focus escaped the owned reader Window" }
                        val label = listOfNotNull((nativeFocus as? TextView)?.text?.toString(),
                            nativeFocus.contentDescription?.toString()).filter(String::isNotEmpty)
                            .distinct().joinToString(" | ")
                        // Keep the actual View identity: recycled IDs and labels are not
                        // evidence that ShiftTab returned to the same focused control.
                        result = Focus(nativeFocus, label, notes)
                        return@onActivity
                    }
                }
                return result
            }
            fun tab(backward: Boolean = false) {
                val previousFocus = focus()
                var beganInTouchMode = false
                scenario.onActivity { activity ->
                    ReaderActivityDisplayScope.verify(activity)
                    val view = activity.window.decorView
                    check(view.isAttachedToWindow && view.hasWindowFocus())
                    beganInTouchMode = view.isInTouchMode
                    val now = SystemClock.uptimeMillis()
                    val meta = if (backward) android.view.KeyEvent.META_SHIFT_ON else 0
                    fun key(action: Int) = android.view.KeyEvent(now, SystemClock.uptimeMillis(), action,
                        android.view.KeyEvent.KEYCODE_TAB, 0, meta,
                        android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, android.view.InputDevice.SOURCE_KEYBOARD)
                    // Route through this Window's real ViewRoot input stages. Direct view
                    // dispatch skips normal keyboard entry out of touch mode and leaves
                    // SystemDefined Material buttons ineligible for keyboard focus.
                    instrumentation.sendStatus(2, Bundle().apply { putString("stream",
                        "[notes-key-entry] backward=$backward touchModeBefore=${view.isInTouchMode}\n") })
                    try { activity.window.injectInputEvent(key(android.view.KeyEvent.ACTION_DOWN)) }
                    finally { activity.window.injectInputEvent(key(android.view.KeyEvent.ACTION_UP)) }
                    // ViewRoot owns the queued events and recycles them after dispatch.
                }
                // IME processing may outlive main-thread idle. Observe actual traversal,
                // not a guessed delay or a chosen destination. The first navigation key
                // may only leave touch mode while retaining an existing host focus.
                await(detail = { "Tab backward=$backward beganInTouchMode=$beganInTouchMode before=$previousFocus current=${focus()}" }) {
                    var keyboard = false
                    scenario.onActivity { activity ->
                        ReaderActivityDisplayScope.verify(activity)
                        val view = activity.window.decorView
                        check(view.isAttachedToWindow && view.hasWindowFocus())
                        keyboard = !view.isInTouchMode
                    }
                    val current = focus()
                    keyboard && current != null && (beganInTouchMode || current.id != previousFocus?.id)
                }
            }
            var source: Focus? = null
            for (step in 0 until 32) {
                tab()
                val current = focus()
                instrumentation.sendStatus(2, Bundle().apply { putString("stream", "[notes-tab] step=$step focus=$current\n") })
                if (current?.notes == true && current.label == "Page 2") { source = current; break }
            }
            val noteButton = requireNotNull(source) { "Natural Tab never focused the nonterminal Notes Page 2 button; current=${focus()}" }
            tab()
            val successor = requireNotNull(focus()) { "Quick Tab lost focus after $noteButton" }
            assertTrue("Quick next Tab must stay in Notes: $successor", successor.notes)
            assertNotEquals("Quick Tab must leave Page 2", noteButton.id, successor.id)
            tab(backward = true)
            assertEquals("ShiftTab must return to the same actual Notes button", noteButton, focus())

            val accessibility = context.getSystemService(android.view.accessibility.AccessibilityManager::class.java)
            assertFalse("Touch exploration deliberately pins chrome; this keyboard-timeout case requires it off",
                accessibility.isTouchExplorationEnabled)
            val timeout = accessibility.getRecommendedTimeoutMillis(5000,
                android.view.accessibility.AccessibilityManager.FLAG_CONTENT_ICONS or
                    android.view.accessibility.AccessibilityManager.FLAG_CONTENT_TEXT or
                    android.view.accessibility.AccessibilityManager.FLAG_CONTENT_CONTROLS).toLong()
            val deadline = SystemClock.uptimeMillis() + timeout + 300L
            while (SystemClock.uptimeMillis() < deadline) {
                SystemClock.sleep(minOf(100L, deadline - SystemClock.uptimeMillis()).coerceAtLeast(1L))
                assertEquals("Notes focus changed during the real chrome timeout", noteButton, focus())
            }
            // Do not reveal, pin, hide, activate or directly focus anything during the wait.
            val chromeAfterTimeout = visible("Home")
            tab()
            assertEquals("Timed Notes Tab must have the same successor as quick Tab, not restart at Home", successor, focus())
            assertTrue("Actual keyboard focus in Notes must hold its reader chrome", chromeAfterTimeout)
        } } finally { slides.delete() }
    }

    private fun withReader(ordinary: Boolean = false, block: (ActivityScenario<MainActivity>) -> Unit) {
        val run = { scenario: ActivityScenario<MainActivity> ->
            ReaderActivityWindows(scenario, ordinary = ordinary).use { windows ->
                check(ownedWindows == null)
                ownedWindows = windows
                try { block(scenario) } finally { ownedWindows = null }
            }
        }
        if (ordinary) persistence.runOrdinaryFullscreen(run)
        else persistence.run(Intent(instrumentation.targetContext, MainActivity::class.java).setAction(Intent.ACTION_MAIN), run)
    }

    private class NotesEvidence(val directory: File, nonce: String, selector: String =
        "app.smallthingz.alldoc.ui.NativeNotesIntegrationTest#actualNotesUseTheToolbarToggleAndEmptyDocumentsHideNotesAndContents") {
        val captures = JSONArray()
        val receipt = JSONObject().put("schema", 1)
            .put("selector", selector)
            .put("nonce", nonce).put("fixture", NOTES_ASSET).put("sourceSha256", NOTES_SOURCE_SHA)
            .put("captureStatus", "incomplete_or_failed").put("captures", captures)
    }

    private fun captureReaderWindow(scenario: ActivityScenario<MainActivity>): Bitmap {
        val completed = CountDownLatch(1)
        val result = AtomicInteger(-1)
        var image: Bitmap? = null
        try {
            scenario.onActivity { activity ->
                ReaderActivityDisplayScope.verify(activity)
                val decor = activity.window.decorView
                val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
                image = bitmap
                PixelCopy.request(activity.window, bitmap,
                    { status -> result.set(status); completed.countDown() }, Handler(Looper.getMainLooper()))
            }
            completed.await()
            assertEquals("The owned Notes window must be captured", PixelCopy.SUCCESS, result.get())
            return requireNotNull(image)
        } catch (failure: Throwable) { image?.recycle(); throw failure }
    }

    /** Opt-in evidence from the actual reader; no global rotation or production-only test hook. */
    private fun captureNotes(scenario: ActivityScenario<MainActivity>, source: File, folder: File, landscape: Boolean,
        evidence: NotesEvidence?) {
        val orientation = if (landscape) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
        val stem = if (landscape) "landscape" else "portrait"
        var previous: Triple<Int, Rect, Rect>? = null
        var stable = 0
        var pending = "unobserved"
        fun readyPage(): Int? {
            var page: Int? = null
            scenario.onActivity { activity ->
                val model = ViewModelProvider(activity)[ReaderModel::class.java]
                assertNull(model.error)
                val observedOrientation = activity.resources.configuration.orientation
                val modelReady = model.bitmap != null && !model.pageLoading && !model.notesLoading &&
                    model.notesVisible && !model.textMode && !model.horizontalPages &&
                    model.info?.pageCount == fixtureNotes.size && model.page in fixtureNotes.indices
                val insets = ViewCompat.getRootWindowInsets(activity.window.decorView)
                val status = insets?.isVisible(WindowInsetsCompat.Type.statusBars())
                val navigation = insets?.isVisible(WindowInsetsCompat.Type.navigationBars())
                val caption = insets?.isVisible(WindowInsetsCompat.Type.captionBar())
                pending = when {
                    observedOrientation != orientation -> "orientation=$observedOrientation, expected=$orientation"
                    !modelReady -> "model page=${model.page}, count=${model.info?.pageCount}, bitmap=${model.bitmap != null}, " +
                        "pageLoading=${model.pageLoading}, notesLoading=${model.notesLoading}, notesVisible=${model.notesVisible}, " +
                        "text=${model.textMode}, present=${model.horizontalPages}"
                    status != false || navigation != false || caption != false ->
                        "bars visible status=$status, navigation=$navigation, caption=$caption"
                    else -> {
                        page = model.page
                        "reader ready"
                    }
                }
            }
            return page
        }
        // The current chrome installs its action on the actual pages node. Fullscreen
        // remains an independent window-insets check, not an accessibility label.
        fun pageBounds(): Rect? = labelBounds("Document pages") { node ->
            node.actionList.any { action ->
                val label = action.label?.toString()
                label == "Show reading controls" || label == "Hide reading controls"
            }
        }
        await(detail = {
            "phase=$stem, pending=$pending, stableSamples=$stable".also {
                evidence?.receipt?.put("captureReadinessFailure", it)
            }
        }) {
            val page = readyPage()
            val current = page?.let { index ->
                val document = pageBounds()
                val note = labelBounds(fixtureNotes[index])
                pending = when {
                    document == null -> "document pages node with reading-controls action"
                    note == null -> "speaker note bounds at page=$index"
                    else -> "stable bounds at page=$index"
                }
                if (document != null && note != null) Triple(index, document, note) else null
            }
            stable = if (current != null && current == previous) stable + 1 else 0
            previous = current
            stable >= 3
        }
        val captured = requireNotNull(previous)
        val (page, document, note) = captured
        if (landscape) assertTrue("Actual speaker notes must be right of the reader", note.left >= document.right)
        else assertTrue("Actual speaker notes must be below the reader", note.top >= document.bottom)
        fun assertUnchanged() {
            assertEquals("Capture must keep its displayed page and actual reading mode", page, readyPage())
            assertEquals(document, pageBounds())
            assertEquals(note, labelBounds(fixtureNotes[page]))
        }
        assertUnchanged()
        val screenshot = if (evidence == null) captureReaderWindow(scenario)
            else captureOrdinaryNotesWindow(scenario, stem, orientation, page)
        try {
            assertUnchanged()
            if (evidence != null) assertTrue("The captured window must have the requested physical orientation",
                if (landscape) screenshot.width > screenshot.height else screenshot.height > screenshot.width)
            if (!landscape) assertTrue("One short speaker note must not reserve a third of the screen",
                document.height() > screenshot.height * .75f)
            val png = File(folder, "$stem.png")
            val metadata = File(folder, "$stem.json")
            var ownsPng = false
            var ownsMetadata = false
            try {
                check(png.createNewFile())
                ownsPng = true
                png.outputStream().use { check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                val capture = JSONObject().apply {
                    put("version", BuildConfig.VERSION_NAME)
                    put("fixture", NOTES_ASSET); put("fixtureSha256", sha256(source))
                    put("orientation", stem); put("width", screenshot.width); put("height", screenshot.height)
                    put("documentBounds", document.flattenToString()); put("noteBounds", note.flattenToString())
                    put("page", page + 1); put("pageCount", fixtureNotes.size)
                    put("speakerText", fixtureNotes[page]); put("mode", "Normal"); put("fullscreen", true)
                }
                check(metadata.createNewFile())
                ownsMetadata = true
                metadata.writeText(capture.toString(2))
                evidence?.captures?.put(capture.put("phase", stem).put("png", png.name).put("pngBytes", png.length())
                    .put("pngSha256", sha256(png)).put("metadata", metadata.name).put("metadataBytes", metadata.length())
                    .put("metadataSha256", sha256(metadata)).put("method", "Window PixelCopy after frame commit"))
            } catch (failure: Throwable) {
                if (ownsMetadata && !metadata.delete()) failure.addSuppressed(IllegalStateException("Incomplete Notes metadata retained"))
                if (ownsPng && !png.delete()) failure.addSuppressed(IllegalStateException("Incomplete Notes PNG retained"))
                throw failure
            }
        } finally { screenshot.recycle() }
    }

    private data class NotesFrame(val bounds: Rect, val task: Int, val document: Long, val page: Int,
        val bitmap: Bitmap, val bitmapGeneration: Int, val pages: View, val row: View, val rowBounds: Rect,
        val exposedPage: Rect,
        val note: View, val exposedNote: Rect)

    private fun captureOrdinaryNotesWindow(scenario: ActivityScenario<MainActivity>, phase: String,
        orientation: Int, page: Int): Bitmap {
        lateinit var decor: View
        scenario.onActivity {
            OrdinaryMainActivityScope.verify(it)
            decor = it.window.decorView
            check(decor.isAttachedToWindow && decor.hasWindowFocus() && decor.isHardwareAccelerated)
        }
        fun bounds(view: View): Rect {
            val at = IntArray(2).also(view::getLocationInWindow)
            return Rect(at[0], at[1], at[0] + view.width, at[1] + view.height)
        }
        val deadline = minOf(checkNotNull(workDeadline), SystemClock.uptimeMillis() + 3_000)
        fun exposed(view: View): Rect? {
            val out = Rect()
            return out.takeIf { view.isShown && !view.isLayoutRequested && view.getGlobalVisibleRect(it) && !it.isEmpty }
        }
        return copyOwnedCommittedWindow(scenario, decor, phase, NotesFrame::bounds, deadline, {
            check(SystemClock.uptimeMillis() < deadline) { "$phase frame/copy deadline elapsed" }
            OrdinaryMainActivityScope.verify(it)
        }) { activity ->
            check(activity.window.decorView === decor)
            if (!decor.isAttachedToWindow || !decor.isShown || !decor.hasWindowFocus() || decor.isLayoutRequested ||
                activity.resources.configuration.orientation != orientation) return@copyOwnedCommittedWindow null
            val model = ViewModelProvider(activity)[ReaderModel::class.java]
            assertNull(model.error)
            val image = model.bitmap
            if (model.documentHash != NOTES_SOURCE_SHA || model.page != page || image == null || image.isRecycled ||
                model.loading || model.pageLoading || model.notesLoading || !model.notesVisible ||
                model.textMode || model.horizontalPages) return@copyOwnedCommittedWindow null
            val insets = ViewCompat.getRootWindowInsets(decor) ?: return@copyOwnedCommittedWindow null
            if (insets.isVisible(WindowInsetsCompat.Type.statusBars()) || insets.isVisible(WindowInsetsCompat.Type.navigationBars()) ||
                insets.isVisible(WindowInsetsCompat.Type.captionBar())) return@copyOwnedCommittedWindow null
            val pages = nativeTestViews(decor).filterIsInstance<NativeReaderPages>().singleOrNull { it.isShown }
                ?: return@copyOwnedCommittedWindow null
            val pane = nativeTestViews(decor).filterIsInstance<NativeReaderNotesPane>().singleOrNull { it.isShown }
                ?: return@copyOwnedCommittedWindow null
            val note = nativeTestViews(pane).filterIsInstance<TextView>()
                .singleOrNull { it.isShown && it.text.toString() == fixtureNotes[page] }
                ?: return@copyOwnedCommittedWindow null
            if (pages.isLayoutRequested || pages.isComputingLayout || pages.hasPendingAdapterUpdates() ||
                pages.displayedPageBitmap(page) !== image) return@copyOwnedCommittedWindow null
            val row = pages.layoutManager?.findViewByPosition(page)?.takeIf {
                it.parent === pages && pages.getChildAdapterPosition(it) == page && it.windowToken === decor.windowToken
            } ?: return@copyOwnedCommittedWindow null
            val pageRect = exposed(row) ?: return@copyOwnedCommittedWindow null
            val noteRect = exposed(note) ?: return@copyOwnedCommittedWindow null
            NotesFrame(bounds(decor), activity.taskId, model.documentId, page, image, image.generationId,
                pages, row, bounds(row), pageRect, note, noteRect)
        }
    }

    private fun labelBounds(label: String, matches: (AccessibilityNodeInfo) -> Boolean = { true }): Rect? {
        var result: Rect? = null
        visit { node ->
            if (node.isVisibleToUser && (node.text?.toString() == label || node.contentDescription?.toString() == label) &&
                matches(node)) {
                result = Rect().also(node::getBoundsInScreen); true
            } else false
        }
        return result
    }

    private fun visible(text: String): Boolean = visit { it.isVisibleToUser &&
        (it.text?.toString() == text || it.contentDescription?.toString() == text) }

    private fun scrollBackTo(label: String) = await {
        if (visible(label)) true else {
            visit { it.isVisibleToUser && it.isScrollable &&
                it.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) }
            false
        }
    }

    private fun clickLabel(label: String) = await(detail = {
        "action=$label, visible=${visible(label)}, controlsHidden=${visit { node ->
            node.isVisibleToUser && node.actionList.any { it.label?.toString() == "Show reading controls" }
        }}"
    }) {
        if (visit { node -> node.isVisibleToUser &&
            (node.text?.toString() == label || node.contentDescription?.toString() == label) && click(node) }) true
        else { revealControls(); false }
    }

    private fun revealControls() = visit { node ->
        node.actionList.firstOrNull { it.label?.toString() == "Show reading controls" }
            ?.let { node.performAction(it.id) } ?: false
    }

    private fun readingControlsVisible(): Boolean {
        if (visible("Reading appearance")) return true
        revealControls()
        return false
    }

    private fun await(scroll: Boolean = false, detail: () -> String = { "" }, limit: Long = Long.MAX_VALUE,
        ready: () -> Boolean) {
        val deadline = minOf(SystemClock.uptimeMillis() + 10_000, workDeadline ?: Long.MAX_VALUE, limit)
        while (SystemClock.uptimeMillis() < deadline) {
            instrumentation.waitForIdleSync()
            if (ready()) {
                checkWorkTime()
                check(SystemClock.uptimeMillis() < limit) { "Notes orientation deadline elapsed" }
                return
            }
            if (scroll) visit { it.isVisibleToUser && it.isScrollable &&
                it.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) }
            SystemClock.sleep(40)
        }
        checkWorkTime()
        fail("Notes UI did not expose the expected state; ${detail()}")
    }

    private fun checkWorkTime() {
        workDeadline?.let { check(SystemClock.uptimeMillis() < it) { "Ordinary Notes work deadline elapsed" } }
    }

    private fun visit(action: (AccessibilityNodeInfo) -> Boolean): Boolean {
        checkWorkTime()
        return checkNotNull(ownedWindows) { "Notes queries require their current owned reader window" }
            .visitRoot { root -> visit(root, 0, action) }
    }

    @Suppress("DEPRECATION")
    private fun visit(node: AccessibilityNodeInfo, depth: Int, action: (AccessibilityNodeInfo) -> Boolean): Boolean {
        checkWorkTime()
        if (depth > 24 || !node.refresh()) return false
        if (node.packageName?.toString() == "app.smallthingz.alldoc" && action(node)) return true
        for (index in 0 until minOf(node.childCount, 64)) {
            val child = node.getChild(index) ?: continue
            try { if (visit(child, depth + 1, action)) return true } finally { child.recycle() }
        }
        return false
    }

    @Suppress("DEPRECATION")
    private fun click(node: AccessibilityNodeInfo, depth: Int = 0): Boolean {
        if (node.isClickable) return node.isEnabled && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (depth >= 16) return false
        val parent = node.parent ?: return false
        return try { click(parent, depth + 1) } finally { parent.recycle() }
    }
    private fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()

    private companion object {
        const val NOTES_ASSET = "examples/office/office-guide.pptx"
        const val NOTES_SOURCE_SHA = "8f58e1526b6ea5eca5e738dff3a6517c73c9bcd110d211a615565741b1093340"
    }
}
