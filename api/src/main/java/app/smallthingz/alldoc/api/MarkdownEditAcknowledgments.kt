package app.smallthingz.alldoc.api

/** Direct ContentProvider ACK replies only; Activity resume uses ALREADY_TRANSFERRED separately. */
object MarkdownEditAcknowledgments {
    class Reply internal constructor(val cleanup: MarkdownEditWire.Cleanup)
    class InvalidReply : IllegalArgumentException("Invalid Markdown acknowledgment reply")

    /** Missing/malformed delivery remains unresolved; it is never permission to retry or discard data. */
    fun parseReply(fields: Map<*, *>?): Reply {
        if (fields == null || fields.keys != setOf("acknowledged", "cleanup") ||
            fields["acknowledged"] !is Boolean || fields["acknowledged"] != true) throw InvalidReply()
        val value = fields["cleanup"] as? String ?: throw InvalidReply()
        val cleanup = MarkdownEditWire.Cleanup.entries.firstOrNull { it.wire == value } ?: throw InvalidReply()
        return Reply(cleanup)
    }

    /** Serialization alone proves no commit. The provider must first hold its durable ACK receipt. */
    fun replyFields(cleanup: MarkdownEditWire.Cleanup): Map<String, Any> =
        mapOf("acknowledged" to true, "cleanup" to cleanup.wire)
}
