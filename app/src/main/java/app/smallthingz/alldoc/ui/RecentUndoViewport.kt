package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.state.RecentUndoRestoration

internal data class RecentMembership(val hash: String, val revision: Long)
internal data class RecentViewportGeometry(val width: Int, val height: Int, val start: Int, val end: Int,
    val density: Float, val fontScale: Float)
internal data class RecentVisibleRow(val hash: String, val offset: Int, val size: Int)
internal data class RecentUndoViewportCapture(val removed: RecentMembership, val offset: Int,
    val membership: List<RecentMembership>, val geometry: RecentViewportGeometry,
    val beforeAnchor: RecentVisibleRow?, val removalObserved: Boolean = false, val survivingAnchor: RecentVisibleRow? = null)
internal data class RecentUndoViewportObservation(val membership: List<RecentMembership>, val geometry: RecentViewportGeometry,
    val visible: List<RecentVisibleRow>, val active: Boolean, val scrolling: Boolean, val restoration: RecentUndoRestoration?)
internal data class RecentUndoViewportDecision(val capture: RecentUndoViewportCapture?, val restoreIndex: Int? = null)

/** LazyList item offsets already use its content-padding coordinate system; restore with their negative. */
internal fun decideRecentUndoViewport(capture: RecentUndoViewportCapture, now: RecentUndoViewportObservation): RecentUndoViewportDecision {
    fun drop() = RecentUndoViewportDecision(null)
    if (!now.active || now.scrolling || now.geometry != capture.geometry) return drop()
    val survivors = capture.membership.filterNot { it.hash == capture.removed.hash }
    fun startsWith(actual: List<RecentMembership>, expected: List<RecentMembership>) =
        actual.size >= expected.size && actual.take(expected.size) == expected
    fun retainedAnchorMatches(): Boolean {
        // Empty-state/debug rows cannot prove that the user kept the same document viewport.
        val anchor = capture.survivingAnchor ?: return false
        // Stable-key insertion normally retains this survivor in exactly the same viewport position.
        // A completed scroll can arrive in the same snapshot as Undo without a scrolling=true frame.
        return now.visible.firstOrNull { it.hash == anchor.hash } == anchor
    }
    val event = now.restoration
    if (event != null) {
        if (event.dismissal.hash != capture.removed.hash || event.dismissal.previousRevision != capture.removed.revision) return drop()
        if (!capture.removalObserved || !retainedAnchorMatches()) return drop()
        val restored = capture.removed.copy(revision = event.restoredRevision)
        val target = now.membership.indexOf(restored)
        if (target < 0) {
            if (now.membership.any { it.hash == restored.hash && it.revision != -1L }) return drop()
            // The current-card placeholder can reappear before the asynchronous history probe.
            return if (startsWith(now.membership.filterNot { it.hash == restored.hash }, survivors))
                RecentUndoViewportDecision(capture) else drop()
        }
        val expected = capture.membership.map { if (it.hash == restored.hash) restored else it }
        return if (startsWith(now.membership, expected))
            RecentUndoViewportDecision(null, target) else drop()
    }
    val anchor = now.visible.firstOrNull { row -> now.membership.any { it.hash == row.hash } &&
        row.offset + row.size > now.geometry.start && row.offset < now.geometry.end }
    if (capture.removed in now.membership) {
        return if (startsWith(now.membership, capture.membership) && anchor == capture.beforeAnchor)
            RecentUndoViewportDecision(capture) else drop()
    }
    if (!startsWith(now.membership, survivors) || now.membership.any { it.hash == capture.removed.hash }) return drop()
    if (now.visible.any { it.hash == capture.removed.hash }) return RecentUndoViewportDecision(capture)
    if (!capture.removalObserved) return RecentUndoViewportDecision(capture.copy(removalObserved = true, survivingAnchor = anchor))
    return if (anchor == capture.survivingAnchor) RecentUndoViewportDecision(capture) else drop()
}
