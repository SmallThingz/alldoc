package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.core.takeScalarSafe

private const val EDITOR_FAILURE_STATUS_LIMIT = 160

/** Keep the polite status concise; the separate diagnostic view retains the full failure. */
internal fun nativeEditorFailureStatus(error: String?): String? {
    if (error == null) return null
    var start = 0
    while (start < error.length && error[start].isWhitespace()) start++
    if (start == error.length) return null
    var end = start
    while (end < error.length && end - start <= EDITOR_FAILURE_STATUS_LIMIT &&
        error[end] != '\n' && error[end] != '\r') end++
    val prefix = error.substring(start, end)
    return if (end - start > EDITOR_FAILURE_STATUS_LIMIT)
        prefix.takeScalarSafe(EDITOR_FAILURE_STATUS_LIMIT - 1).trimEnd() + "…"
    else prefix.trimEnd()
}
