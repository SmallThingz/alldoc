package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.state.LibraryFolderKey
import app.smallthingz.alldoc.state.LibraryFolderPath

/** Owns one requested location and the last validated visited path, never inferred URI ancestry. */
internal class LibraryFolderNavigation {
    data class Request(val serial: Long, val root: String?, val visited: List<String>?)
    var root: String? = null
        private set
    var path: LibraryFolderPath? = null
        private set
    var loading = false
        private set
    var error: String? = null
        private set
    private var serial = 0L
    var requestedVisited: List<String>? = null
        private set

    fun begin(root: String?, visited: List<String>?, retainPath: Boolean): Request {
        require(visited == null || visited.size in 1..65 && visited.distinct().size == visited.size)
        path = path.takeIf { retainPath && it?.snapshot?.rootUri == root }
        this.root = root
        requestedVisited = visited?.toList()
        loading = root != null
        error = null
        return Request(++serial, root, requestedVisited)
    }

    fun current(request: Request): Boolean = request.serial == serial && request.root == root
    fun accepts(captured: LibraryFolderPath): Boolean = captured == path && captured.snapshot.rootUri == root

    fun enter(captured: LibraryFolderPath, key: LibraryFolderKey): List<String>? {
        if (loading || error != null || !accepts(captured) || key.rootUri != root || key.parentUri != captured.segments.last().uri) return null
        val visited = captured.segments.map { it.uri }
        val ancestor = visited.indexOf(key.uri)
        if (ancestor >= 0) return visited.take(ancestor + 1)
        return (visited + key.uri).takeIf { it.size <= 65 }
    }

    /** Last index is also valid: Back may cancel a pending child request without leaving this path. */
    fun navigate(captured: LibraryFolderPath, ancestor: Int): List<String>? =
        if (accepts(captured) && ancestor in captured.segments.indices) captured.segments.take(ancestor + 1).map { it.uri } else null

    fun finish(request: Request, resolved: LibraryFolderPath?, failure: String? = null): Boolean {
        if (!current(request)) return false
        require(resolved == null || resolved.snapshot.rootUri == root && resolved.segments.firstOrNull()?.uri == resolved.snapshot.rootFolderUri)
        if (failure == null) path = resolved
        loading = false
        error = failure
        return true
    }
}
