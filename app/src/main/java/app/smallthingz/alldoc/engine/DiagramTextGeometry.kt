package app.smallthingz.alldoc.engine

import app.smallthingz.alldoc.core.textWordRange
import org.json.JSONObject
import java.io.IOException
import java.util.Collections

internal data class DiagramTextViewBox(val minX: Float, val minY: Float, val width: Float, val height: Float)

/** Measured emitted labels in the order established by their owning renderer. */
internal class DiagramTextGeometry private constructor(
    val status: Status,
    val order: Order,
    val pageText: PageText?,
    val viewBox: DiagramTextViewBox?,
    reasons: List<String>,
    val classViewport: ClassViewport? = null,
    val minVectorGap: Double? = null,
    val viewportClip: ViewportClip? = null,
    val completeMinVectorGap: Double? = null,
) {
    internal data class ClipCheck(val origin: DiagramPoint, val ink: DiagramRect, val local: DiagramRect? = null)
    internal data class ViewportClip(val gap: Double, val checks: Map<String, ClipCheck>)

    fun withDotCompleteViewport(value: JSONObject?, request: DiagramLayoutRequest?, usage: DiagramFontUsage?, vector: DiagramSvgPayload): DiagramTextGeometry {
        val plan = request?.fontPlan ?: return this
        if (request.engine != "dot" || request.selectionMode != DiagramSelectionMode.SELECTION || usage == null || status != Status.PARTIAL ||
            order != Order.PAINT_ORDER || reasons != listOf("coverage_unverified") || value?.opt("version") != 1 || value.length() != 3) return this
        val gap = (value.opt("minVectorGap") as? Number)?.toDouble() ?: return this
        if (!gap.isFinite() || gap <= 0 || !vector.matchesSha256(value.optString("svgSha256"))) return this
        try { usage.requirePlan(plan) } catch (_: IOException) { return this }
        return DiagramTextGeometry(status, order, pageText, viewBox, reasons, completeMinVectorGap = gap)
    }

    fun withViewportClip(value: JSONObject?, mindmap: Boolean = false): DiagramTextGeometry {
        if (if (mindmap) order != Order.PAINT_ORDER || minVectorGap == null else order != Order.KANBAN_ORDER)
            throw IOException("Unrequested label viewport geometry")
        val page = pageText ?: return this
        val directGap = minVectorGap ?: return this
        if (value?.opt("version") != 1) return this
        val gap = (value.opt("minVectorGap") as? Number)?.toDouble() ?: return this
        val rows = value.optJSONArray("checks") ?: return this
        if (!gap.isFinite() || gap <= directGap || rows.length() !in 1..16 ||
            rows.length() != 1 + page.text.count { it == '\n' }) return this
        val checks = readClipChecks(rows) { id, index ->
            if (mindmap) id == "mindmap-foreignobject-label-$index" else KANBAN_LABEL_ID.matches(id)
        } ?: return this
        return DiagramTextGeometry(status, order, page, viewBox, reasons, minVectorGap = directGap,
            viewportClip = ViewportClip(gap, checks))
    }

    private fun readClipChecks(rows: org.json.JSONArray, math: Boolean = false,
        validId: (String, Int) -> Boolean): Map<String, ClipCheck>? {
        val checks = LinkedHashMap<String, ClipCheck>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: return null
            val id = row.opt("owner") as? String ?: return null
            if (!validId(id, i) || id in checks) return null
            fun coordinates(key: String, count: Int): FloatArray? {
                val array = row.optJSONArray(key) ?: return null
                if (array.length() != count) return null
                return FloatArray(count) { j ->
                    val n = (array.opt(j) as? Number)?.toDouble() ?: return null
                    if (!n.toFloat().isFinite() || key != "localBounds" && n !in 0.0..1.0) return null
                    n.toFloat()
                }
            }
            val o = coordinates("origin", 2) ?: return null
            val r = coordinates("bounds", 4) ?: return null
            if (r[0] < o[0] || r[1] < o[1] || r[0] >= r[2] || r[1] >= r[3]) return null
            val local = if (math) {
                val b = coordinates("localBounds", 4) ?: return null
                if (b[0] >= b[2] || b[1] >= b[3] || !(b[2]-b[0]).isFinite() || !(b[3]-b[1]).isFinite()) return null
                DiagramRect(b[0], b[1], b[2], b[3])
            } else null
            checks[id] = ClipCheck(DiagramPoint(o[0], o[1]), DiagramRect(r[0], r[1], r[2], r[3]), local)
        }
        return Collections.unmodifiableMap(checks)
    }

    internal data class ClassCheck(val owner: String, val bounds: DiagramRect)
    internal data class ClassViewport(val geometry: DiagramTextGeometry, val minVectorGap: Double, val checks: List<ClassCheck>)

    enum class ViewportFamily(val wireKey: String) {
        CLASS("classViewportSelection"), ER("erViewportSelection"), FLOW("flowViewportInventory"), STATE("stateViewportSelection"), FLOW_MATH("flowMathViewportSelection"),
        USECASE("usecaseViewportSelection")
    }

    fun withNodeViewport(value: JSONObject?, request: DiagramLayoutRequest?, family: ViewportFamily,
        vector: DiagramSvgPayload? = null, rasterFontsUnused: Boolean? = null): DiagramTextGeometry {
        val header = request?.source?.trimStart()?.lineSequence()?.firstOrNull()?.trimEnd()
        val sourceBound = family == ViewportFamily.FLOW_MATH || family == ViewportFamily.USECASE
        val supported = when (family) {
            ViewportFamily.CLASS -> header == "classDiagram"
            ViewportFamily.ER -> header == "erDiagram"
            ViewportFamily.FLOW -> isInventoryFlowHeader(header)
            ViewportFamily.FLOW_MATH, ViewportFamily.USECASE -> true
            ViewportFamily.STATE -> isStateHeader(header)
        }
        if (request?.engine != "mermaid" || request.selectionMode != DiagramSelectionMode.SELECTION ||
            request.fontPlan == null || !sourceBound && request.source.contains("%%{") || !supported)
            throw IOException("The diagram returned unrequested node viewport geometry.")
        if (value == null) return this
        if (sourceBound) {
            // The worker certifies the typed diagram model and its paint. Bind the exact original
            // bytes without reinterpreting Mermaid directives or front matter on Android.
            val sourceHash = java.security.MessageDigest.getInstance("SHA-256")
                .digest(request.source.toByteArray(Charsets.UTF_8)).toHexString()
            if (value.opt("sourceSha256") != sourceHash) return this
        }
        return try { readNodeViewport(value, request, family, vector, rasterFontsUnused) } catch (_: IOException) { this }
    }

    private fun readNodeViewport(value: JSONObject, request: DiagramLayoutRequest, family: ViewportFamily,
        vector: DiagramSvgPayload?, rasterFontsUnused: Boolean?): DiagramTextGeometry {
        fun invalid(): Nothing = throw IOException("Invalid node viewport selection")
        if (value.opt("version") != 1 || order != Order.PAINT_ORDER) invalid()
        if (family == ViewportFamily.STATE) {
            // All labels may precede a later shadowed end marker. The actual raster owns their visibility.
            if (status != Status.UNAVAILABLE || pageText != null || viewBox != null ||
                reasons.toSet() != setOf("coverage_unverified", "no_supported_visible_labels", "unsupported_label_paint")) invalid()
        } else if (status != Status.PARTIAL || pageText == null || viewBox == null) invalid()
        val candidate = if (family == ViewportFamily.FLOW_MATH) {
            if (reasons != listOf("coverage_unverified") || value.opt("completeWhenClear") != true) invalid()
            val measured = read(value.optJSONObject("geometry") ?: invalid(), request, family)
            val selected = measured.pageText ?: invalid()
            val clips = value.optJSONArray("clips") ?: invalid()
            if (measured.order != Order.FLOW_MATH_ORDER || measured.viewBox != viewBox || measured.status != Status.PARTIAL ||
                measured.reasons != reasons || selected.mathStructure?.spanCount != clips.length()) invalid()
            val checks = readClipChecks(clips, math = true) { id, _ -> MATH_OWNER.matches(id) } ?: invalid()
            val gap = (value.opt("minVectorGap") as? Number)?.toDouble() ?: invalid()
            if (!gap.isFinite() || gap <= 0.0) invalid()
            DiagramTextGeometry(Status.AVAILABLE, measured.order, selected.copy(complete = true), viewBox, emptyList(),
                viewportClip = ViewportClip(gap, checks))
        } else if (family == ViewportFamily.STATE) {
            if (value.opt("completeWhenClear") != true) invalid()
            val measured = read(value.optJSONObject("geometry") ?: invalid(), request, family)
            if (measured.order != Order.STATE_ORDER || measured.pageText == null || measured.viewBox == null ||
                measured.status != Status.PARTIAL || measured.reasons != listOf("coverage_unverified")) invalid()
            DiagramTextGeometry(Status.AVAILABLE, measured.order, measured.pageText.copy(complete = true), measured.viewBox, emptyList())
        } else if (family == ViewportFamily.FLOW) {
            // The worker certifies these exact measured occurrences, conditional on this raster's later shadows.
            if (reasons != listOf("coverage_unverified") || value.has("geometry")) invalid()
            DiagramTextGeometry(Status.AVAILABLE, order, requireNotNull(pageText).copy(complete = true), viewBox, emptyList())
        } else {
            val er = family == ViewportFamily.ER
            if (family == ViewportFamily.USECASE && (value.has("completeWhenClear") || value.has("completeMinVectorGap"))) invalid()
            val measured = read(value.optJSONObject("geometry") ?: invalid(), request, family, vector, rasterFontsUnused)
            if (measured.order != (if (er) Order.ER_ORDER else Order.PAINT_ORDER) || measured.status != Status.PARTIAL ||
                measured.pageText == null || measured.reasons != listOf("coverage_unverified") || measured.viewBox != viewBox) invalid()
            val completeGap = (value.opt("completeMinVectorGap") as? Number)?.toDouble()
            val certified = er && value.opt("completeWhenClear") == true && completeGap != null && completeGap.isFinite() && completeGap > 0.0
            val rowCount = if (certified) measured.pageText.text.count { it == '\n' } + 1 else 0
            val entityCount = (rowCount + 1) / 2
            // Every earlier caption and title must be checked against every later entity shell.
            val expectedChecks = 3L * entityCount * (entityCount - 1) / 2
            if (certified && entityCount >= 2 && rowCount == 2 * entityCount - 1 &&
                value.optJSONArray("checks")?.length()?.toLong() == expectedChecks) {
                DiagramTextGeometry(measured.status, measured.order, measured.pageText, measured.viewBox, measured.reasons,
                    completeMinVectorGap = completeGap)
            } else measured
        }
        val gap = (value.opt("minVectorGap") as? Number)?.toDouble() ?: invalid()
        if (!gap.isFinite() || gap <= 0.0) invalid()
        val array = value.optJSONArray("checks") ?: invalid()
        if (array.length() !in 1..32) invalid()
        val checks = LinkedHashSet<ClassCheck>()
        for (i in 0 until array.length()) {
            val check = array.optJSONObject(i) ?: invalid()
            val id = check.opt("owner") as? String ?: invalid()
            if (family == ViewportFamily.USECASE) {
                val note = USECASE_NOTE_OWNER.matchEntire(id)?.groupValues?.get(1)?.toIntOrNull() ?: invalid()
                if (note !in 0..127) invalid()
            } else {
                val idFamily = when {
                    id.startsWith("merman-state-") -> ViewportFamily.STATE
                    id.startsWith("merman-entity-") -> ViewportFamily.ER
                    id.startsWith("merman-merman-flowchart-document-node-") -> ViewportFamily.FLOW
                    else -> ViewportFamily.CLASS
                }
                if (idFamily != (if (family == ViewportFamily.FLOW_MATH) ViewportFamily.FLOW else family) ||
                    !id.startsWith("merman-") || id.length !in 8..256 || id.any(Char::isISOControl)) invalid()
            }
            val rect = check.optJSONArray("bounds") ?: invalid()
            if (rect.length() != 4) invalid()
            val c = FloatArray(4) { j ->
                val n = (rect.opt(j) as? Number)?.toDouble() ?: invalid()
                if (!n.isFinite() || n !in 0.0..1.0) invalid()
                n.toFloat()
            }
            if (c[0] >= c[2] || c[1] >= c[3] || !checks.add(ClassCheck(id, DiagramRect(c[0], c[1], c[2], c[3])))) invalid()
        }
        return DiagramTextGeometry(status, order, pageText, viewBox, reasons,
            ClassViewport(candidate, gap, Collections.unmodifiableList(checks.toList())))
    }

    enum class Status { AVAILABLE, PARTIAL, UNAVAILABLE }
    enum class Order { PAINT_ORDER, SEQUENCE_ORDER, KANBAN_ORDER, PIE_ORDER, GANTT_ORDER, FLOW_MATH_ORDER, ER_ORDER, STATE_ORDER, MATH_ORDER }
    val scope: PageTextScope = PageTextScope.RENDERED_LABELS
    val reasons: List<String> = Collections.unmodifiableList(ArrayList(reasons))

    // Conservative cache accounting for strings, immutable rectangles and derived selection
    // indexes. This is a retention budget, not a measurement of the VM's object layout.
    val retainedBytes: Long = (classViewport?.let { candidate ->
        candidate.geometry.retainedBytes + candidate.checks.sumOf { 128L + it.owner.length * 2L }
    } ?: 0L) + (viewportClip?.checks?.size ?: 0) * 192L + 128L + this.reasons.sumOf { 32L + it.length.toLong() * 2L } +
        (pageText?.let { 128L + (it.mathStructure?.retainedUnits ?: 0) * 2L + it.text.length.toLong() * 10L +
            (it.boxes.size.toLong() + it.glyphs.size.toLong() * 2L) * 96L } ?: 0L)

    companion object {
        fun isGanttSource(source: String) = source.trimStart { it.isWhitespace() || it == '\u0085' }
            .substringBefore('\n').trimEnd { it.isWhitespace() || it == '\u0085' } == "gantt" && !source.contains("%%{")

        fun isPieSource(source: String): Boolean {
            if (source.contains("%%{")) return false
            val header = source.lineSequence().map { line -> line.trim { it.isWhitespace() || it == '\u0085' } }
                .firstOrNull { it.isNotEmpty() && !it.startsWith("%%") } ?: return false
            return header.takeWhile { !it.isWhitespace() && it != '\u0085' }.lowercase(java.util.Locale.ROOT) == "pie"
        }

        private val MATH_OWNER = Regex("merman-prepared-math-[0-9]{1,6}")
        private val USECASE_NOTE_OWNER = Regex("usecase-usecase-note-(0|[1-9][0-9]{0,2})")
        fun isStateHeader(header: String?): Boolean = header == "stateDiagram" || header == "stateDiagram-v2"

        fun isInventoryFlowHeader(header: String?): Boolean = when (header) {
            "flowchart LR", "flowchart TB", "flowchart TD" -> true
            else -> false
        }

        private val KANBAN_LABEL_ID = Regex("merman-foreignobject-label-[0-9]{1,6}")
        private val REASON = Regex("[a-z][a-z0-9_]*")

        fun read(value: JSONObject, owner: DiagramLayoutRequest? = null, vector: DiagramSvgPayload? = null, rasterFontsUnused: Boolean? = null): DiagramTextGeometry =
            read(value, owner, null, vector, rasterFontsUnused)

        fun readConfiguredFlow(value: JSONObject, owner: DiagramLayoutRequest?, usage: DiagramFontUsage?): DiagramTextGeometry {
            val plan = owner?.fontPlan ?: throw IOException("Missing configured Flow font plan")
            if (owner.engine != "mermaid" || owner.selectionMode != DiagramSelectionMode.SELECTION ||
                !owner.source.trimStart { it.isWhitespace() || it == '\u0085' }.startsWith("%%{") ||
                usage?.rasterFontsUnused != true || value.length() != 3 || value.opt("version") != 1)
                throw IOException("Invalid configured Flow owner")
            usage.requirePlan(plan)
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(owner.source.toByteArray(Charsets.UTF_8)).toHexString()
            val wire = value.optJSONObject("geometry") ?: throw IOException("Missing configured Flow geometry")
            if (value.opt("sourceSha256") != digest || wire.has("configuredMindmapSourceSha256") ||
                wire.opt("status") != "available" || wire.opt("order") != "PAINT_ORDER") throw IOException("Invalid configured Flow geometry")
            return read(wire, owner, null, configuredFlow = true)
        }

        private fun read(value: JSONObject, owner: DiagramLayoutRequest?, viewportFamily: ViewportFamily?,
            vector: DiagramSvgPayload? = null, rasterFontsUnused: Boolean? = null, configuredFlow: Boolean = false): DiagramTextGeometry {
            fun invalid(): Nothing = throw IOException("The diagram selection geometry is invalid")
            val encoded = value.toString()
            if (encoded.length > NativeDiagramOutput.MAX_METADATA_BYTES ||
                encoded.toByteArray(Charsets.UTF_8).size > NativeDiagramOutput.MAX_METADATA_BYTES) invalid()
            if (value.opt("version") != 1 || value.opt("scope") != "RENDERED_LABELS") invalid()
            val order = when (value.opt("order")) {
                "PAINT_ORDER" -> Order.PAINT_ORDER
                "MATH_ORDER" -> {
                    if (owner?.engine != "math" || owner.selectionMode != DiagramSelectionMode.SELECTION || owner.fontPlan != null) invalid()
                    Order.MATH_ORDER
                }
                "GANTT_ORDER" -> {
                    if (owner?.engine != "mermaid" || owner.selectionMode != DiagramSelectionMode.SELECTION ||
                        owner.fontPlan == null || !isGanttSource(owner.source)) invalid()
                    Order.GANTT_ORDER
                }
                "PIE_ORDER" -> {
                    if (owner?.engine != "mermaid" || owner.selectionMode != DiagramSelectionMode.SELECTION ||
                        owner.fontPlan == null || !isPieSource(owner.source)) invalid()
                    Order.PIE_ORDER
                }
                "FLOW_MATH_ORDER" -> if (viewportFamily == ViewportFamily.FLOW_MATH) Order.FLOW_MATH_ORDER else invalid()
                "ER_ORDER" -> if (viewportFamily == ViewportFamily.ER) Order.ER_ORDER else invalid()
                "STATE_ORDER" -> if (viewportFamily == ViewportFamily.STATE) Order.STATE_ORDER else invalid()
                "SEQUENCE_ORDER", "KANBAN_ORDER" -> {
                    val kanban = value.opt("order") == "KANBAN_ORDER"
                    val requiredHeader = if (kanban) "kanban" else "sequenceDiagram"
                    if (owner?.engine != "mermaid" || owner.selectionMode != DiagramSelectionMode.SELECTION ||
                        owner.fontPlan == null || owner.source.contains("%%{") ||
                        owner.source.trimStart { it.isWhitespace() || it == '\u0085' }.substringBefore('\n')
                            .trimEnd { it.isWhitespace() || it == '\u0085' } != requiredHeader) invalid()
                    if (kanban) Order.KANBAN_ORDER else Order.SEQUENCE_ORDER
                }
                else -> invalid()
            }
            val status = when (value.opt("status")) {
                "available" -> Status.AVAILABLE
                "partial" -> Status.PARTIAL
                "unavailable" -> Status.UNAVAILABLE
                else -> invalid()
            }
            val selectedMindmap = owner?.engine == "mermaid" && owner.fontPlan != null &&
                owner.selectionMode == DiagramSelectionMode.SELECTION && !owner.source.contains("%%{") &&
                owner.source.trimStart { it.isWhitespace() || it == '\u0085' }.lineSequence().firstOrNull()?.trimEnd() == "mindmap"
            val configuredMindmap = if (value.has("configuredMindmapSourceSha256")) {
                if (owner?.engine != "mermaid" || owner.selectionMode != DiagramSelectionMode.SELECTION || owner.fontPlan == null ||
                    !owner.source.trimStart { it.isWhitespace() || it == '\u0085' }.startsWith("%%{") || viewportFamily != null ||
                    status != Status.AVAILABLE || order != Order.PAINT_ORDER) invalid()
                val digest = java.security.MessageDigest.getInstance("SHA-256").digest(owner.source.toByteArray(Charsets.UTF_8)).toHexString()
                if (value.opt("configuredMindmapSourceSha256") != digest) invalid()
                true
            } else false
            val completeMindmap = (selectedMindmap || configuredMindmap) && status == Status.AVAILABLE && order == Order.PAINT_ORDER
            val minVectorGap = if (order == Order.KANBAN_ORDER || order == Order.PIE_ORDER || order == Order.GANTT_ORDER || completeMindmap || configuredFlow) {
                if (status != Status.AVAILABLE || viewportFamily != null) invalid()
                val gap = (value.opt("minVectorGap") as? Number)?.toDouble() ?: invalid()
                if (!gap.isFinite() || gap <= 0.0) invalid()
                gap
            } else {
                if (value.has("minVectorGap")) invalid()
                null
            }
            if ((order == Order.MATH_ORDER) != value.has("mathGroups") || (order == Order.MATH_ORDER) != value.has("mathBreaks") ||
                owner?.engine == "math" && status != Status.UNAVAILABLE && order != Order.MATH_ORDER ||
                value.has("mathRows") && (order != Order.MATH_ORDER || value.optJSONArray("mathRows") == null)) invalid()
            if ((order == Order.FLOW_MATH_ORDER) != value.has("mathSpans")) invalid()
            val reasonValues = value.optJSONArray("reasons") ?: invalid()
            val reasons = ArrayList<String>(reasonValues.length())
            val distinctReasons = HashSet<String>()
            for (index in 0 until reasonValues.length()) {
                val reason = reasonValues.opt(index) as? String ?: invalid()
                if (!REASON.matches(reason) || !distinctReasons.add(reason)) invalid()
                reasons.add(reason)
            }
            if ((status == Status.AVAILABLE) != reasons.isEmpty()) invalid()
            val softWrapSeparators = if (value.has("usecaseSoftWraps")) {
                if ((viewportFamily != null && viewportFamily != ViewportFamily.USECASE) ||
                    owner?.engine != "mermaid" || owner.selectionMode != DiagramSelectionMode.SELECTION ||
                    owner.fontPlan == null || order != Order.PAINT_ORDER || status != Status.PARTIAL ||
                    reasons != listOf("coverage_unverified") ||
                    rasterFontsUnused != true || vector?.hasUsecaseRoot() != true) invalid()
                val proof = value.optJSONObject("usecaseSoftWraps") ?: invalid()
                val sourceHash = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(owner.source.toByteArray(Charsets.UTF_8)).toHexString()
                if (proof.opt("version") != 1 || proof.opt("sourceSha256") != sourceHash) invalid()
                proof.optJSONArray("separators") ?: invalid()
            } else null
            if (status == Status.UNAVAILABLE) {
                if (order != Order.PAINT_ORDER || value.has("text") || value.has("clusters") || value.has("viewBox")) invalid()
                return DiagramTextGeometry(status, order, null, null, reasons)
            }
            val viewport = value.optJSONArray("viewBox") ?: invalid()
            if (viewport.length() != 4) invalid()
            fun dimension(index: Int): Float {
                val number = (viewport.opt(index) as? Number)?.toDouble() ?: invalid()
                if (!number.isFinite()) invalid()
                return number.toFloat().also { if (!it.isFinite()) invalid() }
            }
            val viewBox = DiagramTextViewBox(dimension(0), dimension(1), dimension(2), dimension(3))
            if (viewBox.width <= 0f || viewBox.height <= 0f) invalid()
            val text = value.opt("text") as? String ?: invalid()
            if (text.isEmpty() || text.length > PageText.MAX_CHARACTERS || !validUnicode(text)) invalid()
            val rows = value.optJSONArray("clusters") ?: invalid()
            if (rows.length() !in 1..PageText.MAX_GLYPHS) invalid()
            if (softWrapSeparators != null && softWrapSeparators.length() !in 1..minOf(127, rows.length() - 1)) invalid()
            val clusters = ArrayList<TextBox>(rows.length())
            var previousEnd = 0
            var nextSoftWrap = 0
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: invalid()
                fun integer(key: String): Int {
                    val number = row.opt(key)
                    val result = when (number) {
                        is Int -> number.toLong()
                        is Long -> number
                        else -> invalid()
                    }
                    if (result !in 0..text.length.toLong()) invalid()
                    return result.toInt()
                }
                fun coordinate(key: String): Float {
                    val number = (row.opt(key) as? Number)?.toDouble() ?: invalid()
                    if (!number.isFinite() || number !in 0.0..1.0) invalid()
                    return number.toFloat()
                }
                val start = integer("start")
                val end = integer("end")
                val rtl = row.opt("rtl") as? Boolean ?: invalid()
                if (start < previousEnd || end <= start || splitsSurrogate(text, start) ||
                    splitsSurrogate(text, end)) invalid()
                val box = TextBox(start, end, coordinate("left"), coordinate("top"),
                    coordinate("right"), coordinate("bottom"), resolvedRtl = rtl)
                if (box.right <= box.left || box.bottom <= box.top) invalid()
                if ((previousEnd until start).any { text[it] != '\n' }) {
                    // A proved wrap contributes its authored space to Copy, without a hit box.
                    val previous = clusters.lastOrNull() ?: invalid()
                    if (softWrapSeparators?.opt(nextSoftWrap) != previousEnd || start != previousEnd + 1 ||
                        text[previousEnd] != ' ' || !isAsciiGraphic(text[previousEnd - 1]) || !isAsciiGraphic(text[start]) ||
                        previous.bottom >= box.top) invalid()
                    nextSoftWrap++
                }
                clusters.add(box)
                previousEnd = end
            }
            // Every certified wrap must have been consumed between adjacent measured fragments.
            if (nextSoftWrap != (softWrapSeparators?.length() ?: 0) ||
                (previousEnd until text.length).any { text[it] != '\n' }) invalid()
            val math = if (order == Order.MATH_ORDER) MathSelectionStructure.read(value.optJSONArray("mathGroups") ?: invalid(), value.optJSONArray("mathBreaks") ?: invalid(), text, clusters, value.optJSONArray("mathRows"))
                else if (order == Order.FLOW_MATH_ORDER) MathSelectionStructure.readSpans(value.optJSONArray("mathSpans") ?: invalid(), text, clusters)
                else null
            val glyphs: List<TextBox>
            val words: List<TextBox>
            if (order == Order.MATH_ORDER) {
                glyphs = clusters
                words = clusters
            } else {
                val graphemes = TextGraphemes(text)
                val plain = if (math == null) clusters else clusters.filterNot { math.containsAtom(it.start) }
                val plainGlyphs = coalesce(graphemeClusters(graphemes, coalesce(plain)))
                val plainWords = wordHitRegions(text, plainGlyphs, graphemes)
                if (math == null) {
                    glyphs = plainGlyphs
                    words = plainWords
                } else {
                    val formula = clusters.filter { math.containsAtom(it.start) }
                    glyphs = (plainGlyphs + formula).sortedBy { it.start }
                    words = (plainWords + formula).sortedBy { it.start }
                }
            }
            val page = try {
                PageText(text, Collections.unmodifiableList(words), complete = status == Status.AVAILABLE,
                    glyphs = Collections.unmodifiableList(glyphs), scope = PageTextScope.RENDERED_LABELS, mathStructure = math)
            } catch (failure: IllegalArgumentException) {
                throw IOException("The diagram selection geometry is invalid", failure)
            }
            return DiagramTextGeometry(status, order, page, viewBox, reasons, minVectorGap = minVectorGap)
        }

        // Graphic ASCII on either side makes the unboxed space a standalone grapheme.
        private fun isAsciiGraphic(character: Char): Boolean = character in '!'..'~'

        private fun validUnicode(text: String): Boolean {
            var at = 0
            while (at < text.length) {
                val unit = text[at++]
                if (unit.isHighSurrogate()) {
                    if (at == text.length || !text[at++].isLowSurrogate()) return false
                } else if (unit.isLowSurrogate()) return false
            }
            return true
        }

        private fun splitsSurrogate(text: String, at: Int): Boolean = at in 1 until text.length &&
            text[at - 1].isHighSurrogate() && text[at].isLowSurrogate()

        private fun graphemeClusters(graphemes: TextGraphemes, source: List<TextBox>): List<TextBox> {
            val result = ArrayList<TextBox>(source.size)
            for (box in source) {
                val next = box.copy(start = graphemes.floor(box.start), end = graphemes.ceiling(box.end))
                val previous = result.lastOrNull()
                if (previous != null && next.start < previous.end) {
                    if (previous.resolvedRtl != next.resolvedRtl)
                        throw IOException("The diagram selection geometry has inconsistent grapheme direction")
                    // Match PageText's whole-grapheme union before footprint coalescing, so a
                    // combined-mark footprint cannot later acquire invented equal-width carets.
                    result[result.lastIndex] = previous.copy(end = maxOf(previous.end, next.end),
                        left = minOf(previous.left, next.left), top = minOf(previous.top, next.top),
                        right = maxOf(previous.right, next.right), bottom = maxOf(previous.bottom, next.bottom))
                } else result.add(next)
            }
            return result
        }

        private fun coalesce(source: List<TextBox>): ArrayList<TextBox> {
            val result = ArrayList<TextBox>(source.size)
            for (next in source) {
                val previous = result.lastOrNull()
                if (previous != null && previous.end == next.start && previous.left == next.left &&
                    previous.top == next.top && previous.right == next.right && previous.bottom == next.bottom &&
                    previous.resolvedRtl == next.resolvedRtl) {
                    // One identical visual footprint has no evidenced internal caret positions.
                    result[result.lastIndex] = previous.copy(end = next.end)
                } else result.add(next)
            }
            return result
        }

        private fun wordHitRegions(text: String, clusters: List<TextBox>, graphemes: TextGraphemes): ArrayList<TextBox> {
            val result = ArrayList<TextBox>(clusters.size)
            var first = 0
            while (first < clusters.size) {
                val word = graphemeWordRange(text, graphemes, clusters[first].start)
                val start = word.first
                var end = word.last + 1
                var until = first
                var covered = start
                while (until < clusters.size && clusters[until].start < end) {
                    val cluster = clusters[until]
                    if (cluster.start > covered) break
                    covered = maxOf(covered, cluster.end)
                    if (cluster.end > end) {
                        end = graphemeWordRange(text, graphemes, cluster.end - 1).last + 1
                    }
                    until++
                }
                if (clusters[first].start == start && covered >= end) {
                    for (index in first until until) {
                        // Keep disjoint visual pieces: no invented rectangle between lines or bidi runs.
                        result.add(clusters[index].copy(start = start, end = end))
                    }
                }
                first = maxOf(first + 1, until)
            }
            return result
        }

        private fun graphemeWordRange(text: String, graphemes: TextGraphemes, offset: Int): IntRange {
            val graphemeStart = graphemes.floor(offset)
            val graphemeEnd = graphemes.ceiling(graphemeStart + 1)
            // A prepend character can share its grapheme with the first digit of a number.
            val anchor = firstWordCore(text, graphemeStart, graphemeEnd) ?: graphemeStart
            val word = requireNotNull(textWordRange(text, anchor))
            val wordStart = graphemes.floor(word.first)
            val start = if (wordStart == word.first) wordStart else {
                val wordStartEnd = graphemes.ceiling(word.first)
                // Marks attached to preceding punctuation do not start the following word.
                if (firstWordCore(text, word.first, wordStartEnd) == null) wordStartEnd else wordStart
            }
            return start until graphemes.ceiling(word.last + 1)
        }

        private fun firstWordCore(text: String, start: Int, end: Int): Int? {
            var offset = start
            while (offset < end) {
                val codePoint = text.codePointAt(offset)
                if (Character.isLetterOrDigit(codePoint) || codePoint == '_'.code) return offset
                offset += Character.charCount(codePoint)
            }
            return null
        }
    }
}
