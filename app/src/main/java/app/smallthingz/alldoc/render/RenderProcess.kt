package app.smallthingz.alldoc.render

import java.io.*
import java.util.concurrent.*
import app.smallthingz.alldoc.engine.PageRegion
import app.smallthingz.alldoc.fonts.DocumentFontSnapshot

/** Mandatory native limit launcher; child and scratch belong to this call. */
internal object RenderProcess {
    const val PRINT_TEXT_RECEIPT_LIMIT = 4 * 1024 * 1024

    class Module(executable: File, launcher: File, cache: File, val packaged: Boolean = false) {
        val executable = executable.absoluteFile
        val launcher = launcher.absoluteFile
        val cache = cache.absoluteFile
        fun available(): Boolean = executable.isFile && executable.canExecute() &&
            launcher.isFile && launcher.canExecute()
    }
    internal val SLOT = Semaphore(1, true)

    /** A child may only see font inputs from this render owner. */
    fun bindFontEnvironment(builder: ProcessBuilder, fonts: DocumentFontSnapshot?, report: File? = null) {
        val environment = builder.environment()
        for (name in listOf("ALLDOC_FONT_MANIFEST", "ALLDOC_FONT_GENERATION", "ALLDOC_FONT_REPORT", "ALLDOC_DIAGRAM_FONT_PLAN"))
            environment.remove(name)
        if (fonts == null) return
        environment["ALLDOC_FONT_MANIFEST"] = fonts.manifest.absolutePath
        environment["ALLDOC_FONT_GENERATION"] = fonts.generation
        if (report != null) environment["ALLDOC_FONT_REPORT"] = report.absolutePath
    }

    @Throws(IOException::class)
    fun run(module: Module?, input: ByteArray?, inputFile: File?, kind: Int, page: Int, side: Int, poll: DocRenderCore.Check?, region: PageRegion? = null,
        textOnly: Boolean = false, selection: FloatArray? = null, fonts: DocumentFontSnapshot? = null,
        inspectFont: Boolean = false, onFontReport: ((ByteArray) -> Unit)? = null,
        baselineDirectory: File? = null, printWidth: Int = 0, onPrintText: ((ByteArray) -> Unit)? = null): ByteArray {
        return runCompleted(module, input, inputFile, kind, page, side, poll,
            region = region, textOnly = textOnly, selection = selection, fonts = fonts,
            inspectFont = inspectFont, onFontReport = onFontReport, baselineDirectory = baselineDirectory,
            printWidth = printWidth, onPrintText = onPrintText).wire
    }

    /** The returned wire and actual exit belong to the same completed owned worker.
     * The caller owns this bounded byte array; it is not copied. A result is delivered only
     * after the existing cleanup returns without throwing. This is transport data, not
     * reader capability or proof that scratch deletion succeeded.
     */
    internal class Completion(val wire: ByteArray, val exitCode: Int)

    @Throws(IOException::class)
    internal fun runCompleted(module: Module?, input: ByteArray?, inputFile: File?, kind: Int, page: Int, side: Int, poll: DocRenderCore.Check?, region: PageRegion? = null,
        textOnly: Boolean = false, selection: FloatArray? = null, fonts: DocumentFontSnapshot? = null,
        inspectFont: Boolean = false, onFontReport: ((ByteArray) -> Unit)? = null,
        baselineDirectory: File? = null, printWidth: Int = 0, onPrintText: ((ByteArray) -> Unit)? = null,
        readerCommand: ((File) -> WordReaderCommand)? = null, wordBootstrap: Boolean = false,
        adaptiveText: WordReaderRetainedBase? = null, deadlineNanos: Long? = null): Completion {
        if (adaptiveText != null) {
            val stamp = adaptiveText.full.stamp
            require(stamp.format == OfficeReaderFormat.PPTX && kind == 2 && stamp.state.page == page &&
                stamp.inputPath == inputFile?.absolutePath && module?.packaged == true &&
                textOnly.xor(selection != null) && region == null && side == 0 &&
                (fonts == null || stamp.fontGeneration == fonts.generation) &&
                stamp.matches(adaptiveText.context) && !inspectFont && baselineDirectory == null &&
                readerCommand == null && !wordBootstrap && input == null && printWidth == 0 && onPrintText == null)
        }
        if (readerCommand != null || wordBootstrap) {
            require(kind in 1..2 && inputFile != null && input == null && !textOnly && selection == null &&
                !inspectFont && baselineDirectory == null && printWidth == 0 && onPrintText == null)
        }
        require(!wordBootstrap || kind == 1 && readerCommand == null && module?.packaged == true &&
            page == 0 && side == 0 && region == null)
        require(onPrintText == null && printWidth == 0 || onPrintText != null && printWidth in 1..2800 && kind == 1 && region == null && !textOnly && selection == null && !inspectFont && baselineDirectory == null)
        require(!inspectFont || fonts == null && selection == null && !textOnly && region == null)
        require(baselineDirectory == null || !inspectFont && fonts == null && selection == null &&
            !textOnly && region == null && input == null && inputFile == null && onFontReport == null)

        require(!textOnly || region == null)
        require(selection == null || !textOnly && region == null && selection.size == 4 &&
            selection.all { it.isFinite() && it in 0f..1f })
        val receiptLimit = if (inspectFont || baselineDirectory != null) NativeDocumentFonts.REPORT_LIMIT.toLong()
            else if (textOnly || selection != null) DocRenderCore.TEXT_RECEIPT_LIMIT.toLong()
            else if (wordBootstrap) DocRenderCore.WORD_BOOTSTRAP_LIMIT.toLong()
            else DocRenderCore.OUTPUT_LIMIT.toLong() + DocRenderCore.RECEIPT_OVERHEAD +
                if (readerCommand != null) DocRenderCore.WORD_ENVELOPE_BYTES else 0
        val deadline = deadlineNanos ?: (System.nanoTime() + TimeUnit.SECONDS.toNanos(15))
        val fontLease = fonts?.retain()
        var primary: Throwable? = null
        var slot = false
        var dir: File? = null
        var child: Process? = null
        var readers: ExecutorService? = null
        var stdout: Future<Int>? = null
        var stderr: Future<Int>? = null
        try {
            RetainedSlideProcess.acquireCompetingSlot { check(poll, deadline) }
            slot = true
            WorkbookProcess.pauseWorkbookUnderSlot()
            check(poll, deadline)
            if (module == null || !module.available()) throw IOException("Visual renderer module unavailable")
            dir = prepareRenderScratch(module.cache)
            val source = inputFile ?: File(dir, "input")
            val baseline = baselineDirectory?.canonicalFile
            if (baseline != null && (!baseline.isDirectory || baseline.listFiles()?.isEmpty() != true ||
                baseline.toPath().startsWith(dir.canonicalFile.toPath())))
                throw IOException("Diagram baseline needs fresh caller-owned staging outside visual scratch")
            val receipt = if (baseline == null) File(dir, "receipt") else File(baseline, "baseline.json")
            if (input != null) FileOutputStream(source).use { stream ->
                var at = 0
                while (at < input.size) {
                    check(poll, deadline)
                    stream.write(input, at, minOf(8192, input.size - at))
                    at += 8192
                }
            }
            check(poll, deadline)
            val command = mutableListOf(module.launcher.path, android.os.Process.myPid().toString(), module.executable.path)
            if (readerCommand != null) {
                val request = readerCommand(receipt)
                require(request.outputPath == receipt.absolutePath && request.stamp.inputPath == source.absolutePath &&
                    request.stamp.state.page == page && request.stamp.format.kind == kind)
                when (request) {
                    is WordReaderCommand.Full -> require(region == null && request.side == side)
                    is WordReaderCommand.Detail -> require(region == request.region && side == 0)
                }
                command += request.arguments()
            }
            else if (wordBootstrap) command += listOf("--word-bootstrap-v1", source.absolutePath, receipt.absolutePath)
            else if (baseline != null) command += listOf("--diagram-baseline", baseline.absolutePath)
            else if (inspectFont) command += listOf("--inspect-font", source.absolutePath, receipt.absolutePath)
            else if (adaptiveText != null) command += adaptiveText.slideTextArguments(receipt.absolutePath, selection)
            else if (selection != null) command += listOf("--select", kind.toString(), source.absolutePath,
                receipt.absolutePath, page.toString()) + selection.map { it.toString() }
            else if (textOnly) command += listOf("--text", kind.toString(), source.absolutePath, receipt.absolutePath, page.toString())
            else if (onPrintText != null) command += listOf("--print", kind.toString(), source.absolutePath, receipt.absolutePath, side.toString(), page.toString(), printWidth.toString(), File(dir, "print-text").absolutePath)
            else if (region == null) command += listOf(kind.toString(), source.absolutePath, receipt.absolutePath, side.toString(), page.toString())
            else command += authoredRegionArguments(kind, source.absolutePath, receipt.absolutePath, page, region)
            val builder = ProcessBuilder(command).directory(dir)
            builder.environment()["LC_ALL"] = "C.UTF-8"
            builder.environment()["RAYON_NUM_THREADS"] = "2"
            bindFontEnvironment(builder, fontLease, if (onFontReport != null) File(dir, "fonts.json") else null)
            child = builder.start()
            child.outputStream.close()
            val owned = child
            readers = Executors.newFixedThreadPool(2) { r -> Thread(r, "alldoc-visual-pipe").apply { isDaemon = true } }
            stdout = readers.submit(Callable { drain(owned.inputStream) })
            stderr = readers.submit(Callable { drain(owned.errorStream) })
            while (!child.waitFor(20, TimeUnit.MILLISECONDS)) {
                check(poll, deadline)
                completed(stdout)
                completed(stderr)
                if (receipt.length() > receiptLimit) throw IOException("Visual receipt exceeds limit")
                if (File(dir, "fonts.json").length() > NativeDocumentFonts.REPORT_LIMIT) throw IOException("Font report exceeds limit")
            }
            check(poll, deadline)
            finished(stdout, poll, deadline)
            finished(stderr, poll, deadline)
            val exit = child.exitValue()
            if (exit == 125) throw IOException("Native process memory limit unavailable")
            if (baseline != null && exit != 0) throw IOException("Native diagram baseline export failed (exit $exit)")
            if (exit != 0 && exit != 1) throw IOException("Visual renderer failed safely (exit " + exit + ")")
            val length = receipt.length()
            if (length < 32 || length > receiptLimit)
                throw IOException("Visual receipt missing or exceeds limit")
            val wire = ByteArray(length.toInt())
            FileInputStream(receipt).use { stream ->
                var at = 0
                while (at < wire.size) {
                    check(poll, deadline)
                    val n = stream.read(wire, at, minOf(8192, wire.size - at))
                    if (n < 0) throw IOException("Truncated visual receipt")
                    at += n
                }
                if (stream.read() != -1) throw IOException("Visual receipt changed")
            }
            check(poll, deadline)
            if (fonts != null && onFontReport != null && exit == 0) {
                val report = File(dir, "fonts.json")
                val size = report.length()
                if (size !in 1..NativeDocumentFonts.REPORT_LIMIT.toLong()) throw IOException("Font report unavailable")
                val bytes = ByteArray(size.toInt())
                DataInputStream(FileInputStream(report)).use {
                    it.readFully(bytes)
                    if (it.read() != -1) throw IOException("Font report changed")
                }
                check(poll, deadline)
                onFontReport(bytes)
            }
            if (onPrintText != null && exit == 0) {
                val metadata = File(dir, "print-text")
                if (metadata.isFile) {
                    val size = metadata.length()
                    if (size !in 1..PRINT_TEXT_RECEIPT_LIMIT.toLong()) throw IOException("Invalid print text receipt")
                    val bytes = ByteArray(size.toInt())
                    DataInputStream(metadata.inputStream()).use { it.readFully(bytes); if (it.read() != -1) throw IOException("Print text receipt changed") }
                    check(poll, deadline)
                    onPrintText(bytes)
                }
            }
            return Completion(wire, exit)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            val failure = InterruptedIOException("Visual preview cancelled")
            primary = failure
            throw failure
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            var childFailure: Throwable? = null
            var stdoutFailure: Throwable? = null
            var stderrFailure: Throwable? = null
            var readersFailure: Throwable? = null
            var scratchFailure: Throwable? = null
            var slotFailure: Throwable? = null
            var fontFailure: Throwable? = null
            val owned = child
            if (owned != null) try { childFailure = retireRenderChild(owned, primary) }
            catch (failure: Throwable) { childFailure = failure } // Helper escapes only after terminal proof.
            try { stdout?.cancel(true) } catch (failure: Throwable) { stdoutFailure = failure }
            try { stderr?.cancel(true) } catch (failure: Throwable) { stderrFailure = failure }
            try { readers?.shutdownNow() } catch (failure: Throwable) { readersFailure = failure }
            try { dir?.deleteRecursively() } catch (failure: Throwable) { scratchFailure = failure }
            try { if (slot) SLOT.release() } catch (failure: Throwable) { slotFailure = failure }
            try { fontLease?.close() } catch (failure: Throwable) { fontFailure = failure }
            val failure = primary ?: childFailure ?: stdoutFailure ?: stderrFailure ?: readersFailure
                ?: scratchFailure ?: slotFailure ?: fontFailure
            if (failure != null) {
                // Diagnostic allocation must not prevent any owned resource cleanup.
                try {
                    arrayOf(childFailure, stdoutFailure, stderrFailure, readersFailure,
                        scratchFailure, slotFailure, fontFailure).forEach { cleanup ->
                        if (cleanup != null && cleanup !== failure) failure.addSuppressed(cleanup)
                    }
                } catch (_: Throwable) { throw failure }
                if (primary == null) throw failure
            }
        }
    }
    private fun drain(stream: InputStream): Int {
        val buf = ByteArray(4096)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n == -1) break
            total += n
            if (total > 16384) throw IOException("Visual diagnostics exceed limit")
        }
        return total
    }
    private fun completed(future: Future<Int>) {
        if (future.isDone) try { future.get() }
        catch (_: ExecutionException) { throw IOException("Visual diagnostics exceeded limit or failed") }
    }
    private fun finished(future: Future<Int>, poll: DocRenderCore.Check?, deadline: Long) {
        while (true) {
            check(poll, deadline)
            try { future.get(20, TimeUnit.MILLISECONDS); return }
            catch (_: TimeoutException) { }
            catch (_: ExecutionException) { throw IOException("Visual diagnostics exceeded limit or failed") }
        }
    }
    private fun check(poll: DocRenderCore.Check?, deadline: Long) {
        if (Thread.currentThread().isInterrupted || poll?.cancelled() == true)
            throw InterruptedIOException("Visual preview cancelled")
        if (System.nanoTime() >= deadline) throw IOException("Visual preview time limit")
    }
}

internal fun authoredRegionArguments(kind: Int, input: String, output: String, page: Int, region: PageRegion, operation: String = "--region") =
    listOf(operation, kind.toString(), input, output, page.toString(),
        region.left.toString(), region.top.toString(), region.right.toString(), region.bottom.toString(),
        region.width.toString(), region.height.toString())
