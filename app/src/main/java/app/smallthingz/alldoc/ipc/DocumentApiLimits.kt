package app.smallthingz.alldoc.ipc

/** The same constants enforce admission and describe it; no engine is initialized for discovery. */
internal object DocumentApiLimits {
    const val SESSIONS_TOTAL = 8
    const val SESSIONS_PER_UID = 2
    const val REQUESTS_PER_SESSION = 2
    const val OUTPUT_BYTES = 32L * 1024 * 1024
    const val CANCEL_AFTER_MILLIS = 60_000L
    const val IMAGE_MIN = 64
    const val IMAGE_MAX = 2048
    const val SHEET_MAX_SCALE = 32.0
    const val PAGE_REGION_MIN = 1
    const val PAGE_REGION_MAX = 2048
    const val PAGE_REGION_PIXELS = 2_000_000L
}
