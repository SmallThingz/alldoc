package app.smallthingz.alldoc.pdf

internal enum class PdfColdStage(val traceName: String) {
    SLOT("AllDoc.pdf.slot"),
    PREPARE_INPUT("AllDoc.pdf.prepareInput"),
    START_PROCESS("AllDoc.pdf.startProcess"),
    WAIT_FOR_CHILD("AllDoc.pdf.waitForChild"),
    ADMIT_RECEIPT("AllDoc.pdf.admitReceipt"),
    PLATFORM_OPEN("AllDoc.pdf.platformOpen"),
    VALIDATE_PAGE("AllDoc.pdf.validatePage"),
    DRAW_DERIVATIVE("AllDoc.pdf.drawDerivative"),
    DRAW_AUTHORED("AllDoc.pdf.drawAuthored"),
}

/** One explicitly measured readerBase call. Only primitive timings, counts and arguments survive it. */
internal class PdfColdPhaseProbe(val page: Int, val width: Int) {
    data class NativePhases(val page: Int, val loadNs: Long, val eligibilityNs: Long, val outputNs: Long)

    data class WaitParts(val dispatchNs: Long, val blockingWaitNs: Long, val acceptanceNs: Long)
    var waitRecords = 0
        private set
    var waitParts: WaitParts? = null
        private set

    fun recordWait(submit: Long, start: Long, returned: Long, accepted: Long) {
        if (active() !== this) return
        waitRecords++
        val dispatch = start - submit
        val blocking = returned - start
        val acceptance = accepted - returned
        waitParts = if (waitRecords == 1 && dispatch >= 0 && blocking >= 0 && acceptance >= 0)
            WaitParts(dispatch, blocking, acceptance) else null
    }

    private val attempts = IntArray(PdfColdStage.entries.size)
    private val completions = IntArray(PdfColdStage.entries.size)
    private val elapsed = LongArray(PdfColdStage.entries.size)
    private var used = false
    private var depth = 0
    var readerBaseCalls = 0
        private set
    var admitted = false
        private set
    var completed = false
        private set
    var nativeRecordsSeen = 0
        private set
    var nativePhases: NativePhases? = null
        private set

    fun attempts(stage: PdfColdStage): Int = attempts[stage.ordinal]
    fun completions(stage: PdfColdStage): Int = completions[stage.ordinal]
    fun elapsedNs(stage: PdfColdStage): Long? = elapsed[stage.ordinal].takeIf { attempts(stage) != 0 }

    fun enter(page: Int, width: Int) {
        check(installed.get() === this)
        depth++
        readerBaseCalls++
        if (readerBaseCalls == 1) admitted = page == this.page && width == this.width
    }

    fun leave(returned: Boolean) {
        check(installed.get() === this && depth > 0)
        if (depth == 1 && admitted && readerBaseCalls == 1) completed = returned
        depth--
    }

    fun record(stage: PdfColdStage, durationNs: Long, returned: Boolean) {
        if (active() !== this) return
        val index = stage.ordinal
        attempts[index]++
        elapsed[index] += durationNs
        if (returned) completions[index]++
    }

    fun recordNative(requestPage: Int, line: String?) {
        if (active() !== this || line == null) return
        nativeRecordsSeen++
        if (nativeRecordsSeen != 1 || requestPage != page || line.length > MAX_RECORD_CHARS) return
        val match = PHASE_LINE.matchEntire(line) ?: return
        val recordPage = match.groupValues[1].toIntOrNull() ?: return
        if (recordPage != page) return
        val load = phaseNs(match.groupValues[2]) ?: return
        val eligibility = phaseNs(match.groupValues[3]) ?: return
        val output = phaseNs(match.groupValues[4]) ?: return
        nativePhases = NativePhases(recordPage, load, eligibility, output)
    }

    companion object {
        const val MAX_RECORD_CHARS = 192
        private const val MAX_PHASE_NS = 15_000_000_000L
        private val PHASE_LINE = Regex("allpdf-cold-phases-v1 page=([0-9]+) load_ns=([0-9]+) eligibility_ns=([0-9]+) output_ns=([0-9]+)")
        private val installed = ThreadLocal<PdfColdPhaseProbe>()

        private fun phaseNs(value: String): Long? = value.toLongOrNull()?.takeIf { it in 0..MAX_PHASE_NS }

        fun current(): PdfColdPhaseProbe? = installed.get()

        fun active(): PdfColdPhaseProbe? = current()?.takeIf { it.depth == 1 && it.admitted && it.readerBaseCalls == 1 }

        fun <T> capture(probe: PdfColdPhaseProbe, action: () -> T): T {
            synchronized(probe) {
                check(!probe.used) { "A PDF phase probe measures one call" }
                probe.used = true
            }
            val previous = installed.get()
            installed.set(probe)
            try { return action() }
            finally {
                if (previous == null) installed.remove() else installed.set(previous)
            }
        }
    }
}

internal inline fun <T> observePdfReaderBase(page: Int, width: Int, block: () -> T): T {
    val probe = if (PDF_COLD_PHASE_TRACE) PdfColdPhaseProbe.current() else null
    if (probe == null) return block()
    probe.enter(page, width)
    var returned = false
    try {
        val result = block()
        returned = true
        return result
    } finally { probe.leave(returned) }
}
