package app.smallthingz.alldoc.state

import android.content.SharedPreferences
import app.smallthingz.alldoc.theme.*
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

class ReaderAppearancePreferencesTest {
    private fun preferences(snapshot: () -> Map<String, Any?>): SharedPreferences =
        Proxy.newProxyInstance(SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java)) {
            _, method, _ ->
            check(method.name == "getAll") { "unexpected preference call: ${method.name}" }
            snapshot()
        } as SharedPreferences

    private fun read(vararg values: Pair<String, Any?>): ThemeSettings =
        ReaderAppearancePreferences.read { preferences { mapOf(*values) } }

    @Test fun absentRecordUsesNewDefaultButAnyLegacyKeyUsesZeroRoughness() {
        assertEquals(ThemeSettings(), read())
        for (entry in listOf("mode" to "SYSTEM", "imageTreatment" to "AUTO", "paper" to false, "tint" to false)) {
            assertEquals(ThemeSettings(paperRoughness = 0), read(entry))
        }
        assertEquals(ThemeSettings(), read("unrelated" to 7))
    }

    @Test fun savedSepiaAndExplicitFalseRetainTheirOriginalMeaning() {
        assertEquals(ThemeSettings(ReadingMode.ADAPTIVE_LIGHT, paperRoughness = 0, paper = true, tint = true), read("mode" to "SEPIA"))
        assertEquals(ThemeSettings(ReadingMode.ADAPTIVE_LIGHT, paperRoughness = 0, paper = false, tint = false),
            read("mode" to "SEPIA", "paper" to false, "tint" to false))
    }

    @Test fun everyModeAndImagePolicyUsesTheStableWireCodes() {
        for (mode in ReadingMode.entries) for (image in ImageTreatment.entries) {
            val stored = read("mode" to mode.name, "imageTreatment" to image.name,
                "paperRoughness" to 65, "paper" to true, "tint" to false)
            val normalizedMode = if (mode == ReadingMode.SEPIA) ReadingMode.ADAPTIVE_LIGHT else mode
            assertArrayEquals(intArrayOf(1, normalizedMode.ordinal, 65, 1, 0, image.code),
                ReaderAppearancePreferences.encode(stored, paperGrainQualified = true))
            val solid = ReaderAppearancePreferences.encode(stored, paperGrainQualified = false)
            assertEquals(0, solid[2])
            assertArrayEquals(ReaderAppearancePreferences.encode(stored, true).also { it[2] = 0 }, solid)
        }
    }

    @Test fun roughnessClampsWithoutChangingOtherSavedFields() {
        for ((saved, expected) in listOf(-1 to 0, 0 to 0, 99 to 99, 101 to 100, Int.MAX_VALUE to 100)) {
            val value = read("mode" to "ADAPTIVE", "paperRoughness" to saved, "paper" to true)
            assertEquals(ThemeSettings(ReadingMode.ADAPTIVE, paperRoughness = expected, paper = true), value)
        }
    }

    @Test fun badTypesOrEnumsFallBackAsOneRecordNotPartialFields() {
        val fallback = ThemeSettings(ReadingMode.SYSTEM, paperRoughness = 0)
        for (bad in listOf("mode" to "unknown", "mode" to null, "mode" to 1,
            "imageTreatment" to "unknown", "imageTreatment" to null,
            "paperRoughness" to "20", "paperRoughness" to 20L, "paper" to "true", "tint" to 1)) {
            assertEquals(fallback, read("mode" to "ADAPTIVE", "paper" to true, bad))
        }
        assertEquals(fallback, ReaderAppearancePreferences.read { error("preferences unavailable") })
    }

    @Test fun oneSnapshotDoesNotMixConcurrentDefaultWritesOrMutateStorage() {
        var current: Map<String, Any?> = mapOf("mode" to "ADAPTIVE", "paper" to true, "paperRoughness" to 40)
        var reads = 0
        val prefs = preferences {
            reads++
            val old = current.toMap()
            current = mapOf("mode" to "ORIGINAL", "paper" to false)
            old
        }
        assertEquals(ThemeSettings(ReadingMode.ADAPTIVE, paperRoughness = 40, paper = true),
            ReaderAppearancePreferences.read { prefs })
        assertEquals(1, reads)
        assertEquals(ThemeSettings(ReadingMode.ORIGINAL, paperRoughness = 0),
            ReaderAppearancePreferences.read { prefs })
        assertEquals(2, reads)
        assertEquals(mapOf("mode" to "ORIGINAL", "paper" to false), current)
    }
}
