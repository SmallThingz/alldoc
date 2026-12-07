package app.smallthingz.alldoc.core

/** One lazy shared load for the legacy document and descriptor JNI entrypoints. */
internal object NativeDocumentLibrary {
    val AVAILABLE = try {
        System.loadLibrary("alldoc")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    } catch (_: SecurityException) {
        false
    }
}
