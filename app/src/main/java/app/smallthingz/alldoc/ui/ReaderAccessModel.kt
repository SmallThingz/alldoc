package app.smallthingz.alldoc.ui

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.smallthingz.alldoc.sources.LibraryAccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Optional library access never gates an explicitly opened document. */
data class ReaderAccessState(
    val granted: Boolean,
    val ready: Boolean = false,
    val offering: Boolean = false,
    val requesting: Boolean = false,
    val message: String? = null,
)

class ReaderAccessModel internal constructor(application: Application, private val checkAccess: () -> Boolean,
    private val preferencesName: String) : AndroidViewModel(application) {
    constructor(application: Application) : this(application, { LibraryAccess.hasAccess(application) }, "library-access")
    private val mutableState = MutableStateFlow(ReaderAccessState(granted = checkAccess()))
    val state: StateFlow<ReaderAccessState> = mutableState
    val granted get() = state.value.granted
    val ready get() = state.value.ready
    val offering get() = state.value.offering
    val requesting get() = state.value.requesting
    val message get() = state.value.message
    var legacyRequested = false; private set
    private var introduced = false
    private fun preferences() = getApplication<Application>().getSharedPreferences(preferencesName, Context.MODE_PRIVATE)

    init {
        viewModelScope.launch {
            val saved = try { ReaderModel.orderedStateRead {
                preferences().let { it.getBoolean("introduced", false) to it.getBoolean("legacy-requested", false) }
            } } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { false to false }
            introduced = saved.first; legacyRequested = saved.second
            mutableState.value = state.value.copy(offering = !introduced && !granted, ready = true)
            if (granted) introductionShown()
        }
    }
    fun shouldIntroduce(home: Boolean, external: Boolean, reading: Boolean) =
        ready && offering && !granted && home && !external && !reading

    fun introductionShown() {
        if (!introduced) { introduced = true; persist("introduced") }
    }
    fun dismissIntroduction() {
        introductionShown()
        mutableState.value = state.value.copy(offering = false)
    }
    fun beginRequest(legacy: Boolean): Boolean {
        if (!ready || requesting || granted) return false
        mutableState.value = state.value.copy(requesting = true, message = null)
        if (legacy && !legacyRequested) { legacyRequested = true; persist("legacy-requested") }
        return true
    }
    fun refresh(): Boolean {
        val previous = granted
        val current = checkAccess()
        mutableState.value = if (current) state.value.copy(granted = true, requesting = false, offering = false, message = null)
            else state.value.copy(granted = false)
        if (current && ready) introductionShown()
        return current != previous
    }
    fun returned(): Boolean {
        mutableState.value = state.value.copy(requesting = false)
        val changed = refresh()
        if (!granted) mutableState.value = state.value.copy(message = "Access not granted. You can still open individual documents.")
        return changed
    }
    fun launchFailed() {
        mutableState.value = state.value.copy(requesting = false, message = "Device access unavailable. You can still open individual documents.")
    }
    private fun persist(key: String) {
        ReaderModel.enqueueStateWrite("$preferencesName:$key") {
            try { check(preferences().edit().putBoolean(key, true).commit()) }
            catch (failure: Exception) { Log.w("AllDoc", "Could not save library access choice", failure)
                viewModelScope.launch { mutableState.value = state.value.copy(message = "Couldn’t save this choice.") }
            }
        }
    }
}
