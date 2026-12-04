package app.smallthingz.alldoc.ui

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import app.smallthingz.alldoc.MainActivity
import app.smallthingz.alldoc.sources.DocumentSources
import app.smallthingz.alldoc.sources.LibraryAccess
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.DocumentStore
import java.security.MessageDigest
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.TimeUnit
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/** One method's real MainActivity instances share private persistence across launches/recreation. */
class ReaderActivityPersistenceRule : TestRule {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    @Volatile private var scope: Scope? = null
    val context: Context get() = checkNotNull(scope).context

    fun run(intent: Intent, block: (ActivityScenario<MainActivity>) -> Unit) {
        check(Looper.myLooper() != Looper.getMainLooper())
        require(intent.component?.className == MainActivity::class.java.name &&
            intent.component?.packageName == instrumentation.targetContext.packageName)
        val owned = scope ?: Scope().also { scope = it }
        val marked = Intent(intent).putExtra(EXTRA_SCOPE, owned.token)
        ReaderActivityDisplayScope.run(marked) { scenario ->
            scenario.onActivity { activity -> owned.assertInstalled(activity) }
            var failure: Throwable? = null
            try { block(scenario) }
            catch (caught: Throwable) { failure = caught; throw caught }
            finally {
                try {
                    scenario.onActivity { activity ->
                        owned.assertInstalled(activity)
                        ViewModelProvider(activity)[ReaderModel::class.java].documentHash?.let(owned.hashes::add)
                    }
                } catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup }
            }
        }
    }

    /** Explicit ordinary-display case; never entered as recovery from a rejected display scope. */
    @android.annotation.SuppressLint("NewApi") // checkAdmission requires API30+ before Intent.identifier.
    fun runOrdinaryFullscreen(block: (ActivityScenario<MainActivity>) -> Unit) = runOrdinary(false, block)

    /** Real Home with no document history: assert absence rather than relaxing document tests. */
    internal fun runOrdinaryHome(block: (ActivityScenario<MainActivity>) -> Unit) = runOrdinary(true, block)

    @android.annotation.SuppressLint("NewApi")
    private fun runOrdinary(homeOnly: Boolean, block: (ActivityScenario<MainActivity>) -> Unit) {
        check(Looper.myLooper() != Looper.getMainLooper())
        check(scope == null) { "Ordinary fullscreen requires a fresh method-private persistence scope" }
        OrdinaryMainActivityScope.checkAdmission()
        val owned = Scope(ordinary = true, homeOnly = homeOnly).also { scope = it }
        val marked = Intent(instrumentation.targetContext, MainActivity::class.java)
            .setAction(Intent.ACTION_MAIN).putExtra(EXTRA_SCOPE, owned.token)
            .setIdentifier(owned.token)
        OrdinaryMainActivityScope.run(marked) { scenario ->
            scenario.onActivity { owned.assertInstalled(it) }
            var failure: Throwable? = null
            try { block(scenario); owned.ordinaryBodySucceeded = true }
            catch (caught: Throwable) { failure = caught; throw caught }
            finally {
                try { scenario.onActivity { activity ->
                    owned.assertInstalled(activity)
                    ViewModelProvider(activity)[ReaderModel::class.java].documentHash?.let(owned.hashes::add)
                } } catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup }
            }
        }
    }

    override fun apply(base: Statement, description: Description) = object : Statement() {
        override fun evaluate() {
            check(scope == null)
            val callback = ActivityLifecycleCallback { activity, stage ->
                val owned = scope
                if (owned != null && activity is MainActivity) {
                    if (stage == Stage.PRE_ON_CREATE && (owned.ordinary || owned.matches(activity))) {
                        try { owned.install(activity) }
                        catch (failure: Throwable) {
                            owned.injectionFailure = failure
                            // Monitor 1.8.0 catches RuntimeException and continues. Error must escape
                            // PRE_ON_CREATE so MainActivity cannot construct canonical fallback models.
                            throw AssertionError("Cannot install the isolated reader owner", failure)
                        }
                    } else if (stage == Stage.DESTROYED) owned.activities[activity]?.countDown()
                }
            }
            instrumentation.runOnMainSync {
                ActivityLifecycleMonitorRegistry.getInstance().addLifecycleCallback(callback)
            }
            var failure: Throwable? = null
            try { base.evaluate() }
            catch (caught: Throwable) { failure = caught; throw caught }
            finally {
                var cleanupFailure: Throwable? = null
                try { scope?.close() } catch (caught: Throwable) { cleanupFailure = caught }
                try {
                    instrumentation.runOnMainSync {
                        ActivityLifecycleMonitorRegistry.getInstance().removeLifecycleCallback(callback)
                    }
                } catch (caught: Throwable) {
                    if (cleanupFailure == null) cleanupFailure = caught else cleanupFailure.addSuppressed(caught)
                } finally { scope = null }
                cleanupFailure?.let { failure?.addSuppressed(it) ?: throw it }
            }
        }
    }

    private inner class Scope(val ordinary: Boolean = false, val homeOnly: Boolean = false) {
        val token = UUID.randomUUID().toString()
        private val canonicalBefore = state { canonicalState() }
        private val scoped = ReaderPersistenceTest.ScopedContext(instrumentation.targetContext)
        private val preferenceNames = ConcurrentHashMap.newKeySet<String>()
        val context = object : ContextWrapper(scoped) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                preferenceNames.add(name)
                return scoped.getSharedPreferences(name, mode)
            }
        }
        private val application = object : Application() { init { attachBaseContext(context) } }
        private val store = DocumentStore(context)
        private val sources = DocumentSources(context)
        val activities = IdentityHashMap<Activity, CountDownLatch>() // Main-thread lifecycle callbacks only.
        private val stores = java.util.Collections.newSetFromMap(IdentityHashMap<ViewModelStore, Boolean>())
        private val jobs = java.util.Collections.newSetFromMap(IdentityHashMap<Job, Boolean>())
        val hashes = linkedSetOf<String>()
        var injectionFailure: Throwable? = null
        var ordinaryBodySucceeded = false
        private fun <T> state(block: () -> T): T = if (!ordinary) this@ReaderActivityPersistenceRule.state(block)
            else runBlocking { withTimeout(12000) { ReaderModel.orderedStateRead(block) } }


        init {
            state {
                // Scoped files/prefs still delegate the real resolver: never publish fixture
                // retention into MediaStore or a user-selected document tree.
                store.saveCopySettings(CopySettings(enabled = false))
                check(!store.copySettings().enabled && store.copySettings().treeUri == null)
            }
        }

        fun matches(activity: MainActivity): Boolean = activity.intent?.let {
            it.component?.className == MainActivity::class.java.name &&
                it.component?.packageName == instrumentation.targetContext.packageName &&
                it.getStringExtra(EXTRA_SCOPE) == token
        } == true

        fun install(activity: MainActivity) {
            if (ordinary) {
                // Reject even an untagged competing MainActivity before any canonical owner is created.
                check(matches(activity)) { "Ordinary launch received an unowned MainActivity" }
                OrdinaryMainActivityScope.preCreate(activity)
                activities[activity] = CountDownLatch(1)
            } else check(ReaderActivityDisplayScope.active) { "Isolated reader launch lacks an explicit display scope" }
            stores.add(activity.viewModelStore)
            val factory = object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = when (modelClass) {
                    ReaderModel::class.java -> ReaderModel(application, store, sources)
                    MarkdownEditModel::class.java -> MarkdownEditModel(application)
                    ReaderAccessModel::class.java -> ReaderAccessModel(application,
                        { LibraryAccess.hasAccess(application) }, "library-access-$token")
                    else -> error("Unexpected isolated Activity model: $modelClass")
                } as T
            }
            // Default provider keys are preserved; recreation reuses its retained ViewModelStore.
            val provider = ViewModelProvider(activity, factory)
            val reader = provider[ReaderModel::class.java]
            reader.viewModelScope.coroutineContext[Job]?.let(jobs::add)
            val access = provider[ReaderAccessModel::class.java]
            access.viewModelScope.coroutineContext[Job]?.let(jobs::add)
            // MainActivity creates this owner eagerly; draft recovery must also stay inside the fixture.
            val editing = provider[MarkdownEditModel::class.java]
            editing.viewModelScope.coroutineContext[Job]?.let(jobs::add)
            check(reader.getApplication<Application>() === application && access.getApplication<Application>() === application &&
                editing.getApplication<Application>() === application)
            if (!ordinary) activities[activity] = CountDownLatch(1)
        }

        fun assertInstalled(activity: MainActivity) {
            injectionFailure?.let { throw AssertionError("Isolated model injection failed", it) }
            check(matches(activity) && activities.containsKey(activity)) { "Activity bypassed isolated pre-create injection" }
            if (ordinary) OrdinaryMainActivityScope.verify(activity)
            check(ViewModelProvider(activity)[ReaderModel::class.java].getApplication<Application>() === application)
            check(ViewModelProvider(activity)[ReaderAccessModel::class.java].getApplication<Application>() === application)
            check(ViewModelProvider(activity)[MarkdownEditModel::class.java].getApplication<Application>() === application)
        }

        fun close() {
            var failure: Throwable? = null
            fun attempt(action: () -> Unit): Boolean = try { action(); true } catch (caught: Throwable) {
                if (failure == null) failure = caught else failure!!.addSuppressed(caught)
                false
            }
            var ownedActivities: List<Pair<Activity, CountDownLatch>> = emptyList()
            val stopped = attempt {
                instrumentation.runOnMainSync {
                    ownedActivities = activities.entries.map { it.key to it.value }
                    if (ordinary) check(ownedActivities.all { (activity, _) -> activity.isDestroyed }) {
                        "Ordinary exact-task cleanup did not finish; retaining private files"
                    } else ownedActivities.forEach { (activity, _) -> if (!activity.isDestroyed) activity.finish() }
                }
                ownedActivities.forEach { (_, destroyed) ->
                    if (ordinary) check(destroyed.await(12, TimeUnit.SECONDS)) { "Ordinary Activity destruction timed out" }
                    else destroyed.await()
                }
                instrumentation.runOnMainSync { stores.forEach(ViewModelStore::clear) }
                runBlocking {
                    if (ordinary) withTimeout(12000) { jobs.forEach { it.join() } }
                    else jobs.forEach { it.join() }
                }
                state { }
                // close() cancels preview owners but queued disk work must finish before
                // deleting their private directories. These shared executors remain running.
                listOf(ReaderModel::class.java to "CloseWorker", DocumentPreviews::class.java to "worker",
                    LibraryPreviews::class.java to "worker").forEach { (owner, field) ->
                    val worker = owner.getDeclaredField(field).apply { isAccessible = true }.get(null) as ExecutorService
                    val drained = worker.submit {}
                    if (ordinary) drained.get(12, TimeUnit.SECONDS) else drained.get()
                }
                state { }
            }
            if (stopped) {
                attempt {
                    state {
                        hashes.forEach { hash ->
                            checkNotNull(store.get(hash)) { "Fixture document never reached isolated history: $hash" }
                        }
                        if (homeOnly) {
                            check(hashes.isEmpty() && store.recent(1).isEmpty()) { "Home-only scope created document history" }
                            check(context.getSharedPreferences("reader", 0).getString("activeDocument", null) == null) {
                                "Home-only scope created a resume target"
                            }
                        } else if (activities.isNotEmpty() && (!ordinary || ordinaryBodySucceeded)) {
                            check(hashes.isNotEmpty()) { "No isolated fixture history was observed" }
                            val active = context.getSharedPreferences("reader", 0).getString("activeDocument", null)
                            check(active == null || active in hashes) { "Unknown isolated fixture resume target" }
                        }
                    }
                }
                val storeClosed = attempt { state { store.close() } }
                val sourcesClosed = attempt { sources.close() }
                if (storeClosed && sourcesClosed) attempt {
                    preferenceNames.forEach { name ->
                        check(instrumentation.targetContext.deleteSharedPreferences(scoped.root.name + "-" + name)) {
                            "Cannot remove isolated preference file: $name"
                        }
                    }
                    scoped.clear()
                    check(!scoped.root.exists()) { "Isolated reader files were not removed" }
                }
            }
            attempt { state { check(canonicalState() == canonicalBefore) { "Activity fixture changed canonical history or preferences" } } }
            failure?.let { throw it }
        }
    }

    private data class CanonicalState(val history: String?, val preferences: Map<String, Map<String, Any?>>)
    private fun canonicalState(): CanonicalState {
        val target = instrumentation.targetContext
        val preferences = listOf("reader", "library-access", "app-appearance").associateWith { name ->
            target.getSharedPreferences(name, 0).all.mapValues { (_, value) -> if (value is Set<*>) value.toSet() else value }
        }
        val file = target.getDatabasePath("documents.db")
        val history = if (!file.exists()) null else SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            val digest = MessageDigest.getInstance("SHA-256")
            db.rawQuery("SELECT * FROM documents ORDER BY hash", null).use { cursor ->
                while (cursor.moveToNext()) for (column in 0 until cursor.columnCount) {
                    val type = cursor.getType(column)
                    val bytes = when (type) {
                        Cursor.FIELD_TYPE_NULL -> byteArrayOf()
                        Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(column)
                        else -> cursor.getString(column).toByteArray(Charsets.UTF_8)
                    }
                    digest.update(type.toByte())
                    for (shift in intArrayOf(24, 16, 8, 0)) digest.update((bytes.size ushr shift).toByte())
                    digest.update(bytes)
                }
            }
            digest.digest().toHexString()
        }
        return CanonicalState(history, preferences)
    }
    private fun <T> state(block: () -> T): T = runBlocking { ReaderModel.orderedStateRead(block) }
    private companion object { const val EXTRA_SCOPE = "app.smallthingz.alldoc.test.persistenceScope" }
}
