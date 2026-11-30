package app.smallthingz.alldoc.pdf

import org.junit.Assert.assertEquals
import org.junit.Test

class PdfBackendTest {
    @Test fun platformAvailabilityDependsOnBothBaseSdkAndInstalledExtension() {
        for (sdk in 28..30) assertEquals(PdfBackend.LEGACY, PdfBackend.forVersion(sdk, 13))
        for (sdk in 31..34) {
            assertEquals(PdfBackend.LEGACY, PdfBackend.forVersion(sdk, 0))
            assertEquals(PdfBackend.LEGACY, PdfBackend.forVersion(sdk, 12))
            assertEquals(PdfBackend.EXTENSION, PdfBackend.forVersion(sdk, 13))
            assertEquals(PdfBackend.EXTENSION, PdfBackend.forVersion(sdk, 18))
        }
        for (sdk in 35..37) assertEquals(PdfBackend.PLATFORM, PdfBackend.forVersion(sdk, 0))
    }
}
