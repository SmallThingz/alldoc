package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.engine.DiagramPoint
import app.smallthingz.alldoc.engine.DiagramRect

internal fun markdownLabelPoint(image: DiagramRect, visible: DiagramRect, x: Float, y: Float): DiagramPoint? {
    val point = DiagramPoint(x, y)
    if (!image.contains(point) || !visible.contains(point) || x >= minOf(image.right, visible.right) ||
        y >= minOf(image.bottom, visible.bottom)) return null
    return DiagramPoint((x - image.left) / image.width, (y - image.top) / image.height)
}
