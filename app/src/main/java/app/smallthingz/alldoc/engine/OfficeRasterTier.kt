package app.smallthingz.alldoc.engine

import app.smallthingz.alldoc.render.DocRenderCore

internal const val OFFICE_BASE_SIDE = 1400

internal fun officeRasterSide(width: Int, cachedWidth: Int, cachedHeight: Int, fallbackAspect: Float): Int {
    val needsDetail = if (cachedWidth > 0) {
        width.toLong() * maxOf(cachedWidth, cachedHeight) > OFFICE_BASE_SIDE.toLong() * cachedWidth
    } else width * maxOf(1f, fallbackAspect) > OFFICE_BASE_SIDE
    return if (needsDetail) DocRenderCore.SIDE_LIMIT else OFFICE_BASE_SIDE
}

internal fun wordFitRasterSide(width: Int, baseRasterWidth: Int): Int =
    if (width > baseRasterWidth) DocRenderCore.SIDE_LIMIT else OFFICE_BASE_SIDE

internal fun officeRasterCanServe(cachedSide: Int, requestedSide: Int, wordFit: Boolean): Boolean =
    cachedSide == requestedSide || !wordFit && cachedSide > requestedSide
