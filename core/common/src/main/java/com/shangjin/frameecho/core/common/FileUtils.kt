package com.shangjin.frameecho.core.common

import java.text.DecimalFormatSymbols
import java.util.Locale

/**
 * Common file utilities.
 */
object FileUtils {
    private class CachedZeroDigit(
        val locale: Locale,
        val isAsciiZero: Boolean,
    )

    @Volatile
    private var cachedZeroDigit: CachedZeroDigit? = null

    private fun usesAsciiZeroDigit(locale: Locale): Boolean {
        val cached = cachedZeroDigit
        if (cached != null && (cached.locale === locale || cached.locale == locale)) {
            return cached.isAsciiZero
        }
        val isAscii = DecimalFormatSymbols.getInstance(locale).zeroDigit == '0'
        cachedZeroDigit = CachedZeroDigit(locale, isAscii)
        return isAscii
    }

    /**
     * Format file size to human-readable string.
     */
    fun formatFileSize(bytes: Long): String {
        if (bytes < 0) return "$bytes B"
        return when {
            bytes >= 1_073_741_824 -> "%.1f GB".format(bytes / 1_073_741_824.0)
            bytes >= 1_048_576 -> "%.1f MB".format(bytes / 1_048_576.0)
            bytes >= 1_024 -> "%.1f KB".format(bytes / 1_024.0)
            else -> "$bytes B"
        }
    }

    /**
     * Format duration in milliseconds to human-readable string.
     */
    fun formatDuration(durationMs: Long): String {
        val safeDurationMs = durationMs.coerceAtLeast(0L)
        val totalSeconds = safeDurationMs / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60

        return if (hours > 0) {
            "%d:%02d:%02d".format(hours, minutes, seconds)
        } else {
            "%d:%02d".format(minutes, seconds)
        }
    }

    /**
     * Format duration in milliseconds with millisecond precision.
     */
    fun formatDurationWithMillis(durationMs: Long): String {
        val safeDurationMs = durationMs.coerceAtLeast(0L)
        val totalSeconds = safeDurationMs / 1000L
        val hours = totalSeconds / 3600L
        val minutes = ((totalSeconds % 3600L) / 60L).toInt()
        val seconds = (totalSeconds % 60L).toInt()
        val millis = (safeDurationMs % 1000L).toInt()

        val locale = Locale.getDefault(Locale.Category.FORMAT)
        if (!usesAsciiZeroDigit(locale)) {
            return if (hours > 0L) {
                String.format(locale, "%d:%02d:%02d.%03d", hours, minutes, seconds, millis)
            } else {
                String.format(locale, "%d:%02d.%03d", minutes, seconds, millis)
            }
        }

        val sb = StringBuilder(24)
        if (hours > 0L) {
            sb.append(hours)
            sb.append(':')
            appendTwoDigits(sb, minutes)
        } else {
            sb.append(minutes)
        }
        sb.append(':')
        appendTwoDigits(sb, seconds)
        sb.append('.')
        appendThreeDigits(sb, millis)
        return sb.toString()
    }

    private fun appendTwoDigits(
        sb: StringBuilder,
        value: Int,
    ) {
        sb.append(('0'.code + (value / 10)).toChar())
        sb.append(('0'.code + (value % 10)).toChar())
    }

    private fun appendThreeDigits(
        sb: StringBuilder,
        value: Int,
    ) {
        sb.append(('0'.code + (value / 100)).toChar())
        sb.append(('0'.code + ((value / 10) % 10)).toChar())
        sb.append(('0'.code + (value % 10)).toChar())
    }
}
