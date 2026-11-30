package app.smallthingz.alldoc.render

import app.smallthingz.alldoc.fonts.DocumentFontFormat
import java.io.IOException
import java.io.InterruptedIOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SystemDiagramFontInspectionsTest {
    @get:Rule val directory = TemporaryFolder()
    private val inspections = SystemDiagramFontInspections()
    private fun report(family: String = "System Font") = """
        {"version":1,"format":"TTC","faces":[
          {"family":"$family","subfamily":"Regular","weight":400,"italic":false,"collectionIndex":0,
           "axes":[{"tag":"wght","minimum":300,"default":400,"maximum":700},
                   {"tag":"wdth","minimum":50,"default":100,"maximum":125}]},
          {"family":"$family","subfamily":"Italic","weight":400,"italic":true,"collectionIndex":1,"axes":[]}]}
    """.trimIndent().toByteArray()

    private fun renderer(name: String): RenderProcess.Module {
        val executable = directory.newFile(name)
        assertTrue(executable.setExecutable(true))
        return RenderProcess.Module(executable, executable, directory.root, packaged = true)
    }

    private fun digest(value: Int) = value.toString(16).padStart(64, '0')

    @Test fun hitsOnlyPackagedExecutableAndDigestAndDecodesOwnedMetadata() {
        val renderer = renderer("renderer")
        val sameInstallation = RenderProcess.Module(renderer.executable, renderer.launcher, renderer.cache,
            packaged = true)
        val injected = RenderProcess.Module(renderer.executable, renderer.launcher, renderer.cache)
        val bytes = report()
        val first = inspections.inspect(renderer, digest(0), {}) { bytes }
        bytes.fill(0)
        val hit = inspections.inspect(sameInstallation, digest(0), {}) { error("Unexpected inspection") }
        assertEquals(first, hit)
        assertEquals(DocumentFontFormat.TTC, hit.format)
        assertEquals(listOf(0, 1), hit.faces.map { it.collectionIndex })
        assertEquals(listOf("wght", "wdth"), hit.faces[0].axes.map { it.tag })
        assertNotSame(first.faces, hit.faces)
        assertNotSame(first.faces[0].axes, hit.faces[0].axes)
        assertEquals("Other Body", inspections.inspect(renderer, digest(1), {}) { report("Other Body") }.faces[0].family)
        assertEquals("Other Renderer", inspections.inspect(renderer("updated"), digest(0), {}) {
            report("Other Renderer")
        }.faces[0].family)
        repeat(2) {
            assertEquals("Injected", inspections.inspect(injected, digest(0), {}) { report("Injected") }.faces[0].family)
        }
        assertEquals(hit, inspections.inspect(renderer, digest(0), {}) { error("Unexpected inspection") })
        assertTrue(renderer.executable.delete())
        assertThrows(IOException::class.java) {
            inspections.inspect(renderer, digest(0), {}) { throw IOException("Renderer unavailable") }
        }
    }

    @Test fun retainsTwelveRecentReportsAndSkipsLargeReports() {
        val renderer = renderer("renderer")
        for (entry in 0..11) inspections.inspect(renderer, digest(entry), {}) { report() }
        inspections.inspect(renderer, digest(0), {}) { error("Unexpected inspection") }
        inspections.inspect(renderer, digest(12), {}) { report() }
        inspections.inspect(renderer, digest(0), {}) { error("Unexpected inspection") }
        var reads = 0
        inspections.inspect(renderer, digest(1), {}) { reads++; report() }
        val oversized = report() + " ".repeat(64 * 1024).toByteArray()
        repeat(2) { inspections.inspect(renderer, digest(13), {}) { reads++; oversized } }
        assertEquals(3, reads)
    }

    @Test fun failedAndCancelledInspectionsNeverPopulateCache() {
        val renderer = renderer("renderer")
        assertThrows(IOException::class.java) {
            inspections.inspect(renderer, digest(0), {}) { throw IOException("Transport failed") }
        }
        assertThrows(IOException::class.java) {
            inspections.inspect(renderer, digest(0), {}) { "{\"version\":1,\"error\":\"Bad font\"}".toByteArray() }
        }
        var cancelled = false
        val check = { if (cancelled) throw IOException("Cancelled") }
        assertThrows(IOException::class.java) {
            inspections.inspect(renderer, digest(0), check) { cancelled = true; report("Cancelled Font") }
        }
        cancelled = false
        assertEquals("System Font", inspections.inspect(renderer, digest(0), check) { report() }.faces[0].family)
        cancelled = true
        assertThrows(IOException::class.java) {
            inspections.inspect(renderer, digest(0), check) { error("Unexpected inspection") }
        }
        Thread.currentThread().interrupt()
        try {
            assertThrows(InterruptedIOException::class.java) {
                inspections.inspect(renderer, digest(0), {}) { error("Unexpected inspection") }
            }
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }
}
