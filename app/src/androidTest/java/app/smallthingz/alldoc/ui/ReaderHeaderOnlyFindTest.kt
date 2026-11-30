package app.smallthingz.alldoc.ui

import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.state.CopySettings
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Real Word page capability, without pretending the semantic body contains its header/footer. */
class ReaderHeaderOnlyFindTest {
    @Test(timeout = 120_000)
    fun headerFooterOnlyWordFindSurvivesRestoreAndKeyboardWithoutEnablingTextView() = checkHeaderFind(false)

    @Test(timeout = 120_000)
    fun pageOnlyReflowableTextModeCoercesFreshAndSavedFindBackToNativePages() = checkHeaderFind(true)

    private fun checkHeaderFind(reflowableContract: Boolean) {
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.store.saveCopySettings(CopySettings(enabled = false))
            val source = File(fixture.context.root, "header-footer-only.docx")
            writeHeaderOnlyWord(source)
            val original = source.readBytes()
            val hash = MessageDigest.getInstance("SHA-256").digest(original).toHexString()
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(source)) }
            fixture.await { !it.loading && it.info != null && it.documentHash == hash }
            if (reflowableContract) fixture.act { reader ->
                // Separate contract edge: current Word does not advertise reflow. Keep its actual
                // native page/search backend and false textAvailable; change only this scoped model flag.
                val info = requireNotNull(reader.info)
                assertFalse(info.textAvailable || info.reflowable)
                ReaderModel::class.java.getDeclaredMethod("setInfo", DocumentInfo::class.java)
                    .apply { isAccessible = true }.invoke(reader, info.copy(reflowable = true))
                reader.chooseTextView()
                assertTrue("Reflowability legally admits Text view despite no extracted body", reader.textMode)
            }
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                var collector: Job? = null
                var mounted: NativeReaderDocumentRoute? = null
                val reader = fixture.reader
                val epoch = reader.documentId
                fun owner(activity: ReaderTestActivity, textMode: Boolean = false) {
                    activity.verifyTestDisplay()
                    assertTrue(activity.window.decorView.hasWindowFocus())
                    assertTrue(route.view.isAttachedToWindow && route.view.isShown)
                    assertSame(activity.window.decorView, route.view.rootView)
                    assertEquals(epoch, reader.documentId)
                    assertEquals(hash, reader.documentHash)
                    assertEquals(textMode, reader.textMode)
                    val info = requireNotNull(reader.info)
                    assertEquals("DOCX", info.format)
                    assertEquals("VISUAL_BEST_EFFORT", info.fidelity)
                    assertEquals(1, info.pageCount)
                    assertTrue(info.supportsPageSearch && info.supportsPageText && info.supportsPointSelection)
                    assertFalse("Body extraction must not acquire header/footer text or pretend it is available", info.textAvailable)
                    if (!reflowableContract) assertNull(reader.text)
                }
                // Failure-only observations from the same main-thread sample as the failed oracle.
                // Keep query acceptance, completed search, highlighted geometry and pixels distinct.
                fun matchEvidence(expected: String): String {
                    val views = nativeTestViews(route.view).toList()
                    val editor = find(route.view, "Find in document") as? EditText
                    val saved = Bundle().also(route::saveState)
                    val frame = StringWriter().also { buffer ->
                        PrintWriter(buffer).use { route.dumpPageFrame("headerFind ", it) }
                    }
                    return "expected=$expected editor=${editor?.text} editorEnabled=${editor?.isEnabled} " +
                        "editorFocused=${editor?.hasFocus()} windowFocused=${route.view.hasWindowFocus()} " +
                        "sameEpoch=${reader.documentId == epoch} sameHash=${reader.documentHash == hash} " +
                        "textMode=${reader.textMode} loading=${reader.loading} textLoading=${reader.textLoading} " +
                        "error=${reader.error?.take(160)} " +
                        "searching=${saved.getBoolean("documentRouteSearching")} " +
                        "pageSearch=${saved.getBoolean("documentRoutePageSearch")} " +
                        "acceptedQuery=${saved.getString("documentRouteQuery")} " +
                        "labels=${views.filterIsInstance<TextView>().filter { it.isShown && it !is EditText }
                            .map { it.text.toString().take(80) }} " +
                        "pageStates=${views.filter { it.isShown &&
                            it.contentDescription?.toString()?.startsWith("Page 1") == true }
                            .map { ViewCompat.getStateDescription(it)?.toString() }} " +
                        "pagePixels=${views.filterIsInstance<NativeReaderPages>().map {
                            "shown=${it.isShown},bitmap=${it.displayedPageBitmap(0) != null}" }}\n" +
                        frame.toString().take(4096)
                }
                fun matched(query: String) =
                    (find(route.view, "Find in document") as? EditText)?.text?.toString() == query &&
                        nativeTestViews(route.view).any { it.isShown && it is TextView && it.text.toString() == "1 / 1" } &&
                        nativeTestViews(route.view).any { it.isShown &&
                            it.contentDescription?.toString()?.startsWith("Page 1") == true &&
                            ViewCompat.getStateDescription(it) == "Ready, match highlighted" } &&
                        nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().any {
                            it.isShown && it.displayedPageBitmap(0) != null }
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderDocumentRoute(activity, reader, {}, {}, {}).also { mounted = it }
                        activity.setContentView(route.view)
                        collector = activity.lifecycleScope.launch { reader.changes.collect { route.bind(true) } }
                        route.bind(true)
                    }
                    await(scenario) {
                        find(route.view, "Find")?.isEnabled == true &&
                            (reflowableContract || nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().any {
                                it.isShown && it.displayedPageBitmap(0) != null })
                    }
                    scenario.onActivity { activity ->
                        owner(activity, textMode = reflowableContract)
                        // Keep original Word Text-view rejection distinct from the legal reflowable edge.
                        if (!reflowableContract) {
                            reader.chooseTextView(epoch)
                            assertFalse(reader.textMode)
                        }
                        assertTrue(requireNotNull(find(route.view, "Find")).performClick())
                        (requireNotNull(find(route.view, "Find in document")) as EditText).setText("HeaderNeedle")
                    }
                    await(scenario, diagnose = { matchEvidence("HeaderNeedle") }) { matched("HeaderNeedle") }
                    val saved = Bundle()
                    scenario.onActivity { activity ->
                        owner(activity)
                        route.saveState(saved)
                        assertTrue(saved.getBoolean("documentRouteSearching"))
                        assertTrue(saved.getBoolean("documentRoutePageSearch"))
                        // Model a retained Text-search route from before page-only eligibility was corrected.
                        if (reflowableContract) saved.putBoolean("documentRoutePageSearch", false)
                        route.dispose()
                        route = NativeReaderDocumentRoute(activity, reader, {}, {}, {}).also { mounted = it }
                        route.restoreState(saved)
                        activity.setContentView(route.view)
                        route.bind(true)
                    }
                    await(scenario, diagnose = { matchEvidence("HeaderNeedle") }) { matched("HeaderNeedle") }
                    scenario.moveToState(Lifecycle.State.CREATED)
                    scenario.moveToState(Lifecycle.State.RESUMED)
                    await(scenario, diagnose = { matchEvidence("HeaderNeedle") }) { matched("HeaderNeedle") }
                    scenario.onActivity { activity ->
                        owner(activity)
                        // Measured Word page search offers no Text fallback. This checks the UI
                        // state only; it does not exercise the native-PDF fallback callback guard.
                        assertNull(find(route.view, "Search options"))
                        assertFalse(reader.textMode)
                        route.closeSearch()
                    }
                    await(scenario) {
                        find(route.view, "Find in document") == null && find(route.view, "Find")?.isEnabled == true &&
                            reader.textMode == reflowableContract &&
                            (!reflowableContract || nativeTestViews(route.view).none { it is NativeReaderPages })
                        // Enabled Find uses the route input gate; outgoing page removal also proves
                        // the return-to-Text transition retired before Ctrl+F is dispatched.
                    }
                    scenario.onActivity { activity ->
                        owner(activity, textMode = reflowableContract)
                        val now = SystemClock.uptimeMillis()
                        assertTrue(activity.window.callback.dispatchKeyEvent(
                            KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_F, 0, KeyEvent.META_CTRL_ON)))
                        assertTrue(activity.window.callback.dispatchKeyEvent(
                            KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_F, 0, KeyEvent.META_CTRL_ON)))
                        val editor = requireNotNull(find(route.view, "Find in document")) as EditText
                        if (!editor.isEnabled) fail("Ctrl+F returned with Find input disabled: " + matchEvidence("FooterNeedle"))
                        editor.setText("FooterNeedle")
                        val accepted = Bundle().also(route::saveState).getString("documentRouteQuery")
                        if (accepted != "FooterNeedle") fail("Footer input was not accepted: " + matchEvidence("FooterNeedle"))
                    }
                    await(scenario, diagnose = { matchEvidence("FooterNeedle") }) { matched("FooterNeedle") }
                    scenario.onActivity { activity ->
                        owner(activity)
                        route.closeSearch()
                        assertEquals("Closing Find returns to the caller's original view", reflowableContract, reader.textMode)
                        assertFalse(requireNotNull(reader.info).textAvailable)
                    }
                } finally {
                    scenario.onActivity { collector?.cancel(); mounted?.dispose() }
                }
            }
            assertArrayEquals("Find must preserve the original package", original, source.readBytes())
            assertFalse(fixture.store.copySettings().enabled)
        }
    }

    private fun writeHeaderOnlyWord(output: File) {
        val w = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
        val r = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
        val body = """<w:document xmlns:w="$w" xmlns:r="$r"><w:body><w:p/><w:sectPr>
            <w:headerReference w:type="default" r:id="rIdHeaderOnlyFind"/>
            <w:footerReference w:type="default" r:id="rIdFooterOnlyFind"/>
            <w:pgSz w:w="12240" w:h="15840"/>
            <w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440" w:header="720" w:footer="720"/>
            </w:sectPr></w:body></w:document>"""
        fun story(root: String, word: String) = """<w:$root xmlns:w="$w"><w:p><w:r><w:rPr>
            <w:rFonts w:ascii="Source Sans 3" w:hAnsi="Source Sans 3"/><w:sz w:val="32"/>
            </w:rPr><w:t>$word</w:t></w:r></w:p></w:$root>"""
        val replacements = mutableSetOf<String>()
        ZipOutputStream(output.outputStream()).use { zip ->
            ZipInputStream(InstrumentationRegistry.getInstrumentation().context.assets.open("office/sample.docx")).use { input ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    check(entry.name !in setOf("word/findHeader.xml", "word/findFooter.xml"))
                    zip.putNextEntry(ZipEntry(entry.name))
                    when (entry.name) {
                        "word/document.xml" -> { check(replacements.add(entry.name)); zip.write(body.toByteArray()) }
                        "word/_rels/document.xml.rels", "[Content_Types].xml" -> {
                            check(replacements.add(entry.name))
                            val source = input.readBytes().toString(Charsets.UTF_8)
                            val relationships = entry.name.endsWith(".rels")
                            val end = if (relationships) "</Relationships>" else "</Types>"
                            check(source.indexOf(end) >= 0 && source.indexOf(end) == source.lastIndexOf(end))
                            val additions = if (relationships) """<Relationship Id="rIdHeaderOnlyFind" Type="$r/header" Target="findHeader.xml"/>
                                <Relationship Id="rIdFooterOnlyFind" Type="$r/footer" Target="findFooter.xml"/>"""
                            else """<Override PartName="/word/findHeader.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.header+xml"/>
                                <Override PartName="/word/findFooter.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.footer+xml"/>"""
                            zip.write(source.replace(end, additions + end).toByteArray())
                        }
                        else -> input.copyTo(zip)
                    }
                    zip.closeEntry()
                }
            }
            for ((name, text) in listOf("word/findHeader.xml" to story("hdr", "HeaderNeedle"),
                "word/findFooter.xml" to story("ftr", "FooterNeedle"))) {
                zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray()); zip.closeEntry()
            }
        }
        assertEquals(setOf("word/document.xml", "word/_rels/document.xml.rels", "[Content_Types].xml"), replacements)
    }

    private fun find(root: View, description: String): View? =
        nativeTestViews(root).firstOrNull { it.isShown && it.contentDescription?.toString() == description }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, diagnose: () -> String = { "" },
        ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (true) {
            var done = false
            var failure: String? = null
            scenario.onActivity {
                done = ready()
                if (!done && SystemClock.uptimeMillis() >= deadline)
                    failure = "Header/footer page Find did not settle: " + diagnose()
            }
            if (done) return
            failure?.let { fail(it) }
            SystemClock.sleep(25)
        }
    }
}
