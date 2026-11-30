package app.smallthingz.alldoc.ui

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MathGripObservationTest {
    @Test fun duplicateFramesDoNotConsumeTheFiniteStream() {
        val lines = mutableListOf<String>()
        val observation = MathGripObservation(lines::add)
        val fields = linkedMapOf<String, Any>("label" to 2, "result" to "originalRetained")
        repeat(200) { observation.record(fields) }
        assertEquals(1, lines.size)
        repeat(MathGripObservation.LIMIT + 20) { observation.record(fields + ("label" to it + 3)) }
        assertEquals(MathGripObservation.LIMIT, lines.size)
        assertFalse(observation.hasCapacity)
        val first = JSONObject(lines.first())
        assertEquals(2, first.getInt("schema"))
        lines.forEachIndexed { index, line ->
            val row = JSONObject(line)
            assertEquals(index + 1, row.getInt("sequence"))
            assertEquals(first.getInt("controller"), row.getInt("controller"))
        }
    }

    @Test fun failedSinkCannotBreakSelectionOrTriggerRetries() {
        var calls = 0
        val observation = MathGripObservation { calls++; error("sink unavailable") }
        repeat(200) { observation.record(mapOf("label" to it)) }
        assertEquals(1, calls)
        assertFalse(observation.hasCapacity)
    }
}
