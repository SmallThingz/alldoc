package app.smallthingz.alldoc.fonts

import org.junit.Assert.*
import org.junit.Test

class DocumentFontCatalogTest {
    @Test fun availabilityDoesNotReadAssetsAndDistinguishesExactFromCompatibleFaces() {
        val catalog = DocumentFontCatalog { error("Metadata lookup must not perform asset I/O") }
        val chosen = linkedSetOf<String>()
        for (weight in listOf(400, 700)) for (italic in listOf(false, true)) {
            val exact = requireNotNull(catalog.offer(DocumentFontRequest("Carlito", weight, italic)))
            val substitute = requireNotNull(catalog.offer(DocumentFontRequest("Calibri", weight, italic)))
            assertTrue(exact.exact)
            assertFalse("Metric compatibility is not exact Calibri", substitute.exact)
            assertEquals(exact.assetId, substitute.assetId)
            val asset = requireNotNull(catalog.asset(exact.assetId))
            assertEquals("Carlito", asset.face.family)
            assertEquals(weight, asset.face.weight)
            assertEquals(italic, asset.face.italic)
            assertEquals(0, asset.face.collectionIndex)
            assertTrue(chosen.add(asset.id))
        }
        assertEquals(4, chosen.size)
    }

    @Test fun liberationOffersMatchFamilyAndStyleAndVerifyTheSharedNotice() {
        val assets = listOf(java.io.File("src/main/assets"), java.io.File("app/src/main/assets")).first { it.isDirectory }
        val catalog = DocumentFontCatalog { path -> java.io.File(assets, path).readText() }
        val ids = mutableSetOf<String>()
        val families = mapOf(" ARIAL " to "Liberation Sans", "Times New Roman" to "Liberation Serif", "Courier New" to "Liberation Mono")
        for ((requested, supplied) in families) {
            for (weight in listOf(400, 700)) for (italic in listOf(false, true)) {
                val offer = requireNotNull(catalog.offer(DocumentFontRequest(requested, weight, italic)))
                val exact = requireNotNull(catalog.offer(DocumentFontRequest(supplied, weight, italic)))
                assertFalse(offer.exact)
                assertTrue(exact.exact)
                assertEquals(exact.assetId, offer.assetId)
                assertEquals(supplied, offer.suppliedFamily)
                val asset = requireNotNull(catalog.asset(offer.assetId))
                assertEquals(supplied, asset.face.family)
                assertEquals(weight, asset.face.weight)
                assertEquals(italic, asset.face.italic)
                assertEquals(0, asset.face.collectionIndex)
                assertTrue(ids.add(asset.id))
                assertTrue(catalog.notice(asset).contains("with Reserved Font Name Liberation."))
            }
            assertNull(catalog.offer(DocumentFontRequest(requested, 500, false)))
        }
        assertEquals(12, ids.size)
        assertNull(catalog.offer(DocumentFontRequest("Arial Narrow", 400, false)))
        val wrongNotice = DocumentFontCatalog { java.io.File(assets, "fonts/catalog/carlito-OFL.txt").readText() }
        val regular = requireNotNull(wrongNotice.asset("liberation-sans-2.1.5-regular"))
        assertThrows(java.io.IOException::class.java) { wrongNotice.notice(regular) }
    }

    @Test fun unknownFamiliesWeightsAndDocumentUrlsAreNotDownloadable() {
        val catalog = DocumentFontCatalog { error("No notice load for unavailable fonts") }
        assertNull(catalog.offer(DocumentFontRequest("Calibri Light", 300, false)))
        assertNull(catalog.offer(DocumentFontRequest("Carlito", 600, false)))
        assertNull(catalog.offer(DocumentFontRequest("Aptos", 400, false)))
        assertNull(catalog.offer(DocumentFontRequest("https://example.invalid/document-font.ttf", 400, false)))
        assertNull(catalog.asset("https://example.invalid/document-font.ttf"))
    }
}
