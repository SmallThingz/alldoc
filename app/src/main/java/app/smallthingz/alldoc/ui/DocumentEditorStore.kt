package app.smallthingz.alldoc.ui

import android.app.Fragment
import android.app.NativeActivity
import android.content.Context
import android.os.Bundle
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import java.lang.ref.WeakReference

/** State only: no view, document input, picker or foreground authority.
 *
 * NativeActivity is not a ComponentActivity. Its own platform FragmentManager supplies
 * configuration retention instead of a process-global editor or an unrelated Activity's
 * ViewModelStore. The original model keeps its checkpoint writer independent of a UI waiter.
 * Keep the public no-argument constructor for framework restoration.
 */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class DocumentEditorStore : Fragment(), ViewModelStoreOwner {
    private val models = ViewModelStore()
    private var retired = false
    private var started = false
    private var editor: MarkdownEditModel? = null
    private var restoreDraft: String? = null
    private var window: WeakReference<DocumentEditWindow>? = null
    override val viewModelStore: ViewModelStore
        get() { main(); check(!retired); return models }

    companion object {
        private const val TAG = "app.smallthingz.alldoc.document-editor-store"
        private const val DRAFT = "draft"
        private fun main() = check(Looper.myLooper() === Looper.getMainLooper())

        internal fun bind(receiver: NativeActivity): DocumentEditorStore {
            main()
            require(receiver.javaClass.name == "io.smallthingz.nativeui.DocumentActivity")
            check(!receiver.isFinishing && !receiver.isDestroyed)
            val manager = receiver.fragmentManager
            check(!manager.isDestroyed && !manager.isStateSaved)
            val previous = manager.findFragmentByTag(TAG)
            if (previous != null) {
                check(previous is DocumentEditorStore && !previous.retired && previous.activity === receiver)
                return previous
            }
            // commitNow confines ownership to this Activity before the binder returns.
            val owner = DocumentEditorStore()
            manager.beginTransaction().add(owner, TAG).commitNow()
            check(!owner.retired && owner.activity === receiver && manager.findFragmentByTag(TAG) === owner)
            return owner
        }
    }

    override fun onAttach(context: Context) {
        require(context is NativeActivity && context.javaClass.name == "io.smallthingz.nativeui.DocumentActivity")
        check(!retired)
        started = false
        super.onAttach(context)
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        retainInstance = true
        restoreDraft = state?.getString(DRAFT)
    }

    internal fun attach(receiver: NativeActivity, next: DocumentEditWindow) {
        main(); check(!retired && !started && activity === receiver && window?.get() == null)
        window = WeakReference(next)
    }

    internal fun detach(previous: DocumentEditWindow) {
        main()
        if (window?.get() === previous) window = null
    }

    internal fun editor(receiver: NativeActivity, caller: DocumentEditWindow): MarkdownEditModel {
        main(); check(!retired && activity === receiver && window?.get() === caller)
        editor?.let { return it }
        // Same factory as MainActivity; never use the isolated external-result constructor.
        val value = ViewModelProvider(this,
            ViewModelProvider.AndroidViewModelFactory.getInstance(receiver.application))[MarkdownEditModel::class.java]
        editor = value
        val saved = restoreDraft; restoreDraft = null
        // Process restoration reads only an already registered app-private draft through the
        // real hydration/admission path. It never reopens that draft's source Uri or an Intent.
        if (saved != null) value.openDraft(saved)
        return value
    }

    internal fun owns(receiver: NativeActivity, caller: DocumentEditWindow, model: MarkdownEditModel): Boolean {
        main()
        return !retired && activity === receiver && window?.get() === caller && editor === model
    }

    override fun onSaveInstanceState(out: Bundle) {
        editor?.let { model ->
            model.requestCheckpoint()
            model.state.value.draft?.id?.let { out.putString(DRAFT, it) }
        } ?: restoreDraft?.let { out.putString(DRAFT, it) }
        super.onSaveInstanceState(out)
    }

    override fun onStart() {
        started = true // never reset by Stop/Resume; only a different framework attachment
        super.onStart()
    }

    override fun onStop() {
        editor?.requestCheckpoint()
        super.onStop()
    }

    private fun retireWindow() {
        val old = window?.get(); window = null
        old?.close() // retires the exact mount/leave waiter, not its accepted model writer
    }

    override fun onDetach() {
        try { retireWindow() } finally { super.onDetach() }
    }

    override fun onDestroy() {
        // A retained platform Fragment is NOT destroyed on configuration replacement.
        // Final destruction disposes the physical route before clearing its original model.
        try { retireWindow() } finally {
            retired = true
            editor = null
            try { models.clear() } finally { super.onDestroy() }
        }
    }
}
