package app.smallthingz.alldoc.pdf

import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.pdf.NativePdfExports.ReaderPageResult
import app.smallthingz.alldoc.pdf.NativePdfExports.ReaderStatus
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException

/** Cache policy tests accompany real producer reason tests; they do not certify native eligibility. */
class PdfReaderEligibilityTest {
    private val proof = ReaderPageResult.ProvenImmutableSourceReject
    private val unknown = ReaderPageResult.UnclassifiedFallback
    private fun receipt(applied: Boolean, reason: String? = null) = JSONObject()
        .put("format", "pdf-reader-page").put("version", 2).put("page", 0)
        .put("paper", "211e18").put("ink", "e8eaf0").put("applied", applied)
        .put("immutableSourceReason", reason ?: JSONObject.NULL)
    private fun parse(value: JSONObject) = NativePdfExports.parseReaderStatus(value.toString(), 0, "211e18", "e8eaf0")

    @Test fun receiptRequiresExplicitProofAndMatchingVersionRequest() {
        assertEquals(ReaderStatus.APPLIED, parse(receipt(true)))
        assertEquals(ReaderStatus.UNCLASSIFIED, parse(receipt(false)))
        assertEquals(ReaderStatus.PROVEN_SOURCE_COLOR, parse(receipt(false, "source-color")))
        for (value in listOf(receipt(true, "source-color"), receipt(false, "output-limit"),
            receipt(false).put("version", 1), receipt(false).put("page", 1),
            receipt(false).put("paper", "000000"), receipt(false).apply { remove("immutableSourceReason") })) {
            assertThrows(Exception::class.java) { parse(value) }
        }
    }

    @Test fun textureReceiptRequiresTheExactRoughnessAndVersion() {
        val valid = receipt(true).put("version", 3).put("roughness", 80)
        fun read(value: JSONObject, roughness: Int = 80) =
            NativePdfExports.parseReaderStatus(value.toString(), 0, "211e18", "e8eaf0", roughness)
        assertEquals(ReaderStatus.APPLIED, read(valid))
        assertEquals(ReaderStatus.UNCLASSIFIED, read(receipt(false).put("version", 3).put("roughness", 80)))
        assertThrows(Exception::class.java) { read(valid, roughness = 0) }
        assertThrows(Exception::class.java) {
            read(receipt(true).put("version", 3).put("roughness", 9), roughness = 9)
        }
        for (bad in listOf(JSONObject(valid.toString()).put("version", 2),
            JSONObject(valid.toString()).put("roughness", 79),
            JSONObject(valid.toString()).put("roughness", "80"),
            JSONObject(valid.toString()).apply { remove("roughness") })) {
            assertThrows(Exception::class.java) { read(bad) }
        }
    }

    @Test fun snapshotProofSurvivesScrollingBeyondTheDerivativeBudgetAndStaysOwnerBound() {
        val cache = PdfReaderEligibility(immutableSnapshot = true)
        val calls = mutableListOf<Pair<Int, String>>()
        fun read(page: Int, palette: String) = cache.read(page, CancellationSignal()) {
            calls += page to palette; proof
        }
        for (palette in listOf("A", "B", "A")) assertSame(proof, read(0, palette))
        assertEquals(listOf(0 to "A"), calls)
        for (page in 1..8) read(page, "A")
        for (palette in listOf("B", "A", "B")) assertSame(proof, read(0, palette))
        assertEquals("Scrolling past four pages must not repeat page-zero proof", (0..8).toList(), calls.map { it.first })
        cache.clear(); read(0, "A")
        assertEquals(10, calls.size)
        val reopened = PdfReaderEligibility(immutableSnapshot = true)
        reopened.read(0, CancellationSignal()) { calls += 0 to "new-owner"; proof }
        assertEquals(11, calls.size)
        val external = PdfReaderEligibility(immutableSnapshot = false)
        var externalCalls = 0
        repeat(3) { external.read(0, CancellationSignal()) { externalCalls++; proof } }
        assertEquals("A descriptor session is not an immutable snapshot", 3, externalCalls)
    }

    @Test fun actual1024PageMetadataBudgetEvictsLeastRecentlyUsedProof() {
        val cache = PdfReaderEligibility(immutableSnapshot = true)
        val calls = mutableListOf<Int>()
        fun read(page: Int) = cache.read(page, CancellationSignal()) { calls += page; proof }
        for (page in 0 until 1024) read(page)
        assertEquals((0 until 1024).toList(), calls)
        read(0) // Make page one, rather than page zero, the least recently used proof.
        read(1024)
        assertEquals(1025, calls.size)
        read(0); read(2); read(1024)
        assertEquals("Recently touched proofs must survive the actual budget boundary", 1025, calls.size)
        read(1)
        assertEquals("Exactly the least recently used proof is recomputed", 1026, calls.size)
        assertEquals(1, calls.last())
        // Touching two above changed recency; inserting one must evict three, not two.
        read(2)
        assertEquals(1026, calls.size)
        read(3)
        assertEquals(1027, calls.size)
        assertEquals(listOf(1024, 1, 3), calls.takeLast(3))
    }

    @Test fun unclassifiedAndFailedRequestsRemainRetryableEvenAtSamePalette() {
        val cache = PdfReaderEligibility(immutableSnapshot = true)
        var calls = 0
        repeat(2) { assertSame(unknown, cache.read(0, CancellationSignal()) { calls++; unknown }) }
        assertThrows(IOException::class.java) {
            cache.read(0, CancellationSignal()) { calls++; throw IOException("Fixture worker unavailable") }
        }
        assertEquals(3, calls)
        assertSame(proof, cache.read(0, CancellationSignal()) { calls++; proof })
        assertSame(proof, cache.read(0, CancellationSignal()) { calls++; unknown })
        assertEquals(4, calls)
    }

    @Test fun cancellationBeforeAdmissionDoesNotRememberProofOrLeakAppliedDescriptor() {
        val cache = PdfReaderEligibility(immutableSnapshot = true)
        val cancelled = CancellationSignal()
        var calls = 0
        assertThrows(OperationCanceledException::class.java) {
            cache.read(0, cancelled) { calls++; cancelled.cancel(); proof }
        }
        cache.read(0, CancellationSignal()) { calls++; proof }
        assertEquals("Cancelled proof must not suppress the next request", 2, calls)
        assertThrows(OperationCanceledException::class.java) {
            cache.read(0, CancellationSignal().apply { cancel() }) { fail("Cancelled cache hit must not call producer"); proof }
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("reader-status-", ".tmp", context.cacheDir)
        try {
            val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            val raw = descriptor.fileDescriptor
            val cancelApplied = CancellationSignal()
            try {
                assertThrows(OperationCanceledException::class.java) {
                    cache.read(1, cancelApplied) { cancelApplied.cancel(); ReaderPageResult.Applied(descriptor) }
                }
                assertFalse("An untransferred applied descriptor must be closed", raw.valid())
            } finally { descriptor.close() }
        } finally { file.delete() }
    }

    @Test fun appliedResultsAreNotStoredInTheSourceProofCache() {
        val cache = PdfReaderEligibility(immutableSnapshot = true)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("reader-status-", ".tmp", context.cacheDir)
        var calls = 0
        try {
            assertSame(unknown, cache.read(0, CancellationSignal()) { calls++; unknown })
            repeat(2) {
                val result = cache.read(0, CancellationSignal()) {
                    calls++
                    ReaderPageResult.Applied(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY))
                } as ReaderPageResult.Applied
                result.descriptor.use { assertTrue(it.fileDescriptor.valid()) }
            }
            assertEquals("Unclassified first request must not prevent later applied results", 3, calls)
        } finally { file.delete() }
    }
}
