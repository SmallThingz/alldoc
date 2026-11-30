package app.smallthingz.alldoc.render

import app.smallthingz.alldoc.engine.PageRegion
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.util.Collections

internal enum class OfficeReaderFormat(val kind: Int, val full: String, val detail: String, val magic: String) {
    WORD(1, "--word-reader-v1", "--word-reader-region-v1", "WDR1"),
    PPTX(2, "--pptx-reader-v1", "--pptx-reader-region-v1", "PDR1");

    fun admits(settings: ThemeSettings): Boolean = when (this) {
        WORD -> settings.mode != ReadingMode.ORIGINAL
        // Legacy Sepia persists as Adaptive Light with both paper and tint enabled.
        PPTX -> settings.mode == ReadingMode.ADAPTIVE ||
            settings.mode == ReadingMode.ADAPTIVE_LIGHT && !(settings.paper && settings.tint)
    }
}

/** Captured request identity, NOT a lifetime lease or capability admission.
 * The caller must hold the real source/session/font leases and perform publication checks.
 * state.generation is the retained base's policy stamp for detail, not the newest UI task
 * generation. The caller separately checks its current document/detail generation.
 * inputPath names the immutable input owned by that caller; no file is opened or verified here.
 */
internal class WordReaderStamp(
    val inputPath: String,
    val state: DocRenderCore.ViewState,
    val owner: Any,
    val fontGeneration: String,
    val palette: DocRenderCore.WordReaderPalette,
    val format: OfficeReaderFormat = OfficeReaderFormat.WORD,
) {
    init {
        requireArgumentPath(inputPath)
        require(state.page in 0 until DocRenderCore.PAGE_LIMIT) { "Invalid reader page" }
        require(state.sourceKey.isNotBlank() && fontGeneration.isNotBlank()) { "Missing reader identity" }
    }

    /** Context identity only: inputPath is absent from WDR1. Details need a retained Full binding. */
    fun matches(base: DocRenderCore.WordReaderContext): Boolean =
        base.format == format && base.matches(state, owner, fontGeneration, palette)
}

/** Binds a decoded policy to the exact Full command that the caller queued.
 * The caller must supply that command's own decoded context, not an unrelated response.
 * WDR1 has no input path: context.matches alone cannot bind a replacement path to a base.
 * This immutable association is still NOT a lifetime lease, file-content proof or capability.
 */
internal interface ReaderFullRequest {
    val stamp: WordReaderStamp
    val side: Int
}

internal class WordReaderRetainedBase private constructor(
    val full: ReaderFullRequest,
    val context: DocRenderCore.WordReaderContext,
    val retained: RetainedSlideProcess.Full? = null,
) {
    val usesAuthoredRegion: Boolean
        get() = full.stamp.format == OfficeReaderFormat.PPTX && !context.semanticApplied

    fun slideTextArguments(output: String, points: FloatArray?): List<String> {
        val stamp = full.stamp
        require(stamp.format == OfficeReaderFormat.PPTX)
        requireArgumentPath(output)
        require(output != stamp.inputPath)
        require(points == null || points.size == 4 && points.all { it.isFinite() && it in 0f..1f })
        val operation = if (points == null) "--pptx-reader-text-v3" else "--pptx-reader-select-v3"
        return listOf(operation, stamp.format.kind.toString(), stamp.inputPath, output,
            stamp.state.page.toString()) + (points?.map { it.toString() } ?: emptyList())
    }

    companion object {
        fun bindRetained(stamp: WordReaderStamp, side: Int, token: RetainedSlideProcess.Full): WordReaderRetainedBase {
            require(token.stamp === stamp && stamp.matches(token.context) && token.context.semanticApplied)
            val request = object : ReaderFullRequest {
                override val stamp = stamp
                override val side = side
            }
            return WordReaderRetainedBase(request, token.context, token)
        }

        fun bind(full: WordReaderCommand.Full, context: DocRenderCore.WordReaderContext): WordReaderRetainedBase {
            require(full.stamp.matches(context)) { "Reader context does not match its queued full request" }
            return WordReaderRetainedBase(full, context)
        }
    }
}

/** Pure argv contract for the separately admitted optional native reader command.
 * Returned tokens exclude executable/launcher/PID. No runner, probes, cache, I/O or lease work.
 * These tokens cannot establish native capability, source immutability or output ownership.
 */
internal sealed class WordReaderCommand protected constructor(
    val stamp: WordReaderStamp,
    val outputPath: String,
) {
    init {
        requireArgumentPath(outputPath)
        require(stamp.inputPath != outputPath) { "Reader input and output must differ" }
        // Lexical check only: aliases/existing outputs belong to the exclusive writer.
    }

    abstract fun arguments(): List<String>

    class Full(stamp: WordReaderStamp, outputPath: String, override val side: Int) :
        WordReaderCommand(stamp, outputPath), ReaderFullRequest {
        init { require(side in 128..DocRenderCore.SIDE_LIMIT) { "Invalid reader side" } }

        override fun arguments(): List<String> = frozen(listOf(
            stamp.format.full, stamp.inputPath, outputPath, side.toString(),
            stamp.state.page.toString(), hex(stamp.palette.paper), hex(stamp.palette.body)))
    }

    class Detail(val base: WordReaderRetainedBase, outputPath: String, val region: PageRegion) :
        WordReaderCommand(base.full.stamp, outputPath) {
        // No independent input/stamp parameter: every detail uses the bound Full request's path.
        // PageRegion's constructor owns finite/fraction/dimension/pixel-budget admission.
        // Both applied and authored-fallback bases are valid; the decoder checks the result.

        override fun arguments(): List<String> {
            if (base.usesAuthoredRegion) return frozen(authoredRegionArguments(stamp.format.kind,
                stamp.inputPath, outputPath, stamp.state.page, region, operation = "--pptx-reader-fallback-region-v3"))
            return frozen(listOf(stamp.format.detail, stamp.inputPath, outputPath, stamp.state.page.toString(),
                region.left.toString(), region.top.toString(), region.right.toString(), region.bottom.toString(),
                region.width.toString(), region.height.toString(), hex(stamp.palette.paper), hex(stamp.palette.body)))
        }
    }

    companion object {
        // WordReaderPalette requires alpha FF, so signed Int hex is exactly eight ASCII digits.
        private fun hex(color: Int): String = Integer.toHexString(color)
        private fun frozen(tokens: List<String>): List<String> = Collections.unmodifiableList(tokens)
    }
}

private fun requireArgumentPath(value: String) {
    // Preserve spaces and option-looking filenames as one positional argument; never trim.
    require(value.isNotEmpty() && '\u0000' !in value) { "Invalid reader path argument" }
}
