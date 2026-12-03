package app.smallthingz.alldoc.engine

import app.smallthingz.alldoc.engine.PageBaseObservation.Kind
import app.smallthingz.alldoc.engine.PageBaseObservation.Reason

/**
 * Selects cached images in wanted-page order, then in the input map's newest-first iteration order.
 * Charge any context kept with an image through [retainedBytes]. The returned map is in selection order.
 * With a positive page limit, the first available image is retained even if it exceeds the byte limit.
 */
internal fun <T : Any> retainPageImages(
    wanted: Iterable<Int>,
    candidatesByRecency: Map<Int, T>,
    maxBytes: Long,
    maxPages: Int,
    retainedBytes: (T) -> Long,
): Map<Int, T> = retainPageImagesInOrder(
    (wanted.asSequence() + candidatesByRecency.keys.asSequence()).distinct(),
    candidatesByRecency, maxBytes, maxPages, { _, image -> image }, retainedBytes,
)

private fun <T : Any> retainPageImagesInOrder(
    order: Sequence<Int>,
    candidates: Map<Int, T>,
    maxBytes: Long,
    maxPages: Int,
    prepare: (Int, T) -> T,
    retainedBytes: (T) -> Long,
    observation: PageBaseObservation? = null,
): Map<Int, T> {
    require(maxBytes >= 0)
    require(maxPages >= 0)
    val retained = LinkedHashMap<Int, T>()
    var remainingBytes = maxBytes
    for (page in order) {
        if (retained.size == maxPages) break
        val candidate = candidates[page]
        if (candidate == null) {
            observePageBase(observation) { probe -> if (page == probe.page) {
                probe.considered = true
                probe.add(Kind.RETENTION, Reason.CANDIDATE_ABSENT, budget = maxBytes, remaining = remainingBytes)
            } }
            continue
        }
        val image = prepare(page, candidate)
        val bytes = retainedBytes(image)
        require(bytes >= 0)
        val first = retained.isEmpty()
        val keep = first || bytes <= remainingBytes
        observePageBase(observation) { probe -> if (page == probe.page) {
            probe.considered = true
            probe.add(Kind.RETENTION, if (!keep) Reason.CAPACITY else if (first && bytes > remainingBytes)
                Reason.FIRST_OVER_BUDGET else Reason.SELECTED, budget = maxBytes, charged = bytes,
                remaining = remainingBytes, result = keep, order = retained.keys.toList())
        } }
        if (keep) {
            retained[page] = image
            remainingBytes -= bytes
        }
    }
    return retained
}

/**
 * Keep wanted pages first, then up to twelve recent pages in spare byte capacity.
 * Twelve bounds cheap/small-page history without reserving bytes or changing raster budgets.
 * Return viewing recency, not selection priority: speculative neighbours must not become
 * newer than pages actually viewed just because they were wanted or published again.
 * [prepare] is called once per considered candidate, before weighing it, without an
 * intermediate candidate map. It must leave the input image unchanged.
 */
internal fun <T : Any> retainRecentPageImages(
    wanted: List<Int>,
    visible: List<Int>,
    candidates: Map<Int, T>,
    recency: List<Int>,
    maxBytes: Long,
    retainedBytes: (T) -> Long,
    observation: PageBaseObservation? = null,
    prepare: (Int, T) -> T = { _, image -> image },
): Map<Int, T> {
    observePageBase(observation) { it.considered = false }
    val order = wanted.distinct()
    val recent = recency.asSequence().distinct()
        .filter { it in candidates && it !in order }.take(12)
    val retained = retainPageImagesInOrder(
        order.asSequence() + recent, candidates, maxBytes, order.size + 12, prepare, retainedBytes, observation,
    )
    val viewingRecency = LinkedHashMap<Int, T>(retained.size)
    // Replacing an existing key leaves its insertion order intact.
    for (index in visible) retained[index]?.let { viewingRecency[index] = it }
    for (index in recency) retained[index]?.let { viewingRecency[index] = it }
    for ((index, image) in retained) viewingRecency[index] = image
    observePageBase(observation) { probe ->
        probe.add(Kind.RETENTION, if (probe.considered) Reason.SELECTION_RESULT
            else if (probe.page !in candidates) Reason.CANDIDATE_ABSENT
            else if (probe.page !in order && probe.page !in recency) Reason.NOT_IN_HISTORY
            else Reason.HISTORY_LIMIT, budget = maxBytes, result = probe.page in viewingRecency,
            wanted = order, history = recency, order = viewingRecency.keys.toList())
    }
    return viewingRecency
}
