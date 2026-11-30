package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.engine.DiagramPoint
import app.smallthingz.alldoc.engine.DiagramRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MarkdownLabelViewportTest {
    private val image = DiagramRect(10f, 40f, 410f, 240f)
    private val visible = DiagramRect(110f, 12f, 270f, 220f)

    @Test fun scrolledChildOffsetsStayRelativeToTheEntireRaster() {
        assertEquals(DiagramPoint(.25f, 0f), markdownLabelPoint(image, visible, 110f, 40f))
        assertEquals(DiagramPoint(.5f, .5f), markdownLabelPoint(image, visible, 210f, 140f))
    }

    @Test fun letterboxAndClippedPixelsCannotOwnASelection() {
        assertNull(markdownLabelPoint(image, visible, 130f, 39f))
        assertNull(markdownLabelPoint(image, visible, 109f, 110f))
        assertNull(markdownLabelPoint(image, visible, 270f, 110f))
        assertNull(markdownLabelPoint(image, visible, 130f, 220f))
        assertNull(markdownLabelPoint(image, visible, Float.NaN, 100f))
    }
}
