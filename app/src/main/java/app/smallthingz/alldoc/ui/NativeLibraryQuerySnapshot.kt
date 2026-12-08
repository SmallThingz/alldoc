package app.smallthingz.alldoc.ui

import android.widget.EditText

internal data class NativeLibraryQuerySnapshot(val query: String, val start: Int, val end: Int) {
    fun matches(text: CharSequence): Boolean =
        start in 0..text.length && end in 0..text.length && query.contentEquals(text)
}

internal fun EditText.libraryQuerySnapshot(): NativeLibraryQuerySnapshot? {
    val query = text.toString()
    val start = selectionStart
    val end = selectionEnd
    return if (start in 0..query.length && end in 0..query.length) NativeLibraryQuerySnapshot(query, start, end) else null
}

internal fun EditText.restoreLibraryQuery(query: String, saved: NativeLibraryQuerySnapshot?) {
    if (saved != null && saved.query == query && saved.matches(text)) setSelection(saved.start, saved.end)
}

internal inline fun EditText.preservingLibrarySelection(revision: () -> Long,
    stillCurrent: () -> Boolean = { true }, change: () -> Unit) {
    val buffer = text
    val before = revision()
    val start = selectionStart
    val end = selectionEnd
    change()
    if (stillCurrent() && text === buffer && revision() == before &&
        start in 0..buffer.length && end in 0..buffer.length &&
        (selectionStart != start || selectionEnd != end)) {
        setSelection(start, end)
    }
}

/** The Activity keeps one selection per Home search section. A replaced field cannot write back. */
internal class LibraryQuerySelections {
    private val saved = arrayOfNulls<NativeLibraryQuerySnapshot>(2)
    private var current: Visit? = null

    inner class Visit internal constructor(private val slot: Int) {
        val selection = saved[slot]
        fun isCurrent(): Boolean = current === this

        fun finish(snapshot: NativeLibraryQuerySnapshot?) {
            if (isCurrent()) {
                saved[slot] = snapshot
                current = null
            }
        }
    }

    fun begin(folder: Boolean): Visit {
        val slot = if (folder) 1 else 0
        return Visit(slot).also {
            saved[slot] = null
            current = it
        }
    }
}
