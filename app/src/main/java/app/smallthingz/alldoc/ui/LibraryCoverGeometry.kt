package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.core.DocumentFormats

/** Stable slot policy, not authored page dimensions; Fit always retains the complete preview. */
internal fun libraryCoverAspect(name: String?, mime: String?, verifiedHash: String? = null): Float {
    // Match openIndexed: verified plain history retains its explicit raw interpretation.
    // A provisional provider's text/plain hint must not change a native presentation slot.
    if (verifiedHash != null && mime == "text/plain") return .75f
    return when (DocumentFormats.extension(DocumentFormats.routingName(name.orEmpty(), mime))) {
        "pptx", "pptm", "ppsx", "ppsm", "potx", "potm" -> 16f / 9f
        // Legacy presentations use portrait text previews; other routes keep the document slot.
        else -> .75f
    }
}
