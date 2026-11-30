package app.smallthingz.alldoc.fonts

import app.smallthingz.alldoc.core.takeScalarSafe
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.Locale

/** Maps observed layout faces, without claiming complete document or glyph-fallback coverage. */
internal fun documentFontReport(usage: DocumentFontUsage, snapshotId: String, title: String,
    authoredSlides: Boolean = false, preferredPage: Int = usage.page):
    Pair<DocumentFontDocumentState, Map<String, DocumentFontRequest>> {
    data class Request(val family: String, val weight: Int, val italic: Boolean)
    val groups = usage.observations.distinct().groupBy {
        Request(it.requestedFamily.trim().lowercase(Locale.ROOT), it.requestedWeight, it.requestedItalic)
    }
    val missing = ArrayList<DocumentFontMissingFace>()
    val requests = linkedMapOf<String, DocumentFontRequest>()
    groups.entries.sortedWith(compareBy({ it.key.family }, { it.key.weight }, { it.key.italic })).forEach { (request, faces) ->
        val resolutions = faces.map { face ->
            val resolved = face.resolvedFamily.trim().lowercase(Locale.ROOT)
            val knownFamilies = request.family.isNotEmpty() && resolved.isNotEmpty()
            val knownWeights = request.weight in 1..1000 && face.resolvedWeight in 1..1000
            val relationship = when {
                face.familyMatch == DocumentFontFamilyMatch.SUBSTITUTE ||
                    face.faceMatch == DocumentFontFaceMatch.SYNTHESIZED_OR_DIFFERENT ||
                    face.synthesizedBold == true || face.synthesizedItalic == true ->
                    DocumentFontMatch.SUBSTITUTE
                face.familyMatch == DocumentFontFamilyMatch.EXACT_NAME &&
                    face.faceMatch == DocumentFontFaceMatch.EXACT_ATTRIBUTES &&
                    knownFamilies && request.family == resolved && knownWeights && request.weight == face.resolvedWeight &&
                    request.italic == face.resolvedItalic && face.synthesizedBold == false && face.synthesizedItalic == false ->
                    DocumentFontMatch.EXACT
                else -> DocumentFontMatch.UNKNOWN
            }
            DocumentFontResolution(relationship, face.resolvedFamily.trim().ifEmpty { null }, face.resolvedStyle.trim().ifEmpty { null })
        }.distinct().sortedWith(compareBy({ it.match }, { it.family }, { it.style }))
        val match = when {
            resolutions.any { it.match == DocumentFontMatch.SUBSTITUTE } -> DocumentFontMatch.SUBSTITUTE
            resolutions.any { it.match == DocumentFontMatch.UNKNOWN } -> DocumentFontMatch.UNKNOWN
            else -> DocumentFontMatch.EXACT
        }
        if (match == DocumentFontMatch.EXACT) return@forEach
        val encoded = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { output ->
                val family = request.family.toByteArray(Charsets.UTF_8)
                output.writeInt(family.size)
                output.write(family)
                output.writeInt(request.weight)
                output.writeBoolean(request.italic)
            }
        }.toByteArray()
        val id = MessageDigest.getInstance("SHA-256").digest(encoded).toHexString()
        val family = faces.map { it.requestedFamily.trim() }.distinct().sorted().first()
        val weight = when (request.weight) { 400 -> "Regular"; 700 -> "Bold"; in 1..1000 -> "Weight ${request.weight}"; else -> "Unknown weight" }
        val style = weight + if (request.italic) " Italic" else ""
        missing += DocumentFontMissingFace(id, family, style,
            resolvedFamily = resolutions.singleOrNull()?.family, resolvedStyle = resolutions.singleOrNull()?.style,
            match = match, mixedResolutions = if (resolutions.size > 1) resolutions else emptyList())
        if (match == DocumentFontMatch.SUBSTITUTE && request.family.isNotEmpty() && request.weight in 1..1000) {
            requests[id] = DocumentFontRequest(family, request.weight, request.italic)
        }
    }
    val unit = if (authoredSlides) "slide" else "page"
    val heading = if (authoredSlides) "Slide" else "Page"
    val exactPage = usage.page == preferredPage
    val scope = if (exactPage) "Fonts reported for $unit ${usage.page.toLong() + 1}."
        else "Available font report: $unit ${usage.page.toLong() + 1}. A font report for $unit ${preferredPage.toLong() + 1} is not available."
    val summary = "$scope Other ${unit}s may use additional fonts." +
        if (usage.truncated) " Partial report." else ""
    val detail = "Some individual characters or symbols may use fonts that are not listed here." +
        if (usage.truncated) " This $unit's font list is incomplete." else ""
    val compactScope = if (exactPage) heading else "Observed $unit"
    val compactDetail = "$compactScope ${usage.page.toLong() + 1} · font report" +
        if (usage.truncated) " · partial report" else ""
    val layoutFaces = usage.observations.distinctBy {
        listOf(it.sha256, it.collectionIndex, it.resolvedFamily, it.resolvedStyle, it.synthesizedBold, it.synthesizedItalic)
    }
    val layoutMatchDetails = layoutFaces.take(6).map { face ->
        val name = listOf(face.resolvedFamily, face.resolvedStyle).map { it.trim().takeScalarSafe(80) }
            .filter(String::isNotBlank).joinToString(" · ")
        val bold = face.synthesizedBold?.let { if (it) "yes" else "no" } ?: "unknown"
        val italic = face.synthesizedItalic?.let { if (it) "yes" else "no" } ?: "unknown"
        val variationTable = when (face.hasFvar) { true -> "Present"; false -> "Absent"; null -> "Unknown" }
        "Layout match · $name\n" +
            "SHA-256 ${face.sha256}\nFace index ${face.collectionIndex}\n" +
            "Synthetic bold $bold · Synthetic italic $italic\nVariation table (fvar) · $variationTable"
    } + if (layoutFaces.size > 6) listOf("Additional layout matches are omitted from these details.") else emptyList()
    return DocumentFontDocumentState(snapshotId, title, DocumentFontReportStatus.AVAILABLE,
        missing.toList(), detail, compactDetail, summary, layoutMatchDetails = layoutMatchDetails) to requests.toMap()
}
