package app.smallthingz.alldoc.ui

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.FrameLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.TextBox
import app.smallthingz.alldoc.state.ViewportState
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Exercises real attached rows and the asynchronous production excerpt worker. */
@RunWith(AndroidJUnit4::class)
class NativeReaderAttachedExcerptTest {
    private val jobField = NativeReaderPages::class.java.getDeclaredField("accessibilityJob").apply { isAccessible = true }
    private fun text(label: String) = PageText(label, listOf(TextBox(0, label.length, .1f, .1f, .9f, .8f)))
    private fun description(index: Int, label: String) = "Page ${index + 1}\nPage text excerpt\n$label"

    private inner class Fixture(initial: Map<Int, PageText>, val count: Int = 2,
        allowedOwner: () -> Long = { 904L }) : AutoCloseable {
        val scenario = launchReaderTestActivity()
        val bitmap = Bitmap.createBitmap(24, 6, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        lateinit var pages: NativeReaderPages
        lateinit var state: NativeReaderPagesState
        val requests = mutableListOf<Int>() // Main only.
        init {
            scenario.onActivity { activity ->
                val context = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply {
                    densityDpi = 160
                })
                pages = NativeReaderPages(context, NativeReaderPagesCallbacks(
                    allowed = { it == allowedOwner() }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
                    viewport = { _, _ -> }, gestureEnd = {}, zoomAnimation = { _, _ -> },
                    currentPage = { _, _ -> }, navigationSettled = {}, scrollDirection = { _, _ -> }, tap = {},
                    revealControls = { false }, retryPage = { _, _ -> }, readText = null,
                    requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> },
                    requestVisiblePageText = { _, index -> requests += index }))
                activity.setContentView(FrameLayout(activity).apply {
                    addView(pages, FrameLayout.LayoutParams(240, 320))
                })
                state = NativeReaderPagesState(904L, count, 0, 0f, ViewportState(), 0L,
                    (0 until count).associateWith { ReaderPageImage(bitmap) },
                    (0 until count).associateWith { .25f }, emptyMap(), initial,
                    emptySet(), null, false, true, true, false, Color.WHITE, 0, 0, ReaderSelectionToolbarInsets())
                pages.bind(state)
            }
        }
        fun main(block: Fixture.() -> Unit) { scenario.onActivity { block() } }
        fun row(index: Int): View = requireNotNull(pages.findViewHolderForAdapterPosition(index)).itemView
        fun job() = jobField.get(pages) as? Job
        fun bind(next: NativeReaderPagesState) { state = next; pages.bind(next) }
        fun await(condition: Fixture.() -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 5_000
            while (SystemClock.uptimeMillis() < deadline) {
                var ready = false
                main { ready = condition() }
                if (ready) return
                SystemClock.sleep(16)
            }
            main { assertTrue("Attached excerpt did not reach its expected state", condition()) }
        }
        fun ready(vararg labels: String) = await {
            !pages.isLayoutRequested && !pages.hasPendingAdapterUpdates() && job() == null &&
                labels.indices.all { pages.findViewHolderForAdapterPosition(it)?.itemView?.contentDescription?.toString() ==
                    description(it, labels[it]) }
        }
        override fun close() {
            var last: Job? = null
            try {
                main { last = job(); pages.dispose() }
                last?.let(::join)
            } finally { scenario.close(); bitmap.recycle() }
        }
    }

    private class Gate(label: String) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val timedOut = AtomicBoolean()
        private val armed = AtomicBoolean()
        private val claimed = AtomicBoolean()
        val text = PageText(label, object : AbstractList<TextBox>() {
            override val size get() = 1
            override fun get(index: Int): TextBox {
                require(index == 0)
                if (armed.get() && Looper.myLooper() != Looper.getMainLooper() && claimed.compareAndSet(false, true)) {
                    entered.countDown()
                    if (!release.await(5, TimeUnit.SECONDS)) timedOut.set(true)
                }
                return TextBox(0, label.length, .1f, .1f, .9f, .8f)
            }
        })
        fun arm() { armed.set(true) }
    }

    private fun join(job: Job) = runBlocking { withTimeout(5_000) { job.join() } }

    @Test fun evictionKeepsSpeechButNeverSuppliesSelectionTextAndNegativeResultsDoNotRedemand() {
        Fixture(mapOf(0 to text("First"), 1 to PageText("", emptyList()))).use { fixture ->
            fixture.await {
                job() == null && pages.findViewHolderForAdapterPosition(0)?.itemView?.contentDescription?.toString() ==
                    description(0, "First") && pages.findViewHolderForAdapterPosition(1) != null
            }
            fixture.main {
                val before = requests.size
                repeat(10) { bind(state.copy(text = emptyMap())) }
                assertEquals(description(0, "First"), row(0).contentDescription.toString())
                assertEquals("Page 2, Ready", row(1).contentDescription.toString())
                assertNull("Spoken text is not a selection cache", state.selectionText(0))
                assertNull(state.selectionText(1))
                assertEquals(before, requests.size)
            }
            // Drive the posted bind tails too, not just synchronous binds.
            repeat(10) {
                fixture.main { bind(state.copy(text = emptyMap())) }
                SystemClock.sleep(16)
            }
            fixture.main {
                assertTrue("Both resolved rows suppress eviction-driven reads", requests.isEmpty())
                assertNull(job())
                bind(state.copy(text = mapOf(1 to text("Now measured"))))
            }
            fixture.ready("First", "Now measured")
        }
    }

    @Test fun inFlightEvictionDoesNotCancelValidPeersButReplacementThenEvictionRejectsTheOldRow() {
        val gate = Gate("Held first")
        gate.arm()
        try {
            Fixture(mapOf(0 to gate.text, 1 to text("Old second"))).use { fixture ->
                try {
                    assertTrue(gate.entered.await(5, TimeUnit.SECONDS))
                    var captured: Job? = null
                    fixture.main {
                        captured = requireNotNull(job())
                        val before = requests.size
                        bind(state.copy(text = mapOf(1 to text("Replacement second"))))
                        bind(state.copy(text = emptyMap()))
                        assertSame("Ordinary binds must not cancel the captured batch", captured, job())
                        assertEquals("No new row demand while cached inputs are being projected", before, requests.size)
                    }
                    gate.release.countDown()
                    join(requireNotNull(captured))
                    fixture.await {
                        job() == null && row(0).contentDescription.toString() == description(0, "Held first") &&
                            1 in requests
                    }
                    fixture.main {
                        assertEquals("Replacement revoked only its own slot", "Page 2, Ready", row(1).contentDescription.toString())
                        assertFalse("The eviction-safe first row must not reread", 0 in requests)
                        assertNull(state.selectionText(0))
                        bind(state.copy(text = mapOf(1 to text("Replacement second"))))
                    }
                    fixture.ready("Held first", "Replacement second")
                    assertFalse(gate.timedOut.get())
                } finally { gate.release.countDown() }
            }
        } finally { gate.release.countDown() }
    }

    @Test fun sameIdentityFontGenerationRevokesSpeechAndRejectsPendingOldWorkEvenAfterEmptyCache() {
        Fixture(mapOf(0 to text("Before fonts")), count = 1).use { fixture ->
            fixture.ready("Before fonts")
            val gate = Gate("Pending old fonts")
            gate.arm()
            try {
                fixture.main { bind(state.copy(text = mapOf(0 to gate.text))) }
                assertTrue(gate.entered.await(5, TimeUnit.SECONDS))
                var captured: Job? = null
                fixture.main {
                    captured = requireNotNull(job())
                    bind(state.copy(text = emptyMap()))
                    bind(state.copy(pageTextGeneration = state.pageTextGeneration + 1))
                    assertEquals(904L, state.identity)
                    assertEquals("Page 1, Ready", row(0).contentDescription.toString())
                }
                gate.release.countDown()
                join(requireNotNull(captured))
                fixture.await { job() == null && 0 in requests }
                fixture.main {
                    assertEquals("Page 1, Ready", row(0).contentDescription.toString())
                    bind(state.copy(text = mapOf(0 to text("After fonts"))))
                }
                fixture.ready("After fonts")
                assertFalse(gate.timedOut.get())
            } finally { gate.release.countDown() }
        }
    }

    @Test fun cropAndSlideRevisionRevokeAnEvictedExcerptImmediately() {
        Fixture(mapOf(0 to text("Original geometry")), count = 1).use { fixture ->
            fixture.ready("Original geometry")
            fixture.main {
                bind(state.copy(text = emptyMap()))
                assertEquals(description(0, "Original geometry"), row(0).contentDescription.toString())
                bind(state.copy(images = mapOf(0 to ReaderPageImage(bitmap, crop = RectF(0f, .5f, 1f, 1f)))))
                assertEquals("Page 1, Ready", row(0).contentDescription.toString())
                bind(state.copy(text = mapOf(0 to text("Cropped geometry"))))
            }
            fixture.ready("Cropped geometry")
            fixture.main {
                bind(state.copy(text = emptyMap(), slideGeometryRevisions = mapOf(0 to 1L)))
                assertEquals("Page 1, Ready", row(0).contentDescription.toString())
            }
        }
    }

    @Test fun samePositionRebindAfterEvictionGetsOneLayoutWakeWithoutAnotherModelBind() {
        Fixture(mapOf(0 to text("Retained peer"), 1 to text("Before rebind"))).use { fixture ->
            fixture.ready("Retained peer", "Before rebind")
            fixture.main { bind(state.copy(text = emptyMap())) }
            // Drain ordinary bind tails before issuing the adapter-only lifecycle change.
            repeat(5) { fixture.main { assertNull(job()) }; SystemClock.sleep(16) }
            fixture.main {
                assertTrue(requests.isEmpty())
                requireNotNull(pages.adapter).notifyItemChanged(1)
            }
            fixture.await { !pages.hasPendingAdapterUpdates() && 1 in requests }
            fixture.main {
                assertEquals(description(0, "Retained peer"), row(0).contentDescription.toString())
                assertEquals("Page 2, Ready", row(1).contentDescription.toString())
                assertFalse(0 in requests)
                bind(state.copy(text = mapOf(1 to text("After rebind"))))
            }
            fixture.ready("Retained peer", "After rebind")
        }
    }

    @Test fun samePositionHolderRebindRetiresOnlyThatRowsPendingProjection() {
        val gate = Gate("Valid peer")
        gate.arm()
        try {
            Fixture(mapOf(0 to gate.text, 1 to text("Retired row"))).use { fixture ->
                try {
                    assertTrue(gate.entered.await(5, TimeUnit.SECONDS))
                    var captured: Job? = null
                    fixture.main {
                        captured = requireNotNull(job())
                        bind(state.copy(text = emptyMap()))
                        requireNotNull(pages.adapter).notifyItemChanged(1)
                    }
                    fixture.await { !pages.isLayoutRequested && !pages.hasPendingAdapterUpdates() }
                    gate.release.countDown()
                    join(requireNotNull(captured))
                    fixture.await { job() == null && 1 in requests }
                    fixture.main {
                        assertEquals(description(0, "Valid peer"), row(0).contentDescription.toString())
                        assertEquals("Page 2, Ready", row(1).contentDescription.toString())
                        assertFalse(0 in requests)
                    }
                    assertFalse(gate.timedOut.get())
                } finally { gate.release.countDown() }
            }
        } finally { gate.release.countDown() }
    }

    @Test fun oldOwnerCompletionCannotPublishClearOrRestartTheNewOwnersProjection() {
        val ownerA = Gate("Retired owner A")
        val ownerB = Gate("Current owner B")
        ownerA.arm()
        ownerB.arm()
        var admittedOwner = 904L // Read and changed on Main once the fixture is mounted.
        var jobA: Job? = null
        var jobB: Job? = null
        val projectionField = NativeReaderPages::class.java.getDeclaredField("accessibilityProjection")
            .apply { isAccessible = true }
        try {
            Fixture(mapOf(0 to ownerA.text), count = 1, allowedOwner = { admittedOwner }).use { fixture ->
                try {
                    assertTrue("Owner A must be inside the real excerpt worker",
                        ownerA.entered.await(5, TimeUnit.SECONDS))
                    fixture.main {
                        jobA = requireNotNull(job())
                        assertTrue(requireNotNull(jobA).isActive)
                        val retiredRow = row(0)
                        admittedOwner = 905L
                        bind(state.copy(identity = admittedOwner, text = mapOf(0 to ownerB.text)))
                        assertTrue("Owner replacement must cancel A before A can finish",
                            requireNotNull(jobA).isCancelled)
                        assertFalse("A must still be gated while B takes ownership",
                            requireNotNull(jobA).isCompleted)
                        // Owner change invalidates adapter positions until the next layout;
                        // inspect the captured attached row instead of looking it up by position.
                        assertEquals("Page 1, Ready", retiredRow.contentDescription.toString())
                    }
                    assertTrue("B must start without waiting for the retired A worker",
                        ownerB.entered.await(5, TimeUnit.SECONDS))
                    fixture.await { !pages.isLayoutRequested && !pages.hasPendingAdapterUpdates() }
                    var projectionB: Any? = null
                    fixture.main {
                        jobB = requireNotNull(job())
                        assertNotSame(jobA, jobB)
                        assertTrue(requireNotNull(jobB).isActive)
                        projectionB = requireNotNull(projectionField.get(pages))
                        // Eviction leaves B's pending row valid. It also makes an accidental
                        // publishVisible restart observable as a passive metadata request.
                        bind(state.copy(text = emptyMap()))
                        assertSame(jobB, job())
                        assertTrue(requests.isEmpty())
                    }
                    // Finish only A. B remains held: a cleared/replaced B job or projection
                    // token cannot hide behind a quick successful B publication.
                    ownerA.release.countDown()
                    join(requireNotNull(jobA))
                    fixture.main {
                        assertEquals(905L, state.identity)
                        assertEquals(1L, ownerB.release.count)
                        assertSame("A's finally must not clear or replace B's job", jobB, job())
                        assertSame("A must not clear or replace B's publication ownership",
                            projectionB, projectionField.get(pages))
                        assertTrue("A must not cancel B", requireNotNull(jobB).isActive)
                        assertEquals("A must not publish into B's row", "Page 1, Ready",
                            row(0).contentDescription.toString())
                        assertTrue("A must not restart visible text demand", requests.isEmpty())
                        assertNull(state.selectionText(0))
                    }
                    ownerB.release.countDown()
                    join(requireNotNull(jobB))
                    fixture.ready("Current owner B")
                    fixture.main {
                        assertTrue("B must finish from its captured source without another read", requests.isEmpty())
                        assertNull(projectionField.get(pages))
                        assertNull(state.selectionText(0))
                    }
                    // Exercise posted ordinary bind tails after both completions as well.
                    repeat(5) {
                        fixture.main { bind(state.copy(text = emptyMap())) }
                        SystemClock.sleep(16)
                    }
                    fixture.main {
                        assertEquals(description(0, "Current owner B"), row(0).contentDescription.toString())
                        assertNull(job())
                        assertNull(projectionField.get(pages))
                        assertTrue("Settled B must not be re-extracted", requests.isEmpty())
                    }
                    assertFalse(ownerA.timedOut.get())
                    assertFalse(ownerB.timedOut.get())
                } finally {
                    ownerA.release.countDown()
                    ownerB.release.countDown()
                    listOfNotNull(jobA, jobB).distinct().forEach(::join)
                }
            }
        } finally {
            ownerA.release.countDown()
            ownerB.release.countDown()
        }
    }
}
