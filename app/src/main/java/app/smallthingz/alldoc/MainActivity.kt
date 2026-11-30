package app.smallthingz.alldoc

import app.smallthingz.alldoc.ui.NativeGraphicsMemory
import android.Manifest
import android.content.ActivityNotFoundException
import app.smallthingz.alldoc.api.AllDocClient
import app.smallthingz.alldoc.core.TexSource
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.BackEventCompat
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.ActivityResultLauncher
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import app.smallthingz.alldoc.ui.ReaderModel
import app.smallthingz.alldoc.ui.ReaderAccessModel
import app.smallthingz.alldoc.sources.LibraryAccess
import app.smallthingz.alldoc.ui.NativeReaderApp
import app.smallthingz.alldoc.ui.MarkdownEditModel
import app.smallthingz.alldoc.fonts.DocumentFontSettingsAdapter
import app.smallthingz.alldoc.fonts.DocumentFontSettingsActions

class MainActivity : ComponentActivity() {
    private lateinit var reader: ReaderModel
    private lateinit var access: ReaderAccessModel
    private lateinit var nativeApp: NativeReaderApp
    private lateinit var editing: MarkdownEditModel
    private val markdownCopyPickers = LinkedHashMap<String, ActivityResultLauncher<String>>()
    private var externalDocument = false
    private var windowedCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
    private val openDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { externalDocument = false; reader.open(uri, persistPermission = true) }
    }
    private val importFont = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) reader.importDocumentFonts(uri)
    }
    private val saveText = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { reader.export(it) }
    private val saveJson = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { reader.export(it) }
    private val saveImage = registerForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { reader.export(it) }
    private val storageFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) reader.useStorageFolder(uri)
    }

    private val libraryAccess = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { refreshLibraryAccess(true) }
    private val legacyLibraryAccess = registerForActivityResult(ActivityResultContracts.RequestPermission()) { refreshLibraryAccess(true) }

    override fun dump(prefix: String, fd: java.io.FileDescriptor?, writer: java.io.PrintWriter, args: Array<out String>?) {
        if (BuildConfig.DEBUG && args?.size == 1 && args[0] == "--alldoc-page-frame") {
            if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
                writer.println("${prefix}alldocPageFrame={\"status\":\"not_main_thread\"}")
            } else if (::nativeApp.isInitialized) nativeApp.dumpPageFrame(prefix, writer)
            else writer.println("${prefix}alldocPageFrame={\"status\":\"not_initialized\"}")
            return
        }
        if (BuildConfig.DEBUG && args?.size == 1 && args[0] == "--alldoc-home-paint") {
            if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
                writer.println("${prefix}alldocHomePaint={\"status\":\"not_main_thread\"}")
            } else if (::nativeApp.isInitialized) nativeApp.dumpHomePaint(prefix, writer)
            else writer.println("${prefix}alldocHomePaint={\"status\":\"not_initialized\"}")
            return
        }
        super.dump(prefix, fd, writer, args)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        NativeGraphicsMemory.install(application, this)
        enableEdgeToEdge()
        // Edge-to-edge can set the initial Home cutout policy for this window.
        if (Build.VERSION.SDK_INT >= 28) windowedCutoutMode = window.attributes.layoutInDisplayCutoutMode
        externalDocument = savedInstanceState?.getBoolean("externalDocument")
            ?: (intent.action == Intent.ACTION_VIEW || intent.action == Intent.ACTION_SEND)
        reader = ViewModelProvider(this)[ReaderModel::class.java]
        @Suppress("DEPRECATION")
        val restoredOpen = savedInstanceState?.getParcelable<Intent>("pendingExternalOpen")
        reader.restoreExternalOpen(restoredOpen)
        access = ViewModelProvider(this)[ReaderAccessModel::class.java]
        editing = ViewModelProvider(this)[MarkdownEditModel::class.java]
        lifecycleScope.launch {
            editing.state.collect { state ->
                if (state.hydrated) {
                    val requestId = state.pendingCopy?.requestId
                    markdownCopyPickers.keys.filter { it != requestId }.forEach { key ->
                        markdownCopyPickers.remove(key)?.unregister()
                    }
                    requestId?.let(::markdownCopyPicker)
                }
            }
        }
        updateSystemDark(resources.configuration)
        nativeApp = NativeReaderApp(this, reader, access, onOpen = {
                try { openDocument.launch(app.smallthingz.alldoc.core.DocumentFormats.pickerMimeTypes) }
                catch (_: android.content.ActivityNotFoundException) { reader.showError("No document picker is available.") }
            }, onExport = { kind, identity ->
                reader.prepareExport(kind, identity)?.let { name ->
                    try {
                        when (kind) {
                            ReaderModel.ExportKind.TEXT -> saveText.launch(name)
                            ReaderModel.ExportKind.JSON -> saveJson.launch(name)
                            ReaderModel.ExportKind.IMAGE -> saveImage.launch(name)
                        }
                    } catch (_: android.content.ActivityNotFoundException) {
                        reader.discardPendingExport()
                        reader.showError("No file picker is available.")
                    }
                }
            }, onShare = { identity ->
                lifecycleScope.launch {
                    reader.shareOriginal(identity) { send ->
                        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
                            throw kotlinx.coroutines.CancellationException("Sharing activity is no longer visible.")
                        startActivity(Intent.createChooser(send, "Share original").apply {
                            clipData = send.clipData
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        })
                    }
                }
            }, onChooseStorage = {
                try { storageFolder.launch(reader.copySettings.treeUri?.let(Uri::parse)) }
                catch (_: android.content.ActivityNotFoundException) { reader.showError("No folder picker is available.") }
            }, onLibraryAccess = ::requestLibraryAccess, externalDocument = { externalDocument }, onInternalOpen = { externalDocument = false },
                onExternalBack = { identity ->
                    if (isFinishing || isDestroyed || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                        !externalDocument || reader.documentId != identity || reader.pendingExternalOpen.value != null) false
                    else {
                        reader.flushDocumentState()
                        finish()
                        true
                    }
                },
                onFullscreen = ::setFullscreen,
                onPrint = { identity ->
                    reader.createPrintAdapter(identity)?.let { adapter ->
                        try {
                            val manager = getSystemService(android.print.PrintManager::class.java)
                            if (manager == null) { adapter.abort(); reader.showError("Printing is unavailable.") }
                            else if (!adapter.launch(lifecycle) {
                                val job: android.print.PrintJob? = manager.print(reader.currentTitle, adapter, null)
                                job != null
                            }) reader.showError("Couldn’t start printing.")
                        } catch (_: Exception) { adapter.abort(); reader.showError("Couldn’t start printing.") }
                    }
                }, savedState = savedInstanceState, editing = editing, onSaveMarkdownCopy = ::saveMarkdownCopy,
                documentFonts = DocumentFontSettingsAdapter(
                    state = { reader.documentFontsState },
                    actions = DocumentFontSettingsActions(
                        importFonts = {
                            try {
                                importFont.launch(arrayOf("font/ttf", "font/otf", "font/collection",
                                    "application/x-font-ttf", "application/x-font-opentype", "application/octet-stream"))
                            } catch (_: ActivityNotFoundException) { reader.fontImportUnavailable() }
                        },
                        refresh = reader::refreshDocumentFontSettings,
                        downloadAvailable = reader::downloadDocumentFonts,
                        cancel = reader::cancelDocumentFonts,
                        retry = reader::retryDocumentFonts,
                        remove = reader::removeDocumentFont,
                    )))
        setContentView(nativeApp.view)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackProgressed(backEvent: BackEventCompat) {
                nativeApp.followBack(backEvent.progress)
            }
            override fun handleOnBackCancelled() { nativeApp.cancelBack() }
            override fun handleOnBackPressed() {
                if (!nativeApp.back()) {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })
        // A retained failed/cancelled request is still an initialized reader owner.
        // Never replay an older Activity intent over its current retry/error state.
        // A recovered draft owns complete bytes independently of an unavailable original.
        // Reopening that original here would displace the editor or cover it with a reader error.
        if (reader.pendingExternalOpen.value == null && !NativeReaderApp.restoresEditor(savedInstanceState) && reader.documentId == 0L &&
            reader.source == null && reader.info == null && !reader.loading) {
            val restored = savedInstanceState?.getString("document")?.let(Uri::parse)
            val hash = savedInstanceState?.getString("documentHash")
            val mime = savedInstanceState?.getString("documentMime")
            val retiredRawReader = savedInstanceState?.getBoolean("documentRawText", false) == true && mime != TexSource.MIME
            if (savedInstanceState?.getBoolean("openingCancelled") == true) reader.restoreCancelledOpen(restored)
            else if (savedInstanceState != null && !savedInstanceState.getBoolean("readerVisible", true)) Unit
            else if (retiredRawReader) Unit
            else if (hash != null) reader.reopenDocument(hash, restored, mimeHint = mime)
            else if (restored != null) reader.open(restored, mimeHint = mime)
            else if (savedInstanceState?.getBoolean("openingDocument") == true) {
                reader.showError("Opening interrupted.")
            } else if (intent.action == Intent.ACTION_VIEW || intent.action == Intent.ACTION_SEND) openIntent(intent)
            else reader.restoreLastDocument()
        }
        nativeApp.start()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                reader.pendingExternalOpen.collectLatest { request ->
                    if (request == null) return@collectLatest
                    val accepted = nativeApp.prepareExternalOpen()
                    currentCoroutineContext().ensureActive()
                    if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@collectLatest
                    // A failed leave keeps its editor and error; neither outcome can consume a newer request.
                    if (reader.consumeExternalOpen(request) && accepted) {
                        setIntent(request)
                        openIntent(request)
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == Intent.ACTION_VIEW || intent.action == Intent.ACTION_SEND)
            reader.queueExternalOpen(intent)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateSystemDark(newConfig)
    }

    private fun updateSystemDark(configuration: Configuration) {
        reader.setSystemDark(configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        nativeApp.saveState(outState)
        reader.flushDocumentState()
        editing.requestCheckpoint()
        reader.source?.toString()?.let { outState.putString("document", it) }
        reader.sourceHashHint?.let { outState.putString("documentHash", it) }
        reader.sourceMimeHint?.let { outState.putString("documentMime", it) }
        outState.putBoolean("externalDocument", externalDocument)
        outState.putBoolean("openingCancelled", reader.openingCancelled)
        outState.putBoolean("readerVisible", reader.readerVisible)
        outState.putBoolean("openingDocument", reader.loading)
        reader.pendingExternalOpen.value?.let { outState.putParcelable("pendingExternalOpen", Intent(it)) }
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        reader.setAppVisible(true)
    }

    override fun onResume() {
        super.onResume()
        reader.refreshRecentDocuments()
        refreshLibraryAccess()
    }

    override fun onStop() {
        reader.setAppVisible(false)
        reader.flushDocumentState()
        editing.requestCheckpoint()
        super.onStop()
    }

    override fun onDestroy() {
        nativeApp.dispose()
        markdownCopyPickers.values.forEach { it.unregister() }
        markdownCopyPickers.clear()
        super.onDestroy()
    }

    /** The registry key carries the durable request, including late results after recreation. */
    private fun markdownCopyPicker(requestId: String): ActivityResultLauncher<String> =
        markdownCopyPickers.getOrPut(requestId) {
            activityResultRegistry.register("alldoc-markdown-copy-$requestId", ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
                editing.acceptSaveCopy(requestId, uri)
            }
        }

    private fun saveMarkdownCopy(draftId: String) {
        lifecycleScope.launch {
            val request = editing.prepareSaveCopy(draftId) ?: return@launch
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                editing.cancelPendingPicker(request.requestId, "The copy picker wasn't opened. Return to the draft to save a copy.")
                return@launch
            }
            try {
                markdownCopyPicker(request.requestId).launch(request.name)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: ActivityNotFoundException) {
                editing.cancelPendingPicker(request.requestId, "No file picker is available. Your draft is preserved.")
            } catch (_: SecurityException) {
                editing.cancelPendingPicker(request.requestId, "The file picker could not be opened. Your draft is preserved.")
            } catch (_: Exception) {
                editing.reportPickerUncertain(request.requestId, "The copy picker outcome is uncertain. Your draft is preserved.")
            }
        }
    }

    private fun refreshLibraryAccess(returned: Boolean = false) {
        if (if (returned) access.returned() else access.refresh()) reader.refreshLibrary()
    }

    private fun requestLibraryAccess() {
        refreshLibraryAccess()
        val legacy = Build.VERSION.SDK_INT < 30
        val previouslyRequested = access.legacyRequested
        if (!access.beginRequest(legacy)) return
        if (!legacy || previouslyRequested && !shouldShowRequestPermissionRationale(Manifest.permission.READ_EXTERNAL_STORAGE)) {
            if (!LibraryAccess.openSettings(packageName, !legacy) { libraryAccess.launch(it) }) access.launchFailed()
        } else try { legacyLibraryAccess.launch(Manifest.permission.READ_EXTERNAL_STORAGE) }
            catch (_: ActivityNotFoundException) { access.launchFailed() }
            catch (_: SecurityException) { access.launchFailed() }
    }

    private fun setFullscreen(enabled: Boolean) {
        if (Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = when {
                !enabled -> windowedCutoutMode
                Build.VERSION.SDK_INT >= 30 -> WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                else -> WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (enabled) hide(WindowInsetsCompat.Type.systemBars()) else show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun openIntent(intent: Intent) {
        if (intent.action != Intent.ACTION_VIEW && intent.action != Intent.ACTION_SEND) return
        externalDocument = true
        documentUri(intent)?.let { uri ->
            if (uri.scheme != "content" && uri.scheme != "file") reader.rejectOpen("Only local files are supported.")
            else if (runCatching { intent.getBooleanExtra(AllDocClient.EXTRA_RAW_TEXT, false) }.getOrDefault(false))
                reader.rejectOpen("This file type is not supported.")
            else reader.open(uri, persistPermission = (intent.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0,
                mimeHint = intent.type)
            return
        }
        reader.rejectOpen(if (intent.action == Intent.ACTION_SEND) "No readable document was shared." else "No document provided.")
    }

    @Suppress("DEPRECATION")
    private fun documentUri(intent: Intent): Uri? {
        val uri = runCatching { when (intent.action) {
            Intent.ACTION_SEND -> intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
            Intent.ACTION_VIEW -> intent.data
            else -> null
        } }.getOrNull()
        return uri
    }
}
