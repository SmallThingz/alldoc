package app.smallthingz.alldoc.ui

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReaderRtfNormalRangeTest {
    @Test(timeout = 60_000)
    fun bundledRtfNormalSelectionCopiesAcrossHeadingAndParagraph(): Unit {
        ReaderFormatUiEvidenceTest().verifyBundledNormalRange(
            extension = "rtf",
            sourceSha256 = "269af983ea0cd45ee7feefe84cbb0e795b70704538f049a8b74f6aa6dd29f12b",
            expectedCopy = "AllDoc field guide\nNormal",
        )
    }
}
