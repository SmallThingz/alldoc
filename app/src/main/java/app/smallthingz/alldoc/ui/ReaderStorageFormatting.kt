package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.state.CopySettings
import java.util.Locale
import kotlin.math.abs

internal fun readerBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> String.format(Locale.getDefault(), "%.1f GiB", bytes.toDouble() / (1024L * 1024 * 1024))
    bytes >= 1024L * 1024 -> String.format(Locale.getDefault(), "%.0f MiB", bytes.toDouble() / (1024L * 1024))
    bytes >= 1024 -> String.format(Locale.getDefault(), "%.0f KiB", bytes / 1024.0)
    else -> "$bytes B"
}

internal val copyLimitOptions: List<Long> = listOf<Long>(0, 1, 2, 4, 8, 16, 32, 64, 128, 256, 512, 768,
    1024, 1280, 1536, 1792, 2048, 2560, 3072, 3584, 4096).map { it * 1024 * 1024 } + Long.MAX_VALUE

internal fun copyLimitIndex(settings: CopySettings): Int = when {
    !settings.enabled || settings.maxBytes == 0L -> 0
    settings.maxBytes == Long.MAX_VALUE -> copyLimitOptions.lastIndex
    else -> (1 until copyLimitOptions.lastIndex).minBy { abs(copyLimitOptions[it] - settings.maxBytes) }
}

internal fun copyLimitLabel(bytes: Long): String = when (bytes) {
    0L -> "Off"
    Long.MAX_VALUE -> "Unlimited"
    else -> "${bytes / (1024 * 1024)} MB"
}

internal fun copyLimitSelection(settings: CopySettings, index: Int): CopySettings {
    val bytes = copyLimitOptions[index.coerceIn(copyLimitOptions.indices)]
    return settings.copy(enabled = bytes != 0L, maxBytes = bytes, maxCount = 1_000_000)
}

