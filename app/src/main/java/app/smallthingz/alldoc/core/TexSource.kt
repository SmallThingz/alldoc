package app.smallthingz.alldoc.core

/** A literal TeX source document with optional previews of independent display equations. */
internal object TexSource {
    const val FORMAT = "tex"
    const val MIME = "application/x-tex"
    const val SOURCE_FIDELITY = "SOURCE_TEXT"
    const val PREVIEW_FIDELITY = "SOURCE_WITH_EQUATION_PREVIEWS"
    const val ARTICLE_FIDELITY = "MINIMAL_ARTICLE_PREVIEW"
    const val PREVIEW_INPUT_LIMIT = 64 * 1024
    private const val DISPLAY_LIMIT = 32
    const val SOURCE_WARNING = "Showing TeX source. Full LaTeX typesetting is unavailable."
    private const val ARTICLE_WARNING = "Showing a minimal TeX article preview. Full LaTeX typesetting is unavailable."
    private const val PREVIEW_WARNING = "Showing TeX source with previews of supported display equations."
    private const val ARTICLE = "\\documentclass{article}"
    private const val AMSMATH = "\\usepackage{amsmath}"
    private const val BEGIN_DOCUMENT = "\\begin{document}"
    private const val END_DOCUMENT = "\\end{document}"

    private enum class DisplayDelimiter(val opening: String, val closing: String,
        val requiresAmsmath: Boolean = false, val renderWithDelimiters: Boolean = false) {
        BRACKETS("\\[", "\\]"),
        DOLLARS("$$", "$$"),
        DISPLAY_MATH("\\begin{displaymath}", "\\end{displaymath}"),
        EQUATION_STAR("\\begin{equation*}", "\\end{equation*}", requiresAmsmath = true),
        ALIGN_STAR("\\begin{align*}", "\\end{align*}", requiresAmsmath = true, renderWithDelimiters = true),
        GATHER_STAR("\\begin{gather*}", "\\end{gather*}", requiresAmsmath = true, renderWithDelimiters = true),
    }

    private data class Display(val start: Int, val end: Int, val innerExpression: String?)
    private data class Preview(val displays: List<Display>, val articleBody: IntRange?)

    fun isPreview(fidelity: String): Boolean = fidelity == PREVIEW_FIDELITY || fidelity == ARTICLE_FIDELITY

    fun document(source: String, truncated: Boolean, allowPreviews: Boolean, cancel: () -> Boolean): Document {
        if (source.any { it.code < 32 && it !in "\n\r\t\u000c" || it.code in 0x7f..0x9f })
            throw java.io.IOException("Binary or unsupported text encoding.")
        val preview = if (truncated || !allowPreviews) null else analyzePreview(source, cancel)
        val displays = preview?.displays.orEmpty()
        val blocks = buildList {
            var cursor = 0
            for (display in displays) {
                if (cursor < display.start) add(literal(source, cursor, display.start, softWrap = true))
                val authored = source.substring(display.start, display.end)
                add(MarkdownBlock(MarkdownKind.CODE, MarkdownText(authored), display.start,
                    language = "math", mathFenceClosed = true, diagramRenderSource = display.innerExpression ?: authored))
                cursor = display.end
            }
            if (cursor < source.length) add(literal(source, cursor, source.length, softWrap = displays.isNotEmpty()))
        }
        val fidelity = when {
            preview?.articleBody != null -> ARTICLE_FIDELITY
            displays.isNotEmpty() -> PREVIEW_FIDELITY
            else -> SOURCE_FIDELITY
        }
        val warnings = listOf(when (fidelity) {
            PREVIEW_FIDELITY -> PREVIEW_WARNING
            ARTICLE_FIDELITY -> ARTICLE_WARNING
            else -> SOURCE_WARNING
        })
        val flow = MarkdownDocument(blocks, source, truncated, warnings, texArticleBody = preview?.articleBody)
        return Document(FORMAT, fidelity, truncated, warnings,
            listOf(Section("", blocks = blocks.map { Block("code", it.content.text) })), flow)
    }

    private fun literal(source: String, start: Int, end: Int, softWrap: Boolean) =
        MarkdownBlock(MarkdownKind.CODE, MarkdownText(source.substring(start, end)), start, softWrap = softWrap)

    private fun analyzePreview(source: String, cancel: () -> Boolean): Preview? {
        if (source.length > PREVIEW_INPUT_LIMIT) return null
        var start = source.indexOfFirst { !it.isTexSpace() }
        if (start < 0) return null
        var end = source.indexOfLast { !it.isTexSpace() } + 1
        var hasAmsmath = false
        val article = source.startsWith(ARTICLE, start)
        if (article) {
            start += ARTICLE.length
            while (start < end && source[start].isTexSpace()) start++
            if (source.startsWith(AMSMATH, start)) {
                hasAmsmath = true
                start += AMSMATH.length
                while (start < end && source[start].isTexSpace()) start++
            }
            if (!source.startsWith(BEGIN_DOCUMENT, start) || !source.regionMatches(end - END_DOCUMENT.length,
                    END_DOCUMENT, 0, END_DOCUMENT.length)) return null
            start += BEGIN_DOCUMENT.length
            end -= END_DOCUMENT.length
        }
        val found = ArrayList<Display>()
        var plainProse = true
        var index = start
        var lineStart = start
        while (index < end) {
            if (index % 1024 == 0) DocumentReadPolicy.check(cancel)
            when (source[index]) {
                '\r', '\n' -> lineStart = index + 1
                '~', '\u000c' -> plainProse = false
                '%', '{', '}', '^', '#', '&', '_' -> return null
                '\\', '$' -> {
                    val delimiter = DisplayDelimiter.entries.firstOrNull { source.startsWith(it.opening, index) }
                        ?: return null
                    if (delimiter.requiresAmsmath && !hasAmsmath) return null
                    if ((lineStart until index).any { !source[it].isTexSpace() }) return null
                    val bodyStart = index + delimiter.opening.length
                    val closing = source.indexOf(delimiter.closing, bodyStart)
                    if (closing < 0 || closing > end - delimiter.closing.length || found.size >= DISPLAY_LIMIT) return null
                    val expression = source.substring(bodyStart, closing)
                    if (!independent(expression)) return null
                    val displayEnd = closing + delimiter.closing.length
                    var next = displayEnd
                    while (next < end && source[next] != '\r' && source[next] != '\n') {
                        if (!source[next].isTexSpace()) return null
                        next++
                    }
                    // Multiline AMS layouts need the environment itself to position rows and columns.
                    found += Display(index, displayEnd, if (delimiter.renderWithDelimiters) null else expression)
                    index = next
                    continue
                }
            }
            index++
        }
        DocumentReadPolicy.check(cancel)
        val body = if (article && plainProse) {
            while (start < end && source[start].isTexSpace()) start++
            while (end > start && source[end - 1].isTexSpace()) end--
            if (start < end) start until end else null
        } else null
        return if (found.isEmpty() && body == null) null else Preview(found, body)
    }

    private fun independent(expression: String): Boolean {
        // Comments and preprocessing can change delimiter and command semantics.
        if (expression.contains("\\[") || expression.contains("\\]") || expression.contains("^^")) return false
        var index = 0
        var braces = 0
        val environments = ArrayList<Pair<String, Int>>()
        while (index < expression.length) {
            when (expression[index++]) {
                '%', '$' -> return false
                '{' -> braces++
                '}' -> if (--braces < (environments.lastOrNull()?.second ?: 0)) return false
                '\\' -> {
                    if (index == expression.length) return false
                    val start = index
                    while (index < expression.length && expression[index].isControlWordChar()) index++
                    if (start == index) {
                        if (expression[index++] !in "\\{}%$#&_| ,:;!>") return false
                        continue
                    }
                    val command = expression.substring(start, index)
                    if (command !in mathCommands) return false
                    if (command == "begin" || command == "end") {
                        val group = expression.indexOf('}', index)
                        if (group < 0 || expression[index] != '{') return false
                        val environment = expression.substring(index + 1, group)
                        if (environment !in innerEnvironments) return false
                        if (command == "begin") environments.add(environment to braces)
                        else if (environments.removeLastOrNull() != (environment to braces)) return false
                        index = group + 1
                    }
                }
            }
        }
        return braces == 0 && environments.isEmpty()
    }

    private fun Char.isTexSpace() = this == ' ' || this == '\t' || this == '\r' || this == '\n'

    private fun Char.isControlWordChar() = this in 'a'..'z' || this in 'A'..'Z' || this == '@'

    // Accept equation vocabulary, including unnumbered inner layouts. Commands that depend
    // on document state or whose semantics are unknown keep the whole file in source mode.
    private val mathCommands = setOf(
        "frac", "dfrac", "tfrac", "sqrt", "binom", "dbinom", "tbinom", "over", "choose",
        "sum", "prod", "coprod", "int", "iint", "iiint", "oint", "lim", "limsup", "liminf", "infty",
        "log", "ln", "exp", "sin", "cos", "tan", "cot", "sec", "csc", "arcsin", "arccos", "arctan",
        "sinh", "cosh", "tanh", "min", "max", "sup", "inf", "det", "gcd", "arg", "ker", "dim",
        "alpha", "beta", "gamma", "delta", "epsilon", "varepsilon", "zeta", "eta", "theta", "vartheta",
        "iota", "kappa", "lambda", "mu", "nu", "xi", "pi", "varpi", "rho", "varrho", "sigma", "varsigma",
        "tau", "upsilon", "phi", "varphi", "chi", "psi", "omega", "Gamma", "Delta", "Theta", "Lambda", "Xi",
        "Pi", "Sigma", "Upsilon", "Phi", "Psi", "Omega",
        "partial", "nabla", "ell", "imath", "jmath", "hbar", "Re", "Im", "emptyset", "varnothing", "forall",
        "exists", "times", "cdot", "pm", "mp", "div", "ast", "star", "circ", "bullet", "oplus", "otimes",
        "le", "leq", "ge", "geq", "ne", "neq", "approx", "sim", "simeq", "cong", "equiv", "propto", "to",
        "gets", "leftarrow", "rightarrow", "leftrightarrow", "Rightarrow", "Leftarrow", "Leftrightarrow", "mapsto",
        "in", "notin", "subset", "subseteq", "supset", "supseteq", "cup", "cap", "setminus", "land", "lor", "neg",
        "left", "right", "middle", "langle", "rangle", "lceil", "rceil", "lfloor", "rfloor", "lvert", "rvert",
        "lVert", "rVert", "big", "Big", "bigg", "Bigg", "bigl", "bigr", "Bigl", "Bigr", "biggl", "biggr",
        "Biggl", "Biggr", "limits", "nolimits", "dots", "ldots", "cdots", "vdots", "ddots", "quad", "qquad",
        "enspace", "text", "mathrm", "mathbf", "mathit", "mathsf", "mathtt", "mathbb", "mathcal", "mathfrak",
        "boldsymbol", "operatorname", "displaystyle", "textstyle", "scriptstyle", "scriptscriptstyle",
        "begin", "end", "substack", "overset", "underset", "boxed", "hat", "widehat", "tilde", "widetilde",
        "bar", "vec", "dot", "ddot", "overline", "underline", "overbrace", "underbrace", "cancel", "not",
    )
    private val innerEnvironments = setOf("aligned", "gathered", "cases", "matrix", "pmatrix", "bmatrix", "Bmatrix",
        "vmatrix", "Vmatrix")
}
