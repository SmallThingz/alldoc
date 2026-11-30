package app.smallthingz.alldoc.ui

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReaderRemainingVariantNormalRangeTest {
    @SdkSuppress(minSdkVersion = 26)
    @Test(timeout = 60_000)
    fun bundledOttNormalCopiesHeadingIntoBody() {
        ReaderFormatUiEvidenceTest().verifyBundledOdfRange(
            "ott", "application/vnd.oasis.opendocument.text-template",
            "53be8afa6856c88850b1c539a7af8f087ba24c9cebdd098b392b6c0efb7d858c",
        )
    }

    @SdkSuppress(minSdkVersion = 26)
    @Test(timeout = 60_000)
    fun bundledOdmNormalCopiesHeadingIntoBody() {
        ReaderFormatUiEvidenceTest().verifyBundledOdfRange(
            "odm", "application/vnd.oasis.opendocument.text-master",
            "771453ad60cdefd6d5aef26e6dbcae6db59354cda595174af64f327e25131680",
        )
    }

    @SdkSuppress(minSdkVersion = 26)
    @Test(timeout = 60_000)
    fun bundledOthNormalCopiesHeadingIntoBody() {
        ReaderFormatUiEvidenceTest().verifyBundledOdfRange(
            "oth", "application/vnd.oasis.opendocument.text-web",
            "b1a2da23861a6af4503285bfa4d84dea8b632b7be68bb0d1f6878b7417e31745",
        )
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test(timeout = 60_000)
    fun bundledOtsNormalCopiesExactTsv() {
        NativeWorksheetCopyUiTest().verifyBundledOtsRange(
            "ots", "application/vnd.oasis.opendocument.spreadsheet-template",
            "5dba24e7e310d8a460d4891d37e0c66b2b431e7ab3bd54634dbd32fef2bb4dd6",
        )
    }

    @SdkSuppress(minSdkVersion = 26)
    @Test(timeout = 60_000)
    fun bundledOtpNormalCopiesHeadingIntoBody() {
        ReaderFormatUiEvidenceTest().verifyBundledOdfRange(
            "otp", "application/vnd.oasis.opendocument.presentation-template",
            "2edf6f6b300ea0d5c7315fea3ef3c3452217885261e6a0b29fadbb4541403687",
        )
    }

    @SdkSuppress(minSdkVersion = 26)
    @Test(timeout = 60_000)
    fun bundledOtgNormalCopiesHeadingIntoBody() {
        ReaderFormatUiEvidenceTest().verifyBundledOdfRange(
            "otg", "application/vnd.oasis.opendocument.graphics-template",
            "1941a5151b989bb1132ed9c925d9fe8816538a943568124e0b8ddc2c9809c794",
        )
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test(timeout = 60_000)
    fun bundledMarkdownNormalCopiesHeadingThroughNorthCove() {
        ReaderMarkdownNormalRangeTest().verifyBundledMarkdownAlias(
            "markdown", "text/markdown",
            "9988ef5e357a2663ebcde1de34afff5df16c5acaf2bd8f20963389507b572bc9",
        )
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test(timeout = 60_000)
    fun bundledMermaidNormalCopiesStartAndReviewLabels() {
        BundledDiagramNormalLabelDiagnosticTest().verifyBundledMermaidAlias(
            "mermaid", "text/vnd.mermaid",
            "7d4db9a39b661fa5e81969ca7fa6bd5b08140fe6e835a4edfb0c932f4c6bc00f",
        )
    }
}
