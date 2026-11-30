package app.smallthingz.alldoc.ui

import org.json.JSONObject

/** One bounded, content-free stream per controller in an explicitly opted-in QA build. */
internal class MathGripObservation(private val sink: (String) -> Unit) {
    private var emitted = 0
    private var previous: String? = null
    private val controller = System.identityHashCode(this)
    val hasCapacity: Boolean get() = emitted < LIMIT

    fun record(fields: Map<String, Any>) {
        if (emitted >= LIMIT) return
        try {
            val snapshot = JSONObject(fields).toString()
            if (snapshot == previous) return
            previous = snapshot
            val record = JSONObject(fields).put("schema", 2).put("controller", controller)
                .put("sequence", ++emitted)
            sink(record.toString())
        } catch (_: Exception) {
            // Observing a placement must never change selection behavior or retry a failed sink.
            emitted = LIMIT
        }
    }

    companion object { const val LIMIT = 96 }
}
