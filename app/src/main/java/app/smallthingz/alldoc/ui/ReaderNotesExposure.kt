package app.smallthingz.alldoc.ui

/** Column reservation and extra Notes height always occupy the same stable strip. */
internal data class ReaderNotesExposure(val columnBottom: Int, val extraHeight: Int)

internal fun readerNotesExposure(portraitNotes: Boolean, stableBottom: Int,
    exposedBottom: Int): ReaderNotesExposure {
    require(stableBottom >= 0 && exposedBottom >= 0)
    if (!portraitNotes) return ReaderNotesExposure(0, 0)
    val obstruction = exposedBottom.coerceAtMost(stableBottom)
    return ReaderNotesExposure(obstruction, stableBottom - obstruction)
}
