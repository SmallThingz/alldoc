package app.smallthingz.alldoc.ui

import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ReaderVisualFindTest {
    /** Real PDF + served IME at Activity-local font2; no synthetic search controller. */
    @Test fun doubleFontPdfFindKeepsImeKeyboardActionsFocusAndDocumentPose() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 35)
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        val applicationFont = instrumentation.targetContext.resources.configuration.fontScale
        val nonce = androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("alldocFindLargeEvidenceNonce")
        val evidence = nonce?.let {
            require(it.matches(Regex("[0-9a-f]{32}")))
            File(instrumentation.targetContext.cacheDir, "find-large-$it").apply {
                check(mkdir()) { "Find evidence directory already exists or cannot be created" }
                instrumentation.sendStatus(0, android.os.Bundle().apply { putString("findLargeEvidence", absolutePath) })
            }
        }
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.store.saveCopySettings(app.smallthingz.alldoc.state.CopySettings(enabled = false))
            val source = File(fixture.context.root, "large-find.pdf")
            fixture.context.assets.open("examples/office/office-guide.pdf").use { input ->
                source.outputStream().use { input.copyTo(it) }
            }
            val original = source.readBytes()
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(original).toHexString()
            assertEquals("931a3bf2bbae2ff72fdc96f33b37897992e4bfd4317e25d8d6861264235d7c4f", hash)
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(source)) }
            try {
                launchReaderTestActivity(doubleFont = true).use { scenario ->
                    var mounted: NativeReaderDocumentRoute? = null
                    var collector: Job? = null
                    lateinit var route: NativeReaderDocumentRoute
                    lateinit var host: ReaderTestActivity
                    lateinit var editor: EditText
                    lateinit var bar: NativeReaderFindBar
                    var epoch = 0L
                    val query = "AllDoc /"
                    fun ime() = ViewCompat.getRootWindowInsets(route.view)
                    fun served(activity: ReaderTestActivity) = editor.hasFocus() && editor.hasWindowFocus() &&
                        activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java).isActive(editor) &&
                        ime()?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true &&
                        (ime()?.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())?.bottom ?: 0) > 0
                    fun painted() = all(route.view).filterIsInstance<NativeReaderPages>().any {
                        it.isShown && it.displayedPageBitmap(fixture.reader.page) != null
                    }
                    fun owner() {
                        assertEquals(epoch, fixture.reader.documentId)
                        assertEquals(hash, fixture.reader.documentHash)
                        assertFalse(fixture.reader.textMode)
                        assertNull(fixture.reader.error)
                        assertTrue(painted())
                    }
                    fun visible(view: View, action: Boolean = false) {
                        val local = android.graphics.Rect()
                        assertTrue(view.isAttachedToWindow && view.isShown && !view.isLayoutRequested)
                        assertTrue(view.getLocalVisibleRect(local))
                        assertTrue("Complete large-text control must fit its visible ancestors", local.contains(0, 0, view.width, view.height))
                        if (action) {
                            val minimum = (48 * view.resources.displayMetrics.density + .5f).toInt()
                            assertTrue(view.width >= minimum && view.height >= minimum)
                            assertTrue(view.isEnabled && view.isFocusable)
                        }
                    }
                    fun key(activity: ReaderTestActivity, code: Int, modifiers: Int = 0, held: Boolean = false) {
                        val down = SystemClock.uptimeMillis()
                        assertTrue(activity.window.callback.dispatchKeyEvent(android.view.KeyEvent(down, down,
                            android.view.KeyEvent.ACTION_DOWN, code, 0, modifiers)))
                        if (held) assertTrue(activity.window.callback.dispatchKeyEvent(android.view.KeyEvent(down, down,
                            android.view.KeyEvent.ACTION_DOWN, code, 1, modifiers)))
                        assertTrue(activity.window.callback.dispatchKeyEvent(android.view.KeyEvent(down, SystemClock.uptimeMillis(),
                            android.view.KeyEvent.ACTION_UP, code, 0, modifiers)))
                    }
                    fun retain(phase: String, findOpen: Boolean) {
                        val directory = evidence ?: return
                        val image = copyOwnedCommittedReaderWindow(scenario, route.view, phase,
                            { stamp: List<Any?> -> stamp[0] as android.graphics.Rect }) { activity ->
                            if (!route.view.hasWindowFocus() || route.view.isLayoutRequested || !painted() ||
                                (findOpen && (!served(activity) || !hasText(route.view, "3 / 3"))) ||
                                (!findOpen && (find(route.view, "Find in document") != null ||
                                    ime()?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) != false))) null
                            else {
                                owner()
                                val at = IntArray(2).also(route.view::getLocationInWindow)
                                listOf(android.graphics.Rect(at[0], at[1], at[0] + route.view.width, at[1] + route.view.height),
                                    fixture.reader.documentId, fixture.reader.documentHash, fixture.reader.page,
                                    fixture.reader.viewport, route.view.findFocus(), editor.text.toString(),
                                    editor.selectionStart, editor.selectionEnd, activity.resources.configuration.fontScale,
                                    ime()?.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())?.bottom,
                                    bar.currentOptionsMenu)
                            }
                        }
                        try {
                            val output = File(directory, "$phase.png")
                            check(output.createNewFile())
                            output.outputStream().use { check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
                            File(directory, "$phase.json").writeText(org.json.JSONObject()
                                .put("selector", "ReaderVisualFindTest#doubleFontPdfFindKeepsImeKeyboardActionsFocusAndDocumentPose")
                                .put("nonce", nonce).put("phase", phase).put("fontScale", 2)
                                .put("sourceSha256", hash).put("pngSha256", java.security.MessageDigest.getInstance("SHA-256")
                                    .digest(output.readBytes()).toHexString())
                                .put("scope", "Committed owned app-window pixels; IME serving/insets asserted, IME surface excluded; visual review pending")
                                .toString(2))
                        } finally { image.recycle() }
                    }
                    try {
                        scenario.onActivity { activity ->
                            host = activity
                            assertEquals(2f, activity.resources.configuration.fontScale, 0f)
                            assertEquals(applicationFont, activity.application.resources.configuration.fontScale, 0f)
                            activity.window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                            route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {}).also { mounted = it }
                            activity.setContentView(route.view)
                            collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(true) } }
                            route.bind(true)
                        }
                        fixture.await { !it.loading && !it.pageLoading && it.bitmap != null && it.info?.nativePageSearch == true }
                        await(scenario) { route.view.hasWindowFocus() && find(route.view, "Find")?.isEnabled == true && painted() }
                        scenario.onActivity { activity ->
                            epoch = fixture.reader.documentId
                            key(activity, android.view.KeyEvent.KEYCODE_F, android.view.KeyEvent.META_CTRL_ON)
                        }
                        await(scenario) {
                            val field = find(route.view, "Find in document") as? EditText ?: return@await false
                            editor = field
                            bar = all(route.view).filterIsInstance<NativeReaderFindBar>().single()
                            editor.hasFocus() && !bar.isLayoutRequested
                        }
                        scenario.onActivity { assertEquals(2f, editor.resources.configuration.fontScale, 0f) }
                        await(scenario) { served(host) }
                        scenario.onActivity {
                            val connection = requireNotNull(editor.onCreateInputConnection(android.view.inputmethod.EditorInfo()))
                            try { assertTrue(connection.commitText(query, 1)) } finally { connection.closeConnection() }
                        }
                        await(scenario) { hasText(route.view, "1 / 3") && highlighted(route.view, 1) && painted() }
                        scenario.onActivity { activity ->
                            owner(); assertTrue(served(activity)); visible(editor)
                            for (label in listOf("Previous match", "Next match", "Search options", "Close search"))
                                visible(requireNotNull(find(route.view, label)), action = true)
                            val connection = requireNotNull(editor.onCreateInputConnection(android.view.inputmethod.EditorInfo()))
                            try { assertTrue(connection.performEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH)) }
                            finally { connection.closeConnection() }
                        }
                        await(scenario) { hasText(route.view, "2 / 3") && highlighted(route.view, 2) && painted() }
                        scenario.onActivity { activity ->
                            assertSame(editor, find(route.view, "Find in document")); assertTrue(served(activity))
                            key(activity, android.view.KeyEvent.KEYCODE_ENTER, held = true)
                        }
                        await(scenario) { hasText(route.view, "3 / 3") && highlighted(route.view, 3) && painted() }
                        frames(scenario)
                        var pose: app.smallthingz.alldoc.state.ViewportState? = null
                        var page = -1
                        scenario.onActivity { activity ->
                            owner(); assertTrue(served(activity)); assertTrue(hasText(route.view, "3 / 3"))
                            editor.setSelection(1, 4)
                            pose = fixture.reader.viewport; page = fixture.reader.page
                            assertTrue(requireNotNull(find(route.view, "Search options")).performClick())
                        }
                        await(scenario) { bar.currentOptionsMenu?.hasWindowFocus() == true &&
                            ime()?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == false &&
                            ime()?.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())?.bottom == 0 }
                        scenario.onActivity {
                            val popup = requireNotNull(bar.currentOptionsMenu)
                            visible(searchTextFallbackRow(popup), action = true)
                            val down = SystemClock.uptimeMillis()
                            assertTrue(popup.dispatchKeyEvent(android.view.KeyEvent(down, down, android.view.KeyEvent.ACTION_DOWN,
                                android.view.KeyEvent.KEYCODE_ESCAPE, 0)))
                            assertTrue(popup.dispatchKeyEvent(android.view.KeyEvent(down, SystemClock.uptimeMillis(), android.view.KeyEvent.ACTION_UP,
                                android.view.KeyEvent.KEYCODE_ESCAPE, 0)))
                        }
                        await(scenario) { bar.currentOptionsMenu == null && editor.hasFocus() && editor.hasWindowFocus() }
                        scenario.onActivity { activity ->
                            assertEquals(query, editor.text.toString()); assertEquals(1, editor.selectionStart); assertEquals(4, editor.selectionEnd)
                            assertEquals(pose, fixture.reader.viewport); assertEquals(page, fixture.reader.page)
                            if (!served(activity)) activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                                .showSoftInput(editor, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                        }
                        await(scenario) { served(host) && painted() }
                        retain("find-ime-font2", findOpen = true)
                        val closeStarted = SystemClock.uptimeMillis()
                        var firstCloseSample: org.json.JSONObject? = null
                        var finalCloseSample: org.json.JSONObject? = null
                        val inputLifecycle = org.json.JSONObject()
                        val closedEditorChanges = mutableListOf<String>()
                        fun closeSample(): org.json.JSONObject {
                            val insets = ime()
                            val hidden = find(route.view, "Find in document") == null
                            val imeVisible = insets?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())
                            val imeBottom = insets?.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())?.bottom
                            val editorFocused = editor.hasFocus()
                            val inputActive = host.getSystemService(android.view.inputmethod.InputMethodManager::class.java).isActive(editor)
                            val pagePainted = painted()
                            val rootFocus = route.view.rootView.findFocus()
                            return org.json.JSONObject()
                                .put("elapsedMs", SystemClock.uptimeMillis() - closeStarted)
                                .put("findHidden", hidden).put("imeVisible", imeVisible ?: org.json.JSONObject.NULL)
                                .put("imeBottom", imeBottom ?: org.json.JSONObject.NULL).put("pagePainted", pagePainted)
                                .put("editorHasFocus", editorFocused).put("inputMethodActive", inputActive)
                                .put("touchMode", route.view.isInTouchMode)
                                .put("rootFocusClass", rootFocus?.javaClass?.name ?: org.json.JSONObject.NULL)
                                .put("rootFocusId", rootFocus?.id ?: org.json.JSONObject.NULL)
                                .put("rootFocusIsEditor", rootFocus === editor)
                                .put("ready", hidden && imeVisible == false && imeBottom == 0 && pagePainted &&
                                    !editorFocused)
                        }
                        fun closeEvidence() = org.json.JSONObject()
                            .put("phase", "find-close-font2").put("nonce", nonce ?: org.json.JSONObject.NULL)
                            .put("first", firstCloseSample ?: org.json.JSONObject.NULL)
                            .put("final", finalCloseSample ?: org.json.JSONObject.NULL)
                            .put("closeContract", "visible-close-and-ordinary-keyboard-input-lifecycle")
                            .put("servedViewStateIsDiagnostic", true)
                            .put("closedEditorChanges", org.json.JSONArray(closedEditorChanges))
                            .put("inputLifecycle", inputLifecycle)
                        scenario.onActivity {
                            assertTrue(requireNotNull(find(route.view, "Close search")).performClick())
                            firstCloseSample = closeSample(); finalCloseSample = firstCloseSample
                        }
                        var closeFailure: Throwable? = null
                        try {
                            // AOSP may retain the served view after touch-mode focus loss without a successor.
                            // Keep IMM state as evidence; require visible closure and ordinary input behavior.
                            // The existing 20-second timeout is unchanged; no forced focus or input cleanup.
                            await(scenario) {
                                val sample = closeSample()
                                finalCloseSample = sample
                                sample.getBoolean("ready")
                            }
                            var closedQuery = ""
                            scenario.onActivity {
                                finalCloseSample = closeSample()
                                owner(); assertEquals(pose, fixture.reader.viewport); assertEquals(page, fixture.reader.page)
                                assertFalse(editor.hasFocus())
                                assertFalse(editor.isShown)
                                assertFalse(editor.isEnabled)
                                assertEquals("Closing Find clears its query", "", editor.text.toString())
                                closedQuery = editor.text.toString()
                                visible(requireNotNull(find(route.view, "Find")), action = true)
                            }
                            val closedChanges = object : android.text.TextWatcher {
                                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                                override fun afterTextChanged(value: android.text.Editable?) {
                                    closedEditorChanges += value?.toString().orEmpty()
                                }
                            }
                            scenario.onActivity { activity ->
                                owner(); assertTrue(route.view.hasWindowFocus() && activity.window.decorView.hasWindowFocus())
                                editor.addTextChangedListener(closedChanges)
                            }
                            var closedInputFailure: Throwable? = null
                            try {
                                // Same public hardware-key path as ReaderFocusTest; no editor connection or direct edit.
                                instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_Z)
                                frames(scenario)
                                scenario.onActivity { activity ->
                                    val routeFocused = route.view.hasWindowFocus()
                                    val decorFocused = activity.window.decorView.hasWindowFocus()
                                    val afterKey = closeSample()
                                    inputLifecycle.put("closedKey", "KEYCODE_Z").put("afterClosedKey", afterKey)
                                        .put("routeWindowFocusAfterClosedKey", routeFocused)
                                        .put("decorWindowFocusAfterClosedKey", decorFocused)
                                    assertTrue("The reader window must still own the closed-key observation", routeFocused && decorFocused)
                                    assertTrue("Closed Find must stay hidden and unfocused with IME hidden", afterKey.getBoolean("ready"))
                                    assertTrue("Ordinary typing must not edit a hidden Find editor, even transiently", closedEditorChanges.isEmpty())
                                    assertEquals("Closed query must not accept ordinary typing", closedQuery, editor.text.toString())
                                    owner(); assertEquals(pose, fixture.reader.viewport); assertEquals(page, fixture.reader.page)
                                    visible(requireNotNull(find(route.view, "Find")), action = true)
                                    inputLifecycle.put("closedTypingRejected", true)
                                }
                            } catch (failure: Throwable) {
                                closedInputFailure = failure
                                throw failure
                            } finally {
                                try { scenario.onActivity { editor.removeTextChangedListener(closedChanges) } }
                                catch (cleanupFailure: Throwable) {
                                    val originalFailure = closedInputFailure
                                    if (originalFailure != null) originalFailure.addSuppressed(cleanupFailure)
                                    else throw cleanupFailure
                                }
                            }
                            // Preserve the committed closed-reader pixel/pose witness before the positive control.
                            retain("reader-return-font2", findOpen = false)
                            scenario.onActivity { activity ->
                                owner(); assertTrue(route.view.hasWindowFocus() && activity.window.decorView.hasWindowFocus())
                                key(activity, android.view.KeyEvent.KEYCODE_F, android.view.KeyEvent.META_CTRL_ON)
                            }
                            await(scenario) { find(route.view, "Find in document") === editor && editor.isShown &&
                                editor.isEnabled && served(host) && painted() }
                            scenario.onActivity { activity ->
                                owner(); assertEquals(pose, fixture.reader.viewport); assertEquals(page, fixture.reader.page)
                                assertEquals("Reopening Find must not resurrect rejected closed-editor input", closedQuery, editor.text.toString())
                                visible(editor); assertTrue(served(activity))
                                inputLifecycle.put("reopenedViaShortcut", true)
                                assertTrue(route.view.hasWindowFocus() && activity.window.decorView.hasWindowFocus())
                            }
                            // Positive control: the identical ordinary key must edit the now-open, focused field.
                            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_Z)
                            await(scenario) { editor.hasFocus() && editor.text.toString().equals("z", ignoreCase = true) && painted() }
                            scenario.onActivity {
                                owner(); assertTrue(editor.isShown && editor.isEnabled && editor.hasWindowFocus())
                                inputLifecycle.put("openKey", "KEYCODE_Z").put("openTypingAccepted", true)
                                    .put("openEditorHasFocus", editor.hasFocus())
                            }
                        } catch (failure: Throwable) {
                            closeFailure = failure
                            // Preserve the original failure and include observations in the ordinary failure stream.
                            if (failure is AssertionError)
                                failure.addSuppressed(AssertionError("Find close retirement: ${closeEvidence()}"))
                            throw failure
                        } finally {
                            try {
                                evidence?.let { directory ->
                                    val output = File(directory, "find-close-font2.json")
                                    check(output.createNewFile())
                                    output.writeText(closeEvidence().toString(2))
                                }
                            } catch (retentionFailure: Throwable) {
                                val originalFailure = closeFailure
                                if (originalFailure != null) originalFailure.addSuppressed(retentionFailure)
                                else throw retentionFailure
                            }
                        }
                    } finally { scenario.onActivity { collector?.cancel(); mounted?.dispose() } }
                }
            } finally {
                assertArrayEquals("Find must preserve the original document", original, source.readBytes())
                assertEquals(applicationFont, instrumentation.targetContext.resources.configuration.fontScale, 0f)
                assertFalse(fixture.store.copySettings().enabled)
            }
        }
    }

    @Test fun nativePdfFindKeepsPaintedPagesAcrossCropAndOffersTextFallback() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 35)
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.store.saveCopySettings(app.smallthingz.alldoc.state.CopySettings(enabled = false))
            val source = File(fixture.context.root, "native-find-crop.pdf")
            val pdf = android.graphics.pdf.PdfDocument()
            try {
                val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
                for (index in 1..3) {
                    val page = pdf.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(600, 800, index).create())
                    page.canvas.drawColor(android.graphics.Color.WHITE)
                    paint.color = android.graphics.Color.rgb(31, 92, 117)
                    page.canvas.drawRect(40f, 60f, 560f, 200f, paint)
                    paint.color = android.graphics.Color.WHITE; paint.textSize = 28f
                    page.canvas.drawText("AllDoc field guide", 60f, 140f, paint)
                    paint.color = android.graphics.Color.BLACK; paint.textSize = 16f
                    page.canvas.drawText("Native Find keeps the painted page.", 60f, 300f, paint)
                    page.canvas.drawText("AllDoc / Page $index of 3", 60f, 720f, paint)
                    pdf.finishPage(page)
                }
                source.outputStream().use(pdf::writeTo)
            } finally { pdf.close() }
            val original = source.readBytes()
            app.smallthingz.alldoc.pdf.PdfDocument.open(android.os.ParcelFileDescriptor.open(
                source, android.os.ParcelFileDescriptor.MODE_READ_ONLY), source.name).use { document ->
                assertEquals(3, document.pageCount)
                for (page in 0 until document.pageCount) {
                    val signal = android.os.CancellationSignal()
                    val probe = document.renderPage(page, 720, signal)
                    try { assertNotNull(detectPageMargins(probe, signal)) } finally { probe.recycle() }
                }
            }
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(source)) }
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                var collector: Job? = null
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        activity.setContentView(route.view)
                        collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(true) } }
                        route.bind(true)
                    }
                    fixture.await { !it.loading && !it.pageLoading && it.bitmap != null && it.info?.nativePageSearch == true }
                    scenario.onActivity {
                        assertTrue(requireNotNull(find(route.view, "Find")).performClick())
                        (requireNotNull(find(route.view, "Find in document")) as EditText).setText("AllDoc /")
                    }
                    await(scenario) { hasText(route.view, "1 / 3") && highlighted(route.view, 1) }
                    scenario.onActivity { assertTrue(requireNotNull(find(route.view, "Previous match")).performClick()) }
                    await(scenario) { hasText(route.view, "3 / 3") && highlighted(route.view, 3) }
                    scenario.onActivity { assertTrue(requireNotNull(find(route.view, "Next match")).performClick()) }
                    await(scenario) { hasText(route.view, "1 / 3") && highlighted(route.view, 1) }
                    lateinit var oldNext: () -> Unit
                    scenario.onActivity { oldNext = all(route.view).filterIsInstance<NativeReaderFindBar>().single().captureStep(1) }
                    fixture.act { it.setHideMargins(true); it.updateViewport(it.viewport.copy(zoom = 1.5f, rotation = 1)) }
                    fixture.await { !it.pageLoading && it.bitmap != null && it.pageImages.values.any { image -> image.crop != null } }
                    await(scenario) { highlighted(route.view, 1) }
                    fixture.act { assertFalse(it.textMode); assertTrue(it.info?.nativePageSearch == true) }
                    scenario.onActivity { (requireNotNull(find(route.view, "Find in document")) as EditText).setText("not-present-native-needle") }
                    await(scenario) { hasText(route.view, "No page matches") }
                    scenario.onActivity {
                        assertFalse(hasText(route.view, "No matches"))
                        assertFalse(all(route.view).any { ViewCompat.getStateDescription(it) == "Ready, match highlighted" })
                    }
                    scenario.onActivity { (requireNotNull(find(route.view, "Find in document")) as EditText).setText("Doc /") }
                    await(scenario) { hasText(route.view, "1 / 3") && highlighted(route.view, 1) }
                    scenario.onActivity { oldNext() }
                    frames(scenario)
                    scenario.onActivity { assertTrue(hasText(route.view, "1 / 3")); assertTrue(highlighted(route.view, 1)) }
                    scenario.onActivity { (requireNotNull(find(route.view, "Find in document")) as EditText).setText("not-present-native-needle") }
                    await(scenario) { hasText(route.view, "No page matches") }
                    scenario.onActivity {
                        assertNotNull(find(route.view, "Search options"))
                        assertFalse(hasText(route.view, "No matches"))
                        assertFalse(all(route.view).any { ViewCompat.getStateDescription(it) == "Ready, match highlighted" })
                    }
                    scenario.onActivity { (requireNotNull(find(route.view, "Find in document")) as EditText).setText("AllDoc /") }
                    scenario.moveToState(Lifecycle.State.CREATED); scenario.moveToState(Lifecycle.State.RESUMED)
                    await(scenario) { hasText(route.view, "1 / 3") && highlighted(route.view, 1) }
                    lateinit var retiredNext: () -> Unit
                    lateinit var fallback: () -> Unit
                    scenario.onActivity {
                        val findBar = all(route.view).filterIsInstance<NativeReaderFindBar>().single()
                        retiredNext = findBar.captureStep(1)
                        fallback = findBar.captureFallback()
                        assertTrue(requireNotNull(find(route.view, "Search options")).performClick())
                        val menu = requireNotNull(findBar.currentOptionsMenu)
                        assertTrue(searchTextFallbackRow(menu).performClick())
                    }
                    fixture.await { it.textMode && !it.textLoading }
                    await(scenario) { find(route.view, "Find in text") is EditText }
                    var before: List<Any> = emptyList()
                    fixture.act { before = listOf(it.documentId, it.page, it.viewport, it.textMode) }
                    scenario.onActivity { retiredNext() }
                    frames(scenario)
                    fixture.act { assertEquals(before, listOf(it.documentId, it.page, it.viewport, it.textMode)) }
                    val replacement = File(fixture.context.root, "after-native-find.fb2").apply { writeText("<FictionBook><body><section><p>New owner</p></section></body></FictionBook>") }
                    fixture.act { it.open(Uri.fromFile(replacement)) }
                    fixture.await { !it.loading && it.currentTitle == replacement.name && it.bitmap != null }
                    fixture.act { before = listOf(it.documentId, it.page, it.viewport, it.textMode) }
                    scenario.onActivity { retiredNext(); fallback() }
                    frames(scenario)
                    fixture.act { assertEquals(before, listOf(it.documentId, it.page, it.viewport, it.textMode)) }
                } finally { scenario.onActivity { collector?.cancel(); route.dispose() } }
            }
            assertArrayEquals(original, source.readBytes())
            assertFalse(fixture.store.copySettings().enabled)
        }
    }

    @Test fun nativePdfWholePageAccessibilitySurvivesZoomAndRetiresOnReplacement() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 35)
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.store.saveCopySettings(app.smallthingz.alldoc.state.CopySettings(enabled = false))
            val source = File(fixture.context.root, "native-visible.pdf")
            fixture.context.assets.open("examples/office/office-guide.pdf").use { input ->
                source.outputStream().use { input.copyTo(it) }
            }
            val original = source.readBytes()
            assertEquals("931a3bf2bbae2ff72fdc96f33b37897992e4bfd4317e25d8d6861264235d7c4f",
                java.security.MessageDigest.getInstance("SHA-256").digest(original).toHexString())
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(source)) }
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                var collector: Job? = null
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        activity.setContentView(route.view)
                        collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(true) } }
                        route.bind(true)
                    }
                    fixture.await { !it.loading && !it.pageLoading && it.bitmap != null && it.pageText[0]?.complete == true }
                    fixture.act {
                        assertTrue(it.info?.supportsPageText == true)
                        assertTrue(it.info?.supportsPageSearch == true)
                        assertTrue(it.info?.nativePageSearch == true)
                        assertTrue(it.info?.supportsPointSelection == true)
                        assertFalse(it.textMode)
                        val page = requireNotNull(it.pageText[0])
                        assertEquals(app.smallthingz.alldoc.engine.PageTextScope.WHOLE_PAGE, page.scope)
                        assertTrue(page.boxes.isEmpty() && page.glyphs.isEmpty())
                        assertTrue(page.text.contains("AllDoc field guide"))
                        val before = it.notice
                        it.requestPageText(0, explicit = true)
                        assertEquals(before, it.notice)
                    }
                    fun spoken() = all(route.view).any { view ->
                        val node = view.createAccessibilityNodeInfo()
                        try {
                            val description = node.contentDescription?.toString().orEmpty()
                            node.isVisibleToUser && node.text.isNullOrEmpty() && "Page 1" in description &&
                                "Whole-page text excerpt; may include text outside the visible area" in description &&
                                "AllDoc field guide" in description
                        } finally { @Suppress("DEPRECATION") node.recycle() }
                    }
                    await(scenario, ::spoken)
                    var cached: app.smallthingz.alldoc.engine.PageText? = null
                    fixture.act { cached = it.pageText[0]; it.updateViewport(it.viewport.copy(zoom = 2f, rotation = 1)) }
                    fixture.await { !it.pageLoading && it.bitmap != null }
                    await(scenario, ::spoken)
                    fixture.act {
                        assertSame(cached, it.pageText[0])
                        assertTrue(it.pageText.size <= 3)
                        assertTrue(it.pageText.values.all { page -> page.text.length <= app.smallthingz.alldoc.engine.PageText.MAX_CHARACTERS })
                        assertTrue(it.info?.supportsPageSearch == true)
                    }
                    val replacement = File(fixture.context.root, "after-pdf.fb2").apply { writeText("<FictionBook><body><section><p>New owner</p></section></body></FictionBook>") }
                    fixture.act { it.open(Uri.fromFile(replacement)) }
                    fixture.await { !it.loading && it.currentTitle == replacement.name && it.bitmap != null }
                    scenario.onActivity { assertFalse(spoken()) }
                } finally { scenario.onActivity { collector?.cancel(); route.dispose() } }
            }
            assertArrayEquals(original, source.readBytes())
            assertFalse(fixture.store.copySettings().enabled)
        }
    }

    @Test fun presentationSearchPreservesPaintedPagesAndWrapsAcrossSlides() =
        ReaderPersistenceTest().Fixture().use { fixture ->
            val source = File(fixture.context.root, "native-visual-find.pptx")
            fixture.context.assets.open("examples/office/office-guide.pptx").use { input ->
                source.outputStream().use { input.copyTo(it) }
            }
            val original = source.readBytes()
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(source)) }
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                var collector: Job? = null
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        activity.setContentView(route.view)
                        collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(true) } }
                        route.bind(true)
                    }
                    fixture.await { !it.loading && it.bitmap != null && it.info?.supportsPageSearch == true }
                    await(scenario) { descriptions(route.view).any { "AllDoc field guide" in it } }
                    scenario.onActivity {
                        val excerpts = descriptions(route.view).filter { it.startsWith("Page ") && '\n' in it }
                            .map { it.substringAfter('\n').substringAfter('\n') }
                        assertTrue(excerpts.isNotEmpty())
                        assertTrue(excerpts.all { it.length <= ACCESSIBLE_PAGE_CHARACTERS })
                    }
                    fixture.act {
                        assertFalse(it.textMode)
                        assertTrue(it.pageText.size <= 3)
                        assertTrue(it.pageText[0]?.complete == true)
                    }
                    await(scenario) {
                        all(route.view).any { view ->
                            val node = view.createAccessibilityNodeInfo()
                            try {
                                val description = node.contentDescription?.toString().orEmpty()
                                node.isVisibleToUser && node.text.isNullOrEmpty() && "Page 1" in description &&
                                    "Page text excerpt" in description && "AllDoc field guide" in description
                            } finally { @Suppress("DEPRECATION") node.recycle() }
                        }
                    }
                    scenario.onActivity {
                        assertTrue(requireNotNull(find(route.view, "Find")).performClick())
                        (requireNotNull(find(route.view, "Find in document")) as EditText).setText("field")
                    }
                    await(scenario) { hasText(route.view, "1 / 1") && highlighted(route.view, 1) }
                    scenario.onActivity { (requireNotNull(find(route.view, "Find in document")) as EditText).setText("AllDoc /") }
                    await(scenario) { hasText(route.view, "1 / 5") && highlighted(route.view, 1) }
                    scenario.onActivity {
                        val field = requireNotNull(find(route.view, "Find in document"))
                        val page = requireNotNull(all(route.view).firstOrNull {
                            it.contentDescription?.toString()?.startsWith("Page 1") == true
                        })
                        val fieldPosition = IntArray(2); val pagePosition = IntArray(2)
                        field.getLocationInWindow(fieldPosition); page.getLocationInWindow(pagePosition)
                        assertTrue("Persistent Find must not cover the first page's title",
                            pagePosition[1] >= fieldPosition[1] + field.height)
                    }
                    scenario.onActivity { assertTrue(requireNotNull(find(route.view, "Previous match")).performClick()) }
                    await(scenario) { hasText(route.view, "5 / 5") && highlighted(route.view, 5) }
                    await(scenario) {
                        val spoken = descriptions(route.view).filter { it.startsWith("Page ") }
                        spoken.isNotEmpty() && spoken.none { "AllDoc field guide" in it }
                    }
                    scenario.onActivity { assertTrue(requireNotNull(find(route.view, "Next match")).performClick()) }
                    await(scenario) { hasText(route.view, "1 / 5") && highlighted(route.view, 1) }
                    lateinit var previousDocumentNext: () -> Unit
                    scenario.onActivity { previousDocumentNext = all(route.view).filterIsInstance<NativeReaderFindBar>().single().captureStep(1) }
                    scenario.onActivity {
                        val editor = requireNotNull(find(route.view, "Find in document")) as EditText
                        editor.setText("AllDoc")
                        editor.setText("No such visual find phrase")
                    }
                    await(scenario) { hasText(route.view, "No matches") }
                    scenario.onActivity { assertFalse(all(route.view).any { ViewCompat.getStateDescription(it) == "Ready, match highlighted" }) }
                    scenario.onActivity { (requireNotNull(find(route.view, "Find in document")) as EditText).setText("AllDoc /") }
                    scenario.moveToState(Lifecycle.State.CREATED)
                    scenario.moveToState(Lifecycle.State.RESUMED)
                    await(scenario) { hasText(route.view, "1 / 5") && highlighted(route.view, 1) }
                    fixture.act { assertFalse(it.textMode); assertTrue(it.info?.supportsPageSearch == true) }
                    scenario.onActivity {
                        assertTrue(all(route.view).any {
                            val node = it.createAccessibilityNodeInfo()
                            try { node.contentDescription?.toString() == "Document pages" }
                            finally { @Suppress("DEPRECATION") node.recycle() }
                        })
                        assertNull(find(route.view, "Find in text"))
                    }
                    scenario.onActivity { assertTrue(requireNotNull(find(route.view, "Close search")).performClick()) }
                    await(scenario) { find(route.view, "Find in document") == null }
                    fixture.act { assertFalse(it.textMode); assertTrue(it.pageText.size <= 3) }
                    val replacement = File(fixture.context.root, "replacement.fb2").apply {
                        writeText("<FictionBook><body><section><p>New document ownership</p></section></body></FictionBook>")
                    }
                    fixture.act { it.open(Uri.fromFile(replacement)) }
                    fixture.await { !it.loading && it.info != null && it.bitmap != null }
                    var before: List<Any> = emptyList()
                    fixture.act { before = listOf(it.documentId, it.page, it.viewport, it.textMode) }
                    scenario.onActivity { previousDocumentNext() }
                    frames(scenario)
                    fixture.act { assertEquals(before, listOf(it.documentId, it.page, it.viewport, it.textMode)) }
                    scenario.onActivity {
                        assertNull(find(route.view, "Find in document"))
                        assertFalse(descriptions(route.view).any { "AllDoc field guide" in it })
                    }
                } finally { scenario.onActivity { collector?.cancel(); route.dispose() } }
            }
            assertArrayEquals(original, source.readBytes())
        }

    private fun all(root: View): List<View> = buildList {
        fun visit(view: View) {
            if (!view.isShown) return
            add(view)
            if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i))
        }
        visit(root)
    }
    private fun find(root: View, label: String) = all(root).firstOrNull { it.contentDescription?.toString() == label }
    private fun descriptions(root: View) = all(root).mapNotNull { it.contentDescription?.toString() }
    private fun hasText(root: View, text: String) = all(root).any { it is TextView && it.text.toString() == text }
    private fun highlighted(root: View, page: Int) = all(root).any {
        it.contentDescription?.toString()?.startsWith("Page $page") == true &&
            ViewCompat.getStateDescription(it) == "Ready, match highlighted"
    }
    private fun await(scenario: ActivityScenario<ReaderTestActivity>, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (true) {
            var ready = false
            scenario.onActivity { ready = condition() }
            if (ready) return
            assertTrue("Timed out waiting for visual find", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(25)
        }
    }

    private fun frames(scenario: ActivityScenario<ReaderTestActivity>) {
        val delivered = java.util.concurrent.atomic.AtomicBoolean()
        scenario.onActivity { activity ->
            activity.window.decorView.postOnAnimation {
                activity.window.decorView.postOnAnimation { delivered.set(true) }
            }
        }
        await(scenario) { delivered.get() }
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    }
}
