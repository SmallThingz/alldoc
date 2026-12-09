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
import app.smallthingz.alldoc.state.LibraryCatalog
import app.smallthingz.alldoc.state.LibraryCategory
import app.smallthingz.alldoc.state.LibraryQuery
import app.smallthingz.alldoc.state.LibrarySort
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import app.smallthingz.alldoc.state.AppAppearance
import java.io.Closeable

/**
 * Bind once from the original service binder in NativeActivity.onCreate, before onStart.
 * This owner drives presentation only. Foreground document authority is the native attempt,
 * not this lifecycle, focus, a window token or the presence of a mounted field.
 */
internal class DocumentEditWindow private constructor(private val activity: NativeActivity) :
    LifecycleOwner, Application.ActivityLifecycleCallbacks, Closeable {
    private val events = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = events
    private var dead = false
    private var created = false
    private var boundOwner: DocumentEditorStore? = null
    private var createFailure: Throwable? = null
    private val modelOwner: DocumentEditorStore get() = checkNotNull(boundOwner) {
        "The receiving Activity has not restored its editor state owner."
    }
    private var closing = false
    private var mounting = false
    private var resumeEpoch = 0L
    private var current: Mount? = null
    private var draftWatch: DraftWatch? = null
    private var drafts: PreparedDrafts? = null
    private val searchSelections = LibraryQuerySelections()

    companion object {
        private fun main() = check(Looper.myLooper() === Looper.getMainLooper())
        @JvmStatic fun bindInCreate(receiver: NativeActivity): DocumentEditWindow {
            main()
            require(receiver.javaClass.name == "io.smallthingz.nativeui.DocumentActivity")
            check(!receiver.isFinishing && !receiver.isDestroyed)
            // NativeActivity invokes the native entry BEFORE Activity.onCreate restores
            // fragments. Register the exact window now, but do not transact a fragment yet.
            DocumentEditorStore.checkInCreate(receiver)
            val window = DocumentEditWindow(receiver)
            try {
                window.events.currentState = Lifecycle.State.CREATED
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
        main(); check(isReady()) { createFailure?.message ?: "Editor state owner is not ready." }
        return modelOwner.editor(activity, this)
    }

    private val homeTabs = HomeTabMeasure()

    fun homeTabHeight(width: Int, selected: Int, rtl: Boolean): Int {
        main()
        if (dead || closing || activity.isFinishing || activity.isDestroyed) return 0
        return homeTabs.height(activity, width, selected, rtl)
    }

    fun observeLibraryFilters(publish: java.util.function.IntPredicate): LibraryFilterBinding? {
        main()
        if (dead || closing || activity.isFinishing || activity.isDestroyed) return null
        return LibraryFilterBinding(activity.application, lifecycleScope, publish).also { it.start() }
    }

    fun openLibrarySearch(query: String, folder: Boolean, focusOnMount: Boolean, ready: java.util.function.IntPredicate): WindowLibrarySearch? {
        main()
        if (!isReady() || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return null
        val host = activity.findViewById<FrameLayout>(android.R.id.content) ?: return null
        if (!host.isAttachedToWindow) return null
        return WindowLibrarySearch(host, query, focusOnMount, searchSelections.begin(folder), lifecycleScope, { !dead && !closing && !activity.isFinishing &&
            !activity.isDestroyed && activity.findViewById<View>(android.R.id.content) === host }, ready)
    }

    fun selectLibraryRow(page: LibraryPageRead, generation: Long, index: Int, documentId: Long): IndexedLibraryInput? {
        main()
        if (page.owner !== lifecycleScope || dead || closing || activity.isFinishing || activity.isDestroyed ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return null
        val row = page.selected(generation, index, documentId) ?: return null
        return IndexedLibraryInput(activity.application, row)
    }

    fun readLibraryPage(text: String, sort: String, hidden: Int, offset: Int, limit: Int,
        ready: java.util.function.IntPredicate): LibraryPageRead? {
        main()
        if (dead || closing || activity.isFinishing || activity.isDestroyed) return null
        require(limit in 1..48 && hidden in 0..15)
        val application = activity.application
        val query = LibraryQuery(text = text, sort = LibrarySort.valueOf(sort),
            excluded = LibraryCategory.available.filterTo(mutableSetOf()) { hidden and (1 shl it.code) != 0 })
        return LibraryPageRead(lifecycleScope, ready) {
            withContext(ReaderStateQueue.dispatcher) {
                val context = currentCoroutineContext()
                LibraryCatalog(application).use { catalog ->
                    catalog.readPage(offset, limit + 1, query) { context.ensureActive() }
                }
            }
        }
    }

    /** Readiness is not leave/admission authority. No model is created by this query. */
    fun isReady(): Boolean {
        main()
        return !dead && !closing && created && boundOwner != null &&
            !activity.isFinishing && !activity.isDestroyed
    }

    fun initializationFailure(): String? { main(); return createFailure?.toString() }

    /** One observation requested for a genuine current Home visit, never by mere binding.
     * Publish a current ticketed mailbox value before
     * signaling the original ServiceWake. 0/1 mean absent/present after real hydration;
     * 2 means state-owner initialization failed. A false return stops, never retries.
     * This may be installed before Activity-created; no model is touched until then.
     */
    fun observeDrafts(current: java.util.function.BooleanSupplier,
        publish: java.util.function.IntPredicate): DraftWatch? {
        main()
        if (dead || closing || draftWatch != null) return null
        val watch = DraftWatch(current, publish)
        draftWatch = watch
        watch.startIfReady()
        return watch
    }

    inner class DraftWatch internal constructor(
        private val current: java.util.function.BooleanSupplier,
        private val publish: java.util.function.IntPredicate,
    ) : Closeable {
        private var closed = false
        private var observation: MarkdownDraftObservation? = null
        private var problem: Throwable? = null
        fun isOpen(): Boolean { main(); return !closed && !dead && !closing && draftWatch === this }
        fun failure(): String? { main(); return (problem ?: observation?.failure ?: createFailure)?.toString() }
        private fun owns(): Boolean = isOpen() && current.asBoolean && isOpen()
        internal fun startIfReady() {
            main()
            if (!isReady() || closed || observation != null) return
            try {
                if (!owns()) { close(); return }
                val model = retainedEditor()
                if (!owns()) { close(); return }
                val next = MarkdownDraftObservation(lifecycleScope, model, ::owns,
                    { publish.test(if (it) 1 else 0) }, ::close)
                observation = next
                next.start()
            } catch (failure: Exception) { problem = failure; close() }
        }
        internal fun unavailable() {
            main()
            try { if (owns()) publish.test(2) }
            catch (failure: Exception) { problem = failure }
            finally { close() }
        }
        override fun close() {
            main()
            if (closed) return
            closed = true
            if (draftWatch === this) draftWatch = null
            val old = observation; observation = null
            if (problem == null) problem = old?.failure
            old?.close() // only this collector, never the model's accepted checkpoint/writer
        }
    }

    /** Called only for the current app Home action, never by binding or a lifecycle edge.
     * The native caller retains this owner before start. Integer replies use the existing
     * draft callback ABI: 1 prepared, 2 unavailable; no reply is an editor leave decision. */
    fun prepareDrafts(current: java.util.function.BooleanSupplier,
        publish: java.util.function.IntPredicate): PreparedDrafts? {
        main()
        if (!isReady() || drafts != null || this.current != null) return null
        return PreparedDrafts(current, publish).also { drafts = it }
    }
    inner class PreparedDrafts internal constructor(
        private val current: java.util.function.BooleanSupplier,
        private val publish: java.util.function.IntPredicate,
    ) : Closeable {
        private var closed = false
        private var started = false
        private var preparation: DocumentDraftPreparation? = null
        private var model: MarkdownEditModel? = null
        private var mounted: Mount? = null
        private fun owns(): Boolean = !closed && drafts === this && isReady() &&
            current.asBoolean && !closed && drafts === this && isReady()
        fun start() {
            main()
            if (started || !owns()) return
            started = true
            val editor = retainedEditor()
            if (!owns()) return
            model = editor
            val work = DocumentDraftPreparation(lifecycleScope, editor,
                app.smallthingz.alldoc.state.AppAppearanceStore(activity.applicationContext),
                ::owns, { ok -> publish.test(if (ok) 1 else 2) })
            preparation = work
            work.start()
        }
        /** Readiness only; failed preparation cannot silently select a default palette. */
        fun status(): Int {
            main()
            if (!owns()) return 2
            val work = preparation ?: return 0
            return if (!work.isOpen || work.failure != null) 2 else if (work.appearance != null) 1 else 0
        }
        internal fun started() {
            main()
            if (mounted == null && status() == 1 && !publish.test(1)) close()
        }
        fun mount(slot: FrameLayout, back: java.util.function.LongPredicate): Mount? {
            main()
            if (mounted != null || status() != 1 || !canMount(slot)) return null
            val editor = checkNotNull(model)
            check(!editor.hasDocumentFontInteraction) // this Home route retains no Reader document
            val actual = checkNotNull(preparation?.appearance)
            val next = mountQueuedBack(slot, editor, { actual }, back, { { owns() } }, { null },
                { _, _, _ -> error("Standalone drafts cannot claim or release a reader font owner.") })
            mounted = next
            if (!owns()) { next.close(); mounted = null; return null }
            return next
        }
        override fun close() {
            main()
            if (closed) return
            closed = true
            if (drafts === this) drafts = null
            preparation?.close(); preparation = null
            // Shared frame owns exact Mount retirement; only its waiter is withdrawn here.
            model = null; mounted = null
        }
    }

    fun lifecycleFor(receiver: Activity): LifecycleOwner {
        main()
        check(receiver === activity && !dead)
        return this
    }

    private fun owns(slot: FrameLayout): Boolean {
        if (dead || closing || activity.isDestroyed || activity.isFinishing || !slot.isAttachedToWindow) return false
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

    /** Presentation readiness only; no model creation, leave decision or input admission. */
    fun canMount(slot: FrameLayout): Boolean {
        main()
        return isReady() && !mounting && current == null &&
            events.currentState.isAtLeast(Lifecycle.State.STARTED) && owns(slot) && slot.childCount == 0
    }

    /** The original model, source admission, picker callbacks and route owner come from AllDoc.
     * slot is the retained host's empty editor slot; this never takes over the window or decor.
     */
    fun mount(slot: FrameLayout, model: MarkdownEditModel, appearance: () -> AppAppearance,
        onBack: () -> Unit, backOwner: () -> (() -> Boolean),
        fontDocument: () -> Long?, fontInteraction: (Any, Boolean, Long) -> Unit): Mount {
        main()
        check(!closing && !mounting && current == null && events.currentState.isAtLeast(Lifecycle.State.STARTED))
        check(owns(slot) && slot.childCount == 0 && !model.externalResultOnly &&
            model.getApplication<Application>() === activity.application && modelOwner.owns(activity, this, model))
        mounting = true
        try {
            var mounted: Mount? = null
            val route = NativeReaderEditRoute(activity, model, onBack,
                { draftId -> mounted?.saveCopy(model, draftId) }, { appearance().theme },
                captureBackOwner = backOwner, appAppearance = appearance, fontDocumentIdentity = fontDocument,
                onFontInteraction = fontInteraction, documentWindow = this)
            val mount = Mount(slot, route, model)
            mounted = mount
            try {
                check(owns(slot) && slot.childCount == 0 && events.currentState.isAtLeast(Lifecycle.State.STARTED))
                current = mount
                route.view.addOnAttachStateChangeListener(mount)
                slot.addView(route.view, FrameLayout.LayoutParams(-1, -1))
                check(mount.routeIfCurrent() === route)
                val saved = modelOwner.presentation(activity, this, model)
                saved?.let { route.restoreMountedState(it.state) }
                route.bind(true)
                check(mount.routeIfCurrent() === route)
                mount.markInstalled()
                // A failing/reentrant mount cannot consume a newer saved presentation.
                saved?.let { modelOwner.consumePresentation(activity, this, model, it) }
                return mount
            } catch (t: Throwable) {
                try { mount.close() } catch (cleanup: Throwable) { t.addSuppressed(cleanup) }
                throw t
            }
        } finally { mounting = false }
    }

    /** Shell variant: the existing editor supplies the actual settled result. The
     * callback only publishes its token and signals the original registration. */
    fun mountQueuedBack(slot: FrameLayout, model: MarkdownEditModel, appearance: () -> AppAppearance,
        publish: java.util.function.LongPredicate, backOwner: () -> (() -> Boolean),
        fontDocument: () -> Long?, fontInteraction: (Any, Boolean, Long) -> Unit): Mount {
        var mounted: Mount? = null
        return mount(slot, model, appearance, { mounted?.publishBack(publish) },
            { mounted?.captureBackOwner(backOwner()) ?: { false } }, fontDocument, fontInteraction)
            .also { mounted = it }
    }

    /** Retain this identity across suspension, not just the draft ID. A new mount is distinct. */
    internal inner class Mount internal constructor(private val slot: FrameLayout,
        private val route: NativeReaderEditRoute,
        private val model: MarkdownEditModel) : View.OnAttachStateChangeListener, Closeable {
        private var retired = false
        private var installed = false
        private var retiring = false
        private var capturing = false
        private var leave: LeaveTicket? = null
        private var backSerial = 0L
        private var back: BackTicket? = null
        private inner class BackTicket(val serial: Long, val owner: () -> Boolean) {
            val epoch = resumeEpoch
            val destination = model.backIdentity()
            var settled: MarkdownEditModel.BackIdentity? = null
            private fun local(): Boolean = back === this && epoch == resumeEpoch &&
                events.currentState.isAtLeast(Lifecycle.State.RESUMED) && leave == null &&
                routeIfCurrent() === route && model.backDestinationCurrent(destination)
            fun current(): Boolean = local() && owner() && local()
        }
        internal fun captureBackOwner(owner: () -> Boolean): () -> Boolean {
            main()
            val old = back
            // An already queued live completion is not another Back action.
            if (old?.settled != null && old.current()) return { false }
            // owner() can reenter. Never overwrite a replacement Back or an
            // incoming leave reserved while that predicate was running.
            if (back !== old || leave != null || route.hasLeaveCommitment ||
                routeIfCurrent() !== route || backSerial == Long.MAX_VALUE) return { false }
            val ticket = BackTicket(++backSerial, owner)
            back = ticket
            return ticket::current
        }
        internal fun publishBack(publish: java.util.function.LongPredicate) {
            main()
            route.deferBackPop() // never lend allowPop to a later keyboard event
            val ticket = back ?: return
            if (ticket.settled != null || !ticket.current()) return
            ticket.settled = model.backIdentity()
            var sent = false
            try {
                if (ticket.current()) sent = publish.test(ticket.serial)
            } finally {
                if (!sent && back === ticket) back = null
            }
        }
        /** Consume only the exact queued receipt after the original result wake.
         * Pause, a replaced mount/admission or further text edits never revive it. */
        fun consumeBack(serial: Long): Boolean {
            main()
            val ticket = back?.takeIf { it.serial == serial } ?: return false
            val settled = ticket.settled ?: return false
            val accepted = ticket.current() && model.backContentCurrent(settled) &&
                ticket.current() && model.backContentCurrent(settled)
            if (back !== ticket) return false // a reentrant predicate cannot consume its replacement
            back = null
            return accepted
        }

        internal fun markInstalled() { main(); check(routeIfCurrent() === route); installed = true }

        internal fun rememberPresentation() {
            main()
            if (!retiring) capturePresentation()
        }
        private fun capturePresentation() {
            if (!installed || retired || capturing || current !== this || dead || !route.view.isAttachedToWindow ||
                !modelOwner.owns(activity, this@DocumentEditWindow, model)) return
            capturing = true
            try {
                val saved = Bundle()
                route.saveState(saved)
                // Checkpoint notifications may retire the route or replace the window.
                if (!retired && current === this && !dead)
                    modelOwner.rememberPresentation(activity, this@DocumentEditWindow, model, saved)
            } finally { capturing = false }
        }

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
            // Refusal only: an incoming request cannot steal an accepted ordinary
            // Back checkpoint or its already-published, not-yet-consumed receipt.
            // Leave the exact old waiter intact; no approval is inferred here.
            val previousBack = back
            if (route.hasLeaveCommitment || (previousBack?.settled != null && previousBack.current())) return null
            // The Back owner's predicate can synchronously replace the ticket,
            // mount or route. Its false result is not permission to clear B.
            if (back !== previousBack || leave != null || routeIfCurrent() !== route ||
                route.hasLeaveCommitment) return null
            back = null // only an unchanged, noncommitted obsolete Back may retire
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
            private val epoch = resumeEpoch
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
            /** A consumed admission can fail after native finish intentionally revokes
             * its proof. This reports a notice only, never reinstates that proof or opens.
             * A pause, replaced mount/request or changed editor still refuses the notice.
             */
            fun reportAdmissionFailure(reason: Int): Boolean {
                main()
                val message = when (reason) {
                    0 -> "Another document is still opening. Your draft is preserved."
                    1 -> "The incoming document could not be opened. Your draft is preserved."
                    2 -> "This incoming document is not supported. Your draft is preserved."
                    else -> return false
                }
                fun currentNotice() = epoch == resumeEpoch &&
                    events.currentState.isAtLeast(Lifecycle.State.RESUMED) && currentMount()
                if (!currentNotice()) return false
                return hold?.reportAdmissionFailure(message, ::currentNotice) == true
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
            return route.takeIf { !retired && !retiring && current === this && owns(slot) &&
                route.view.isAttachedToWindow && route.view.parent === slot && slot.childCount == 1 }
        }
        override fun onViewAttachedToWindow(v: View) = Unit
        override fun onViewDetachedFromWindow(v: View) = retire(true)
        override fun close() = retire(false)
        private fun retire(inDetach: Boolean) {
            main()
            if (retired || retiring) return
            retiring = true
            try {
                if (installed && current === this) {
                    if (activity.isChangingConfigurations) capturePresentation()
                    else modelOwner.clearPresentation(activity, this@DocumentEditWindow)
                }
            } finally {
                retired = true
                back = null
                if (current === this) current = null
                val ticket = leave; leave = null
                val root = route.view
                root.removeOnAttachStateChangeListener(this)
                try { try { ticket?.close() } finally { route.dispose() } } finally {
                    // Do not edit a child array while the framework dispatches detachment.
                    if (inDetach) Handler(Looper.getMainLooper()).post { if (root.parent === slot) slot.removeView(root) }
                    else if (root.parent === slot) slot.removeView(root)
                }
            }
        }
    }

    internal fun rememberPresentation() {
        main()
        if (!dead) current?.rememberPresentation()
    }

    private fun move(a: Activity, state: Lifecycle.State) {
        if (a === activity && isReady()) events.currentState = state
    }
    override fun onActivityStarted(a: Activity) {
        move(a, Lifecycle.State.STARTED)
        if (a === activity && isReady()) drafts?.started() // real readiness edge, never a new job/open
    }
    override fun onActivityResumed(a: Activity) = move(a, Lifecycle.State.RESUMED)
    override fun onActivityPaused(a: Activity) {
        if (a === activity) {
            // Retire old approval even if the same Activity resumes before ready dispatch.
            if (resumeEpoch == Long.MAX_VALUE) close() else ++resumeEpoch
        }
        move(a, Lifecycle.State.STARTED)
    }
    override fun onActivityStopped(a: Activity) {
        if (a === activity) rememberPresentation()
        move(a, Lifecycle.State.CREATED)
    }
    override fun onActivityCreated(a: Activity, state: Bundle?) {
        main()
        if (a !== activity || dead || created) return
        created = true // reserve before FragmentManager or lifecycle callbacks can reenter
        try {
            // Activity has restored and dispatched Create to its platform fragments now.
            val owner = DocumentEditorStore.bindAfterCreate(activity)
            if (dead || closing) return
            boundOwner = owner
            owner.attach(activity, this)
            if (dead || closing) { owner.detach(this); boundOwner = null }
            else draftWatch?.startIfReady()
        } catch (failure: Exception) {
            createFailure = failure
            try { draftWatch?.unavailable() }
            finally { try { close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) } }
        }
    }
    override fun onActivitySaveInstanceState(a: Activity, state: Bundle) = Unit
    override fun onActivityDestroyed(a: Activity) { if (a === activity) close() }

    override fun close() {
        main()
        if (dead || closing) return
        closing = true
        try {
            if (activity.isChangingConfigurations) rememberPresentation()
        } finally {
            dead = true
            activity.application.unregisterActivityLifecycleCallbacks(this)
            try { try { draftWatch?.close() } finally {
                try { drafts?.close() } finally { current?.close() }
            } } finally {
                boundOwner?.detach(this)
                boundOwner = null
                events.currentState = Lifecycle.State.DESTROYED
            }
        }
    }
}
