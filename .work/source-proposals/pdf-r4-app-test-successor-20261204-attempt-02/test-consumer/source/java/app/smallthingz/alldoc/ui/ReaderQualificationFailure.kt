package app.smallthingz.alldoc.ui

import org.json.JSONArray
import org.json.JSONObject

internal fun readerQualificationFailure(failure: Throwable): JSONObject {
    val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
    var remaining = 24
    fun encode(value: Throwable, depth: Int): JSONObject {
        val result = JSONObject().put("type", value.javaClass.name).put("message", value.message?.take(1024))
        if (depth >= 5 || remaining-- <= 0 || !seen.add(value)) return result.put("truncatedOrRepeated", true)
        result.put("at", JSONArray(value.stackTrace.take(3).map { it.toString() }))
        value.cause?.let { result.put("cause", encode(it, depth + 1)) }
        result.put("suppressed", JSONArray(value.suppressed.take(8).map { encode(it, depth + 1) }))
        return result
    }
    return encode(failure, 0)
}
