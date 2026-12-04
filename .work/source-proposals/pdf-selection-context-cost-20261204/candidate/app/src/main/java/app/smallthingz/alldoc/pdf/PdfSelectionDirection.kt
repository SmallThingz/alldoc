package app.smallthingz.alldoc.pdf

import android.os.CancellationSignal
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.PageTextScope
import app.smallthingz.alldoc.engine.PageTextSelection
import java.io.IOException
import java.util.concurrent.CancellationException
import kotlin.math.abs

/** Whole-page direction evidence only: no selection geometry or eager grapheme index. */
internal data class PdfSelectionTextContext(val text: String, val complete: Boolean, val scope: PageTextScope) {
    init { require(text.length <= PageText.MAX_CHARACTERS) { "PDF selection context exceeds its text limit" } }
}

/**
 * Some platform result conversions discard the native direction bit. Repair only a single,
 * unambiguous RTL run when its real endpoints and complete page metadata agree. This never
 * invents an endpoint, changes selected text/bounds, or replaces a native true direction.
 */
internal fun pdfSelectionDirection(
    source: PageTextSelection,
    nativePoints: Boolean,
    pageWidth: Int,
    pageHeight: Int,
    signal: CancellationSignal,
    pageText: () -> PdfSelectionTextContext,
): PageTextSelection {
    signal.throwIfCanceled()
    if (source.start.platformIsRtl == null || source.end.platformIsRtl == null ||
        source.start.isRtl && source.end.isRtl || !nativePoints || pageWidth <= 0 || pageHeight <= 0) return source

    // A selected substring alone cannot resolve mixed runs, digits, neutrals, or embeddings.
    // An initial combining mark also depends on context outside the selected range.
    var strong = false
    var at = 0
    while (at < source.text.length) {
        signal.throwIfCanceled()
        val scalar = source.text.codePointAt(at)
        if (scalar == 0x061c || scalar in 0x200e..0x200f ||
            scalar in 0x202a..0x202e || scalar in 0x2066..0x2069) return source
        when (Character.getDirectionality(scalar)) {
            Character.DIRECTIONALITY_RIGHT_TO_LEFT, Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC -> strong = true
            Character.DIRECTIONALITY_NONSPACING_MARK -> if (!strong) return source
            else -> return source
        }
        at += Character.charCount(scalar)
    }
    if (!strong || source.boxes.isEmpty() || source.boxes.any {
            it.start != 0 || it.end != source.text.length
        }) return source

    // Require one native horizontal line and a right-to-left native point pair. Rotated,
    // reversed, index-only, or disjoint geometry stays authoritative and unmodified.
    val lineTop = source.boxes.maxOf { it.top }
    val lineBottom = source.boxes.minOf { it.bottom }
    val lineLeft = source.boxes.minOf { it.left }
    val lineRight = source.boxes.maxOf { it.right }
    val roundingX = 1f / pageWidth
    val rounding = 1f / pageHeight // The public platform boundary uses integer PDF points.
    if (lineBottom <= lineTop || source.start.x <= source.end.x ||
        abs(source.start.y - source.end.y) > rounding ||
        source.start.x !in lineLeft - roundingX..lineRight + roundingX ||
        source.end.x !in lineLeft - roundingX..lineRight + roundingX ||
        source.start.y !in lineTop - rounding..lineBottom + rounding ||
        source.end.y !in lineTop - rounding..lineBottom + rounding) return source

    // Read lazily only for the rare candidate above. A control outside the selected word can
    // change its resolved direction; incomplete metadata cannot establish its absence.
    val context = try {
        pageText()
    } catch (_: IOException) {
        signal.throwIfCanceled()
        return source
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: IllegalStateException) {
        signal.throwIfCanceled()
        return source
    }
    signal.throwIfCanceled()
    if (!context.complete || context.scope != PageTextScope.WHOLE_PAGE || context.text.isEmpty()) return source
    at = 0
    while (at < context.text.length) {
        signal.throwIfCanceled()
        val scalar = context.text.codePointAt(at)
        if (scalar == 0x061c || scalar in 0x200e..0x200f ||
            scalar in 0x202a..0x202e || scalar in 0x2066..0x2069) return source
        at += Character.charCount(scalar)
    }
    signal.throwIfCanceled()
    return source.copy(start = source.start.copy(isRtl = true), end = source.end.copy(isRtl = true))
}
