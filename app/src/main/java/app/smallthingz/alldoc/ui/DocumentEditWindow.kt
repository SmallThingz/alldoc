package app.smallthingz.alldoc.ui

import android.app.Activity
import android.app.Application
import android.app.NativeActivity
import android.content.ContextWrapper
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import app.smallthingz.alldoc.state.AppAppearance
import java.io.Closeable

/**
 * Bind once from the original service binder in NativeActivity.onCreate, before onStart.
 * This owner drives presentation only. Foreground document authority is the native attempt,
 * not this lifecycle, focus, a window token or the presence of a mounted field.
 */
internal class DocumentEditWindow private constructor(private val activity: NativeActivity,
    private val modelOwner: DocumentEditorStore) :
    LifecycleOwner, Application.ActivityLifecycleCallbacks, Closeable {
    private val events = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = events
    private var dead = false
    private var mounting = false
    private var current: Mount? = null

    companion object {
        private fun main() = check(Looper.myLooper() === Looper.getMainLooper())
        @JvmStatic fun bindInCreate(receiver: NativeActivity): DocumentEditWindow {
            main()
            require(receiver.javaClass.name == "io.smallthingz.nativeui.DocumentActivity")
            check(!receiver.isFinishing && !receiver.isDestroyed)
            val owner = DocumentEditorStore.bind(receiver)
            val window = DocumentEditWindow(receiver, owner)
            try {
                window.events.currentState = Lifecycle.State.CREATED
                owner.attach(receiver, window)
                receiver.application.registerActivityLifecycleCallbacks(window)
                return window
            } catch (failure: Throwable) {
                try { window.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }
    }

    /** Original app model retained by this Activity's state owner, never by a native worker.
     * Calling this creates the model's real hydration task, not an editor or an admission.
     */
    fun retainedEditor(): MarkdownEditModel {
        main(); check(!dead)
        return modelOwner.editor(activity, this)
    }

    fun lifecycleFor(receiver: Activity): LifecycleOwner {
        main()
        check(receiver === activity && !dead)
        return this
    }

    private fun owns(slot: FrameLayout): Boolean {
        if (dead || activity.isDestroyed || activity.isFinishing || !slot.isAttachedToWindow) return false
        val content = activity.findViewById<View>(android.R.id.content) ?: return false
        var ctx = slot.context
        while (ctx !== activity && ctx is ContextWrapper && ctx !is Activity) {
            val next = ctx.baseContext ?: return false
            if (next === ctx) return false
            ctx = next
        }
        if (ctx !== activity || slot.rootView !== activity.window.decorView.rootView) return false
        var parent = slot.parent
        while (parent != null) {
            if (parent === content) return true // never adopt the Activity content root itself
            parent = parent.parent
        }
        return false
    }

    /** The original model, source admission, picker callbacks and route owner come from AllDoc.
     * slot is the retained host's empty editor slot; this never takes over the window or decor.
     */
    fun mount(slot: FrameLayout, model: MarkdownEditModel, appearance: () -> AppAppearance,
        onBack: () -> Unit, backOwner: () -> (() -> Boolean),
        fontDocument: () -> Long?, fontInteraction: (Any, Boolean, Long) -> Unit): Mount {
        main()
        check(!mounting && current == null && events.currentState.isAtLeast(Lifecycle.State.STARTED))
        check(owns(slot) && slot.childCount == 0 && !model.externalResultOnly &&
            model.getApplication<Application>() === activity.application && modelOwner.owns(activity, this, model))
        mounting = true
        try {
            var mounted: Mount? = null
            val route = NativeReaderEditRoute(activity, model, onBack,
                { draftId -> mounted?.saveCopy(model, draftId) }, { appearance().theme },
                captureBackOwner = backOwner, appAppearance = appearance, fontDocumentIdentity = fontDocument,
                onFontInteraction = fontInteraction, documentWindow = this)
            val mount = Mount(slot, route)
            mounted = mount
            try {
                check(owns(slot) && slot.childCount == 0 && events.currentState.isAtLeast(Lifecycle.State.STARTED))
                current = mount
                route.view.addOnAttachStateChangeListener(mount)
                slot.addView(route.view, FrameLayout.LayoutParams(-1, -1))
                check(mount.routeIfCurrent() === route)
                route.bind(true)
                check(mount.routeIfCurrent() === route)
                return mount
            } catch (t: Throwable) {
                mount.close()
                throw t
            }
        } finally { mounting = false }
    }

    /** Retain this identity across suspension, not just the draft ID. A new mount is distinct. */
    internal inner class Mount internal constructor(private val slot: FrameLayout,
        private val route: NativeReaderEditRoute) : View.OnAttachStateChangeListener, Closeable {
        private var retired = false
        private var leave: LeaveTicket? = null

        internal fun saveCopy(model: MarkdownEditModel, draftId: String) {
            main()
            val admission = model.state.value.editorAdmission
            fun current(): Boolean = routeIfCurrent() === route && leave == null &&
                model.state.value.let { it.draft?.id == draftId && it.editorAdmission == admission }
            if (!current()) return
            lifecycleScope.launch {
                modelOwner.saveCopy(activity, this@DocumentEditWindow, model, draftId, ::current)
            }
        }

        /** Called only by the receiving Activity's current managed-slot callback.
         * The proof supplier is the original retained native attempt, not attachment.
         * The caller stores this move-only request before calling start().
         */
        fun requestLeave(receiver: NativeActivity, receivingSlot: FrameLayout,
            proof: java.util.function.BooleanSupplier,
            answer: java.util.function.Consumer<Boolean>): LeaveTicket? {
            main()
            if (receiver !== activity || receivingSlot !== slot || routeIfCurrent() !== route || leave != null) return null
            val ticket = LeaveTicket(proof, answer)
            leave = ticket // reserve before invoking either current-state predicate
            try {
                val hold = route.holdManagedLeave({ ticket.currentMount() }, { ticket.currentProof() }, ticket::answer)
                if (hold == null) { ticket.close(); return null }
                ticket.install(hold) // make rollback own the hold before another call-out
                if (leave !== ticket || !ticket.currentProof()) { ticket.close(); return null }
                return ticket
            } catch (failure: Throwable) {
                try { ticket.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }

        inner class LeaveTicket internal constructor(private val proof: java.util.function.BooleanSupplier,
            private val reply: java.util.function.Consumer<Boolean>) : Closeable, java.util.function.BooleanSupplier {
            private var closed = false
            private var answered = false
            private var hold: NativeReaderEditRoute.ManagedLeave? = null
            internal fun currentMount(): Boolean = !closed && leave === this && routeIfCurrent() === route
            internal fun currentProof(): Boolean = currentMount() && proof.getAsBoolean() && currentMount()
            internal fun install(value: NativeReaderEditRoute.ManagedLeave) { check(!closed && hold == null); hold = value }
            internal fun answer(accepted: Boolean) {
                if (answered) return
                answered = true
                try { reply.accept(accepted && currentProof()) }
                catch (failure: Throwable) {
                    try { close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                    throw failure
                }
            }
            fun start() {
                main()
                try { if (currentProof()) hold?.start() else close() }
                catch (failure: Throwable) {
                    try { close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                    throw failure
                }
            }
            fun consume(): Boolean {
                main()
                if (!currentProof()) return false
                // Do not report "unconsumed" after the irreversible take. The native
                // finish protocol and separate publication fence recheck later withdrawal.
                return hold?.consume() == true
            }
            override fun getAsBoolean(): Boolean {
                main(); return currentProof() && hold?.getAsBoolean() == true && currentProof()
            }
            override fun close() {
                main()
                if (closed) return
                closed = true
                if (leave === this) leave = null
                val previous = hold; hold = null
                try { previous?.release() } // cancel only that waiter, never an accepted checkpoint
                finally { answer(false) }
            }
        }

        fun routeIfCurrent(): NativeReaderEditRoute? {
            main()
            return route.takeIf { !retired && current === this && owns(slot) &&
                route.view.isAttachedToWindow && route.view.parent === slot && slot.childCount == 1 }
        }
        override fun onViewAttachedToWindow(v: View) = Unit
        override fun onViewDetachedFromWindow(v: View) = retire(true)
        override fun close() = retire(false)
        private fun retire(inDetach: Boolean) {
            main()
            if (retired) return
            retired = true
            if (current === this) current = null
            val ticket = leave; leave = null
            val root = route.view
            root.removeOnAttachStateChangeListener(this)
            try { try { ticket?.close() } finally { route.dispose() } } finally {
                // Do not edit a child array while the framework is dispatching detachment.
                if (inDetach) Handler(Looper.getMainLooper()).post { if (root.parent === slot) slot.removeView(root) }
                else if (root.parent === slot) slot.removeView(root)
            }
        }
    }

    private fun move(a: Activity, state: Lifecycle.State) {
        if (a === activity && !dead) events.currentState = state
    }
    override fun onActivityStarted(a: Activity) = move(a, Lifecycle.State.STARTED)
    override fun onActivityResumed(a: Activity) = move(a, Lifecycle.State.RESUMED)
    override fun onActivityPaused(a: Activity) = move(a, Lifecycle.State.STARTED)
    override fun onActivityStopped(a: Activity) = move(a, Lifecycle.State.CREATED)
    override fun onActivityCreated(a: Activity, state: Bundle?) = Unit
    override fun onActivitySaveInstanceState(a: Activity, state: Bundle) = Unit
    override fun onActivityDestroyed(a: Activity) { if (a === activity) close() }

    override fun close() {
        main()
        if (dead) return
        dead = true
        activity.application.unregisterActivityLifecycleCallbacks(this)
        try { current?.close() } finally {
            modelOwner.detach(this)
            events.currentState = Lifecycle.State.DESTROYED
        }
    }
}
