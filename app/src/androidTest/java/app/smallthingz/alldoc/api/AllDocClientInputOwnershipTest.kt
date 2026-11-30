package app.smallthingz.alldoc.api

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.IInterface
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import app.smallthingz.alldoc.sources.OwnedHeadlessGuard
import org.junit.Test
import org.junit.runner.RunWith

/** Real Android descriptor/comm-socket ownership through AIDL parcel marshalling; no Activity. */
@RunWith(AndroidJUnit4::class)
class AllDocClientInputOwnershipTest {
    @Test fun providerCloseListenerSourceSurvivesAsynchronousOpen() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.SDK_INPUT_ASYNC)
        ProviderSource().use { source ->
            val context = BindingContext()
            context.connect().use { client ->
                var ready = 0
                client.openForPreview(source.descriptor, "owned.txt", "text/plain") { _, state ->
                    assertEquals("ready", state.getString("state"))
                    ready++
                }.use {
                    assertTrue("SDK closed input before asynchronous service consumption", source.handle.valid())
                    assertEquals(0, source.closes.get())
                    assertEquals(0, ready)
                    context.service.session.complete()
                    assertEquals(TEXT, context.service.session.text)
                    assertEquals(1, ready)
                    assertFalse("Terminal open did not release source", source.handle.valid())
                    source.assertCleanClose()
                }
                assertEquals(1, context.service.session.closes)
            }
            assertEquals(1, context.unbinds)
        }
    }

    @Test fun callbackBeforeOpenReturnsReleasesSourceAndKeepsDocumentOwner() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.SDK_INPUT_INLINE_CALLBACK)
        ProviderSource().use { source ->
            val context = BindingContext().apply { service.completeBeforeReturn = true }
            context.connect().use { client ->
                var callbackOwner: AllDocClient.Document? = null
                val document = client.open(source.descriptor, "owned.txt") { owner, state ->
                    assertEquals("ready", state.getString("state"))
                    assertFalse(source.handle.valid())
                    callbackOwner = owner
                }
                try {
                    assertSame(document, callbackOwner)
                    assertEquals(TEXT, context.service.session.text)
                    source.assertCleanClose()
                } finally { document.close() }
                document.close()
                assertEquals(1, context.service.session.closes)
            }
        }
    }

    @Test fun reliableProducerFailureSurvivesTheInputHandoff() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.SDK_INPUT_PRODUCER_ERROR)
        val pipe = ParcelFileDescriptor.createReliablePipe()
        val handle = pipe[0].fileDescriptor
        val context = BindingContext()
        try {
            context.connect().use { client ->
                var state: Bundle? = null
                client.openForPreview(pipe[0], "owned.txt", "text/plain") { _, value -> state = value }.use {
                    assertTrue(handle.valid())
                    val bytes = TEXT.toByteArray(Charsets.UTF_8)
                    android.system.Os.write(pipe[1].fileDescriptor, bytes, 0, bytes.size)
                    pipe[1].closeWithError(PROVIDER_ERROR)
                    context.service.session.complete()
                    assertEquals("error", state?.getString("state"))
                    assertTrue(state?.getString("error").orEmpty().contains(PROVIDER_ERROR))
                    assertNull("Failed producer must not publish partial text", context.service.session.text)
                    assertFalse(handle.valid())
                }
            }
        } finally { pipe.forEach { it.close() } }
    }

    @Test fun cancelledDocumentReleasesInputEvenWhenRemoteCloseFails() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.SDK_INPUT_CANCEL_CLOSE_ERROR)
        ProviderSource().use { source ->
            val context = BindingContext()
            context.connect().use { client ->
                var states = 0
                val document = client.open(source.descriptor, "owned.txt") { _, _ -> states++ }
                context.service.session.failClose = true
                val error = runCatching { document.close() }.exceptionOrNull()
                assertTrue(error is IllegalStateException)
                assertEquals("Synthetic remote close failure", error?.message)
                assertFalse(source.handle.valid())
                source.assertCleanClose()
                context.service.session.publishReady()
                assertEquals("Cancelled document published a late callback", 0, states)
                document.close()
                assertEquals(1, context.service.session.closes)
            }
        }
    }

    @Test fun stalledRemoteCloseCannotRetainLocalInput() {
        ProviderSource().use { source ->
            val context = BindingContext()
            context.connect().use { client ->
                val entered = CountDownLatch(1)
                val resume = CountDownLatch(1)
                val finished = CountDownLatch(1)
                val failure = AtomicReference<Throwable?>()
                val document = client.open(source.descriptor, "owned.txt") { _, _ -> fail("No state expected") }
                context.service.session.beforeClose = {
                    entered.countDown()
                    check(resume.await(3, TimeUnit.SECONDS)) { "Test did not release stalled close" }
                }
                val thread = Thread {
                    try { document.close() } catch (error: Throwable) { failure.set(error) }
                    finally { finished.countDown() }
                }.apply { start() }
                try {
                    assertTrue("Close did not reach remote session", entered.await(3, TimeUnit.SECONDS))
                    assertFalse("Stalled remote close retained the local source", source.handle.valid())
                } finally {
                    resume.countDown()
                    assertTrue("Owned close did not finish", finished.await(3, TimeUnit.SECONDS))
                    thread.join()
                    document.close()
                }
                assertNull(failure.get())
                source.assertCleanClose()
                assertEquals(1, context.service.session.closes)
            }
        }
    }

    @Test fun closingClientReleasesPendingInputAndSuppressesLateCallback() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.SDK_INPUT_CLIENT_CLOSE)
        ProviderSource().use { source ->
            val context = BindingContext()
            context.connect().use { client ->
                var states = 0
                client.open(source.descriptor, "owned.txt") { _, _ -> states++ }.use {
                    client.close()
                    assertFalse(source.handle.valid())
                    source.assertCleanClose()
                    context.service.session.publishReady()
                    assertEquals(0, states)
                    assertEquals(1, context.unbinds)
                }
            }
        }
    }

    @Test fun disconnectReleasesPendingInputAndSuppressesLateCallback() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.SDK_INPUT_DISCONNECT)
        ProviderSource().use { source ->
            val context = BindingContext()
            var disconnected = 0
            context.connect { disconnected++ }.use { client ->
                var states = 0
                client.open(source.descriptor, "owned.txt") { _, _ -> states++ }.use {
                    context.disconnect()
                    assertEquals(1, disconnected)
                    // Platform callbacks retire local leases on the shared cleanup worker.
                    source.assertCleanClose()
                    assertFalse(source.handle.valid())
                    context.service.session.publishReady()
                    assertEquals(0, states)
                }
            }
        }
    }

    @Test fun failedBindRetiresInputOpenedByEarlyConnectionCallback() {
        for (denied in listOf(false, true)) ProviderSource().use { source ->
            val sourceService = SourceService()
            var unbinds = 0
            var document: AllDocClient.Document? = null
            var owner: AllDocClient? = null
            val denial = SecurityException("Synthetic binding denial after callback")
            val context = object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
                override fun getApplicationContext(): Context = this
                override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
                    val remote = object : IBinder by sourceService.asBinder() {
                        override fun queryLocalInterface(descriptor: String): IInterface? = null
                    }
                    connection.onServiceConnected(COMPONENT, remote)
                    if (denied) throw denial
                    return false
                }
                override fun unbindService(connection: ServiceConnection) { unbinds++ }
            }
            try {
                val failure = runCatching {
                    AllDocClient.connect(context, Executor { it.run() }) { connected ->
                        owner = connected
                        document = connected.open(source.descriptor, "owned.txt") { _, _ -> fail("No late state expected") }
                    }
                }.exceptionOrNull()
                if (denied) assertSame(denial, failure) else assertTrue(failure is IllegalStateException)
                assertNotNull("The fixture must exercise an opening before bind returns", document)
                assertEquals(1, unbinds)
                source.assertCleanClose()
                assertFalse("Failed binding retained its early input lease", source.handle.valid())
                assertThrows(IllegalStateException::class.java) { requireNotNull(owner).capabilities() }
                sourceService.session.publishReady()
            } finally {
                document?.close()
                owner?.close()
            }
            assertEquals(1, unbinds)
            assertEquals(1, sourceService.session.closes)
        }
    }

    @Test fun disconnectBeforeOpenReturnsClosesReturnedSessionAndInput() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.SDK_INPUT_DISCONNECT_RETURN)
        ProviderSource().use { source ->
            val context = BindingContext()
            context.service.beforeReturn = { context.disconnect() }
            context.connect().use { client ->
                var states = 0
                val error = runCatching {
                    client.open(source.descriptor, "owned.txt") { _, _ -> states++ }
                }.exceptionOrNull()
                assertTrue(error is IllegalStateException)
                assertEquals("AllDoc connection changed", error?.message)
                assertFalse(source.handle.valid())
                assertEquals(1, context.service.session.closes)
                source.assertCleanClose()
                context.service.session.publishReady()
                assertEquals(0, states)
            }
        }
    }

    @Test fun rejectedOpenConsumesInputWithoutStartingSession() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.SDK_INPUT_REJECTED)
        ProviderSource().use { source ->
            val context = BindingContext()
            context.connect().use { client ->
                val error = runCatching {
                    client.open(source.descriptor, "owned.txt", checkOpen = {
                        throw IllegalStateException("Synthetic cancelled open")
                    }) { _, _ -> fail("Rejected open published a callback") }
                }.exceptionOrNull()
                assertEquals("Synthetic cancelled open", error?.message)
                assertFalse(source.handle.valid())
                assertEquals(0, context.service.opens)
                source.assertCleanClose()
            }
        }
    }

    private class ProviderSource : Closeable {
        private val context = ApplicationProvider.getApplicationContext<Context>()
        private val file = File.createTempFile("alldoc-input-", ".txt", context.cacheDir).apply { writeText(TEXT) }
        private val thread = HandlerThread("alldoc-input-close").apply { start() }
        private val closed = CountDownLatch(1)
        private val closeError = AtomicReference<IOException?>()
        val closes = AtomicInteger()
        val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY,
            Handler(thread.looper)) { error ->
            closeError.set(error)
            closes.incrementAndGet()
            closed.countDown()
        }
        val handle = descriptor.fileDescriptor
        fun assertCleanClose() {
            assertTrue("Provider did not observe source close", closed.await(3, TimeUnit.SECONDS))
            assertNull("Provider observed a detached/failed descriptor", closeError.get())
            assertEquals(1, closes.get())
        }
        override fun close() {
            try { descriptor.close() } finally {
                try { assertCleanClose() } finally {
                    thread.quitSafely()
                    thread.join(3000)
                    assertFalse("Close-listener thread remained alive", thread.isAlive)
                    assertTrue("Owned input fixture was not removed", file.delete())
                }
            }
        }
    }

    private class BindingContext : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
        val service = SourceService()
        private var connection: ServiceConnection? = null
        var unbinds = 0
        override fun getApplicationContext(): Context = this
        override fun bindService(intent: Intent, conn: ServiceConnection, flags: Int): Boolean {
            assertEquals(COMPONENT, intent.component)
            assertNull(connection)
            connection = conn
            return true
        }
        override fun unbindService(conn: ServiceConnection) {
            assertSame(connection, conn)
            connection = null
            unbinds++
        }
        fun connect(onDisconnected: () -> Unit = {}): AllDocClient {
            var connected = 0
            val client = AllDocClient.connect(this, Executor { it.run() }, onDisconnected) { connected++ }
            // Force the generated AIDL proxy so the PFD is parceled just as across processes.
            val remote = object : IBinder by service.asBinder() {
                override fun queryLocalInterface(descriptor: String): IInterface? = null
            }
            checkNotNull(connection).onServiceConnected(COMPONENT, remote)
            assertEquals(1, connected)
            return client
        }
        fun disconnect() { checkNotNull(connection).onServiceDisconnected(COMPONENT) }
    }

    private class SourceService : IAllDocService.Stub() {
        var opens = 0
        var completeBeforeReturn = false
        var beforeReturn: (() -> Unit)? = null
        lateinit var session: SourceSession
        override fun version() = AllDocClient.VERSION
        override fun capabilities() = Bundle()
        override fun open(input: ParcelFileDescriptor, name: String, mime: String, password: String,
                          callback: IAllDocCallback): IAllDocSession {
            opens++
            session = SourceSession(input, callback)
            if (completeBeforeReturn) session.complete()
            beforeReturn?.invoke()
            return session
        }
        override fun openForPreview(input: ParcelFileDescriptor, name: String, mime: String, password: String,
                                    callback: IAllDocCallback): IAllDocSession = open(input, name, mime, password, callback)
    }

    private class SourceSession(private val input: ParcelFileDescriptor, private val callback: IAllDocCallback) : IAllDocSession.Stub() {
        var text: String? = null
        var closes = 0
        var failClose = false
        var beforeClose: (() -> Unit)? = null
        fun complete() {
            val state = try {
                val read = ParcelFileDescriptor.AutoCloseInputStream(input).use { it.readBytes().toString(Charsets.UTF_8) }
                text = read
                state("ready")
            } catch (error: IOException) { state("error").apply { putString("error", error.message) } }
            callback.onState(state)
        }
        fun publishReady() { callback.onState(state("ready")) }
        override fun status() = state("opening")
        override fun close() {
            closes++
            beforeClose?.invoke()
            input.close()
            if (failClose) throw IllegalStateException("Synthetic remote close failure")
        }
        override fun cancel(requestId: Long) = Unit
        override fun read(requestId: Long, format: String, page: Int, width: Int,
                          theme: String, imageTreatment: String): ParcelFileDescriptor = error("No output expected")
        override fun readSheet(requestId: Long, sheet: Int, x: Double, y: Double, scale: Double,
                               width: Int, height: Int, theme: String, imageTreatment: String): ParcelFileDescriptor = error("No output expected")
        override fun readPageRegion(requestId: Long, page: Int, left: Float, top: Float, right: Float, bottom: Float,
                                   width: Int, height: Int, theme: String, imageTreatment: String): ParcelFileDescriptor = error("No output expected")
    }

    companion object {
        private const val TEXT = "Owned provider document."
        private const val PROVIDER_ERROR = "Synthetic provider download failed"
        private val COMPONENT = ComponentName(AllDocClient.PACKAGE, AllDocClient.SERVICE)
        private fun state(value: String) = Bundle().apply {
            putInt("version", AllDocClient.VERSION)
            putString("state", value)
        }
    }
}
