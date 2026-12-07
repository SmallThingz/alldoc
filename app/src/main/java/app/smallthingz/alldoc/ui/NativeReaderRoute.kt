package app.smallthingz.alldoc.ui

import android.os.Bundle
import android.view.View

/** A retained route owns its view and updates it without replacing focused controls. */
internal interface NativeReaderRoute {
    val view: View
    fun bind(active: Boolean)
    fun dispose()
    fun saveState(out: Bundle) = Unit
    fun restoreState(saved: Bundle) = Unit
    fun handleBack(): Boolean = false
    fun prepareHome(): Boolean = false
    fun canPredictBack(): Boolean = false
    fun followBack(progress: Float): Boolean = false
    fun cancelBack() = Unit
}
