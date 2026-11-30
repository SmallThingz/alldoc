package app.smallthingz.alldoc.engine

/** Completed immutable layout only: no renderer, bitmap, session, signal or per-job timing. */
internal data class ReusableDiagramSvg(val svg: DiagramSvgPayload, val width: Float, val height: Float,
    val description: DiagramTextDescription, val producerJobId: Int? = null,
    val fontUsage: DiagramFontUsage? = null, val textGeometry: DiagramTextGeometry? = null)

/** Two recently used completed layouts, within one shared textual-payload budget. */
internal class DiagramSvgCache<C>(private val payloadLimit: Long) {
    data class Key<C>(val source: String, val engine: String, val configuration: C, val renderer: Any)
    data class Ticket<C>(val key: Key<C>, val generation: Long)
    private data class Entry<C>(val key: Key<C>, val value: ReusableDiagramSvg, val bytes: Long)
    private var generation = 0L
    private var recent: Entry<C>? = null
    private var previous: Entry<C>? = null

    @Synchronized fun probe(key: Key<C>) = Ticket(key, generation)
    @Synchronized fun isCurrent(ticket: Ticket<C>) = ticket.generation == generation

    @Synchronized fun lookup(ticket: Ticket<C>): ReusableDiagramSvg? {
        if (!isCurrent(ticket)) return null
        recent?.takeIf { it.key == ticket.key }?.let { return it.value }
        val entry = previous?.takeIf { it.key == ticket.key } ?: return null
        // Recency tracks cache access, independently of later caller cancellation or display.
        previous = recent
        recent = entry
        return entry.value
    }

    private fun bytes(key: Key<C>, value: ReusableDiagramSvg): Long {
        val description = when (val text = value.description) {
            is DiagramTextDescription.Available -> text.text
            is DiagramTextDescription.Unavailable -> text.reason
        }
        return (key.source.length.toLong() + description.length) * 2L + value.svg.retentionCharge +
            (value.fontUsage?.retainedUtf16Bytes ?: 0L) + (value.textGeometry?.retainedBytes ?: 0L)
    }

    fun eligible(key: Key<C>, value: ReusableDiagramSvg): Boolean =
        payloadLimit > 0 && (key.engine == "dot" || key.engine == "mermaid" || key.engine == "math") &&
            value.width.isFinite() && value.height.isFinite() && value.width > 0 && value.height > 0 &&
            bytes(key, value) <= payloadLimit

    @Synchronized fun publish(ticket: Ticket<C>, value: ReusableDiagramSvg, cancelled: Boolean) {
        if (cancelled || !isCurrent(ticket) || !eligible(ticket.key, value)) return
        val entry = Entry(ticket.key, value, bytes(ticket.key, value))
        // Replace an exact key once; a third key keeps only the most recently used other layout.
        // Existing consumers keep their own immutable value after eviction.
        val other = if (recent?.key == ticket.key) previous else recent
        recent = entry
        previous = other?.takeIf { it.key != ticket.key && entry.bytes + it.bytes <= payloadLimit }
    }

    /** A late configuration mismatch must not invalidate a newer generation. */
    @Synchronized fun clearIfCurrent(ticket: Ticket<C>) {
        if (isCurrent(ticket)) clear()
    }

    @Synchronized fun clear() { generation++; recent = null; previous = null }
}
