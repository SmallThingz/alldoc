package app.smallthingz.alldoc.ui

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReaderDistinctNormalRangeTest {
    @Test(timeout = 60_000)
    fun bundledBinaryPptNormalSelectionCopiesAcrossTitleAndBody(): Unit {
        ReaderFormatUiEvidenceTest().verifyBundledNormalRange(
            extension = "ppt",
            sourceSha256 = "e9456df3d6c4707889940969318b52f0d2c6d3121249725c73c240c80a1c02f1",
            expectedCopy = "AllDoc field guide\nFive",
            expectedFidelity = "TEXT_STRUCTURE",
        )
    }

    @Test(timeout = 60_000)
    fun bundledDocNormalSelectionCopiesAcrossHeadingAndParagraph(): Unit {
        ReaderFormatUiEvidenceTest().verifyBundledNormalRange(
            extension = "doc",
            sourceSha256 = "df31954a9ff441500df9e070fd986658a82d8a03567a840f903918a0194d83c2",
            expectedCopy = "AllDoc field guide\nFive",
            expectedFidelity = "TEXT_STRUCTURE",
        )
    }

    @Test(timeout = 60_000)
    fun bundledOdpNormalSelectionCopiesAcrossTitleAndBody(): Unit {
        ReaderFormatUiEvidenceTest().verifyBundledNormalRange(
            extension = "odp",
            sourceSha256 = "4557a10437cf64b95991351d72e89478b65ebffd96e8c423ab12012bbb85edc1",
            expectedCopy = "AllDoc field guide\nFive",
            expectedFidelity = "POSITIONED_TEXT",
        )
    }

    @Test(timeout = 60_000)
    fun bundledOdgNormalSelectionCopiesAcrossExtractedTextShapes(): Unit {
        ReaderFormatUiEvidenceTest().verifyBundledNormalRange(
            extension = "odg",
            sourceSha256 = "dd17e3e67f0e78d7ac2f706d5203b59db0ae77fafcd9bb56c1cc5e63ce612d53",
            expectedCopy = "AllDoc field guide\nFive",
            expectedFidelity = "TEXT_STRUCTURE",
        )
    }

    @Test(timeout = 60_000)
    fun bundledFodtNormalRangeCopiesHeadingIntoBody(): Unit {
        ReaderFormatUiEvidenceTest().verifyBundledNormalRange(
            extension = "fodt",
            sourceSha256 = "3cb92d71a599287105a9c20f4ba1ed14aafe5c77961077ee520b493029b759d3",
            expectedCopy = "AllDoc field guide\nFive",
            expectedFidelity = "TEXT_STRUCTURE",
            expectedEngineFormat = "ODT",
        )
    }

    @Test(timeout = 60_000)
    fun bundledFodpNormalRangeCopiesHeadingIntoBody(): Unit {
        ReaderFormatUiEvidenceTest().verifyBundledNormalRange(
            extension = "fodp",
            sourceSha256 = "e094b69bacad48eb43f56d9b7c58eebe3964bedef29fbdcad2dbc3607990b6a3",
            expectedCopy = "AllDoc field guide\nFive",
            expectedFidelity = "POSITIONED_TEXT",
            expectedEngineFormat = "ODP",
        )
    }

    @Test(timeout = 60_000)
    fun bundledFodgNormalRangeCopiesHeadingIntoBody(): Unit {
        ReaderFormatUiEvidenceTest().verifyBundledNormalRange(
            extension = "fodg",
            sourceSha256 = "7b6791460208089ad2797113c7790be25e29114d0f4eb3b685868d7f2184f558",
            expectedCopy = "AllDoc field guide\nFive",
            expectedFidelity = "TEXT_STRUCTURE",
            expectedEngineFormat = "ODG",
        )
    }
}
