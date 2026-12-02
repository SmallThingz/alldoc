package app.smallthingz.alldoc.ui

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.core.view.OneShotPreDrawListener
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowCompat
import androidx.core.graphics.Insets
import app.smallthingz.alldoc.R
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import smallthingz.ui.components.NativeActionSheet
import smallthingz.ui.input.phase.NativeClickPhaseNode
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeTextStyle
import kotlin.math.roundToInt

/** A retained route owns its view and updates it without replacing focused controls. */
internal interface NativeReaderRoute {
    val view: View
    fun bind(active: Boolean)
    fun dispose()
    fun saveState(out: Bundle) = Unit
    fun restoreState(saved: Bundle) = Unit
    fun handleBack(): Boolean = false
    fun prepareHome(): Boolean = false
    fun canPredictBack(): Boolean = false
    fun followBack(progress: Float): Boolean = false
    fun cancelBack() = Unit
}

/**
 * Owns the native route stack. Factories are required for every admitted route so
 * an incomplete migration cannot silently substitute an empty reader surface.
 */
internal class NativeReaderHost(
    context: Context,
    private val owner: LifecycleOwner,
    private val model: ReaderModel,
    private val access: ReaderAccessModel?,
    private val externalDocument: () -> Boolean,
    private val createRoute: (String) -> NativeReaderRoute,
    savedState: Bundle?,
    private val onReaderVisibility: (Boolean) -> Unit,
    private val onCloseSearch: () -> Unit,
    private val onExport: (ReaderModel.ExportKind, Long) -> Unit,
    private val onPrint: (Long) -> Unit,
    private val onExternalBack: (Long) -> Boolean = { false },
    private val onEditorRemoved: () -> Unit = {},
) : FrameLayout(context) {
    internal fun dumpHomePaint(prefix: String, writer: java.io.PrintWriter) {
        if (!app.smallthingz.alldoc.BuildConfig.DEBUG) return
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            writer.println("${prefix}alldocHomePaint={\"status\":\"not_main_thread\"}")
            return
        }
        // Inspect only an existing mounted route; never create or bind one for a dump.
        val result = (mounted["home"] as? NativeReaderHomeRoute)?.homePaintDiagnostic()
            ?: org.json.JSONObject().put("status", "no_home_route")
        result.put("hostTopRoute", routes.lastOrNull() ?: org.json.JSONObject.NULL)
            .put("hostDisposed", disposed).put("panelVisible", panelVisible)
        writer.println("${prefix}alldocHomePaint=$result")
    }

    private val routes = savedState?.getStringArrayList(ROUTES)
        ?.filter { it in ROUTE_NAMES }?.distinct()?.toMutableList()
        ?.takeIf { it.isNotEmpty() } ?: mutableListOf("home")
    private val mounted = LinkedHashMap<String, NativeReaderRoute>()
    private val routePadding = HashMap<String, IntArray>()
    private var lastInsets: WindowInsetsCompat? = null
    private val restoredRoutes = savedState?.getBundle(ROUTE_STATES) ?: Bundle()
    private val errors = NativeReaderErrors(this, model)
    private val notices = NativeReaderNotices(this, model)
    private var panelName: String? = savedState?.getString(PANEL)?.takeIf { it in PANEL_NAMES }
    private var panelVisible = panelName != null
    private var panels: NativeReaderPanels? = null
    private var panelIdentity = model.documentId
    private var clearDialog: NativeActionSheet? = null
    private var updateClearAction: (() -> Unit)? = null
    private var observation: Job? = null
    private var disposed = false
    private var externalExitCommitted = false
    private var lastRoute: String? = null
    private var immersive = false
    private var routedIdentity = model.documentId
    private var closingRoute: String? = null
    private var closingIdentity = 0L
    private var motion: NativeReaderMotion? = null
    private var entrance: NativeReaderMotion? = null
    private var entranceRoute: String? = null
    private var entrancePreDraw: OneShotPreDrawListener? = null
    private class EntranceUnderlay(val name: String, val view: View, val incoming: View) {
        val accessibility = view.importantForAccessibility
        val focusable = view.focusable
        val focusableInTouchMode = view.isFocusableInTouchMode
        val descendantFocusability = (view as? ViewGroup)?.descendantFocusability
    }
    private var entranceUnderlay: EntranceUnderlay? = null
    private var entranceTouchIntercepted = false
    private var skipNextEntrance = false
    private var predictive = false
    private var renderPending = false
    private val render = Runnable {
        renderPending = false
        if (!disposed && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            if (closingRoute != null && (panelVisible || model.error != null || model.exportFailure != null ||
                    closingIdentity != model.documentId)) {
                motion?.dispose()
                motion = null
                closingRoute = null
                predictive = false
            }
            traceFirstOpenStage("AllDoc.host.bind.pass") {
                syncReaderRoute()
                showCurrent()
            }
        }
    }

    init {
        if ("home" !in routes) routes.add(0, "home")
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            lastInsets = insets
            applyRouteInsets()
            insets
        }
    }

    override fun onDetachedFromWindow() {
        clearEntrance()
        entranceTouchIntercepted = false
        super.onDetachedFromWindow()
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) entranceTouchIntercepted = false
        if (entranceUnderlay != null) entranceTouchIntercepted = true
        return entranceTouchIntercepted || super.onInterceptTouchEvent(event)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!entranceTouchIntercepted && entranceUnderlay == null) return super.onTouchEvent(event)
        entranceTouchIntercepted = event.actionMasked != MotionEvent.ACTION_UP &&
            event.actionMasked != MotionEvent.ACTION_CANCEL
        return true
    }

    private fun clearEntrance() {
        val opening = entrance
        val underlay = entranceUnderlay
        val beforeDraw = entrancePreDraw
        entrance = null
        entranceRoute = null
        entranceUnderlay = null
        entrancePreDraw = null
        beforeDraw?.removeListener()
        opening?.dispose()
        underlay?.let {
            it.incoming.translationX = 0f
            it.incoming.translationY = 0f
            it.incoming.alpha = 1f
            if (routes.lastOrNull() != it.name) it.view.visibility = View.GONE
            it.view.importantForAccessibility = it.accessibility
            it.descendantFocusability?.let { mode -> (it.view as ViewGroup).descendantFocusability = mode }
            it.view.isFocusableInTouchMode = it.focusableInTouchMode
            it.view.focusable = it.focusable
        }
    }

    fun start() {
        check(!disposed)
        if (observation != null) return
        syncReaderRoute()
        showCurrent()
        observation = owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                try {
                    launch { model.changes.collect { scheduleRender() } }
                    access?.let { launch { it.state.collect { scheduleRender() } } }
                } finally {
                    removeCallbacks(render)
                    renderPending = false
                    errors.bind(active = false, readerRoute = false, panelVisible = false)
                    notices.bind(false)
                    panels?.dispose()
                    panels = null
                    closeClearCopies()
                }
            }
        }
    }

    fun setPanelVisible(visible: Boolean) {
        if (panelVisible == visible) return
        panelVisible = visible
        if (closingRoute != null) scheduleRender() else showCurrent()
    }

    fun showPanel(name: String) {
        require(name in PANEL_NAMES)
        if (name == "contents" && model.contentsError == null) model.loadContents(model.documentId)
        panels?.dispose()
        panels = null
        panelIdentity = model.documentId
        panelName = name
        panelVisible = true
        if (closingRoute != null) scheduleRender() else showCurrent()
    }

    fun dismissPanel() {
        panelName = null
        panelVisible = false
        panels?.dispose()
        panels = null
        showCurrent()
    }

    fun showClearCopies() {
        if (clearDialog != null || disposed) return
        val opener = (context as? Activity)?.currentFocus
        panelVisible = true
        showCurrent()
        val palette = NativeReaderTheme.palette(context, model.appAppearance)
        val controls = NativeControlStyle(palette).palette
        val title = context.getString(R.string.clear_saved_copies_title)
        var retiring = false
        lateinit var dialog: NativeActionSheet
        fun finish() {
            if (retiring || clearDialog !== dialog) return
            retiring = true
            updateClearAction?.invoke()
            dialog.dismiss()
        }
        dialog = NativeActionSheet.create(this, readerSheetStyle(context, palette), "", ::finish, readerSheetClose(context, controls))
        dialog.setTitle(title)
        ViewCompat.setAccessibilityPaneTitle(dialog.contentView, title)
        fun owns() = !retiring && !disposed && clearDialog === dialog && dialog.isShowing &&
            owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        val body = NativeText(context, controls, NativeTextStyle(16f, 24f, letterSpacingSp = .5f)).apply {
            text = context.getString(R.string.clear_saved_copies_message)
        }
        val actions = NativeChoiceFlow(context, dialogActionPair = true)
        val actionPalette = controls.copy(content = controls.accent)
        val cancel = readerAction(context, context.getString(R.string.clear_saved_copies_cancel), actionPalette) {
            if (owns()) finish()
        }
        val clear = readerAction(context, context.getString(R.string.clear_saved_copies_confirm), actionPalette) {
            if (owns() && model.compoundSettingsReady && !model.storageBusy) {
                retiring = true
                updateClearAction?.invoke()
                try { model.clearRetainedCopies() } finally { dialog.dismiss() }
            }
        }
        val buttons = listOf(cancel, clear)
        val pointer = dialog.contentContext
        val clicks = buttons.map { button -> NativeClickPhaseNode(button, button.nativeClickEndpoint, pointer.interestedParent) }
        val hits = buttons.mapIndexed { index, button ->
            actions.addView(button)
            pointer.hit(button, listOf(clicks[index]), clip = { button.containsPointerLayer(it.x, it.y) })
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(NativeText(context, controls, NativeTextStyle(22f, lineHeightSp = 28f)).apply {
                text = title
                isAccessibilityHeading = true
            }, LinearLayout.LayoutParams(-1, -2))
            addView(body, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.readerDp(12) })
            addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.readerDp(12) })
        }
        val viewport = dialog.installReaderViewport(this, content, hits)
        dialog.setOnDismissListener {
            viewport.close()
            clicks.forEach { it.cancel() }
            buttons.forEach { it.close() }
            if (clearDialog === dialog) {
                clearDialog = null
                updateClearAction = null
                panelVisible = panelName != null
                if (!disposed && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    showCurrent()
                    if (opener != null && opener.isAttachedToWindow && opener.isShown && opener.isEnabled &&
                        !opener.isInTouchMode && opener.rootView === rootView) opener.requestFocus()
                }
            }
        }
        clearDialog = dialog
        updateClearAction = { clear.bindReaderAction(controls.copy(content = controls.accent),
            enabled = owns() && model.compoundSettingsReady && !model.storageBusy) }
        try {
            dialog.show()
        } catch (failure: Throwable) {
            closeClearCopies()
            scheduleRender()
            throw failure
        }
        updateClearAction?.invoke()
        dialog.window?.let { window ->
            WindowCompat.getInsetsController(window, window.decorView).apply {
                isAppearanceLightStatusBars = !palette.dark
                isAppearanceLightNavigationBars = !palette.dark
            }
        }
    }

    private fun closeClearCopies() {
        val previous = clearDialog ?: return
        clearDialog = null
        updateClearAction = null
        panelVisible = panelName != null
        previous.dismiss()
    }

    fun push(route: String) {
        require(route in ROUTE_NAMES)
        model.cancelAutomaticResume()
        routes.remove(route)
        routes.add(route)
        showCurrent()
    }

    fun goHome(identity: Long): Boolean {
        if (!homeRequestAllowed(identity)) return false
        val surface = mounted["reader"] ?: return false
        if (!surface.prepareHome() || !homeRequestAllowed(identity)) return false
        return popRoute(routes.toList())
    }

    private fun homeRequestAllowed(identity: Long): Boolean = !disposed && !externalExitCommitted &&
        owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        routes.lastOrNull() == "reader" && model.readerVisible && identity == model.documentId &&
        !panelVisible && panelName == null && clearDialog == null && model.error == null &&
        model.exportFailure == null && closingRoute == null && !predictive

    internal suspend fun prepareExternalOpen(): Boolean {
        if (disposed || externalExitCommitted || !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return false
        val stack = routes.toList()
        val current = mounted[stack.lastOrNull()] ?: return false
        val identity = model.documentId
        fun owns() = !disposed && !externalExitCommitted && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            routes == stack && mounted[stack.last()] === current && model.documentId == identity
        fun editorAvailable() = !panelVisible && panelName == null && clearDialog == null &&
            closingRoute == null && !predictive
        if (stack.last() == "edit" && (!editorAvailable() ||
            (current as? NativeReaderEditRoute)?.prepareExternalOpen() != true)) return false
        return owns() && (stack.last() != "edit" || editorAvailable())
    }

    internal fun captureBackOwner(): () -> Boolean {
        val stack = routes.toList()
        val current = mounted[stack.lastOrNull()]
        val identity = model.documentId
        val pending = model.pendingExternalOpen.value
        val external = externalDocument()
        return {
            !disposed && !externalExitCommitted && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                routes == stack && mounted[stack.lastOrNull()] === current && model.documentId == identity &&
                model.pendingExternalOpen.value === pending && externalDocument() == external
        }
    }

    fun pop(): Boolean {
        if (disposed || externalExitCommitted || !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return true
        if (predictive && (panelVisible || clearDialog != null || model.error != null ||
                model.exportFailure != null || closingIdentity != model.documentId ||
                model.pendingExternalOpen.value != null)) cancelBack()
        if (predictive) { predictive = false; motion?.commitBack(); return true }
        if (clearDialog != null) { clearDialog?.dismiss(); return true }
        if (panelName != null) {
            if (panels?.requestDismiss() != true) dismissPanel()
            return true
        }
        if (model.error != null || model.exportFailure != null) return true
        if (closingRoute != null) return true
        if (mounted[routes.last()]?.handleBack() == true) return true
        if (externalRoot()) {
            finishExternalRoot()
            return true
        }
        if (routes.last() == "home" && model.restoringLastDocument && !model.readerVisible && !model.loading) {
            model.cancelAutomaticResume()
            return true
        }
        return popRoute()
    }

    private fun externalRoot(): Boolean = externalDocument() &&
        (routes == listOf("home", "reader") ||
            // A process-restored draft stays editable without reopening its original URI.
            routes == listOf("home", "edit") && model.documentId == 0L && !model.readerVisible)

    private fun finishExternalRoot() {
        val stack = routes.toList()
        val current = mounted[stack.lastOrNull()] ?: return
        val identity = model.documentId
        fun owns(expectedIdentity: Long = identity) = !disposed && !externalExitCommitted &&
            owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && externalRoot() &&
            routes == stack && mounted[stack.last()] === current && routedIdentity == identity &&
            model.documentId == expectedIdentity && model.pendingExternalOpen.value == null &&
            !panelVisible && panelName == null && clearDialog == null && model.error == null &&
            model.exportFailure == null && closingRoute == null && !predictive
        if (!owns()) return
        var exitIdentity = identity
        if (stack.last() == "reader") {
            if (!model.readerVisible) return
            if (model.loading) {
                model.cancelLoading(identity)
                exitIdentity = model.documentId
                if (exitIdentity != identity + 1L || !model.openingCancelled || model.loading || model.readerVisible ||
                    !owns(exitIdentity)) return
            } else if (!current.prepareHome() || !owns()) return
        } else if (model.loading || current !is NativeReaderEditRoute) return
        // The editor reaches this point only after handleBack has accepted its leave barrier.
        if (onExternalBack(exitIdentity)) {
            externalExitCommitted = true
            current.bind(false)
        }
    }

    private fun captureOpenerFocusReturn(outgoing: String, beneath: String): (() -> Unit)? {
        if (model.pendingExternalOpen.value != null) return null
        val target = mounted[beneath] ?: return null
        val request = when {
            outgoing == "settings" && beneath == "home" -> (target as? NativeReaderHomeRoute)?.captureSettingsFocusReturn()
            outgoing == "fonts" && beneath == "settings" -> (target as? NativeReaderSettings)?.captureFontsFocusReturn()
            outgoing == "fonts" && beneath == "reader" -> (target as? NativeReaderDocumentRoute)?.captureFontsFocusReturn()
            else -> null
        } ?: return null
        val expectedStack = routes.dropLast(1)
        val identity = model.documentId
        return {
            if (!disposed && !externalExitCommitted && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                routes == expectedStack && mounted[beneath] === target && model.documentId == identity &&
                model.pendingExternalOpen.value == null && closingRoute == null && !predictive && entrance == null &&
                !panelVisible && panelName == null && clearDialog == null && model.error == null && model.exportFailure == null) {
                request()
            }
        }
    }

    private fun showUnderlay(route: NativeReaderRoute) {
        route.view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        if (route is NativeReaderSettings) route.bindVisibility(visible = true, active = false)
        else {
            route.view.visibility = View.VISIBLE
            route.bind(false)
        }
    }

    private fun popRoute(homeRoutes: List<String>? = null): Boolean {
        if (routes.size <= 1) return false
        val outgoing = routes.last()
        clearEntrance()
        val outgoingIdentity = model.documentId
        val beneath = if (homeRoutes != null) "home" else routes[routes.lastIndex - 1]
        val returnSettingsFocus = if (homeRoutes == null) captureOpenerFocusReturn(outgoing, beneath) else null
        val underneath = mounted.getOrPut(beneath) {
            createRoute(beneath).also {
                restoredRoutes.getBundle(beneath)?.let(it::restoreState)
                addView(it.view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            }
        }
        applyRouteInsets()
        showUnderlay(underneath)
        val surface = mounted[outgoing]
        if (surface == null) { finishPop(outgoing, outgoingIdentity, homeRoutes, returnSettingsFocus); return true }
        surface.bind(false)
        surface.view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        surface.view.bringToFront()
        closingRoute = outgoing
        closingIdentity = outgoingIdentity
        motion?.dispose()
        val exitMotion = NativeReaderMotion(surface.view, fromTop = outgoing == "settings") {
            motion = null
            closingRoute = null
            finishPop(outgoing, outgoingIdentity, homeRoutes, returnSettingsFocus)
        }
        motion = exitMotion
        exitMotion.dismiss()
        return true
    }

    fun followBack(progress: Float) {
        if (disposed || externalExitCommitted || panelVisible || clearDialog != null || model.error != null ||
            model.exportFailure != null || model.pendingExternalOpen.value != null ||
            !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        if (!predictive && mounted[routes.last()]?.followBack(progress) == true) return
        if (externalRoot()) return
        if (!predictive) {
            if (disposed || panelVisible || clearDialog != null || closingRoute != null || routes.size <= 1 ||
                mounted[routes.last()]?.canPredictBack() != true) return
            val outgoing = routes.last()
            val identity = model.documentId
            val surface = mounted[outgoing] ?: return
            clearEntrance()
            surface.view.translationX = 0f
            surface.view.translationY = 0f
            surface.view.alpha = 1f
            val beneath = routes[routes.lastIndex - 1]
            val returnSettingsFocus = captureOpenerFocusReturn(outgoing, beneath)
            val underneath = mounted.getOrPut(beneath) {
                createRoute(beneath).also {
                    restoredRoutes.getBundle(beneath)?.let(it::restoreState)
                    addView(it.view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
                }
            }
            applyRouteInsets()
            showUnderlay(underneath)
            surface.bind(false)
            surface.view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            surface.view.bringToFront()
            closingRoute = outgoing
            closingIdentity = identity
            predictive = true
            motion = NativeReaderMotion(surface.view, fromTop = outgoing == "settings") {
                motion = null
                closingRoute = null
                predictive = false
                finishPop(outgoing, identity, returnSettingsFocus = returnSettingsFocus)
            }
        }
        motion?.follow(progress)
    }

    fun cancelBack() {
        mounted[routes.last()]?.cancelBack()
        if (!predictive) return
        predictive = false
        val old = motion
        motion = null
        closingRoute = null
        old?.dispose()
        showCurrent()
    }

    private fun finishPop(outgoing: String, identity: Long, homeRoutes: List<String>? = null,
        returnSettingsFocus: (() -> Unit)? = null,
    ) {
        if (routes.lastOrNull() != outgoing || homeRoutes != null &&
            (routes != homeRoutes || !homeRequestAllowed(identity))) { showCurrent(); return }
        if (outgoing == "reader" && !model.showReader(false, identity)) { showCurrent(); return }
        if (outgoing == "library-access") access?.dismissIntroduction()
        val removedLicenses = outgoing == "licenses" || homeRoutes?.contains("licenses") == true
        if (homeRoutes == null) routes.removeAt(routes.lastIndex)
        else { routes.clear(); routes.add("home") }
        if (removedLicenses) retireLicenses()
        skipNextEntrance = true
        showCurrent()
        // Rebinding can synchronously change ownership; the captured request checks it again.
        returnSettingsFocus?.invoke()
    }

    private fun retireLicenses() {
        val route = mounted.remove("licenses") ?: return
        clearEntrance()
        // Keep the saved controls and position while releasing the parsed notice catalogue.
        restoredRoutes.putBundle("licenses", Bundle().also(route::saveState))
        routePadding.remove("licenses")
        route.dispose()
        removeView(route.view)
    }

    fun saveState(out: Bundle) {
        out.putStringArrayList(ROUTES, ArrayList(routes))
        out.putString(PANEL, panelName)
        val states = Bundle(restoredRoutes)
        mounted.forEach { (name, surface) ->
            val state = Bundle()
            surface.saveState(state)
            states.putBundle(name, state)
        }
        out.putBundle(ROUTE_STATES, states)
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        clearEntrance()
        entranceTouchIntercepted = false
        motion?.dispose()
        motion = null
        observation?.cancel()
        observation = null
        removeCallbacks(render)
        renderPending = false
        errors.dispose()
        notices.dispose()
        panels?.dispose()
        panels = null
        closeClearCopies()
        mounted.values.forEach { it.dispose() }
        mounted.clear()
        routePadding.clear()
        removeAllViews()
        if (immersive) { immersive = false; onReaderVisibility(false) }
    }

    private fun syncReaderRoute() {
        if (routes.lastOrNull() == "library-access" && access?.granted == true) routes.removeAt(routes.lastIndex)
        if (model.readerVisible) {
            if (routedIdentity != model.documentId || "reader" !in routes) {
                if (externalDocument()) {
                    val removedLicenses = "licenses" in routes
                    routes.clear(); routes.add("home")
                    if (removedLicenses) retireLicenses()
                }
                else routes.remove("reader")
                routes.add("reader")
            }
        } else routes.remove("reader")
        routedIdentity = model.documentId
        if (routes.isEmpty()) routes.add("home")
        if (access?.shouldIntroduce(routes.last() == "home", externalDocument(),
                model.readerVisible || model.loading || model.restoringLastDocument) == true) {
            access.introductionShown()
            routes.add("library-access")
        }
    }

    private fun scheduleRender() {
        if (disposed || renderPending) return
        renderPending = true
        postOnAnimation(render)
    }

    private fun applyRouteInsets() {
        val insets = lastInsets ?: return
        val bars = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars())
        val safe = Insets.max(bars, insets.getInsets(WindowInsetsCompat.Type.displayCutout()))
        val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
        mounted.forEach { (name, route) ->
            val view = route.view
            val base = routePadding.getOrPut(name) { intArrayOf(view.paddingLeft, view.paddingTop, view.paddingRight, view.paddingBottom) }
            val inset = if (name == "reader") Insets.NONE else if (name == routes.lastOrNull()) Insets.max(safe, ime) else safe
            view.setPadding(base[0] + inset.left, base[1] + inset.top, base[2] + inset.right, base[3] + inset.bottom)
        }
    }

    private fun showCurrent() {
        if (disposed) return
        if (closingRoute != null) return
        val current = routes.last()
        val previous = lastRoute
        val animateEntrance = !skipNextEntrance && previous != null && previous != current &&
            !(current == "reader" && externalDocument())
        skipNextEntrance = false
        if (animateEntrance || entranceRoute != current) clearEntrance()
        val retainedEntrance = entrance
        val palette = (context as? Activity)?.let { NativeReaderTheme.apply(it, model.appAppearance) }
        if (current == "settings" && lastRoute != current) model.refreshStorageUsage()
        if (lastRoute != current) ViewCompat.requestApplyInsets(this)
        lastRoute = current
        val route = mounted.getOrPut(current) {
            createRoute(current).also {
                restoredRoutes.getBundle(current)?.let(it::restoreState)
                addView(it.view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            }
        }
        if (disposed || closingRoute != null || routes.lastOrNull() != current || entrance !== retainedEntrance) {
            if (retainedEntrance != null && entrance === retainedEntrance) clearEntrance()
            return
        }
        val opening = if (animateEntrance && previous != null) mounted[previous]?.let { beneath ->
            NativeReaderMotion(route.view, fromTop = current == "settings") { }.also {
                entrance = it
                entranceRoute = current
                entranceUnderlay = EntranceUnderlay(previous, beneath.view, route.view)
                requestDisallowInterceptTouchEvent(false)
                (beneath.view as? ViewGroup)?.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                beneath.view.isFocusableInTouchMode = false
                beneath.view.isFocusable = false
                beneath.view.clearFocus()
            }
        } else null
        val ownedEntrance = opening ?: retainedEntrance
        fun stillCurrent() = !disposed && closingRoute == null && routes.lastOrNull() == current &&
            mounted[current] === route && entrance === ownedEntrance
        fun retireOwnedEntrance() {
            if (ownedEntrance != null && entrance === ownedEntrance) clearEntrance()
        }
        if (!stillCurrent()) {
            retireOwnedEntrance()
            return
        }
        if (entranceRoute != current || entrance?.openness == 1f) {
            route.view.translationX = 0f
            route.view.translationY = 0f
            route.view.alpha = 1f
        }
        // A restored covered editor may not have a mounted view to announce its later removal.
        if ("edit" !in routes) onEditorRemoved()
        if (!stillCurrent()) {
            retireOwnedEntrance()
            return
        }
        mounted.forEach { (name, surface) ->
            if (palette != null) when (surface) {
                is NativeExamplesRoute -> surface.applyPalette(palette)
                is NativeLicensesRoute -> surface.applyPalette(palette)
                else -> Unit
            }
            val visible = name == current || name == entranceUnderlay?.name
            val active = name == current && !externalExitCommitted && !panelVisible && model.error == null && model.exportFailure == null
            if (surface !is NativeReaderSettings) surface.view.visibility = if (visible) View.VISIBLE else View.GONE
            surface.view.importantForAccessibility = if (active) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            if (surface is NativeReaderSettings) surface.bindVisibility(visible, active)
            else if (surface is NativeReaderDocumentRoute) {
                val retainDiagrams = name == "reader" && name == current && panelVisible &&
                    (panelName == "appearance" || panelName == "export" && model.markdown != null &&
                        !model.isStandaloneDiagramPresentation) && panelIdentity == model.documentId &&
                    !externalExitCommitted && model.error == null && model.exportFailure == null
                surface.bind(active, retainInactiveDiagrams = retainDiagrams)
            } else if (surface is NativeReaderEditRoute) surface.bind(active, retainedInStack = name in routes)
            else surface.bind(active)
            if (!stillCurrent()) {
                retireOwnedEntrance()
                return
            }
        }
        applyRouteInsets()
        if (getChildAt(childCount - 1) !== route.view) route.view.bringToFront()
        if (opening != null) {
            entrancePreDraw = OneShotPreDrawListener.add(route.view) {
                if (entrance === opening) entrancePreDraw = null
                if (stillCurrent() && entrance === opening) {
                    opening.follow(1f)
                    opening.reveal {
                        if (entrance === opening) clearEntrance()
                    }
                } else if (entrance === opening) clearEntrance()
            }
        }
        val nextImmersive = current == "reader" && model.readerVisible
        if (nextImmersive != immersive) { immersive = nextImmersive; onReaderVisibility(nextImmersive) }
        val started = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        if (started && panelName != null) {
            if (panelIdentity != model.documentId) {
                panels?.dispose()
                panels = null
                panelIdentity = model.documentId
                if (panelName != "about") { panelName = null; panelVisible = false; scheduleRender() }
            }
            panelName?.let { name ->
                val existing = panels
                if (existing == null) {
                    val identity = model.documentId
                    panels = NativeReaderPanels(context, model, identity,
                        onDismiss = { if (panelName == it) { panelName = null; panelVisible = false; scheduleRender() } },
                        onCloseSearch = onCloseSearch,
                        onExport = { onExport(it, identity) }, onPrint = { onPrint(identity) })
                        .also { it.syncWindow(immersive); it.show(name) }
                } else { existing.syncWindow(immersive); existing.bind(true) }
            }
        }
        errors.bind(started, current == "reader", panelVisible, immersive)
        notices.bind(started)
        updateClearAction?.invoke()
    }

    companion object {
        private const val ROUTES = "nativeReaderRoutes"
        private const val ROUTE_STATES = "nativeReaderRouteStates"
        private const val PANEL = "nativeReaderPanel"
        private val ROUTE_NAMES = setOf("home", "reader", "edit", "library-access", "settings", "fonts", "examples", "licenses")
        private val PANEL_NAMES = setOf("contents", "export", "details", "appearance", "about")

        fun restoresEditor(saved: Bundle?): Boolean = saved?.getStringArrayList(ROUTES)
            ?.filter { it in ROUTE_NAMES }?.distinct()?.lastOrNull() == "edit"
    }
}
