package app.smallthingz.alldoc.ipc

import android.os.Bundle
import app.smallthingz.alldoc.api.AllDocClient
import app.smallthingz.alldoc.core.DocumentFormats
import app.smallthingz.alldoc.core.DocumentParser
import app.smallthingz.alldoc.engine.DocumentEngine
import app.smallthingz.alldoc.engine.SheetViewport

/** Static registry only. Never touches documents, storage, sessions or worker admission. */
internal object DocumentCapabilities {
    // These are candidate worksheet inputs; the parsed session's supportsSheets remains authoritative.
    private val worksheetExtensions = DocumentFormats.all.flatMap { format ->
        when (format.id) {
            "spreadsheet" -> format.extensions.toList()
            "opendocument" -> format.extensions.filter { it in setOf("ods", "ots", "fods") }
            else -> emptyList()
        }
    }
    private val mimeTypes = DocumentFormats.intentMimeTypes.groupBy {
        checkNotNull(DocumentFormats.find(DocumentFormats.routingName("", it))).id
    }

    /** Fresh lists and nested Bundles also isolate in-process Binder callers from later replies. */
    fun snapshot(): Bundle = Bundle().apply {
        putInt("protocolVersion", AllDocClient.VERSION)
        putInt("schemaVersion", AllDocClient.CAPABILITIES_SCHEMA_VERSION)
        putString("inputIdentification", "content_verified")
        putBoolean("plainTextReader", false)
        putParcelableArrayList("formats", ArrayList(DocumentFormats.all.map { format ->
            Bundle().apply {
                putString("id", format.id)
                putStringArrayList("extensions", ArrayList(format.extensions))
                putStringArrayList("mimeTypes", ArrayList(mimeTypes[format.id].orEmpty()))
                putStringArrayList("outputs", arrayListOf("text", "json", "pagePng"))
                putString("contentScope", if (format.id == "iwork") "embeddedPreview" else "document")
            }
        }))
        putStringArrayList("worksheetExtensions", ArrayList(worksheetExtensions))
        putBundle("limits", Bundle().apply {
            putInt("sessionsTotal", DocumentApiLimits.SESSIONS_TOTAL)
            putInt("sessionsPerUid", DocumentApiLimits.SESSIONS_PER_UID)
            putInt("requestsPerSession", DocumentApiLimits.REQUESTS_PER_SESSION)
            putLong("outputBytes", DocumentApiLimits.OUTPUT_BYTES)
            putLong("cancelAfterMillis", DocumentApiLimits.CANCEL_AFTER_MILLIS)
            putLong("snapshotBytes", DocumentParser.INPUT_LIMIT.toLong())
            putLong("pdfSnapshotBytes", DocumentEngine.PDF_INPUT_LIMIT)
            putLong("textPrefixBytes", DocumentParser.TEXT_LIMIT.toLong())
            putInt("imageMinDimension", DocumentApiLimits.IMAGE_MIN)
            putInt("imageMaxDimension", DocumentApiLimits.IMAGE_MAX)
            putDouble("sheetMinScale", SheetViewport.MIN_SCALE)
            putDouble("sheetMaxScale", DocumentApiLimits.SHEET_MAX_SCALE)
            putInt("pageRegionMinDimension", DocumentApiLimits.PAGE_REGION_MIN)
            putInt("pageRegionMaxDimension", DocumentApiLimits.PAGE_REGION_MAX)
            putLong("pageRegionMaxPixels", DocumentApiLimits.PAGE_REGION_PIXELS)
        })
    }
}
