package app.smallthingz.alldoc.fonts

import android.content.Context
import app.smallthingz.alldoc.render.DocRenderCore
import java.io.File

/** Same app-private registry for each process; all file work stays in the store's worker methods. */
internal object DocumentFontStores {
    fun forApplication(context: Context): DocumentFontStore {
        val application = context.applicationContext
        return DocumentFontStore(File(application.filesDir, "document-fonts"),
            DocRenderCore.documentFontInspector(application))
    }
}
