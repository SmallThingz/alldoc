package app.smallthingz.alldoc.fonts

import android.os.CancellationSignal
import android.content.Context
import app.smallthingz.alldoc.sources.readPinnedDownload
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale

internal data class DocumentFontRequest(val family: String, val weight: Int, val italic: Boolean)
internal data class CatalogFontOffer(val assetId: String, val suppliedFamily: String, val exact: Boolean)
internal data class CatalogFontAsset(
    val id: String,
    val url: String,
    val sha256: String,
    val bytes: Long,
    val face: FontFaceMetadata,
    val origin: DocumentFontOrigin,
)

private const val LIBERATION_SOURCE = "https://raw.githubusercontent.com/storytold/craft-fonts/cc9269cd8d8258785dac603fba3122e5d2556795/fonts"
private const val LIBERATION_NOTICE = "93fed46019c38bbe566b479d22148e2e8a1e85ada614accb0211c37b2c61c19b"

internal enum class CatalogFamily(val displayName: String, val substituteFor: String, val slug: String,
    val version: String, val directoryUrl: String, val noticeSha256: String, noticeSlug: String = slug) {
    CARLITO("Carlito", "Calibri", "carlito", "1.104",
        "https://raw.githubusercontent.com/google/fonts/605c9f29dd5770762bd7ee8ea8ac4ae7664b2b7b/ofl/carlito",
        "58402f82a7c332a700294988fe7554fbb0a63a8d27ccc1ee3bbc640311990a00"),
    LIBERATION_SANS("Liberation Sans", "Arial", "liberation-sans", "2.1.5",
        "$LIBERATION_SOURCE/liberation-sans", LIBERATION_NOTICE),
    LIBERATION_SERIF("Liberation Serif", "Times New Roman", "liberation-serif", "2.1.5",
        "$LIBERATION_SOURCE/liberation-serif", LIBERATION_NOTICE, "liberation-sans"),
    LIBERATION_MONO("Liberation Mono", "Courier New", "liberation-mono", "2.1.5",
        "$LIBERATION_SOURCE/liberation-mono", LIBERATION_NOTICE, "liberation-sans");

    val noticePath = "fonts/catalog/$noticeSlug-OFL.txt"
}

/** Fixed metadata only. A user selects which font files to download. */
internal class DocumentFontCatalog(
    entries: List<CatalogFontAsset> = fixedEntries(),
    private val loadNotice: (String) -> String,
) {
    private val assets = entries.associateBy { it.id }
    init { require(assets.size == entries.size) }

    fun asset(id: String): CatalogFontAsset? = assets[id]

    /** Called by the download worker, never while binding Settings or looking up availability. */
    fun notice(asset: CatalogFontAsset): String {
        val family = CatalogFamily.entries.single { it.displayName == asset.face.family }
        val text = loadNotice(family.noticePath)
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        if (digest != family.noticeSha256)
            throw IOException("The font catalog notice is unavailable")
        return text
    }

    /** Exact family/weight/slant availability; compatibility is never reported as an exact match. */
    fun offer(request: DocumentFontRequest): CatalogFontOffer? {
        val requested = request.family.trim()
        val family = CatalogFamily.entries.singleOrNull {
            requested.equals(it.displayName, true) || requested.equals(it.substituteFor, true)
        } ?: return null
        val asset = assets.values.singleOrNull { it.face.family == family.displayName && it.face.weight == request.weight && it.face.italic == request.italic }
            ?: return null
        return CatalogFontOffer(asset.id, family.displayName, exact = requested.equals(family.displayName, true))
    }

    companion object {
        private fun fixedEntries() = listOf(
            entry(CatalogFamily.CARLITO, "Regular", 400, false, 628032, "f6418f708baede9789daef5d458c0f53d2a888af9820e8062934e504fedc6595"),
            entry(CatalogFamily.CARLITO, "Bold", 700, false, 682468, "bb5d20f79b82599ec72983597437373a80f2d2085fa91fc144fd74e876a594db"),
            entry(CatalogFamily.CARLITO, "Italic", 400, true, 615236, "0b019225e58d702bfedcbd35c21696769f8ee115cb6343f84c2f240312450d1c"),
            entry(CatalogFamily.CARLITO, "BoldItalic", 700, true, 808508, "b32928186c119599e03ca6a1ffc680fdcb7fac95772f4b95d989cf6cd3861517"),
            entry(CatalogFamily.LIBERATION_SANS, "Regular", 400, false, 410712, "76d04c18ea243f426b7de1f3ad208e927008f961dc5945e5aad352d0dfde8ee8"),
            entry(CatalogFamily.LIBERATION_SANS, "Bold", 700, false, 414456, "788abee4c806d660e8aee46689dd8540cd4bb98da03dcc9d171ce3efd99a9173"),
            entry(CatalogFamily.LIBERATION_SANS, "Italic", 400, true, 415816, "e5bae5c4cde31f22142753855f4f8fb86da6ff39955ed3c0a11248b0d16948b0"),
            entry(CatalogFamily.LIBERATION_SANS, "BoldItalic", 700, true, 408996, "698da70fc191cc5f33ad4d6d3fe830fe4624b898ea2e3169955928b7c491f1ee"),
            entry(CatalogFamily.LIBERATION_SERIF, "Regular", 400, false, 393576, "058ea80864aef09a23f45cbec2bb5400bc3dfbdea01c3f10538a21fcb497fb74"),
            entry(CatalogFamily.LIBERATION_SERIF, "Bold", 700, false, 370096, "d754ba427cfe0bca54ae052384baa8f842da5bd6550ad4da024ac441e7a7d5ce"),
            entry(CatalogFamily.LIBERATION_SERIF, "Italic", 400, true, 375632, "0e3dea9f8d613e006ccfa62201f33e265d19167bd0907725c3e145368b04fc2e"),
            entry(CatalogFamily.LIBERATION_SERIF, "BoldItalic", 700, true, 376772, "f17db8af71e24d2066b587546021d4f0b296be389512b658dec3c09affeb11a7"),
            entry(CatalogFamily.LIBERATION_MONO, "Regular", 400, false, 319508, "f2b83c763e8afd21709333370bed4774337fae82267937e2b5aea7e2fbd922c1"),
            entry(CatalogFamily.LIBERATION_MONO, "Bold", 700, false, 307996, "bd62a0672d0b9b6710b01df434c80ad54fa5f0835207eb7b17b7a761463067bb"),
            entry(CatalogFamily.LIBERATION_MONO, "Italic", 400, true, 281536, "605c01c711b44480a7508d349dfbf3264e81fa43d69e61cfa7d10b86e764c4d1"),
            entry(CatalogFamily.LIBERATION_MONO, "BoldItalic", 700, true, 284068, "79451f3c09fe25116098853b7a2ca6e2436220ccc11af022979adbcf195be130"),
        )
        private fun entry(family: CatalogFamily, style: String, weight: Int, italic: Boolean, bytes: Long, sha256: String): CatalogFontAsset {
            val label = if (style == "BoldItalic") "Bold Italic" else style
            val id = "${family.slug}-${family.version}-${style.lowercase(Locale.ROOT)}"
            val filename = family.displayName.replace(" ", "") + "-$style.ttf"
            return CatalogFontAsset(id,
                "${family.directoryUrl}/$filename",
                sha256, bytes, FontFaceMetadata(family.displayName, label, weight, italic, 0),
                DocumentFontOrigin(id, "${family.displayName} $label", family.version, "", imported = false))
        }
        fun forApplication(context: Context): DocumentFontCatalog {
            val application = context.applicationContext
            return DocumentFontCatalog { path ->
                application.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
            }
        }
    }
}

/** An app command selects a known catalog ID. Document text can never supply this client's URL. */
internal class DocumentFontDownloader(private val catalog: DocumentFontCatalog, private val store: DocumentFontStore) {
    fun download(id: String, signal: CancellationSignal, progress: (Long, Long) -> Unit): DocumentFontInventory {
        val asset = catalog.asset(id) ?: throw IOException("This font is not in the downloadable catalog")
        signal.throwIfCanceled()
        val origin = asset.origin.copy(notice = catalog.notice(asset))
        return readPinnedDownload(asset.url, asset.bytes, "font", signal, progress) { stream ->
            store.install(stream, origin, asset.bytes, asset.sha256, asset.bytes) { signal.throwIfCanceled() }
        }
    }
}
