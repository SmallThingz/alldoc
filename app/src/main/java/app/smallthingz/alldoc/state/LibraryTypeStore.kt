package app.smallthingz.alldoc.state

import java.io.Closeable

internal interface LibraryTypeStore : Closeable {
    fun hiddenTypes(): Set<LibraryCategory>
    fun setHiddenTypes(categories: Set<LibraryCategory>)
}
