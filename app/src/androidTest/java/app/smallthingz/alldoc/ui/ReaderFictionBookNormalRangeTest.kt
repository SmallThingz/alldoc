package app.smallthingz.alldoc.ui

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReaderFictionBookNormalRangeTest {
    @Test(timeout = 60_000)
    fun bundledFictionBookNormalSelectionCopiesAcrossTitlesAndParagraph(): Unit {
        ReaderFormatUiEvidenceTest().verifyBundledNormalRange(
            extension = "fb2",
            sourceSha256 = "ee558712014843f46b8c6e5486567dc7014e83343025c194f78fc7dc90c88a8d",
            expectedCopy = "AllDoc coastal story\nNorth cove\nThe tide",
        )
    }
}
