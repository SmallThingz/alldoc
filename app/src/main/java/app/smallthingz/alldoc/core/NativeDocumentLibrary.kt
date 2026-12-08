package app.smallthingz.alldoc.core

/** Shared primitives may live in the stock document library or the managed app library. */
internal object NativeDocumentLibrary {
    val AVAILABLE = load("alldoc")
    val supportAvailable: Boolean by lazy { AVAILABLE || load("alldoc_app") }

    private fun load(name: String): Boolean = try {
        System.loadLibrary(name)
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    } catch (_: SecurityException) {
        false
    }
}
