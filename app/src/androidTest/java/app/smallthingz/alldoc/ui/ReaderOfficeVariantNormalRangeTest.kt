package app.smallthingz.alldoc.ui

import androidx.test.filters.SdkSuppress
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReaderOfficeVariantNormalRangeTest {
    @Test(timeout = 60_000)
    fun bundledPpsNormalCopiesFromTitleIntoBody() = verifyBinaryPresentation("pps")

    @Test(timeout = 60_000)
    fun bundledPotNormalCopiesFromTitleIntoBody() = verifyBinaryPresentation("pot")

    @Test(timeout = 60_000)
    fun bundledDocmNormalCopiesFromHeadingIntoBody() {
        NativePageSelectionDocumentTest().verifyBundledWordRange(
            "docm", "application/vnd.ms-word.document.macroEnabled.12",
            "eba5b2fd90cca7709382b535e8cbb26afa36ab8bf8b4dc21de58d5322b6d0ebd",
        )
    }

    @Test(timeout = 60_000)
    fun bundledDotxNormalCopiesFromHeadingIntoBody() {
        NativePageSelectionDocumentTest().verifyBundledWordRange(
            "dotx", "application/vnd.openxmlformats-officedocument.wordprocessingml.template",
            "74a5f68f5aa0ae4da28d805dfe42b9148a2a8fbb28c0faa49aae41429b1e9cf5",
        )
    }

    @Test(timeout = 60_000)
    fun bundledDotmNormalCopiesFromHeadingIntoBody() {
        NativePageSelectionDocumentTest().verifyBundledWordRange(
            "dotm", "application/vnd.ms-word.template.macroEnabled.12",
            "e1d74becfd41301246fab7db32399af88491abb39094f1c55eabc1434e1b53fc",
        )
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test(timeout = 60_000)
    fun bundledXlsmNormalCopiesExactTsv() {
        NativeWorksheetCopyUiTest().verifyBundledWorksheetRange(
            "xlsm", "application/vnd.ms-excel.sheet.macroEnabled.12",
            "7c4a396a7809f95e0a7080bb6d15c3f1efedbe5b3bfbc23cf4d996d3253d9b90",
        )
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test(timeout = 60_000)
    fun bundledXltxNormalCopiesExactTsv() {
        NativeWorksheetCopyUiTest().verifyBundledWorksheetRange(
            "xltx", "application/vnd.openxmlformats-officedocument.spreadsheetml.template",
            "6931fff55c69d5859d67b8f7ec8c38f053b9c6c3c5642e5fe4c7b7203a69a512",
        )
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test(timeout = 60_000)
    fun bundledXltmNormalCopiesExactTsv() {
        NativeWorksheetCopyUiTest().verifyBundledWorksheetRange(
            "xltm", "application/vnd.ms-excel.template.macroEnabled.12",
            "7daa2ee015628812e37e2bb45f8dd8a3737bb705149b7a83ad6f503023c3e124",
        )
    }

    @Test(timeout = 60_000)
    fun bundledPptmNormalCopiesAcrossTitleAndBodyShapes() {
        ReaderFormatUiEvidenceTest().verifyBundledSlideRange(
            "pptm", "application/vnd.ms-powerpoint.presentation.macroEnabled.12",
            "d8e4da292b557275ba3ef9addcc85e5d57ce00ed4fd8148642cbd97a48b04c53",
        )
    }

    @Test(timeout = 60_000)
    fun bundledPpsxNormalCopiesAcrossTitleAndBodyShapes() {
        ReaderFormatUiEvidenceTest().verifyBundledSlideRange(
            "ppsx", "application/vnd.openxmlformats-officedocument.presentationml.slideshow",
            "d99a8f0a30f037da9ccca4012257fb5fc2d2239271d60eb29f20684f8681a6f6",
        )
    }

    @Test(timeout = 60_000)
    fun bundledPpsmNormalCopiesAcrossTitleAndBodyShapes() {
        ReaderFormatUiEvidenceTest().verifyBundledSlideRange(
            "ppsm", "application/vnd.ms-powerpoint.slideshow.macroEnabled.12",
            "589669d396939e7642de946cb06a9270a83fb780ee8be4896684272fe9888641",
        )
    }

    @Test(timeout = 60_000)
    fun bundledPotxNormalCopiesAcrossTitleAndBodyShapes() {
        ReaderFormatUiEvidenceTest().verifyBundledSlideRange(
            "potx", "application/vnd.openxmlformats-officedocument.presentationml.template",
            "c936c33c33a08585ade9a7dc03ae410533465343165b1c192481131ed7f56797",
        )
    }

    @Test(timeout = 60_000)
    fun bundledPotmNormalCopiesAcrossTitleAndBodyShapes() {
        ReaderFormatUiEvidenceTest().verifyBundledSlideRange(
            "potm", "application/vnd.ms-powerpoint.template.macroEnabled.12",
            "f705e6651efb04add0e93838673abf7fbfba412ff5690c88568a7bf42813ec0d",
        )
    }

    // Separate catalog selections, intentionally identical authored CFB payloads.
    private fun verifyBinaryPresentation(extension: String) {
        ReaderFormatUiEvidenceTest().verifyBundledNormalRange(
            extension = extension,
            sourceSha256 = "e9456df3d6c4707889940969318b52f0d2c6d3121249725c73c240c80a1c02f1",
            expectedCopy = "AllDoc field guide\nFive",
            expectedFidelity = "TEXT_STRUCTURE",
            expectedEngineFormat = "PPT",
        )
    }
}
