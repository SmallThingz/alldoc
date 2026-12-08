package app.smallthingz.alldoc.ui

import android.app.Application
import android.util.Log
import android.widget.Toast
import app.smallthingz.alldoc.state.LibraryCatalog
import app.smallthingz.alldoc.state.LibraryCategory
import java.io.Closeable
import java.util.function.IntPredicate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive

/** Main-thread delivery for one native registration. Only real catalog results signal its mailbox. */
internal class LibraryFilterBinding(application: Application, parent: CoroutineScope, publish: IntPredicate) : Closeable {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private var loaded = false
    private val settings = LibraryTypeSettings(scope, { LibraryCatalog(application) }, { hidden ->
        loaded = true
        val mask = hidden.fold(0) { bits, type -> bits or (1 shl type.code) }
        if (!publish.test(mask)) close()
    }, { message, failure ->
        if (scope.isActive) {
            Log.e("AllDoc", message, failure)
            Toast.makeText(application, message, Toast.LENGTH_SHORT).show()
            if (!loaded) {
                loaded = true
                if (!publish.test(-1)) close()
            }
        }
    })

    fun start() = settings.load { loaded = true }

    fun store(mask: Int): Boolean {
        if (!loaded || mask !in 0..15 || !scope.isActive) return false
        settings.store(LibraryCategory.available.filterTo(mutableSetOf()) { mask and (1 shl it.code) != 0 })
        return true
    }

    override fun close() = scope.cancel()
}
