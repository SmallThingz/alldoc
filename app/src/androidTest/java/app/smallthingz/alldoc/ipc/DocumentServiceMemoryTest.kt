package app.smallthingz.alldoc.ipc

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Binder
import android.os.IBinder
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.Parcel
import android.os.SystemClock
import android.os.StrictMode
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.api.IAllDocCallback
import app.smallthingz.alldoc.api.IAllDocService
import app.smallthingz.alldoc.api.IAllDocSession
import app.smallthingz.alldoc.core.DocumentFormats
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.DocumentSession
import app.smallthingz.alldoc.engine.PageRegion
import app.smallthingz.alldoc.engine.SheetInfo
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.engine.WorkbookInfo
import app.smallthingz.alldoc.sources.OwnedHeadlessGuard
import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.Closeable
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DocumentServiceMemoryTest {
    @Test fun discoveryIsBoundedIsolatedAndDoesNotAdmitDocumentWork() {
        OwnedHeadlessGuard.admitIfRequested(
            "app.smallthingz.alldoc.ipc.DocumentServiceMemoryTest#discoveryIsBoundedIsolatedAndDoesNotAdmitDocumentWork")
        Fixture().use { fixture ->
            val service = IAllDocService.Stub.asInterface(fixture.instance.onBind(Intent()))
            val violations = ConcurrentLinkedQueue<android.os.strictmode.Violation>()
            val priorPolicy = StrictMode.getThreadPolicy()
            val first: Bundle
            try {
                StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder().detectDiskReads().detectDiskWrites()
                    .penaltyListener(Executor { it.run() }) { violations.add(it) }.build())
                first = service.capabilities()
            } finally { StrictMode.setThreadPolicy(priorPolicy) }
            assertTrue("Discovery performed disk I/O: $violations", violations.isEmpty())
            assertEquals(4, first.getInt("protocolVersion"))
            assertEquals(4, first.getInt("schemaVersion"))
            assertEquals("content_verified", first.getString("inputIdentification"))
            assertFalse(first.hasFileDescriptors())
            assertFalse(first.getBoolean("plainTextReader", true))
            val parcel = Parcel.obtain()
            try {
                parcel.writeBundle(first)
                assertTrue("Static discovery exceeded its 32 KiB wire budget", parcel.dataSize() <= 32 * 1024)
            } finally { parcel.recycle() }
            val formats = checkNotNull(first.getParcelableArrayList<Bundle>("formats"))
            assertEquals(DocumentFormats.all.map { it.id }, formats.map { it.getString("id") })
            assertEquals(DocumentFormats.all.flatMap { it.extensions }.toSet(),
                formats.flatMap { checkNotNull(it.getStringArrayList("extensions")) }.toSet())
            assertEquals(DocumentFormats.intentMimeTypes.toSet(),
                formats.flatMap { checkNotNull(it.getStringArrayList("mimeTypes")) }.toSet())
            for (format in formats) {
                assertEquals(listOf("text", "json", "pagePng"), format.getStringArrayList("outputs"))
                assertEquals(if (format.getString("id") == "iwork") "embeddedPreview" else "document",
                    format.getString("contentScope"))
                for (mime in checkNotNull(format.getStringArrayList("mimeTypes"))) {
                    val readerFamily = checkNotNull(DocumentFormats.find(DocumentFormats.routingName("opaque", mime))).id
                    assertEquals(format.getString("id"), readerFamily)
                    assertFalse(mime in setOf("application/octet-stream", "application/xml", "text/xml", "text/plain"))
                }
            }
            assertTrue(formats.none { it.getString("id") == "plain_text" })
            val tex = formats.single { it.getString("id") == "tex" }
            assertEquals(listOf("tex"), tex.getStringArrayList("extensions"))
            assertEquals(setOf("application/x-tex", "text/x-tex"), tex.getStringArrayList("mimeTypes")?.toSet())
            assertEquals(setOf("xlsx", "xlsm", "xltx", "xltm", "xls", "ods", "ots", "fods"),
                checkNotNull(first.getStringArrayList("worksheetExtensions")).toSet())
            val limits = checkNotNull(first.getBundle("limits"))
            assertEquals(8, limits.getInt("sessionsTotal"))
            assertEquals(2, limits.getInt("sessionsPerUid"))
            assertEquals(2, limits.getInt("requestsPerSession"))
            assertEquals(32L * 1024 * 1024, limits.getLong("outputBytes"))
            assertEquals(60_000L, limits.getLong("cancelAfterMillis"))
            assertEquals(1, limits.getInt("pageRegionMinDimension"))
            assertEquals(2048, limits.getInt("pageRegionMaxDimension"))
            assertEquals(2_000_000L, limits.getLong("pageRegionMaxPixels"))
            checkNotNull(formats[0].getStringArrayList("extensions")).clear()
            checkNotNull(formats[0].getStringArrayList("mimeTypes")).clear()
            formats[0].putString("contentScope", "edit")
            checkNotNull(first.getStringArrayList("worksheetExtensions")).clear()
            limits.putInt("sessionsTotal", 0)
            first.putBoolean("plainTextReader", true)
            val next = service.capabilities()
            assertEquals(listOf("pdf"), checkNotNull(next.getParcelableArrayList<Bundle>("formats"))[0].getStringArrayList("extensions"))
            assertEquals(8, checkNotNull(next.getBundle("limits")).getInt("sessionsTotal"))
            assertEquals(8, checkNotNull(next.getStringArrayList("worksheetExtensions")).size)
            assertFalse(next.getBoolean("plainTextReader", true))
            assertTrue(fixture.currentSessions().isEmpty())
            assertNull("Discovery acquired an input descriptor", fixture.input)
            assertEquals("Discovery scheduled document work", 0L, fixture.workers.taskCount)
            assertEquals(0, fixture.workers.poolSize)
        }
    }

    @Test fun descriptorSnapshotBoundaryMatchesDiscoveryAndRejectedOpensReleaseOwnership() = Fixture().use { fixture ->
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val service = IAllDocService.Stub.asInterface(fixture.instance.onBind(Intent()))
        val limit = checkNotNull(service.capabilities().getBundle("limits")).getLong("snapshotBytes")
        assertEquals("The public copied-input contract must not be raised to hide a regression", 16L * 1024 * 1024, limit)
        val source = File.createTempFile("service-markdown-boundary-", ".md", context.cacheDir)
        val marker = app.smallthingz.alldoc.engine.DocumentEngine.newSnapshot(context)
        val snapshots = requireNotNull(marker.parentFile)
        assertTrue(marker.delete())
        val before = snapshots.list().orEmpty().toSet()
        fun openInput(expected: String, preview: Boolean = false, name: String = "boundary.md",
            mime: String = "text/markdown", errorContains: String = "16 MiB input limit"): IAllDocSession {
            val settled = CountDownLatch(1)
            val state = AtomicReference<Bundle>()
            val callback = object : IAllDocCallback.Stub() {
                override fun onState(value: Bundle) { state.set(value); settled.countDown() }
            }
            val descriptor = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)
            val handle = descriptor.fileDescriptor
            var session: IAllDocSession? = null
            try {
                session = if (preview) service.openForPreview(descriptor, name, mime, "", callback)
                    else service.open(descriptor, name, mime, "", callback)
                assertTrue("Input did not settle: $name", settled.await(DocumentApiLimits.CANCEL_AFTER_MILLIS + 5000, TimeUnit.MILLISECONDS))
                assertEquals(state.get()?.getString("error"), expected, state.get()?.getString("state"))
                assertFalse("Ready/error must retire the adopted input descriptor", handle.valid())
                if (expected == "error") assertTrue(state.get().getString("error").orEmpty().contains(errorContains))
                return checkNotNull(session)
            } catch (failure: Throwable) {
                session?.close()
                throw failure
            } finally { descriptor.close() }
        }
        try {
            // Stream one exact-boundary fixture; no whole-file String/ByteArray and no checked-in payload.
            val markdown = "# Boundary\n\n".toByteArray(Charsets.UTF_8)
            val block = ByteArray(32768) { ' '.code.toByte() }
            source.outputStream().use { output ->
                output.write(markdown)
                var remaining = limit - markdown.size
                while (remaining > 0L) {
                    val count = minOf(block.size.toLong(), remaining).toInt()
                    output.write(block, 0, count); remaining -= count
                }
            }
            val accepted = openInput("ready")
            try {
                assertEquals("text/markdown", accepted.status().getString("mimeType"))
                assertTrue(accepted.status().getInt("pageCount") > 0)
            } finally { accepted.close(); fixture.drainClosers() }
            assertEquals(limit, source.length())
            assertTrue("Accepted session retained its private snapshot", (snapshots.list().orEmpty().toSet() - before).isEmpty())
            // Reuse the same streamed file, one byte above the advertised boundary.
            java.io.FileOutputStream(source, true).use { it.write('x'.code) }
            for (preview in listOf(false, true)) {
                val rejected = openInput("error", preview)
                rejected.close(); fixture.drainClosers()
                assertEquals(limit + 1L, source.length())
                assertTrue("Rejected input left a partial snapshot", (snapshots.list().orEmpty().toSet() - before).isEmpty())
                assertTrue("Closed failed session kept its admission slot", fixture.currentSessions().isEmpty())
            }
            source.writeText("Ordinary text")
            for (preview in listOf(false, true)) {
                openInput("error", preview, "boundary.txt", "text/plain", "not supported").close()
                fixture.drainClosers()
                assertEquals(before, snapshots.list().orEmpty().toSet())
                assertTrue(fixture.currentSessions().isEmpty())
            }
            val recovered = fixture.open()
            try { assertEquals("Small document", fixture.read(recovered, "text").toString(Charsets.UTF_8)) }
            finally { recovered.close(); fixture.drainClosers() }
        } finally { assertTrue(source.delete()) }
    }

    @Test fun pageImagePoliciesAreStrictAndReachTheRendererWithoutBooleanFallback() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.SERVICE_PAGE_IMAGES)
        Fixture().use { fixture ->
            val session = fixture.open()
            val observed = ArrayList<ThemeSettings>()
            val replacement = object : DocumentSession {
                override val info = DocumentInfo("Policy fixture", "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                    "PPTX", 1, false, "VISUAL_BEST_EFFORT")
                override fun text(signal: CancellationSignal) = "Policy fixture"
                override fun json(signal: CancellationSignal) = "{}"
                override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
                    signal.throwIfCanceled(); observed += settings
                    return Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
                }
                override fun close() = Unit
            }
            fixture.replace(session, replacement)
            for ((value, policy) in listOf("auto" to ImageTreatment.AUTO, "KEEP" to ImageTreatment.KEEP,
                "all" to ImageTreatment.RECOLOR)) {
                assertTrue(fixture.bytes(session.read(101, "png", 0, 64, "adaptive", value)).isNotEmpty())
                fixture.idle()
                assertEquals(ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ADAPTIVE, policy), observed.last())
            }
            val tasks = fixture.workers.taskCount
            for (value in listOf("", "true", "dim", " auto", "a".repeat(9))) {
                assertEquals("Unknown image treatment", assertThrows(IllegalArgumentException::class.java) {
                    session.read(101, "png", 0, 64, "original", value)
                }.message)
            }
            assertEquals("Invalid policy must not admit an output worker", tasks, fixture.workers.taskCount)
            assertEquals("Invalid policy must not render", 3, observed.size)
            assertTrue(fixture.bytes(session.read(101, "png", 0, 64, "original", "auto")).isNotEmpty())
            fixture.idle()
            assertEquals(4, observed.size)
            assertEquals(ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ORIGINAL, ImageTreatment.AUTO), observed.last())
        }
    }

    @Test fun pageRegionBoundsGeometryAndWarningsAreCommittedBeforeEof() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.SERVICE_PAGE_REGION)
        Fixture().use { fixture ->
            val session = fixture.open()
            assertFalse("Continuous Markdown does not advertise PAGE detail", session.status().getBoolean("supportsPageRegions"))
            val beforeUnsupported = fixture.workers.taskCount
            assertThrows(IllegalStateException::class.java) {
                session.readPageRegion(201, 0, 0f, 0f, 1f, 1f, 64, 64, "original", "auto")
            }
            assertEquals(beforeUnsupported, fixture.workers.taskCount)
            val unsupported = object : DocumentSession {
                override val info = DocumentInfo("Saved preview", "application/vnd.apple.keynote", "KEY", 1, false, "EMBEDDED_PREVIEW")
                override fun text(signal: CancellationSignal) = ""
                override fun json(signal: CancellationSignal) = "{}"
                override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
                    error("Unsupported PAGE region must not fall back to full-page rendering")
                override fun close() = Unit
            }
            fixture.replacePageRegion(session, unsupported)
            assertEquals("page", session.status().getString("view"))
            assertFalse(session.status().getBoolean("supportsPageRegions"))
            assertThrows(IllegalStateException::class.java) {
                session.readPageRegion(201, 0, 0f, 0f, 1f, 1f, 64, 64, "original", "auto")
            }
            assertEquals(beforeUnsupported, fixture.workers.taskCount)
            val fake = RegionSession()
            fixture.replacePageRegion(session, fake)
            val before = session.status()
            val bytes = fixture.bytes(session.readPageRegion(201, 1, .25f, .125f, .75f, .875f,
                96, 144, "adaptive", "auto"))
            val image = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
            try {
                assertEquals(96, image.width); assertEquals(144, image.height)
                assertEquals(android.graphics.Color.RED, image.getPixel(0, 0))
                assertEquals(android.graphics.Color.BLUE, image.getPixel(95, 143))
            } finally { image.recycle() }
            assertEquals(PageRegion(.25f, .125f, .75f, .875f, 96, 144), fake.region)
            assertEquals(ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ADAPTIVE, ImageTreatment.AUTO), fake.settings)
            assertEquals("Region warning must be visible at PNG EOF", listOf("Region note 1"),
                session.status().getStringArrayList("warnings"))
            assertEquals(before.getInt("pageCount"), session.status().getInt("pageCount"))
            assertTrue(session.status().getBoolean("supportsPageRegions"))
            fixture.idle()
            val tasks = fixture.workers.taskCount
            for (bounds in listOf(floatArrayOf(Float.NaN, 0f, 1f, 1f),
                floatArrayOf(0f, Float.NEGATIVE_INFINITY, 1f, 1f),
                floatArrayOf(0f, 0f, Float.POSITIVE_INFINITY, 1f),
                floatArrayOf(-.01f, 0f, 1f, 1f), floatArrayOf(0f, 0f, 1.01f, 1f),
                floatArrayOf(.5f, 0f, .5f, 1f), floatArrayOf(0f, 1f, 1f, .5f))) {
                assertThrows(IllegalArgumentException::class.java) {
                    session.readPageRegion(202, 0, bounds[0], bounds[1], bounds[2], bounds[3], 64, 64, "original", "auto")
                }
            }
            for ((width, height) in listOf(0 to 64, 64 to 0, 2049 to 1, 1 to 2049,
                2048 to 2048, Int.MAX_VALUE to Int.MAX_VALUE)) {
                assertThrows(IllegalArgumentException::class.java) {
                    session.readPageRegion(202, 0, 0f, 0f, 1f, 1f, width, height, "original", "auto")
                }
            }
            assertThrows(IllegalArgumentException::class.java) {
                session.readPageRegion(202, -1, 0f, 0f, 1f, 1f, 64, 64, "original", "auto")
            }
            assertThrows(IllegalArgumentException::class.java) {
                session.readPageRegion(202, 0, 0f, 0f, 1f, 1f, 64, 64, "original", "dim")
            }
            assertEquals("Invalid requests must not admit workers", tasks, fixture.workers.taskCount)
            assertEquals("Only the admitted region rendered", 1, fake.images.size)
            assertTrue(fake.images.all { it.isRecycled })
            val smallest = fixture.bytes(session.readPageRegion(202, 0, 0f, 0f, 1f, 1f, 1, 1, "original", "keep"))
            val one = checkNotNull(BitmapFactory.decodeByteArray(smallest, 0, smallest.size))
            try { assertEquals(1, one.width); assertEquals(1, one.height) } finally { one.recycle() }
            fixture.idle()
            assertTrue(fake.images.all { it.isRecycled })
        }
    }

    @Test fun pageRegionCancellationAndFailedOutputRetainWarningsUntilSuccess() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.SERVICE_PAGE_REGION_CANCEL)
        for (mode in listOf("render", "unread", "dimensions")) Fixture().use { fixture ->
            val session = fixture.open()
            val fake = RegionSession().apply { block = mode == "render"; noise = mode == "unread"; wrongSize = mode == "dimensions" }
            fixture.replacePageRegion(session, fake)
            val size = if (fake.noise) 1024 else 64
            val failed = session.readPageRegion(203, 1, 0f, 0f, 1f, 1f, size, size, "original", "auto")
            try {
                if (mode == "render") {
                    assertTrue("Region renderer did not enter", fake.entered.await(5, TimeUnit.SECONDS))
                    session.cancel(203)
                    fake.resume.countDown()
                } else if (mode == "unread") {
                    // Do not drain: cancellation must retire a producer blocked on this real reliable pipe.
                    fixture.started(failed)
                    session.cancel(203)
                }
                assertThrows(IOException::class.java) { fixture.bytes(failed) }
                fixture.idle()
                assertTrue("Failed/cancelled region must not publish its note", session.status().getStringArrayList("warnings").orEmpty().isEmpty())
                assertTrue(fake.images.all { it.isRecycled })
                fake.block = false; fake.noise = false; fake.wrongSize = false
                fixture.bytes(session.readPageRegion(203, 1, 0f, 0f, 1f, 1f, 64, 64, "original", "auto"))
                assertEquals(listOf("Region note 1"), session.status().getStringArrayList("warnings"))
                fixture.idle()
                assertTrue(fake.images.all { it.isRecycled })
            } finally { fake.resume.countDown(); failed.close() }
        }
    }

    @Test fun unreadTextStreamDoesNotBlockSameSessionPagesAndCancellationRetiresItsLease() {
        for (windowed in listOf(false, true)) Fixture().use { fixture ->
            val session = fixture.open()
            val fake = BackpressuredTextSession(windowed)
            fixture.replace(session, fake)
            val unread = session.read(301, "text", 0, 64, "original", "keep")
            try {
                // The real pipe has data but remains open: the large producer cannot finish while
                // this test deliberately leaves its read end undrained.
                fixture.started(unread)
                val bytes = fixture.bytes(session.read(302, "png", 0, 64, "original", "keep"))
                val bitmap = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
                try {
                    assertEquals(2, bitmap.width)
                    assertEquals(android.graphics.Color.BLUE, bitmap.getPixel(0, 0))
                } finally { bitmap.recycle() }
                assertEquals("The text stream must retain its session", 0, fake.closes.get())
                fixture.started(unread)
                session.cancel(301)
                assertThrows(IOException::class.java) { fixture.bytes(unread) }
                fixture.idle()
                assertTrue("The independent rendered bitmap is released", fake.images.all { it.isRecycled })
                assertEquals("Cancelling output must keep the session usable", 0, fake.closes.get())
                fixture.bytes(session.read(301, "png", 0, 64, "original", "keep"))
                fixture.idle()
                session.close()
                fixture.drainClosers()
                assertEquals("Session close must retire the released stream lease", 1, fake.closes.get())
            } finally { session.cancel(301); unread.close(); session.close() }
        }
    }

    @Test fun serviceDestructionBeforeCallbackRegistrationDoesNotLinkOrLeakInput() {
        app.smallthingz.alldoc.sources.OwnedHeadlessGuard.admitIfRequested(
            app.smallthingz.alldoc.sources.OwnedHeadlessGuard.SERVICE_LIFECYCLE)
        Fixture().use { fixture ->
            val resolving = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val resolutions = AtomicInteger()
            val resumed = AtomicBoolean()
            val links = AtomicInteger()
            val registrations = ConcurrentLinkedQueue<IBinder.DeathRecipient>()
            val binder = object : Binder() {
                override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
                    links.incrementAndGet()
                    registrations.add(recipient)
                }
                override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int) = registrations.remove(recipient)
            }
            val callback = object : IAllDocCallback.Stub() {
                override fun asBinder(): IBinder {
                    if (resolutions.incrementAndGet() == 1) {
                        resolving.countDown()
                        check(resume.await(5, TimeUnit.SECONDS)) { "Callback resolution was not released" }
                        resumed.set(true)
                    }
                    return binder
                }
                override fun onState(value: Bundle) { error("A destroyed service published document state") }
            }
            val failure = AtomicReference<Throwable>()
            val result = AtomicReference<IAllDocSession>()
            val opener = Thread({
                try { result.set(fixture.open(callback)) } catch (error: Throwable) { failure.set(error) }
            }, "alldoc-link-race").apply { isDaemon = true; start() }
            try {
                assertTrue("Open did not reach callback resolution", resolving.await(5, TimeUnit.SECONDS))
                assertEquals("Open must already own its session", 1, fixture.currentSessions().size)
                InstrumentationRegistry.getInstrumentation().runOnMainSync { fixture.destroy() }
                assertTrue("Destruction did not stop new work", fixture.workers.isShutdown)
            } finally {
                resume.countDown()
                opener.join(5_000)
            }
            assertFalse("Open did not finish after destruction", opener.isAlive)
            assertTrue("Open never resumed the paused callback resolution", resumed.get())
            assertNull("A destroyed service returned a session", result.get())
            assertNotNull("Open must reject its closed owner", failure.get())
            assertEquals("A closed session registered a late death callback", 0, links.get())
            assertTrue("Death registration survived session closure", registrations.isEmpty())
            assertFalse("Rejected open must close its source descriptor", checkNotNull(fixture.input).valid())
            val closers = field(fixture.instance, "closers") as ThreadPoolExecutor
            assertTrue("Destroyed session cleanup did not finish", closers.awaitTermination(5, TimeUnit.SECONDS))
            assertTrue("Destroyed session kept admission", fixture.currentSessions().isEmpty())
        }
    }

    @Test fun openingAndAdmissionMemoryFailuresReleaseOwnershipAndAllowRetry() {
        for (admission in listOf(false, true)) Fixture().use { fixture ->
            if (admission) {
                val original = fixture.workers.threadFactory
                fixture.workers.threadFactory = ThreadFactory { throw OutOfMemoryError("Synthetic admission failure") }
                try {
                    try { fixture.open(); fail("Admission must fail") } catch (error: IllegalStateException) {
                        assertTrue(error.message.orEmpty().contains("memory"))
                    }
                } finally { fixture.workers.threadFactory = original }
                fixture.drainClosers()
                assertTrue(fixture.currentSessions().isEmpty())
                val timer = field(fixture.instance, "timer") as java.util.concurrent.ScheduledThreadPoolExecutor
                assertTrue("Admission timeout must be removed", timer.queue.isEmpty())
            } else {
                val installed = AtomicReference<DocumentSession>()
                val failed = fixture.open(expected = "error") { state ->
                    if (state.getString("state") == "ready") {
                        installed.set(field(fixture.currentSessions().single(), "document") as DocumentSession)
                        throw OutOfMemoryError("Synthetic publication failure")
                    }
                }
                assertNull(field(failed, "document"))
                assertTrue(failed.status().getString("error").orEmpty().contains("memory"))
                try { checkNotNull(installed.get()).text(CancellationSignal()); fail("Installed source must be closed") }
                catch (_: IllegalStateException) { }
                failed.close()
                fixture.drainClosers()
            }
            assertFalse("Failed open must close its input", checkNotNull(fixture.input).valid())
            val recovered = fixture.open()
            assertEquals("Small document", fixture.read(recovered, "text").toString(Charsets.UTF_8))
            recovered.close()
        }
    }

    @Test fun exportMemoryFailuresClosePipesRetireIdsAndKeepOtherSessionsUsable() = Fixture().use { fixture ->
        val session = fixture.open()
        val sibling = fixture.open()
        val fake = FailingSession()
        val lock = field(session, "access") as ReentrantLock
        lock.withLock {
            val source = field(session, "document") as DocumentSession
            session.javaClass.getDeclaredField("document").apply { isAccessible = true }.set(session, fake)
            source.close()
        }
        for (format in listOf("text", "json", "png")) {
            fake.failure.set(format)
            try { fixture.read(session, format); fail("Memory failure must end the reliable pipe with an error") }
            catch (error: IOException) { assertTrue(error.message.orEmpty().contains("memory")) }
            val bytes = fixture.read(session, format) // Reuse the same request ID immediately after error EOF.
            if (format == "png") {
                val image = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
                try { assertEquals(2, image.width) } finally { image.recycle() }
            } else assertEquals(if (format == "text") "Recovered" else "{}", bytes.toString(Charsets.UTF_8))
            assertEquals("Small document", fixture.read(sibling, "text").toString(Charsets.UTF_8))
        }
        assertTrue(fake.images.all { it.isRecycled })
        session.close() // Fake close throws OOM too; the cleanup executor must still retire admission.
        fixture.drainClosers()
        assertEquals(1, fake.closes)
        assertFalse(fixture.currentSessions().contains(session))
        val recovered = fixture.open()
        assertEquals("Small document", fixture.read(recovered, "text").toString(Charsets.UTF_8))
        recovered.close()
        sibling.close()
    }

    @Suppress("DEPRECATION")
    @Test fun previewMetadataKeepsOriginalSheetIdsAndNeverResolvesPrintPages() {
        val fake = GridSession()
        val preview = documentState(fake, true, CancellationSignal())
        assertEquals("worksheet", preview.getString("view"))
        assertFalse(preview.getBoolean("paginationKnown")); assertFalse(preview.containsKey("pageCount"))
        assertEquals(3, preview.getInt("activeSheet"))
        val sheets = checkNotNull(preview.getParcelableArrayList<Bundle>("sheets"))
        assertEquals(listOf(1, 3), sheets.map { it.getInt("index") })
        assertEquals(1_048_576, sheets.last().getInt("rowCount"))
        assertEquals(0, fake.prints)
        val pages = documentState(fake, false, CancellationSignal())
        assertEquals("page", pages.getString("view")); assertTrue(pages.getBoolean("paginationKnown"))
        assertEquals(7, pages.getInt("pageCount")); assertEquals(1, fake.prints)
        for (state in listOf(preview, pages)) {
            assertEquals("VISUAL_BEST_EFFORT", state.getString("fidelity"))
            assertEquals(listOf("Visual fixture warning"), state.getStringArrayList("warnings"))
            assertEquals("TEXT_STRUCTURE", state.getString("textFidelity"))
            assertEquals(fake.textWarnings, state.getStringArrayList("textWarnings"))
        }
        assertEquals("Metadata must not extract text or JSON", 0, fake.extractions)
        fake.textFidelity = "x".repeat(79) + "😀"
        fake.textWarnings = (0..17).map { "x".repeat(255) + "😀" + it }
        val bounded = documentState(fake, true, CancellationSignal())
        assertEquals("x".repeat(79), bounded.getString("textFidelity"))
        assertEquals(List(16) { "x".repeat(255) }, bounded.getStringArrayList("textWarnings"))
        fake.sheets = (0..1023).map { fake.sheets.last().copy(index = it, name = "😀".repeat(200)) }
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(documentState(fake, true, CancellationSignal()))
            assertTrue("Worksheet metadata must fit comfortably below Binder's transaction limit", parcel.dataSize() < 512 * 1024)
        } finally { parcel.recycle() }
        assertEquals("Bounded metadata must not extract text or JSON", 0, fake.extractions)
        val cancelled = CancellationSignal().apply { cancel() }
        assertThrows(android.os.OperationCanceledException::class.java) { documentState(fake, true, cancelled) }
    }

    @Test fun worksheetOutputPreservesDoublePoseThemeAndRequestOwnership() = Fixture().use { fixture ->
        val session = fixture.open()
        val fake = GridSession()
        val lock = field(session, "access") as ReentrantLock
        lock.withLock {
            val previous = field(session, "document") as DocumentSession
            session.javaClass.getDeclaredField("document").apply { isAccessible = true }.set(session, fake)
            previous.close()
        }
        val pose = SheetViewport(3, 29_000_000.03125, 29_000_000.0625, 32.0, 64, 64)
        assertThrows(IllegalArgumentException::class.java) {
            session.readSheet(17, pose.sheet, pose.x, pose.y, 33.0, 64, 64, "adaptive", "auto").close()
        }
        assertNull(fake.viewport)
        fun render(treatment: String = "auto") = fixture.bytes(session.readSheet(17, pose.sheet, pose.x, pose.y, pose.scale,
            pose.width, pose.height, "adaptive", treatment))
        fake.fail = true
        assertThrows(IOException::class.java) { render() }
        val bytes = render()
        val image = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        try { assertEquals(64, image.width); assertEquals(64, image.height) } finally { image.recycle() }
        assertEquals(pose, fake.viewport)
        assertEquals(ImageTreatment.AUTO, fake.settings?.imageTreatment)
        for ((wire, expected) in listOf("auto" to ImageTreatment.AUTO, "keep" to ImageTreatment.KEEP, "all" to ImageTreatment.RECOLOR)) {
            assertTrue(render(wire).isNotEmpty())
            assertEquals(expected, fake.settings?.imageTreatment)
        }
        assertEquals(0, fake.prints); assertTrue(fake.images.all { it.isRecycled })
        assertEquals("Grid values", fixture.read(session, "text").toString(Charsets.UTF_8))
        session.close()
    }

    @Test fun renderedWarningsCommitBeforeEofAndOnlyPublishNewVisualMetadata() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.SERVICE_WARNING_EOF)
        Fixture().use { fixture ->
            val updates = ConcurrentLinkedQueue<Bundle>()
            val session = fixture.open(observe = { updates.add(Bundle(it)) })
            val initial = session.status()
            val fake = WarningSession()
            fixture.replace(session, fake)
            assertTrue(fixture.bytes(session.read(81, "png", 1, 64, "original", "keep")).isNotEmpty())
            // No callback wait: EOF itself must make status authoritative.
            assertEquals((initial.getStringArrayList("warnings").orEmpty() + "Render note 1").distinct(), session.status().getStringArrayList("warnings"))
            for (key in initial.keySet().filter { it != "warnings" })
                @Suppress("DEPRECATION") assertEquals(key, initial.get(key), session.status().get(key))
            fixture.idle()
            assertEquals(2, updates.size)
            fixture.bytes(session.read(81, "png", 1, 64, "original", "keep")) // immediate ID reuse and duplicate note
            fixture.read(session, "text"); fixture.read(session, "json")
            fixture.idle()
            assertEquals(2, updates.size)
            assertEquals(0, fake.prints)
            assertTrue(fake.images.all { it.isRecycled })
        }
    }

    @Test fun warningCallbacksCoalesceWithoutBlockingAnotherOutputOrReorderingState() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.SERVICE_WARNING_CALLBACKS)
        Fixture().use { fixture ->
            val entered = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val updates = ConcurrentLinkedQueue<List<String>>()
            val active = AtomicInteger()
            val overlap = AtomicBoolean()
            val session = fixture.open(observe = { value ->
                if (active.incrementAndGet() != 1) overlap.set(true)
                try {
                    val warnings = value.getStringArrayList("warnings").orEmpty().toList()
                    updates.add(warnings)
                    if ("Render note 1" in warnings && "Render note 2" !in warnings) {
                        entered.countDown()
                        check(resume.await(5, TimeUnit.SECONDS)) { "Callback was not resumed" }
                    }
                } finally { active.decrementAndGet() }
            })
            val initial = session.status().getStringArrayList("warnings").orEmpty().toList()
            fixture.replace(session, WarningSession())
            try {
                fixture.bytes(session.read(82, "png", 1, 64, "original", "keep"))
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                // The first callback is still running. Neither the pipe nor status waits on it.
                fixture.bytes(session.read(83, "png", 2, 64, "original", "keep"))
                assertEquals((initial + listOf("Render note 1", "Render note 2")).distinct(), session.status().getStringArrayList("warnings"))
            } finally { resume.countDown() }
            fixture.idle()
            assertFalse(overlap.get())
            assertEquals(listOf(initial, (initial + "Render note 1").distinct(), (initial + listOf("Render note 1", "Render note 2")).distinct()), updates.toList())
        }
    }

    @Test fun outOfOrderPngCompletionUnionsWarningsAndRetainsTheNewestState() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.SERVICE_WARNING_ORDER)
        Fixture().use { fixture ->
            val updates = ConcurrentLinkedQueue<Bundle>()
            val session = fixture.open(observe = { updates.add(Bundle(it)) })
            val initial = session.status().getStringArrayList("warnings").orEmpty().toList()
            val fake = WarningSession().apply { largePage = 1 }
            fixture.replace(session, fake)
            val earlier = session.read(84, "png", 1, 64, "original", "keep")
            try {
                fixture.started(earlier)
                assertEquals(initial, session.status().getStringArrayList("warnings").orEmpty())
                fixture.bytes(session.read(85, "png", 2, 64, "original", "keep"))
                assertEquals((initial + listOf("Render note 1", "Render note 2")).distinct(), session.status().getStringArrayList("warnings"))
                // Drain the older producer only after the newer producer has completed.
                assertTrue(ParcelFileDescriptor.AutoCloseInputStream(earlier).use { it.readBytes() }.isNotEmpty())
                assertEquals((initial + listOf("Render note 1", "Render note 2")).distinct(), session.status().getStringArrayList("warnings"))
                fixture.idle()
                assertEquals(2, updates.size)
                assertTrue(fake.images.all { it.isRecycled })
            } finally { earlier.close() }
        }
    }

    @Test fun completedProducerEofAndWarningsDoNotWaitForAnotherRender() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.SERVICE_WARNING_RENDER_WAIT)
        Fixture().use { fixture ->
            val session = fixture.open()
            val initial = session.status().getStringArrayList("warnings").orEmpty().toList()
            val fake = WarningSession().apply { largePage = 1; blockedPage = 2 }
            fixture.replace(session, fake)
            session.read(90, "png", 1, 64, "original", "keep").use { first ->
                fixture.started(first)
                session.read(91, "png", 2, 64, "original", "keep").use { second ->
                    val finished = CountDownLatch(1)
                    val failure = AtomicReference<Throwable?>()
                    val reader = Thread {
                        try {
                            assertTrue(ParcelFileDescriptor.AutoCloseInputStream(first).use { it.readBytes() }.isNotEmpty())
                        } catch (error: Throwable) { failure.set(error) }
                        finally { finished.countDown() }
                    }
                    try {
                        assertTrue("Second render did not acquire access", fake.renderEntered.await(5, TimeUnit.SECONDS))
                        reader.start()
                        assertTrue("First PNG EOF waited for an unrelated render", finished.await(5, TimeUnit.SECONDS))
                        assertNull(failure.get())
                        assertEquals("Second render must still be held", 1L, fake.resumeRender.count)
                        assertEquals((initial + "Render note 1").distinct(), session.status().getStringArrayList("warnings"))
                    } finally {
                        fake.resumeRender.countDown()
                        first.close()
                        reader.join(5_000)
                    }
                    assertFalse("PNG reader did not retire", reader.isAlive)
                    fixture.bytes(second)
                }
            }
            fixture.idle()
            assertEquals((initial + listOf("Render note 1", "Render note 2")).distinct(), session.status().getStringArrayList("warnings"))
            assertTrue(fake.images.all { it.isRecycled })
        }
    }

    @Test fun failedOrCancelledPngDoesNotPublishUntilASuccessfulProducerCompletes() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.SERVICE_WARNING_FAILURE)
        for (cancel in listOf(false, true)) Fixture().use { fixture ->
            val updates = ConcurrentLinkedQueue<Bundle>()
            val session = fixture.open(observe = { updates.add(Bundle(it)) })
            val initial = session.status().getStringArrayList("warnings").orEmpty().toList()
            val fake = WarningSession().apply { largePage = 1 }
            fixture.replace(session, fake)
            val failed = session.read(86, "png", 1, 64, "original", "keep")
            try {
                fixture.started(failed)
                if (cancel) {
                    session.cancel(86)
                    assertThrows(IOException::class.java) { fixture.bytes(failed) }
                } else failed.close() // broken producer pipe after successful rendering
                fixture.idle()
                assertEquals(initial, session.status().getStringArrayList("warnings").orEmpty())
                assertEquals(1, updates.size)
                assertTrue(fake.images.all { it.isRecycled })
                fake.largePage = -1
                fixture.bytes(session.read(86, "png", 1, 64, "original", "keep"))
                assertEquals((initial + "Render note 1").distinct(), session.status().getStringArrayList("warnings"))
                fixture.idle()
                assertEquals(2, updates.size)
            } finally { failed.close() }
        }
    }

    @Test fun closedOrReplacedSessionCannotPublishAnEarlierProducerWarning() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.SERVICE_WARNING_SESSION)
        for (close in listOf(false, true)) Fixture().use { fixture ->
            val updates = ConcurrentLinkedQueue<Bundle>()
            val session = fixture.open(observe = { updates.add(Bundle(it)) })
            val initial = session.status().getStringArrayList("warnings").orEmpty().toList()
            val fake = WarningSession().apply { largePage = 1 }
            fixture.replace(session, fake)
            val earlier = session.read(87, "png", 1, 64, "original", "keep")
            try {
                fixture.started(earlier)
                if (close) {
                    session.close()
                    assertThrows(IOException::class.java) { fixture.bytes(earlier) }
                    assertEquals("closed", session.status().getString("state"))
                } else {
                    fixture.replace(session, WarningSession())
                    ParcelFileDescriptor.AutoCloseInputStream(earlier).use { it.readBytes() }
                    assertEquals(initial, session.status().getStringArrayList("warnings").orEmpty())
                }
                fixture.idle()
                assertEquals(1, updates.size)
                assertTrue(fake.images.all { it.isRecycled })
            } finally { earlier.close() }
        }
    }

    @Test fun renderedWarningMetadataRetainsExistingBoundsAndScalarSafety() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.SERVICE_WARNING_BOUNDS)
        Fixture().use { fixture ->
            val session = fixture.open()
            val fake = WarningSession().apply {
                info = info.copy(warnings = (0..20).map { "$it:" + "x".repeat(252) + "😀" })
            }
            fixture.replace(session, fake)
            fixture.bytes(session.read(88, "png", 1, 64, "original", "keep"))
            val warnings = checkNotNull(session.status().getStringArrayList("warnings"))
            assertEquals(16, warnings.size)
            assertTrue(warnings.all { it.length <= 256 && !it.last().isHighSurrogate() })
            assertEquals(0, fake.prints)
        }
    }

    @Test fun repeatedAndTruncatedWarningsDoNotHideLaterUniqueRenderNotes() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.SERVICE_WARNING_DUPLICATES)
        Fixture().use { fixture ->
            val session = fixture.open()
            val initial = session.status().getStringArrayList("warnings").orEmpty().toList()
            val bounded = "x".repeat(256)
            val fake = WarningSession().apply {
                info = info.copy(warnings = List(40) { "Repeated" } + listOf(bounded + "A", bounded + "B", "Late unique"))
            }
            fixture.replace(session, fake)
            fixture.bytes(session.read(89, "png", 1, 64, "original", "keep"))
            assertEquals((initial + listOf("Repeated", bounded, "Late unique", "Render note 1")).distinct(),
                session.status().getStringArrayList("warnings"))
            assertEquals(0, fake.prints)
        }
    }

    private class RegionSession : DocumentSession {
        override val supportsPageRegions = true
        override var info = DocumentInfo("Region fixture", "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "PPTX", 2, false, "VISUAL_BEST_EFFORT")
        var region: PageRegion? = null
        var settings: ThemeSettings? = null
        var block = false
        var noise = false
        var wrongSize = false
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val images = ArrayList<Bitmap>()
        override fun text(signal: CancellationSignal) = "Region fixture"
        override fun json(signal: CancellationSignal) = "{}"
        override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
            error("A region request must not enlarge a full-page bitmap")
        override fun renderRegion(index: Int, region: PageRegion, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
            require(index in 0..1)
            signal.throwIfCanceled()
            if (block) { entered.countDown(); check(resume.await(5, TimeUnit.SECONDS)); signal.throwIfCanceled() }
            this.region = region; this.settings = settings
            info = info.copy(warnings = listOf("Region note $index"))
            val width = region.width + if (wrongSize) 1 else 0
            return Bitmap.createBitmap(width, region.height, Bitmap.Config.ARGB_8888).also { image ->
                var seed = 123456789
                val pixels = IntArray(width * region.height) { at ->
                    if (noise) {
                        seed = seed xor (seed shl 13); seed = seed xor (seed ushr 17); seed = seed xor (seed shl 5)
                        seed or 0xff000000.toInt()
                    } else if (at / width < region.height / 2) android.graphics.Color.RED else android.graphics.Color.BLUE
                }
                image.setPixels(pixels, 0, width, 0, 0, width, region.height)
                images += image
            }
        }
        override fun close() = Unit
    }

    private class WarningSession : DocumentSession {
        override var info = DocumentInfo("Warnings", "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "PPTX", 3, false, "VISUAL_BEST_EFFORT")
        var largePage = -1
        var blockedPage = -1
        val renderEntered = CountDownLatch(1)
        val resumeRender = CountDownLatch(1)
        var prints = 0
        val images = ArrayList<Bitmap>()
        override fun printInfo(signal: CancellationSignal): DocumentInfo { prints++; return info }
        override fun text(signal: CancellationSignal) = "Warnings"
        override fun json(signal: CancellationSignal) = "{}"
        override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
            signal.throwIfCanceled()
            if (index == blockedPage) {
                renderEntered.countDown()
                check(resumeRender.await(15, TimeUnit.SECONDS)) { "Blocked render was not resumed" }
                signal.throwIfCanceled()
            }
            info = info.copy(warnings = info.warnings + "Render note $index")
            val side = if (index == largePage) 1024 else 2
            return Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888).also { image ->
                if (side > 2) {
                    // An authored deterministic noise raster exceeds pipe capacity and exposes partial-write failure.
                    var noise = 123456789
                    val pixels = IntArray(side * side) {
                        noise = noise xor (noise shl 13); noise = noise xor (noise ushr 17); noise = noise xor (noise shl 5)
                        noise or 0xff000000.toInt()
                    }
                    image.setPixels(pixels, 0, side, 0, 0, side, side)
                }
                images.add(image)
            }
        }
        override fun close() = Unit
    }

    private class GridSession : DocumentSession {
        override val info = DocumentInfo("Grid", "application/vnd.oasis.opendocument.spreadsheet", "ODS", 0, true, "VISUAL_BEST_EFFORT",
            warnings = listOf("Visual fixture warning"), supportsSheets = true)
        var textFidelity = "TEXT_STRUCTURE"
        var textWarnings = listOf("Semantic fixture warning")
        override val textInfo get() = info.copy(fidelity = textFidelity, warnings = textWarnings)
        var extractions = 0
        var sheets = listOf(1, 3).map { SheetInfo(it, "Sheet $it", 1_048_576, 16_384, 12000, 52, 1_966_080.0, 29_360_128.0) }
        var prints = 0
        var viewport: SheetViewport? = null
        var settings: ThemeSettings? = null
        var fail = false
        val images = ArrayList<Bitmap>()
        override fun workbook(signal: CancellationSignal) = WorkbookInfo(sheets, 3)
        override fun printInfo(signal: CancellationSignal): DocumentInfo { prints++; return info.copy(pageCount = 7) }
        override fun text(signal: CancellationSignal): String { extractions++; return "Grid values" }
        override fun json(signal: CancellationSignal): String { extractions++; return """{"sections":[]}""" }
        override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
            error("Worksheet output must not render a print page")
        override fun renderSheet(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
            if (fail) { fail = false; throw OutOfMemoryError("Synthetic worksheet allocation failure") }
            this.viewport = viewport; this.settings = settings
            return Bitmap.createBitmap(viewport.width, viewport.height, Bitmap.Config.ARGB_8888).also { images += it }
        }
        override fun close() = Unit
    }

    /** Four MiB cannot fit in an ordinary Android reliable pipe, and remains below API output limits. */
    private class BackpressuredTextSession(windowed: Boolean) : DocumentSession {
        override val info = DocumentInfo("Backpressure", "text/plain", "TEXT", 1, true, "COMPLETE_TEXT",
            windowedText = windowed)
        val closes = AtomicInteger()
        val images = ConcurrentLinkedQueue<Bitmap>()
        override fun text(signal: CancellationSignal): String {
            check(!info.windowedText) { "A whole-file stream must not materialize text" }
            signal.throwIfCanceled()
            return "x".repeat(4 * 1024 * 1024)
        }
        override fun json(signal: CancellationSignal): String = error("This fixture requests text")
        override fun writeText(writer: java.io.Writer, signal: CancellationSignal) {
            check(info.windowedText) { "Regular extraction must retain its unlocked delivery path" }
            val block = CharArray(8192) { 'x' }
            repeat(512) { signal.throwIfCanceled(); writer.write(block) }
            signal.throwIfCanceled()
        }
        override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
            signal.throwIfCanceled()
            assertEquals(0, closes.get())
            return Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).also {
                it.eraseColor(android.graphics.Color.BLUE)
                images.add(it)
            }
        }
        override fun close() { closes.incrementAndGet() }
    }

    private class FailingSession : DocumentSession {
        override val info = DocumentInfo("Memory fixture", "text/markdown", "text", 1, true, "TEXT")
        val failure = AtomicReference<String?>()
        val images = ArrayList<Bitmap>()
        var closes = 0
        private fun check(format: String) { if (failure.getAndSet(null) == format) throw OutOfMemoryError("Synthetic $format failure") }
        override fun text(signal: CancellationSignal): String { check("text"); return "Recovered" }
        override fun json(signal: CancellationSignal): String { check("json"); return "{}" }
        override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
            check("png")
            return Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).also { images.add(it) }
        }
        override fun close() { closes++; throw OutOfMemoryError("Synthetic close failure") }
    }

    private class Fixture : Closeable {
        private val context = InstrumentationRegistry.getInstrumentation().targetContext
        val instance = DocumentService().also {
            ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
                .apply { isAccessible = true }.invoke(it, context)
        }
        private val service = IAllDocService.Stub.asInterface(instance.onBind(Intent()))
        val workers = field(instance, "workers") as ThreadPoolExecutor
        private val closers = field(instance, "closers") as ThreadPoolExecutor
        private val errors = ConcurrentLinkedQueue<Throwable>()
        private val destroyed = AtomicBoolean()
        private val source = File.createTempFile("service-memory-", ".md", context.cacheDir).apply { writeText("Small document") }
        var input: FileDescriptor? = null
            private set
        init {
            for (pool in listOf(workers, closers)) {
                val original = pool.threadFactory
                pool.threadFactory = ThreadFactory { work -> original.newThread(work).apply {
                    uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> errors.add(error) }
                } }
            }
        }
        fun currentSessions(): List<Any> {
            val sessions = field(instance, "sessions") as Set<*>
            return synchronized(sessions) { sessions.filterNotNull() }
        }
        fun open(expected: String = "ready", observe: (Bundle) -> Unit = {}): IAllDocSession {
            val settled = CountDownLatch(1)
            val status = AtomicReference<Bundle>()
            val callback = object : IAllDocCallback.Stub() {
                override fun onState(value: Bundle) { observe(value); status.set(value); settled.countDown() }
            }
            val session = open(callback)
            assertTrue("Open did not settle: $errors", settled.await(10, TimeUnit.SECONDS))
            assertEquals(status.get().getString("error"), expected, status.get().getString("state"))
            return session
        }
        fun open(callback: IAllDocCallback): IAllDocSession {
            val descriptor = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)
            input = descriptor.fileDescriptor
            return service.open(descriptor, "fixture.md", "text/markdown", "", callback)
        }
        fun destroy() { if (destroyed.compareAndSet(false, true)) instance.onDestroy() }
        fun read(session: IAllDocSession, format: String): ByteArray {
            return bytes(session.read(17, format, 0, 64, "original", "keep"))
        }
        fun bytes(descriptor: ParcelFileDescriptor): ByteArray {
            try {
                // Fixtures fit in the pipe: wait for writer closure so a broken worker cannot hang the test.
                val poll = StructPollfd().apply { fd = descriptor.fileDescriptor; events = 0 }
                val deadline = SystemClock.elapsedRealtime() + 5_000
                while (true) {
                    Os.poll(arrayOf(poll), 100)
                    if (poll.revents.toInt() and OsConstants.POLLHUP != 0) break
                    check(SystemClock.elapsedRealtime() < deadline) { "Output writer did not close: $errors" }
                }
                return ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() }
            } finally { descriptor.close() }
        }
        fun replace(session: IAllDocSession, replacement: DocumentSession) {
            (field(session, "access") as ReentrantLock).withLock {
                val previous = field(session, "document") as DocumentSession
                session.javaClass.getDeclaredField("document").apply { isAccessible = true }.set(session, replacement)
                previous.close()
            }
        }
        fun replacePageRegion(session: IAllDocSession, replacement: DocumentSession) {
            // This fixture installs matching ready metadata; existing replacement tests keep their original state.
            replace(session, replacement)
            (field(session, "access") as ReentrantLock).withLock {
                val ready = documentState(replacement, false, CancellationSignal())
                synchronized(checkNotNull(field(session, "stateLock"))) {
                    session.javaClass.getDeclaredField("state").apply { isAccessible = true }.set(session, ready)
                }
            }
        }
        fun started(descriptor: ParcelFileDescriptor) {
            val poll = StructPollfd().apply { fd = descriptor.fileDescriptor; events = OsConstants.POLLIN.toShort() }
            assertTrue("Producer did not start writing", Os.poll(arrayOf(poll), 5_000) > 0)
            assertTrue(poll.revents.toInt() and OsConstants.POLLIN != 0)
            assertEquals("Noise PNG must remain blocked until the reader drains", 0, poll.revents.toInt() and OsConstants.POLLHUP)
        }
        fun idle() {
            val deadline = SystemClock.elapsedRealtime() + 5_000
            while (workers.activeCount != 0 || workers.queue.isNotEmpty()) {
                check(SystemClock.elapsedRealtime() < deadline) { "Output workers did not settle: $errors" }
                Thread.sleep(10)
            }
            assertTrue("Unexpected worker failures: $errors", errors.isEmpty())
        }
        fun drainClosers() {
            val done = CountDownLatch(1)
            closers.execute { done.countDown() }
            assertTrue("Cleanup did not drain", done.await(5, TimeUnit.SECONDS))
        }
        override fun close() {
            try {
                destroy()
                assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS))
                assertTrue(closers.awaitTermination(10, TimeUnit.SECONDS))
                assertTrue("Unexpected worker failures: $errors", errors.isEmpty())
            } finally { source.delete() }
        }
    }

    companion object {
        private fun field(owner: Any, name: String): Any? =
            owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)
    }
}
