package app.smallthingz.alldoc.ui

import android.view.View

/** Page identity is the exact first line, never a prefix match or authored-body search. */
internal fun String.readerPageNumber(): Int? {
    val label = substringBefore('\n')
    if (!label.startsWith("Page ")) return null
    val page = label.removePrefix("Page ").toIntOrNull() ?: return null
    return page.takeIf { it > 0 && label == "Page $it" }
}

internal fun View.hasReaderDescription(label: String): Boolean {
    val description = nativeTestDescription(this) ?: return false
    return description == label || label.readerPageNumber()?.let { page ->
        label == "Page $page" && description.substringBefore('\n') == label
    } == true
}

internal fun View.readerPageExcerpt(): String? = nativeTestDescription(this)?.readerPageExcerptText()

private fun String.readerPageExcerptText(): String? {
    if (readerPageNumber() == null) return null
    val fields = split('\n', limit = 3)
    if (fields.size != 3 || fields[1] != "Page text excerpt") return null
    return fields[2]
}
