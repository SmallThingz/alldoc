package app.smallthingz.alldoc.ui

import android.app.Fragment
import android.app.NativeActivity
import android.content.Intent
import android.content.Context
import android.os.Bundle
import android.os.Looper
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import java.lang.ref.WeakReference

/** State and original Save-copy result routing only: no view or incoming-open authority.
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
    // Presentation only. Never retain a Mount, leave ticket, native attempt or approval.
    internal class Presentation internal constructor(val state: Bundle)
    private var presentation: Presentation? = null
    private var window: WeakReference<DocumentEditWindow>? = null
    private val observation = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var copies: MarkdownCopyPicker? = null
    // Reuse AndroidX's stock request-key, buffering and restoration implementation.
    // This is only the platform Fragment transport, not a second picker or result pump.
    private val results = object : ActivityResultRegistry() {
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I,
            options: ActivityOptionsCompat?) {
            main()
            check(contract is ActivityResultContracts.CreateDocument && copyResumed())
            val receiver = requireNotNull(activity)
            val intent = contract.createIntent(receiver, input)
            check(copyResumed() && activity === receiver)
            startActivityForResult(intent, requestCode, options?.toBundle())
        }
    }
    private fun copyResumed(): Boolean = !retired && isResumed &&
        fragmentManager?.isStateSaved == false && activity?.let { !it.isFinishing && !it.isDestroyed } == true
    override val viewModelStore: ViewModelStore
        get() { main(); check(!retired); return models }

    companion object {
        private const val TAG = "app.smallthingz.alldoc.document-editor-store"
        private const val DRAFT = "draft"
        private const val RESULTS = "copy-results"
        private const val PRESENTATION = "editor-presentation"
        private fun main() = check(Looper.myLooper() === Looper.getMainLooper())

        internal fun checkInCreate(receiver: NativeActivity) {
            main()
            require(receiver.javaClass.name == "io.smallthingz.nativeui.DocumentActivity")
            check(!receiver.isFinishing && !receiver.isDestroyed)
            val manager = receiver.fragmentManager
            check(!manager.isDestroyed && !manager.isStateSaved)
            val previous = manager.findFragmentByTag(TAG)
            check(previous == null || previous is DocumentEditorStore && !previous.retired &&
                !previous.started && previous.window?.get() == null && previous.activity === receiver)
        }

        /** Called only from this Activity's onActivityCreated callback, after restoration. */
        internal fun bindAfterCreate(receiver: NativeActivity): DocumentEditorStore {
            checkInCreate(receiver)
            val manager = receiver.fragmentManager
            val previous = manager.findFragmentByTag(TAG)
            if (previous != null) {
                check(previous is DocumentEditorStore && !previous.retired && previous.activity === receiver)
                return previous
            }
            // The framework has already restored its fragment state. A fresh owner is
            // committed only now, and still before this Activity reaches onStart.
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
        presentation = state?.getBundle(PRESENTATION)?.let { Presentation(Bundle(it)) }
        results.onRestoreInstanceState(state?.getBundle(RESULTS))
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
        return editor(receiver)
    }

    private fun editor(receiver: NativeActivity): MarkdownEditModel {
        editor?.let { return it }
        // Same factory as MainActivity; never use the isolated external-result constructor.
        val value = ViewModelProvider(this,
            ViewModelProvider.AndroidViewModelFactory.getInstance(receiver.application))[MarkdownEditModel::class.java]
        editor = value
        val picker = MarkdownCopyPicker(results, value, ::copyResumed)
        copies = picker
        observation.launch { value.state.collect(picker::observe) }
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

    internal fun presentation(receiver: NativeActivity, caller: DocumentEditWindow,
        model: MarkdownEditModel): Presentation? = if (owns(receiver, caller, model)) presentation else null

    internal fun rememberPresentation(receiver: NativeActivity, caller: DocumentEditWindow,
        model: MarkdownEditModel, state: Bundle) {
        if (owns(receiver, caller, model)) presentation = Presentation(Bundle(state))
    }

    internal fun consumePresentation(receiver: NativeActivity, caller: DocumentEditWindow,
        model: MarkdownEditModel, expected: Presentation) {
        if (owns(receiver, caller, model) && presentation === expected) presentation = null
    }

    internal fun clearPresentation(receiver: NativeActivity, caller: DocumentEditWindow) {
        main()
        if (activity === receiver && window?.get() === caller) presentation = null
    }

    internal suspend fun saveCopy(receiver: NativeActivity, caller: DocumentEditWindow,
        model: MarkdownEditModel, draftId: String, current: () -> Boolean) {
        main()
        if (!owns(receiver, caller, model)) return
        copies?.save(draftId) { owns(receiver, caller, model) && current() }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        main()
        if (!retired && results.dispatchResult(requestCode, resultCode, data)) {
            // Results can precede model hydration after process restoration. The original
            // registry buffers them until observe registers that exact durable request ID.
            if (editor == null) editor(requireNotNull(activity as? NativeActivity))
        } else super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onSaveInstanceState(out: Bundle) {
        window?.get()?.rememberPresentation()
        presentation?.let { out.putBundle(PRESENTATION, Bundle(it.state)) }
        out.putBundle(RESULTS, Bundle().also(results::onSaveInstanceState))
        editor?.let { model ->
            model.requestCheckpoint()
            model.restorableDraftId()?.let { out.putString(DRAFT, it) }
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
        val old = window?.get()
        try {
            if (activity?.isChangingConfigurations == true) old?.rememberPresentation()
        } finally {
            if (window?.get() === old) window = null
            old?.close() // retires the exact mount/leave waiter, not its accepted model writer
        }
    }

    override fun onDetach() {
        try { retireWindow() } finally { super.onDetach() }
    }

    override fun onDestroy() {
        // A retained platform Fragment is NOT destroyed on configuration replacement.
        // Final destruction disposes the physical route before clearing its original model.
        try { retireWindow() } finally {
            retired = true
            observation.cancel()
            copies?.close(); copies = null
            editor = null
            presentation = null
            try { models.clear() } finally { super.onDestroy() }
        }
    }
}
