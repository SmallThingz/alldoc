package app.smallthingz.alldoc.engine

// Keep the threshold in sync with the producer's signed offset division.
internal const val MIN_PDF_PAPER_ROUGHNESS = 10

internal fun validPdfPaperRoughness(roughness: Int) =
    roughness == 0 || roughness in MIN_PDF_PAPER_ROUGHNESS..100
