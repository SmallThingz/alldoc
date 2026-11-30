package app.smallthingz.alldoc.pdf

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.pdf.LoadParams
import android.graphics.pdf.PdfRenderer
import android.graphics.pdf.PdfRendererPreV
import android.graphics.pdf.RenderParams
import android.graphics.pdf.content.PdfPageTextContent
import android.graphics.pdf.models.PageMatchBounds
import android.graphics.pdf.models.selection.PageSelection
import android.graphics.pdf.models.selection.SelectionBoundary
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.ext.SdkExtensions
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.RequiresApi
import androidx.annotation.RequiresExtension
import java.io.Closeable

internal enum class PdfBackend {
    LEGACY, EXTENSION, PLATFORM;

    companion object {
        fun forVersion(sdk: Int, sExtension: Int): PdfBackend = when {
            sdk >= 35 -> PLATFORM
            sdk >= 31 && sExtension >= 13 -> EXTENSION
            else -> LEGACY
        }

        @ChecksSdkIntAtLeast(api = 35)
        fun hasPlatformRenderer() = current() == PLATFORM

        @ChecksSdkIntAtLeast(api = 13, extension = Build.VERSION_CODES.S)
        fun hasExtensionRenderer() = current() == EXTENSION

        fun current(): PdfBackend = forVersion(Build.VERSION.SDK_INT,
            if (Build.VERSION.SDK_INT in 31..34) SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) else 0)
    }
}

internal interface PdfPlatform : Closeable {
    val pageCount: Int
    fun openPage(index: Int): RasterPage

    companion object {
        fun open(fd: ParcelFileDescriptor, password: String?): PdfPlatform = when {
            PdfBackend.hasPlatformRenderer() -> PlatformPdf(fd, password)
            PdfBackend.hasExtensionRenderer() -> ExtensionPdf(fd)
            else -> LegacyPdf(PdfRenderer(fd))
        }
    }
}

internal interface TextPdfPlatform : PdfPlatform {
    override fun openPage(index: Int): TextPdfPage
}

internal interface RasterPage : Closeable {
    val width: Int
    val height: Int
    fun render(bitmap: Bitmap, matrix: Matrix, mode: Int)
}

internal interface TextPdfPage : RasterPage {
    val textContents: List<PdfPageTextContent>
    fun searchText(query: String): List<PageMatchBounds>
    fun selectContent(start: SelectionBoundary, stop: SelectionBoundary): PageSelection?
}

private open class LegacyPdf(protected val renderer: PdfRenderer) : PdfPlatform {
    override val pageCount get() = renderer.pageCount
    override fun openPage(index: Int): RasterPage = LegacyPage(renderer.openPage(index))
    override fun close() = renderer.close()
}

private open class LegacyPage(protected val page: PdfRenderer.Page) : RasterPage {
    override val width get() = page.width
    override val height get() = page.height
    override fun render(bitmap: Bitmap, matrix: Matrix, mode: Int) = page.render(bitmap, null, matrix, mode)
    override fun close() = page.close()
}

@RequiresApi(35)
private class PlatformPdf(fd: ParcelFileDescriptor, password: String?) : LegacyPdf(
    if (password == null) PdfRenderer(fd) else PdfRenderer(fd, LoadParams.Builder().setPassword(password).build())
), TextPdfPlatform {
    override fun openPage(index: Int): TextPdfPage = PlatformPage(renderer.openPage(index))
}

@RequiresApi(35)
private class PlatformPage(page: PdfRenderer.Page) : LegacyPage(page), TextPdfPage {
    override val textContents get() = page.textContents
    override fun searchText(query: String) = page.searchText(query)
    override fun selectContent(start: SelectionBoundary, stop: SelectionBoundary) = page.selectContent(start, stop)
}

@RequiresExtension(extension = Build.VERSION_CODES.S, version = 13)
private class ExtensionPdf(fd: ParcelFileDescriptor) : TextPdfPlatform {
    private val renderer = PdfRendererPreV(fd)
    override val pageCount get() = renderer.pageCount
    override fun openPage(index: Int): TextPdfPage = ExtensionPage(renderer.openPage(index))
    override fun close() = renderer.close()
}

@RequiresExtension(extension = Build.VERSION_CODES.S, version = 13)
private class ExtensionPage(private val page: PdfRendererPreV.Page) : TextPdfPage {
    override val width get() = page.width
    override val height get() = page.height
    override val textContents get() = page.textContents
    override fun searchText(query: String) = page.searchText(query)
    override fun selectContent(start: SelectionBoundary, stop: SelectionBoundary) = page.selectContent(start, stop)
    override fun render(bitmap: Bitmap, matrix: Matrix, mode: Int) =
        page.render(bitmap, null, matrix, RenderParams.Builder(mode).build())
    override fun close() = page.close()
}
