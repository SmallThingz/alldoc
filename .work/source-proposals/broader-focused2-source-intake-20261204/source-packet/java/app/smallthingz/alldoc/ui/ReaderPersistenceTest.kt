package app.smallthingz.alldoc.ui

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.fonts.DocumentFontStores
import app.smallthingz.alldoc.sources.DocumentSources
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.DocumentMetadata
import app.smallthingz.alldoc.state.DocumentStore
import app.smallthingz.alldoc.state.LibraryCatalog
import app.smallthingz.alldoc.state.TextPosition
import app.smallthingz.alldoc.state.ViewportState
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

class ReaderPersistenceTest {

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private fun main(action: () -> Unit) = instrumentation.runOnMainSync { action() }

    internal inner class Fixture(
        storeClock: () -> Long = System::currentTimeMillis,
        private val pdfPaperGrainQualified: Boolean = app.smallthingz.alldoc.BuildConfig.PDF_PAPER_GRAIN_QUALIFIED,
        storeContext: (ScopedContext) -> Context = { it },
    ) : Closeable {
        val context = ScopedContext(instrumentation.targetContext)
        val store = DocumentStore(storeContext(context), clock = storeClock)
        val sources = DocumentSources(context)
        val application = object : Application() { init { attachBaseContext(context) } }
        private var owner: ViewModelStore? = null
        private var current: ReaderModel? = null
        val reader get() = checkNotNull(current)
        fun launch(resume: Boolean = false, width: Int = 720, beforeCreate: () -> Unit = {}, onCreate: (ReaderModel) -> Unit = {}) {
            stop()
            beforeCreate()
            main {
                current = ReaderModel(application, store, sources, pdfPaperGrainQualified)
                reader.setRenderWidth(width)
                owner = ViewModelStore().also { it.put("reader", reader) }
                onCreate(reader)
                if (resume) reader.restoreLastDocument()
            }
        }
        fun act(action: (ReaderModel) -> Unit) = main { action(reader) }
        fun await(allowError: Boolean = false, ready: (ReaderModel) -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 20_000
            while (SystemClock.uptimeMillis() < deadline) {
                var complete = false
                act { if (!allowError) assertNull(it.error); complete = ready(it) }
                if (complete) return
                SystemClock.sleep(25)
            }
            fail("Persisted reader state did not settle")
        }
        fun stateBarrier() {
            val field = ReaderModel::class.java.getDeclaredField("StateWorker").apply { isAccessible = true }
            (field.get(null) as ExecutorService).submit {}.get(15, TimeUnit.SECONDS)
        }
        fun activeHash(): String? {
            stateBarrier()
            return context.getSharedPreferences("reader", 0).getString("activeDocument", null)
        }
        fun retained(text: String, original: File? = null, publishState: Boolean = true): Pair<String, Uri> {
            sources.status(store.copySettings())
            val bytes = text.toByteArray()
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
            val token = UUID.randomUUID().toString()
            val directory = File(context.filesDir, "imports").apply { mkdirs() }
            val file = File(directory, "Retained-$token.fb2").apply { writeBytes(bytes) }
            val uri = Uri.fromFile(file)
            SQLiteDatabase.openDatabase(context.getDatabasePath("imports.sqlite").path, null, SQLiteDatabase.OPEN_READWRITE).use { database ->
                database.execSQL("INSERT INTO copies(hash,name,mime,bytes,uri,target,token,pending,owner,touched) VALUES(?,?,?,?,?,?,?,?,?,?)",
                    arrayOf<Any?>(hash, "Retained.fb2", "application/x-fictionbook+xml", bytes.size, uri.toString(), "private", token, 0,
                        android.os.Process.myPid(), System.currentTimeMillis()))
            }
            if (publishState) store.open(hash, DocumentMetadata("Retained.fb2", "application/x-fictionbook+xml", bytes.size.toLong(),
                original?.let { Uri.fromFile(it).toString() }, uri.toString()))
            return hash to uri
        }
        private fun stop() {
            var job: Job? = null
            main {
                job = current?.viewModelScope?.coroutineContext?.get(Job)
                owner?.clear()
                owner = null
                current = null
            }
            runBlocking { withTimeout(15_000) { job?.join() } }
            // State snapshots and native closes deliberately outlive the cancelled UI scope.
            for (name in listOf("StateWorker", "CloseWorker")) {
                val field = ReaderModel::class.java.getDeclaredField(name).apply { isAccessible = true }
                (field.get(null) as ExecutorService).submit {}.get(15, TimeUnit.SECONDS)
            }
        }
        override fun close() {
            stop()
            store.close()
            sources.close()
            context.clear()
        }
    }

    internal class ScopedContext(base: Context) : ContextWrapper(base) {
        val root = File(base.cacheDir, "reader-state-" + UUID.randomUUID()).apply { mkdirs() }
        override fun getApplicationContext(): Context = this
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, handler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).path, factory, handler)
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no-backup").apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int) =
            super.getSharedPreferences(root.name + "-" + name, mode)
        fun clear() {
            super.deleteSharedPreferences(root.name + "-reader")
            super.deleteSharedPreferences(root.name + "-app-appearance")
            root.deleteRecursively()
        }
    }
}
