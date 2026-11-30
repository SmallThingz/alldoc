package app.smallthingz.alldoc.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Tests the real AndroidSVG inline parser without constructing an Android Canvas. */
class DiagramInlinePriorityTest {
    private val element = Class.forName("com.caverock.androidsvg.SVG\$SvgElementBase")
    private val newGroup = Class.forName("com.caverock.androidsvg.SVG\$Group")
        .getDeclaredConstructor().apply { isAccessible = true }
    private val parse = Class.forName("com.caverock.androidsvg.SVGParser")
        .getDeclaredMethod("parseStyle", element, String::class.java).apply { isAccessible = true }
    private val style = element.getDeclaredField("style").apply { isAccessible = true }
    private val shadow = "drop-shadow(1px 2px 2px rgba(185,185,185,1))"

    @Test fun inlineNoneAndShadowKeepTheirTypedMeaningWithPriority() {
        for (value in listOf("none!important", "none ! IMPORTANT", "none/* opt */! /*\n comment */ important")) {
            val disabled = parsed("opacity:1!important;filter:$value;fill:#333!important")
            assertNull(field(disabled, "filter"))
            assertNull(field(disabled, "cssShadow"))
            assertNotNull(field(disabled, "fill"))
            assertEquals(field(parsed("filter:none"), "specifiedFlags"),
                field(parsed("filter:$value"), "specifiedFlags"))
        }
        val precedingPriority = parsed("filter:none!important;filter:$shadow")
        assertNull(field(precedingPriority, "filter"))
        assertNull(field(precedingPriority, "cssShadow"))
        val filtered = parsed("filter:none!important;filter:$shadow!important")
        assertNull(field(filtered, "filter"))
        assertNotNull(field(filtered, "cssShadow"))
        assertEquals("#label!important", field(parsed("filter:url('#label!important')!important"), "filter"))
        assertEquals("#label/*inside*/", field(parsed("filter:url('#label/*inside*/')!important"), "filter"))
    }

    @Test fun priorityDoesNotAdmitInvalidOrExternalFilters() {
        for (value in listOf("none!important trailing", "none !important !important", "none !im/**/portant",
            "url(https://example.invalid/filter)!important", "$shadow blur(2px)!important",
            "url('https://example.invalid/x;filter:none!important;tail')",
            "url(https://example.invalid/x;filter:none!important;tail)")) {
            val invalid = parsed("filter:$value")
            assertEquals(value, "", field(invalid, "filter"))
            assertNull(value, field(invalid, "cssShadow"))
        }
    }

    private fun parsed(declarations: String): Any {
        val group = newGroup.newInstance()
        parse.invoke(null, group, declarations)
        return requireNotNull(style.get(group))
    }

    private fun field(owner: Any, name: String): Any? =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)
}
