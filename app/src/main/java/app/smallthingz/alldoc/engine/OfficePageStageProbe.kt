package app.smallthingz.alldoc.engine

/** Explicit caller-scoped diagnostic only. No bitmap, document identifier, callback or log is retained. */
internal class OfficePageStageProbe(capacity: Int = 4) {
    init { require(capacity in 1..16) }
    class Call {
        var page = -1
        var widthRequested = 0
        var startNs = 0L
        var endNs = 0L
        var status = RUNNING
        var path = 0 // 1 ordinary PNG; 2 PDF; 3 fitted Word; 4 reader; 5 print-text.
        var finalHitKnown = false
        var finalHit = false
        var authoredRasterHit = false
        var authoredRasterStored = false
        var copyInAttempted = false
        var copyInCompleted = false
        var copyInElapsedNs = 0L
        var copyOutAttempted = false
        var copyOutCompleted = false
        var copyOutElapsedNs = 0L
        var nativeStarted = 0
        var nativeCompleted = 0
        var nativeElapsedNs = 0L
        var pngBytes = 0
        var side = 0
        var sample = 0
        var decodeAttempted = false
        var decodeCompleted = false
        var decodeElapsedNs = 0L
        var decodedWidth = 0
        var decodedHeight = 0
        var decodedConfig = -1
        var decodedDensity = 0
        var decodedAllocationBytes = 0
        var scaleAttempted = false
        var scaleCompleted = false
        var scaleElapsedNs = 0L
        var separateScaledBitmap = false
        var outputWidth = 0
        var outputHeight = 0
        var outputConfig = -1
        var outputDensity = 0
        var outputAllocationBytes = 0
    }

    // All storage is allocated by the explicit caller before its outer operation timer.
    val calls = Array(capacity) { Call() }
    var count = 0
        private set
    var dropped = 0
        private set
    private var active: Call? = null

    fun begin(page: Int, width: Int, startNs: Long): Call? {
        if (active != null || count == calls.size) { dropped++; return null }
        return calls[count++].also {
            it.page = page; it.widthRequested = width; it.startNs = startNs
            active = it
        }
    }

    fun finish(call: Call, endNs: Long) {
        call.endNs = endNs
        if (active === call) active = null
    }

    companion object {
        const val RUNNING = 0
        const val SUCCESS = 1
        const val CANCELLED = 2
        const val FAILED = 3
        private val installed = ThreadLocal<OfficePageStageProbe>()
        fun current(): OfficePageStageProbe? = installed.get()

        /** Install/restore outside the caller's timer, including on its original failure. */
        fun <T> capture(probe: OfficePageStageProbe, action: () -> T): T {
            val previous = installed.get()
            installed.set(probe)
            try { return action() }
            finally {
                if (previous == null) installed.remove() else installed.set(previous)
            }
        }
    }
}
