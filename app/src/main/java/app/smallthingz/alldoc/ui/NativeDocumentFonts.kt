package app.smallthingz.alldoc.ui

import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.alldoc.AllDocSelectableLabels

import android.content.Context
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.Parcelable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.core.view.ViewCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.fonts.*
import app.smallthingz.alldoc.state.AppAppearance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import smallthingz.ui.components.*

/** A retained, virtualized manager for app-owned document fonts. It never applies a font to app chrome. */
internal class NativeDocumentFonts(
    private val context: Context,
    owner: LifecycleOwner,
    private val fonts: DocumentFontSettingsAdapter,
    private val onBack: () -> Unit,
    private val appAppearance: () -> AppAppearance,
) : NativeReaderRoute {
    private val scope = owner.lifecycleScope
    private var active = false
    private var disposed = false
    private var state = fonts.state()
    private var palette = NativeReaderTheme.palette(context, appAppearance())
    private var controls = NativeControlStyle(palette).palette
    private val root = NativeSurface(context, surfaceStyle())
    override val view: View get() = root
    private val manager = LinearLayoutManager(context)
    private val adapter = FontRows()
    private val list = RecyclerView(context).apply {
        layoutManager = manager
        adapter = this@NativeDocumentFonts.adapter
        itemAnimator = null
        clipToPadding = false
        setPadding(dp(16), dp(8), dp(16), dp(16))
        descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
    }
    private val back = nativeControlButton(context, "Back", R.drawable.ic_reader_back, iconOnly = true) {
        if (allowed() && !handleBack()) onBack()
    }.apply { AllDocAppearance.bindButtonIconGrain(this, controls) }
    private val title = NativeText(context, controls, NativeTextStyle(22f, 28f, 700)).apply {
        text = context.getString(R.string.document_fonts)
        gravity = Gravity.CENTER
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        isAccessibilityHeading = true
        setPadding(dp(8), 0, dp(8), 0)
    }
    private val importButton = readerAction(context, context.getString(R.string.action_import), controls) {
        dispatch(Action(Kind.IMPORT))
    }.apply { contentDescription = "Import fonts" }
    private var selectedFile: String? = null
    private var selectedOrigin: String? = null
    private var expandedReport: String? = null
    private var expandedOperation: String? = null
    private var rootScroll: Parcelable? = null
    private var fileScroll: Parcelable? = null
    private var pendingScroll: Parcelable? = null
    private var noticeSource: DocumentFontOrigin? = null
    private var noticeChunks: List<String>? = null
    private var diagnosticSource: Pair<String, String>? = null
    private var diagnosticChunks: List<String>? = null
    private var noticeJob: Job? = null
    private var noticeRevision = 0L
    private var rowState: DocumentFontSettingsState? = null
    private var rowSelection: Triple<String?, String?, String?>? = null
    private var rowOperationExpansion: String? = null

    init {
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            setPadding(dp(4), 0, dp(8), 0)
            addView(back, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(importButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        root.addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun allowed() = active && !disposed
    private fun mutable(current: DocumentFontSettingsState) = current.ready && current.inventory != null && current.operation?.running != true
    private fun installed(current: DocumentFontSettingsState, id: String?) = current.inventory?.installed?.firstOrNull { it.sha256 == id }
    private fun downloadable(current: DocumentFontSettingsState) = current.currentDocument?.let { document ->
        val equivalentRetry = document.retryDownloadOperationId?.let { operationId ->
            current.operation?.let { it.id == operationId && !it.running && it.canRetry }
        } == true
        !equivalentRetry && document.status == DocumentFontReportStatus.AVAILABLE &&
            document.missingFaces.any { face -> face.downloadMatch != null }
    } == true

    override fun bind(active: Boolean) {
        if (disposed) return
        val activityChanged = this.active != active
        this.active = active
        val next = fonts.state()
        val previous = state
        state = next
        if (expandedReport != next.currentDocument?.snapshotId) expandedReport = null
        if (expandedOperation != next.operation?.id || next.operation?.running != false ||
            previous.operation?.diagnostic != next.operation?.diagnostic || next.operation?.diagnostic.isNullOrEmpty())
            expandedOperation = null
        val nextPalette = NativeReaderTheme.palette(context, appAppearance())
        val paletteChanged = nextPalette != palette
        if (paletteChanged) {
            palette = nextPalette
            controls = NativeControlStyle(palette).palette
            root.applyStyle(surfaceStyle())
            title.applyPalette(controls)
        }
        back.bindReaderAction(controls, enabled = allowed(), container = controls.selection)
        importButton.bindReaderAction(controls, enabled = allowed() && mutable(state))
        if (!active) { list.stopScroll(); noticeJob?.cancel(); noticeJob = null }
        prepareNotice()
        // Byte progress must not rebuild the inventory or replace the focused action owner.
        val structural = next.copy(operation = next.operation?.copy(receivedBytes = 0L, totalBytes = null))
        val selection = Triple(selectedFile, selectedOrigin, expandedReport)
        if (structural != rowState || selection != rowSelection || expandedOperation != rowOperationExpansion) {
            rowState = structural
            rowSelection = selection
            rowOperationExpansion = expandedOperation
            adapter.submit(rows())
        } else if (previous.operation != next.operation) adapter.refreshOperation()
        if (activityChanged || paletteChanged) adapter.refreshBindings()
        restoreScrollIfNeeded()
    }

    private fun rows(): List<Row> = buildList<Row> {
        state.operation?.let { operation ->
            add(Row(Key("operation", operation.id), operation.label, operationDetail(operation),
                action = when {
                    operation.running && operation.canCancel -> Action(Kind.CANCEL, operation.id)
                    !operation.running && operation.canRetry -> Action(Kind.RETRY, operation.id)
                    else -> null
                }, button = if (operation.running) "Cancel" else "Retry", progress = true,
                diagnosticAction = operation.diagnostic?.takeIf { !operation.running && it.isNotEmpty() }?.let { diagnostic ->
                    Action(Kind.DIAGNOSTIC, operation.id, diagnostic, expanded = expandedOperation == operation.id)
                }))
            if (!operation.running && expandedOperation == operation.id && !operation.diagnostic.isNullOrEmpty()) {
                val group = Key("operation", operation.id)
                val chunks = diagnosticChunks
                if (chunks == null) add(Row(Key("diagnostic-loading", operation.id), "Loading details…", group = group))
                else chunks.forEachIndexed { index, chunk ->
                    add(Row(Key("diagnostic", operation.id, index.toString()),
                        body = visibleTextChunk(chunk, index == chunks.lastIndex), group = group))
                }
            }
        }
        state.error?.let { add(Row(Key("error"), "Fonts could not be updated", it, Action(Kind.REFRESH), "Retry")) }
        val font = installed(state, selectedFile)
        if (selectedFile != null) {
            if (font == null) {
                when {
                    !state.ready && state.inventory == null -> add(Row(Key("loading"), "Loading document fonts…"))
                    state.inventory == null -> add(Row(Key("unavailable"), "Font details unavailable", "The installed font list could not be loaded."))
                    else -> add(Row(Key("removed"), "Font no longer installed", "Use Back to return to your document fonts."))
                }
                return@buildList
            }
            val origin = font.origins.firstOrNull { it.id == selectedOrigin }
            if (selectedOrigin != null) {
                add(Row(Key("notice-title", font.sha256, selectedOrigin.orEmpty()), origin?.label ?: "Font notice",
                    origin?.version?.takeIf { it.isNotBlank() }))
                when {
                    origin == null -> add(Row(Key("notice-missing"), "Notice no longer available", "The installed font's source information changed."))
                    noticeChunks == null -> add(Row(Key("notice-loading"), "Loading notice…"))
                    noticeChunks!!.isEmpty() -> add(Row(Key("notice-empty"), "No licence information included", "This source did not include a notice."))
                    else -> noticeChunks!!.forEachIndexed { index, text ->
                        add(Row(Key("notice-text", origin.id, index.toString()), body = visibleTextChunk(text, index == noticeChunks!!.lastIndex)))
                    }
                }
                return@buildList
            }
            val summaryGroup = Key("font-summary", font.sha256)
            add(Row(Key("font-title", font.sha256), familyLabel(font), "${font.format.name} · ${readerBytes(font.bytes)} · ${faceCount(font.faces.size)}", group = summaryGroup))
            font.faces.forEach { face ->
                add(Row(Key("face", font.sha256, face.collectionIndex.toString()), face.family,
                    listOf(face.subfamily.takeIf { it.isNotBlank() }, "Weight ${face.weight}", if (face.italic) "Italic" else "Upright").filterNotNull().joinToString(" · "), group = summaryGroup))
            }
            font.origins.forEach { source ->
                add(Row(Key("origin", font.sha256, source.id), source.label,
                    listOf(if (source.imported) "Imported" else "Downloaded", source.version.takeIf { it.isNotBlank() }).filterNotNull().joinToString(" · "),
                    Action(Kind.NOTICE, font.sha256, source.id), "Notices", group = Key("origins", font.sha256)))
            }
            add(Row(Key("remove", font.sha256), "Remove installed copy", "Removes this font file from AllDoc. Imported originals are kept.",
                Action(Kind.REMOVE, font.sha256), "Remove"))
            return@buildList
        }
        val inventory = state.inventory
        state.documentUpdate?.let { add(Row(Key("document-update"), "Current document", it)) }
        if (!state.ready && inventory == null) add(Row(Key("loading"), "Loading document fonts…"))
        state.currentDocument?.let { document ->
            val group = Key("document", document.snapshotId)
            val detail = document.reportSummary ?: document.detail ?: when (document.status) {
                DocumentFontReportStatus.PENDING -> "Checking document fonts…"
                DocumentFontReportStatus.UNSUPPORTED -> "Font information is not available for this document format."
                DocumentFontReportStatus.UNAVAILABLE -> "Font information is not available for this document."
                DocumentFontReportStatus.AVAILABLE -> if (document.missingFaces.isEmpty()) "No missing fonts were reported." else "Reported font matches for this document."
            }
            val hasDetails = document.reportSummary != null && !document.detail.isNullOrBlank()
            add(Row(Key("document", document.snapshotId), document.title, detail,
                action = if (hasDetails) Action(Kind.REPORT, document.snapshotId, expanded = expandedReport == document.snapshotId) else null,
                button = if (hasDetails) context.getString(R.string.action_details) else null, group = group))
            if (hasDetails && expandedReport == document.snapshotId)
                add(Row(Key("report-details", document.snapshotId), body = document.detail, group = group))
            if (document.status == DocumentFontReportStatus.AVAILABLE) {
                document.missingFaces.forEach { face ->
                    val current = face.currentMatchSummary()
                    val candidate = listOfNotNull(face.downloadFamily?.takeIf { it.isNotBlank() },
                        face.downloadStyle?.takeIf { it.isNotBlank() }).joinToString(" · ")
                    val available = when (face.downloadMatch) {
                        DocumentFontMatch.EXACT -> "Exact font available" + if (candidate.isBlank()) " to download" else ": $candidate"
                        DocumentFontMatch.SUBSTITUTE -> "Substitute available" + if (candidate.isBlank()) " to download" else ": $candidate"
                        else -> if (candidate.isEmpty()) "No download available" else null
                    }
                    val detail = if (available == null) current else "$current\n$available"
                    add(Row(Key("missing", document.snapshotId, face.id),
                        listOf(face.requestedFamily, face.requestedStyle).filter { it.isNotBlank() }.joinToString(" · "), detail, group = group))
                    if (expandedReport == document.snapshotId) {
                        face.mixedResolutions.forEachIndexed { index, resolution ->
                            add(Row(Key("resolution", face.id, index.toString()), title = resolution.description(), group = group))
                        }
                    }
                }
                if (downloadable(state)) add(Row(Key("download", document.snapshotId), "Download available fonts",
                    "Only fonts listed in this report will be downloaded.", Action(Kind.DOWNLOAD, document.snapshotId), "Download", group = group))
                if (expandedReport == document.snapshotId) {
                    document.layoutMatchDetails.forEachIndexed { index, details ->
                        add(Row(Key("layout-match", document.snapshotId, index.toString()), body = details, group = group))
                    }
                }
            }
        }
        if (inventory != null) {
            val files = inventory.installed
            val group = Key("installed")
            if (files.isEmpty()) add(Row(Key("storage"), "No document fonts installed",
                "Import TTF, OTF or TTC font files.", group = group))
            else {
                val fileCount = context.resources.getQuantityString(R.plurals.font_file_count, files.size, files.size)
                val faces = faceCount(files.sumOf { it.faces.size })
                add(Row(Key("storage"), "Installed fonts", "$fileCount · $faces · ${readerBytes(files.sumOf { it.bytes })}", group = group))
            }
            files.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER, ::familyLabel)).forEach { font ->
                val sources = font.origins.map { if (it.imported) "Imported" else "Downloaded" }.distinct().joinToString(" / ")
                add(Row(Key("file", font.sha256), familyLabel(font),
                    "$sources · ${faceCount(font.faces.size)} · ${readerBytes(font.bytes)}", Action(Kind.FILE, font.sha256), group = group))
            }
        }
    }.let { rows -> rows.mapIndexed { index, row -> row.copy(
        groupStart = index == 0 || rows[index - 1].group != row.group,
        groupEnd = index == rows.lastIndex || rows[index + 1].group != row.group) } }

    private fun operationDetail(operation: DocumentFontOperationState): String = operation.error ?: when {
        operation.totalBytes != null -> "${readerBytes(operation.receivedBytes)} of ${readerBytes(operation.totalBytes)}"
        operation.receivedBytes > 0 -> "${readerBytes(operation.receivedBytes)} received"
        operation.running -> "In progress…"
        else -> ""
    }
    private fun faceCount(count: Int) = context.resources.getQuantityString(R.plurals.font_face_count, count, count)
    private fun familyLabel(font: InstalledDocumentFont) = font.faces.map { it.family }.distinct().joinToString(", ")

    private fun enabled(action: Action?, current: DocumentFontSettingsState = state): Boolean {
        if (!allowed() || action == null) return false
        return when (action.kind) {
            Kind.IMPORT -> mutable(current)
            Kind.REFRESH -> current.operation?.running != true
            Kind.DOWNLOAD -> mutable(current) && current.currentDocument?.snapshotId == action.id && downloadable(current)
            Kind.REMOVE -> mutable(current) && installed(current, action.id) != null
            Kind.FILE -> installed(current, action.id) != null
            Kind.NOTICE -> installed(current, action.id)?.origins?.any { it.id == action.second } == true
            Kind.REPORT -> current.currentDocument?.let { it.snapshotId == action.id && it.reportSummary != null &&
                !it.detail.isNullOrBlank() && (expandedReport == it.snapshotId) == action.expanded } == true
            Kind.DIAGNOSTIC -> current.operation?.let { it.id == action.id && !it.running &&
                it.diagnostic == action.second && (expandedOperation == it.id) == action.expanded } == true
            Kind.CANCEL -> current.operation?.let { it.id == action.id && it.running && it.canCancel } == true
            Kind.RETRY -> current.operation?.let { it.id == action.id && !it.running && it.canRetry } == true
        }
    }
    private fun dispatch(action: Action) {
        val current = fonts.state()
        if (!enabled(action, current)) return
        when (action.kind) {
            Kind.IMPORT -> fonts.actions.importFonts()
            Kind.REFRESH -> fonts.actions.refresh()
            Kind.DOWNLOAD -> fonts.actions.downloadAvailable(action.id)
            Kind.CANCEL -> fonts.actions.cancel(action.id)
            Kind.RETRY -> fonts.actions.retry(action.id)
            Kind.REMOVE -> fonts.actions.remove(action.id)
            Kind.REPORT -> { expandedReport = action.id.takeUnless { it == expandedReport }; bind(active) }
            Kind.DIAGNOSTIC -> { expandedOperation = action.id.takeUnless { it == expandedOperation }; bind(active) }
            Kind.FILE -> { rootScroll = manager.onSaveInstanceState(); selectedFile = action.id; selectedOrigin = null; resetPosition() }
            Kind.NOTICE -> { fileScroll = manager.onSaveInstanceState(); selectedOrigin = action.second; resetPosition() }
        }
    }
    private fun resetPosition() { list.stopScroll(); manager.scrollToPosition(0); rowSelection = null; bind(active) }

    private fun prepareNotice() {
        val origin = installed(state, selectedFile)?.origins?.firstOrNull { it.id == selectedOrigin }
        val operation = state.operation?.takeIf { !it.running && expandedOperation == it.id }
        val diagnostic = operation?.diagnostic?.takeIf { it.isNotEmpty() }?.let { operation.id to it }
        val noticeChanged = origin != noticeSource
        val diagnosticChanged = diagnostic != diagnosticSource
        if (noticeChanged || diagnosticChanged) {
            noticeRevision++; noticeJob?.cancel(); noticeJob = null
            // Changing one disclosure must not erase the other disclosure's already-loaded text.
            if (noticeChanged) { noticeSource = origin; noticeChunks = null }
            if (diagnosticChanged) { diagnosticSource = diagnostic; diagnosticChunks = null }
        }
        val readNotice = origin != null && noticeChunks == null
        val readDiagnostic = diagnostic != null && diagnosticChunks == null
        if (!allowed() || !readNotice && !readDiagnostic || noticeJob?.isActive == true) return
        val revision = noticeRevision
        noticeJob = scope.launch {
            val chunks = withContext(Dispatchers.Default) {
                val notice = if (readNotice) splitText(requireNotNull(origin).notice) { ensureActive() } else null
                val failure = if (readDiagnostic) splitText(requireNotNull(diagnostic).second) { ensureActive() } else null
                notice to failure
            }
            if (allowed() && revision == noticeRevision && noticeSource == origin && diagnosticSource == diagnostic) {
                if (readNotice) noticeChunks = chunks.first
                if (readDiagnostic) diagnosticChunks = chunks.second
                adapter.submit(rows())
                restoreScrollIfNeeded()
            }
        }
    }

    override fun handleBack(): Boolean {
        if (!allowed()) return false
        when {
            selectedOrigin != null -> { selectedOrigin = null; pendingScroll = fileScroll }
            selectedFile != null -> { selectedFile = null; pendingScroll = rootScroll }
            else -> return false
        }
        rowSelection = null; bind(active); return true
    }
    override fun canPredictBack() = selectedFile == null
    override fun saveState(out: Bundle) {
        out.putString("fontFile", selectedFile); out.putString("fontOrigin", selectedOrigin)
        out.putParcelable("fontList", manager.onSaveInstanceState())
        out.putParcelable("fontRootList", rootScroll); out.putParcelable("fontFileList", fileScroll)
    }
    @Suppress("DEPRECATION")
    override fun restoreState(saved: Bundle) {
        selectedFile = saved.getString("fontFile"); selectedOrigin = saved.getString("fontOrigin")
        pendingScroll = saved.getParcelable("fontList")
        rootScroll = saved.getParcelable("fontRootList"); fileScroll = saved.getParcelable("fontFileList")
    }
    private fun restoreScrollIfNeeded() {
        val saved = pendingScroll ?: return
        if (!allowed() || !state.ready || state.inventory == null) return
        val origin = installed(state, selectedFile)?.origins?.firstOrNull { it.id == selectedOrigin }
        if (origin != null && noticeChunks == null) return
        pendingScroll = null
        manager.onRestoreInstanceState(saved)
    }
    override fun dispose() {
        disposed = true; active = false; noticeRevision++
        noticeJob?.cancel(); noticeJob = null; list.stopScroll(); list.adapter = null
    }
    private fun surfaceStyle() = NativeSurfaceStyle(palette.surface, cornerRadiusDp = 0f, noise = palette.paper)
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density + .5f).toInt()

    private enum class Kind { IMPORT, REFRESH, DOWNLOAD, CANCEL, RETRY, REMOVE, FILE, NOTICE, REPORT, DIAGNOSTIC }
    private data class Action(val kind: Kind, val id: String = "", val second: String = "", val expanded: Boolean = false)
    private data class Key(val kind: String, val id: String = "", val second: String = "")
    private data class Row(val key: Key, val title: String = "", val detail: String? = null,
        val action: Action? = null, val button: String? = null, val progress: Boolean = false, val body: String? = null,
        val group: Key = key, val groupStart: Boolean = true, val groupEnd: Boolean = true,
        val diagnosticAction: Action? = null)

    private inner class FontRows : RecyclerView.Adapter<FontHolder>() {
        private var rows = emptyList<Row>()
        private val ids = linkedMapOf<Key, Long>()
        init { setHasStableIds(true) }
        override fun getItemCount() = rows.size
        override fun getItemId(position: Int) = ids.getOrPut(rows[position].key) { ids.size.toLong() }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = FontHolder()
        override fun onBindViewHolder(holder: FontHolder, position: Int) { holder.bind(rows[position], getItemId(position)) }
        override fun onViewRecycled(holder: FontHolder) { holder.retireProgress(); super.onViewRecycled(holder) }
        fun submit(next: List<Row>) {
            val previous = rows
            val changes = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize() = previous.size
                override fun getNewListSize() = next.size
                override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int) = previous[oldItemPosition].key == next[newItemPosition].key
                override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int) = previous[oldItemPosition] == next[newItemPosition]
            })
            rows = next; changes.dispatchUpdatesTo(this)
        }
        fun refreshOperation() { rows.indexOfFirst { it.progress }.takeIf { it >= 0 }?.let { notifyItemChanged(it) } }
        fun refreshBindings() { if (rows.isNotEmpty()) notifyItemRangeChanged(0, rows.size) }
    }

    private inner class FontHolder : RecyclerView.ViewHolder(NativeGroupLayout(context, 20f)) {
        private val group = itemView as NativeGroupLayout
        private val row = NativeSettingsRow(context, controls, NativeSettingsRowStyle(horizontalPaddingDp = 14f, verticalPaddingDp = 12f))
        private var current: Row? = null
        private val button = readerAction(context, "", controls) { current?.action?.let(::dispatch) }
            .apply { exposeReaderActionState() }
        private val detailsButton = readerAction(context, "", controls) {
            current?.diagnosticAction?.let(::dispatch)
        }
        private val actions = NativeChoiceFlow(context).apply { addView(button); addView(detailsButton) }
        private val arrow = ImageView(context).apply {
            setImageDrawable(AllDocAppearance.foregroundIcon(this,
                context.getDrawable(R.drawable.ic_reader_chevron_right)?.mutate(), controls))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val progressView = FrameLayout(context)
        private var progressSlot: ReaderProgressSlot? = null
        private val knownProgress by lazy {
            NativeDeterminateLinearProgress(context, controls.accent, palette.secondaryContainer,
                resourcesDensity()).apply {
                    id = View.generateViewId()
                    AllDocAppearance.bindProgress(this, controls)
                }
        }
        private val unknownProgress by lazy {
            readerIndeterminateProgress(context, controls.accent, palette.secondaryContainer, scope).apply {
                id = View.generateViewId()
                AllDocAppearance.bindProgress(this, controls)
            }
        }
        private fun resourcesDensity() = context.resources.displayMetrics.density
        fun retireProgress() {
            progressSlot?.show(null)
            progressView.visibility = View.GONE
            row.labelFor = View.NO_ID
        }
        private val body = AllDocSelectableLabels.create(context, controls, "", NativeTextStyle(14f, 21f)).apply {
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        init {
            group.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }
            for (child in listOf(row, progressView, body)) {
                val height = if (child === progressView) dp(3) else ViewGroup.LayoutParams.WRAP_CONTENT
                group.addRow(child, NativeGroupLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height))
            }
        }
        fun bind(value: Row, rowId: Long) {
            val previous = current
            if (previous?.action != value.action || previous?.button != value.button) {
                if (previous?.button != null) button.cancelInput()
                if (previous?.action != null && previous.button == null) {
                    row.cancelPendingInputEvents()
                    row.cancelLongPress()
                    row.isPressed = false
                }
            }
            if (previous?.diagnosticAction != value.diagnosticAction) detailsButton.cancelInput()
            current = value
            group.setJoinedEdges(if (value.groupStart && value.groupEnd) null else NativeGroupEdges(value.groupStart, value.groupEnd))
            AllDocAppearance.bindGroup(group, palette.field, controls.outline, controls)
            group.setJoinedSeparatorColor(controls.outline)
            row.applyPalette(controls); body.applyPalette(controls)
            val spacing = if (value.groupEnd) dp(8) else 0
            (group.layoutParams as RecyclerView.LayoutParams).let { params ->
                if (params.bottomMargin != spacing) { params.bottomMargin = spacing; group.layoutParams = params }
            }
            val operation = state.operation?.takeIf { value.progress && it.id == value.key.id }
            row.visibility = if (value.body == null) View.VISIBLE else View.GONE
            body.visibility = if (value.body == null) View.GONE else View.VISIBLE
            body.isEnabled = allowed()
            if (value.body != null && body.text.toString() != value.body) body.text = value.body
            row.titleView.maxLines = if (value.key.kind == "file") 2 else Int.MAX_VALUE
            row.titleView.ellipsize = if (value.key.kind == "file") TextUtils.TruncateAt.END else null
            val actionEnabled = enabled(value.action)
            val hasButton = value.button != null && value.action != null
            val hasDiagnostic = value.diagnosticAction != null
            button.visibility = if (hasButton) View.VISIBLE else View.GONE
            detailsButton.visibility = if (hasDiagnostic) View.VISIBLE else View.GONE
            val detailsLabel = context.getString(if (value.diagnosticAction?.expanded == true)
                R.string.action_hide_details else R.string.action_details)
            detailsButton.bindReaderAction(controls, detailsLabel, enabled = enabled(value.diagnosticAction))
            detailsButton.contentDescription = "$detailsLabel ${operation?.label.orEmpty()}"
            row.bind(operation?.label ?: value.title, operation?.let(::operationDetail) ?: value.detail,
                onClick = value.action?.takeIf { value.button == null }?.let { action -> { dispatch(action) } })
            row.isEnabled = if (value.action != null && value.button == null) actionEnabled else allowed()
            when {
                hasButton || hasDiagnostic -> row.setAccessory(actions)
                value.action?.kind == Kind.FILE -> {
                    AllDocAppearance.bindForegroundIcon(arrow.drawable, controls)
                    arrow.imageTintList = ColorStateList.valueOf(controls.muted)
                    row.setAccessory(arrow, FrameLayout.LayoutParams(dp(20), dp(20)))
                }
                else -> row.setAccessory(null)
            }
            val report = value.action?.takeIf { it.kind == Kind.REPORT }
            val reportExpanded = report?.expanded == true
            button.bindReaderAction(controls, value.button.orEmpty(), enabled = actionEnabled,
                container = if (reportExpanded) controls.selection else android.graphics.Color.TRANSPARENT)
            button.isSelected = reportExpanded
            ViewCompat.setStateDescription(button, report?.let { if (reportExpanded) "Expanded" else "Collapsed" })
            val reportLabel = report?.let { context.getString(if (reportExpanded)
                R.string.action_hide_details else R.string.action_details) }
            button.tooltipText = reportLabel
            button.contentDescription = when (value.action?.kind) {
                Kind.REPORT -> "$reportLabel ${value.title}"
                Kind.REMOVE -> "Remove installed font copy"
                Kind.NOTICE -> "Notices for ${value.title}"
                Kind.DOWNLOAD -> "Download available fonts"
                else -> "${value.button.orEmpty()} ${value.title}"
            }
            if (!active || operation?.running != true) {
                retireProgress()
            } else {
                val density = resourcesDensity()
                val total = operation.totalBytes
                val indicator = if (total == null) unknownProgress.apply {
                    bindColors(controls.accent, palette.secondaryContainer, density)
                } else knownProgress.apply {
                    val fraction = (operation.receivedBytes.toDouble() / total * 1000).toInt().coerceIn(0, 1000) / 1000f
                    // Existing adapter IDs are keyed to the authoritative String operation ID.
                    bind(fraction, controls.accent, palette.secondaryContainer, density, operationId = rowId, terminal = false)
                }
                AllDocAppearance.bindProgress(indicator, controls)
                progressView.visibility = View.VISIBLE
                row.labelFor = indicator.id
                val slot = progressSlot ?: ReaderProgressSlot(progressView).also { progressSlot = it }
                slot.show(indicator)
            }
        }
    }
}
