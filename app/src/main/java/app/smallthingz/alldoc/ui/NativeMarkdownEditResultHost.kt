package app.smallthingz.alldoc.ui

import android.os.Bundle
import android.view.View
import androidx.activity.ComponentActivity
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.AppAppearance

/** One request-owned editor surface. No reader navigation, global draft catalogue or picker. */
internal class NativeMarkdownEditResultHost(
    private val activity: ComponentActivity,
    private val editing: MarkdownEditModel,
    private val requestId: String,
    private val draftId: String,
    savedState: Bundle?,
    private val appTheme: () -> AppTheme,
    onCancelledAfterCheckpoint: () -> Unit,
    publish: suspend (MarkdownEditResultSnapshot) -> Boolean,
    onPublished: () -> Unit,
    private val appAppearance: () -> AppAppearance = { AppAppearance(appTheme()) },
) {
    private var disposed = false
    private val route: NativeReaderEditRoute
    val view: View get() = route.view

    init {
        require(editing.externalResultOnly) { "A result activity requires a request-isolated editor." }
        require(editing.state.value.draft?.id.let { it == null || it == draftId }) {
            "The retained editor belongs to another draft."
        }
        if (savedState != null) {
            require(savedState.getString(REQUEST_KEY) == requestId) { "The saved request changed." }
            require(savedState.getString("markdownDraft").let { it == null || it == draftId }) {
                "The saved editor belongs to another draft."
            }
        }
        NativeReaderTheme.apply(activity, appAppearance())
        route = NativeReaderEditRoute(activity, editing,
            onBack = onCancelledAfterCheckpoint,
            onSaveCopy = { error("Save copy is unavailable in a result editor.") },
            appTheme = appTheme, appAppearance = appAppearance,
            externalResult = MarkdownExternalResultActions(publish, onPublished))
        val base = intArrayOf(view.paddingLeft, view.paddingTop, view.paddingRight, view.paddingBottom)
        ViewCompat.setOnApplyWindowInsetsListener(view) { target, insets ->
            val bars = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars())
            val safe = Insets.max(bars, insets.getInsets(WindowInsetsCompat.Type.displayCutout()))
            val visible = Insets.max(safe, insets.getInsets(WindowInsetsCompat.Type.ime()))
            target.setPadding(base[0] + visible.left, base[1] + visible.top,
                base[2] + visible.right, base[3] + visible.bottom)
            insets
        }
        if (savedState?.getString("markdownDraft") != null) route.restoreState(savedState)
        else if (editing.state.value.draft?.id != draftId) editing.openDraft(draftId)
    }

    fun start() {
        check(!disposed)
        route.bind(true)
        ViewCompat.requestApplyInsets(view)
    }

    fun back(): Boolean = !disposed && route.handleBack()

    fun refreshAppearance() {
        if (!disposed) {
            NativeReaderTheme.apply(activity, appAppearance())
            route.bind(true)
        }
    }

    fun saveState(out: Bundle) {
        if (disposed) return
        out.putString(REQUEST_KEY, requestId)
        route.saveState(out)
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        route.dispose()
        ViewCompat.setOnApplyWindowInsetsListener(view, null)
    }

    companion object {
        private const val REQUEST_KEY = "markdownEditResultRequest"
    }
}
