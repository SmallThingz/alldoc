package app.smallthingz.alldoc.ui

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReaderOdtEpubNormalRangeTest {
    @Test(timeout = 60_000)
    fun bundledOdtNormalSelectionCopiesAcrossHeadingAndParagraph(): Unit {
        ReaderFormatUiEvidenceTest().verifyBundledNormalRange(
            extension = "odt",
            sourceSha256 = "4f8182e98a4fbf49b87fc9b8db1026bb2bd901bd8a309634ffaffb3dde5c617c",
            expectedCopy = "AllDoc field guide\nFive",
        )
    }

    @Test(timeout = 60_000)
    fun bundledEpubNormalSelectionCopiesAcrossHeadingAndParagraph(): Unit {
        ReaderFormatUiEvidenceTest().verifyBundledNormalRange(
            extension = "epub",
            sourceSha256 = "e201bf1b2bb23250bfb05c485f308b0ace04aa9396f3f2a201c6a947ceaf516d",
            expectedCopy = "AllDoc field guide\nA short",
        )
    }
}
