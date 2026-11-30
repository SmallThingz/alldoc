package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.caverock.androidsvg.SVG
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DiagramMarkerOrientationTest {
    private data class Geometry(
        val name: String,
        val attributes: String,
        val strokeWidth: Int = 2,
        val inheritedStyle: Boolean = false,
    )

    private val geometries = listOf(
        Geometry("centered-user-space", """markerUnits="userSpaceOnUse" markerWidth="12" markerHeight="12" refX="5" refY="4" overflow="hidden" """),
        Geometry("sequence-reference-clipped", """markerUnits="userSpaceOnUse" markerWidth="12" markerHeight="12" refX="7.9" refY="5" overflow="hidden" """, inheritedStyle = true),
        Geometry("stroke-width-scaled", """markerUnits="strokeWidth" markerWidth="12" markerHeight="12" refX="7.9" refY="5" overflow="hidden" """, strokeWidth = 3),
        Geometry("view-box-clipped", """markerUnits="strokeWidth" markerWidth="20" markerHeight="16" refX="7.9" refY="5" viewBox="2 1 16 10" preserveAspectRatio="xMaxYMin slice" overflow="hidden" """, inheritedStyle = true),
        Geometry("view-box-visible", """markerUnits="userSpaceOnUse" markerWidth="20" markerHeight="16" refX="7.9" refY="5" viewBox="2 1 16 10" preserveAspectRatio="xMidYMid meet" overflow="visible" """),
    )

    private fun marker(id: String, orientation: String, geometry: Geometry) = """
        <marker id="$id" orient="$orientation" ${geometry.attributes}>
            <path d="M -1 0 L 10 5 L 0 10 Z" fill="#ff0000"/>
        </marker>
    """.trimIndent()

    private fun document(
        geometry: Geometry,
        reversePath: Boolean,
        sharedOrientation: String? = null,
        explicitAngles: List<Int> = emptyList(),
    ): String {
        val references: List<String>
        val definitions: String
        if (sharedOrientation != null) {
            definitions = marker("shared", sharedOrientation, geometry)
            references = listOf("shared", "shared", "shared")
        } else {
            require(explicitAngles.size == 3)
            references = listOf("start", "middle", "end")
            definitions = references.zip(explicitAngles).joinToString("\n") { (id, angle) ->
                marker(id, angle.toString(), geometry)
            }
        }
        val points = if (reversePath) "M 250 64 L 150 64 L 50 64" else "M 50 64 L 150 64 L 250 64"
        val path = """<path d="$points" fill="none" stroke="#808080" stroke-width="${geometry.strokeWidth}"/>"""
        val roles = listOf("start", "mid", "end")
        val body = if (geometry.inheritedStyle) {
            val style = roles.zip(references).joinToString(";") { (role, id) -> "marker-$role:url(#$id)" }
            """<g style="$style">$path</g>"""
        } else {
            val attributes = roles.zip(references).joinToString(" ") { (role, id) -> """marker-$role="url(#$id)" """ }
            path.replace("/>", " $attributes/>")
        }
        return """<svg xmlns="http://www.w3.org/2000/svg" width="300" height="128" viewBox="0 0 300 128"><defs>$definitions</defs>$body</svg>"""
    }

    private fun render(source: String): IntArray {
        val bitmap = Bitmap.createBitmap(300, 128, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.WHITE)
            SVG.getFromString(source).renderToCanvas(Canvas(bitmap))
            return IntArray(bitmap.width * bitmap.height).also {
                bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun assertMarkerPixels(label: String, pixels: IntArray) {
        assertTrue("$label must draw the red marker, not only its gray path", pixels.any { it == Color.RED })
    }

    @Test fun sharedSvg2MarkerReversesOnlyStartAcrossUnitsReferenceAndClipGeometry() {
        for (geometry in geometries) for (reverse in listOf(false, true)) {
            val label = "${geometry.name}, reverse=$reverse"
            val actual = render(document(geometry, reverse, sharedOrientation = "auto-start-reverse"))
            // Horizontal path tangents are known independently: 0 degrees right, 180 left.
            // Use 360 for a reversed leftward start to avoid equivalent-angle rounding differences.
            val angles = if (reverse) listOf(360, 180, 180) else listOf(180, 0, 0)
            val expected = render(document(geometry, reverse, explicitAngles = angles))
            assertMarkerPixels(label, actual)
            assertMarkerPixels("$label numeric control", expected)
            assertArrayEquals("$label: one shared marker must reverse only its start instance", expected, actual)

            val ordinary = render(document(geometry, reverse, sharedOrientation = "auto"))
            assertFalse("$label must detect a missing start reversal", actual.contentEquals(ordinary))
        }
    }

    @Test fun ordinaryAutoKeepsThePathTangentAtStartMiddleAndEnd() {
        for (geometry in geometries) for (reverse in listOf(false, true)) {
            val angle = if (reverse) 180 else 0
            val actual = render(document(geometry, reverse, sharedOrientation = "auto"))
            val expected = render(document(geometry, reverse, explicitAngles = listOf(angle, angle, angle)))
            assertMarkerPixels(geometry.name, actual)
            assertArrayEquals("${geometry.name}: existing auto orientation must be unchanged", expected, actual)
        }
    }

    @Test fun numericOrientationRemainsIndependentOfThePathDirection() {
        val geometry = geometries[1]
        for (angle in listOf(0, 37, 180)) {
            val rightward = render(document(geometry, false, sharedOrientation = angle.toString()))
            val leftward = render(document(geometry, true, sharedOrientation = angle.toString()))
            assertMarkerPixels("fixed $angle", rightward)
            assertArrayEquals("A fixed $angle-degree marker must not inherit a start reversal", rightward, leftward)
        }
    }
}
