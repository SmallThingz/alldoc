package app.smallthingz.alldoc.ui

import android.os.Bundle
import android.view.View
import androidx.activity.ComponentActivity
import app.smallthingz.alldoc.BuildConfig
import app.smallthingz.alldoc.fonts.DocumentFontSettingsAdapter

/** Connects retained native routes to the Activity-owned document operations. */
internal class NativeReaderApp(
    private val activity: ComponentActivity,
    private val model: ReaderModel,
    private val access: ReaderAccessModel?,
    private val onOpen: () -> Unit,
    private val onExport: (ReaderModel.ExportKind, Long) -> Unit,
    private val onShare: (Long) -> Unit,
    private val onChooseStorage: () -> Unit,
    private val onPrint: (Long) -> Unit,
    private val onLibraryAccess: () -> Unit,
    private val onInternalOpen: () -> Unit,
    private val onFullscreen: (Boolean) -> Unit,
    private val externalDocument: () -> Boolean,
    savedState: Bundle?,
    private val editing: MarkdownEditModel? = null,
    private val onSaveMarkdownCopy: (String) -> Unit = {},
    private val onExternalBack: (Long) -> Boolean = { false },
    private val documentFonts: DocumentFontSettingsAdapter? = null,
) {
    private var document: NativeReaderDocumentRoute? = null
    private lateinit var host: NativeReaderHost
    val view: View get() = host

    init {
        host = NativeReaderHost(activity, activity, model, access, externalDocument,
            createRoute = ::createRoute, savedState = savedState,
            onReaderVisibility = onFullscreen,
            onCloseSearch = { document?.closeSearch() },
            onExport = onExport, onPrint = onPrint, onExternalBack = onExternalBack,
            onEditorRemoved = { editing?.endDocumentFontInteraction(model::setDocumentFontInteraction) })
    }

    private fun createRoute(name: String): NativeReaderRoute = when (name) {
        "home" -> NativeReaderHomeRoute(activity, activity, model, access,
            onOpen = onOpen, onInternalOpen = onInternalOpen,
            onSettings = { host.push("settings") },
            onAbout = { model.cancelAutomaticResume(); host.showPanel("about") },
            onAccess = { if (access != null) host.push("library-access") else onOpen() },
            editing = editing, onMarkdownDrafts = { editing?.let { onInternalOpen(); it.showDrafts(); host.push("edit") } })
        "reader" -> NativeReaderDocumentRoute(activity, model,
            onHome = { identity -> if (host.goHome(identity)) onInternalOpen() }, onPanel = { host.showPanel(it) }, onShare = onShare,
            onEdit = editing?.let { editor -> { identity: Long ->
                editor.begin { model.readMarkdownEditSource(identity) }
                host.push("edit")
            } }, documentFonts = documentFonts,
            onFonts = documentFonts?.let { { identity -> openFonts(identity) } })
            .also { document = it }
        "edit" -> NativeReaderEditRoute(activity, requireNotNull(editing),
            onBack = { host.pop() }, onSaveCopy = onSaveMarkdownCopy, appTheme = { model.appTheme }, appAppearance = { model.appAppearance },
            captureBackOwner = host::captureBackOwner,
            fontDocumentIdentity = { model.documentId.takeIf { model.readerVisible } },
            onFontInteraction = model::setDocumentFontInteraction)
        "settings" -> NativeReaderSettings(activity, model, access,
            onBack = { host.pop() }, onRequestAccess = onLibraryAccess,
            onChooseStorage = onChooseStorage, onClear = { host.showClearCopies() },
            onExamples = { if (BuildConfig.DEBUG) host.push("examples") },
            onFonts = documentFonts?.let { { openFonts(model.documentId) } })
        "fonts" -> NativeDocumentFonts(activity, activity, requireNotNull(documentFonts),
            onBack = { host.pop() }, appAppearance = { model.appAppearance })
        "library-access" -> NativeReaderAccessRoute(activity, requireNotNull(access),
            onRequest = onLibraryAccess, onSkip = { host.pop() }, appTheme = { model.appTheme }, appAppearance = { model.appAppearance })
        "examples" -> {
            NativeExamplesRoute(activity, activity, onBack = { host.pop() }, onOpen = {
                onInternalOpen(); model.openExample(it)
            }, appTheme = { model.appTheme }, appAppearance = { model.appAppearance })
        }
        "licenses" -> NativeLicensesRoute(activity, activity, onBack = { host.pop() }, appTheme = { model.appTheme }, appAppearance = { model.appAppearance })
        else -> error("Unknown reader route: $name")
    }

    private fun openFonts(identity: Long) {
        if (identity != model.documentId) return
        model.refreshDocumentFontReport(identity)
        if (identity == model.documentId) host.push("fonts")
    }

    internal suspend fun prepareExternalOpen(): Boolean = host.prepareExternalOpen()

    internal fun dumpPageFrame(prefix: String, writer: java.io.PrintWriter) {
        if (!BuildConfig.DEBUG) return
        val route = document
        if (route == null) writer.println("${prefix}alldocPageFrame={\"status\":\"no_document_route\"}")
        else route.dumpPageFrame(prefix, writer)
    }

    internal fun dumpHomePaint(prefix: String, writer: java.io.PrintWriter) {
        if (BuildConfig.DEBUG) host.dumpHomePaint(prefix, writer)
    }

    fun start() = host.start()
    fun back(): Boolean = host.pop()
    fun followBack(progress: Float) = host.followBack(progress)
    fun cancelBack() = host.cancelBack()
    fun saveState(out: Bundle) = host.saveState(out)
    fun dispose() {
        host.dispose()
        if (!activity.isChangingConfigurations) editing?.endDocumentFontInteraction(model::setDocumentFontInteraction)
        document = null
    }

    companion object {
        fun restoresEditor(saved: Bundle?): Boolean = NativeReaderHost.restoresEditor(saved)
    }
}
