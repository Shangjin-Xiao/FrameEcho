package com.shangjin.frameecho.core.media.utils

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.time.temporal.ChronoField
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs

/**
 * Thread-safe utilities for date and time parsing, validation, and formatting.
 * Replaces repeated instantiation of SimpleDateFormat.
 */
object DateTimeUtils {
    /**
     * Minimum accepted creation timestamp: 1971-01-01T00:00:00Z.
     * Rejects unset container/OS epoch sentinels such as MP4/QuickTime epoch zero
     * (1904-01-01) and Unix epoch zero (1970-01-01) across all UTC offsets (-12..+14).
     */
    internal const val MIN_VALID_CREATION_EPOCH_MS: Long = 31_536_000_000L

    /**
     * Maximum accepted creation timestamp: 9999-12-31T23:59:59.999Z (EXIF 4-digit year limit).
     */
    internal const val MAX_VALID_CREATION_EPOCH_MS: Long = 253_402_300_799_999L

    private const val MAX_EXIF_YEAR: Int = 9999

    private val systemZone: ZoneId
        get() = ZoneId.systemDefault()

    internal data class ExifDateTimeParts(
        val dateTime: String,
        val subSec: String,
        val offset: String?,
    )

    private val ISO_LOCAL_OUT_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
    private val ISO_LOCAL_MILLIS_OUT_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US)
    private val ISO_OFFSET_OUT_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)
    private val ISO_OFFSET_MILLIS_OUT_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US)
    private val EXIF_OUT_FORMATTER = DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss", Locale.US)

    private fun buildStrictFormatter(
        pattern: String,
        caseInsensitive: Boolean = false,
    ): DateTimeFormatter =
        DateTimeFormatterBuilder()
            .apply {
                if (caseInsensitive) parseCaseInsensitive()
            }.appendPattern(pattern)
            .toFormatter(Locale.US)
            .withResolverStyle(ResolverStyle.STRICT)

    private fun buildOffsetFormatter(
        basePattern: String,
        offsetPattern: String,
    ): DateTimeFormatter =
        DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .appendPattern(basePattern)
            .optionalStart()
            .appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true)
            .optionalEnd()
            .appendPattern(offsetPattern)
            .toFormatter(Locale.US)
            .withResolverStyle(ResolverStyle.STRICT)

    private fun buildLocalFractionFormatter(basePattern: String): DateTimeFormatter =
        DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .appendPattern(basePattern)
            .optionalStart()
            .appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true)
            .optionalEnd()
            .toFormatter(Locale.US)
            .withResolverStyle(ResolverStyle.STRICT)

    // Offset/Z-aware input formats
    private val FMT_COMPACT_OFFSET_X = buildOffsetFormatter("uuuuMMdd'T'HHmmss", "X")
    private val FMT_COMPACT_OFFSET_XXX = buildOffsetFormatter("uuuuMMdd'T'HHmmss", "XXX")
    private val FMT_ISO_SECONDS_X = buildStrictFormatter("uuuu-MM-dd'T'HH:mm:ssX", caseInsensitive = true)
    private val FMT_ISO_OFFSET_NO_COLON = buildStrictFormatter("uuuu-MM-dd'T'HH:mm:ssZ", caseInsensitive = true)
    private val FMT_ISO_MILLIS_OFFSET_NO_COLON = buildOffsetFormatter("uuuu-MM-dd'T'HH:mm:ss", "Z")
    private val FMT_SPACE_OFFSET_X = buildOffsetFormatter("uuuu-MM-dd HH:mm:ss", "X")
    private val FMT_SPACE_OFFSET_XXX = buildOffsetFormatter("uuuu-MM-dd HH:mm:ss", "XXX")

    // Local (no offset) input formats
    private val FMT_COMPACT_LOCAL = buildStrictFormatter("uuuuMMdd'T'HHmmss", caseInsensitive = true)
    private val FMT_COMPACT_MILLIS_LOCAL = buildLocalFractionFormatter("uuuuMMdd'T'HHmmss")
    private val FMT_ISO_LOCAL = buildStrictFormatter("uuuu-MM-dd'T'HH:mm:ss", caseInsensitive = true)
    private val FMT_ISO_MILLIS_LOCAL = buildLocalFractionFormatter("uuuu-MM-dd'T'HH:mm:ss")
    private val FMT_SPACE_SEP_DATE_TIME = buildLocalFractionFormatter("uuuu-MM-dd HH:mm:ss")
    private val FMT_EXIF_DATE_TIME = buildStrictFormatter("uuuu:MM:dd HH:mm:ss")
    private val FMT_COMPACT_NO_T = buildStrictFormatter("uuuuMMddHHmmss")
    private val FMT_SPACE_SEP_LOCAL = buildStrictFormatter("uuuu MM dd")
    private val FMT_ISO_DATE_ONLY = buildStrictFormatter("uuuu-MM-dd")

    private val FORMATTERS_OFFSET_COMPACT = listOf(FMT_COMPACT_OFFSET_X, FMT_COMPACT_OFFSET_XXX)
    private val FORMATTERS_OFFSET_ISO_MILLIS =
        listOf(FMT_ISO_MILLIS_OFFSET_NO_COLON, DateTimeFormatter.ISO_OFFSET_DATE_TIME)
    private val FORMATTERS_OFFSET_ISO_STANDARD =
        listOf(DateTimeFormatter.ISO_OFFSET_DATE_TIME, FMT_ISO_SECONDS_X, FMT_ISO_OFFSET_NO_COLON)
    private val FORMATTERS_OFFSET_SPACE = listOf(FMT_SPACE_OFFSET_X, FMT_SPACE_OFFSET_XXX)

    private val FORMATTERS_LOCAL_ISO_MILLIS = listOf(FMT_ISO_MILLIS_LOCAL)
    private val FORMATTERS_LOCAL_ISO_STANDARD = listOf(FMT_ISO_LOCAL)
    private val FORMATTERS_LOCAL_COMPACT = listOf(FMT_COMPACT_LOCAL)
    private val FORMATTERS_LOCAL_COMPACT_MILLIS = listOf(FMT_COMPACT_MILLIS_LOCAL)
    private val FORMATTERS_LOCAL_SPACE_SEP = listOf(FMT_SPACE_SEP_DATE_TIME)
    private val FORMATTERS_LOCAL_EXIF = listOf(FMT_EXIF_DATE_TIME)
    private val FORMATTERS_LOCAL_COMPACT_NO_T = listOf(FMT_COMPACT_NO_T)

    /**
     * Returns whether [epochMillis] represents a valid media creation timestamp
     * (rejecting unset epoch sentinels such as 1904-01-01 and 1970-01-01).
     */
    fun isValidCreationEpochMillis(epochMillis: Long): Boolean = epochMillis in MIN_VALID_CREATION_EPOCH_MS..MAX_VALID_CREATION_EPOCH_MS

    /**
     * Normalizes a media creation date string to ISO 8601 format.
     * Returns null when the input is blank, unparseable, or an invalid epoch sentinel
     * (such as MP4 epoch zero `1904-01-01` or Unix epoch zero `1970-01-01`).
     */
    fun normalizeCreationDate(dateStr: String?): String? {
        if (dateStr.isNullOrBlank()) return null
        val parsed = parseDateTime(dateStr) ?: return null
        if (!isValidCreationEpochMillis(parsedToEpochMillis(parsed))) return null
        return formatParsedToIso(parsed)
    }

    /**
     * Formats a valid creation timestamp in epoch milliseconds as a UTC ISO 8601 string.
     * Returns null if [epochMillis] is outside the valid creation timestamp range.
     */
    fun formatEpochMillisToIso(epochMillis: Long): String? {
        if (!isValidCreationEpochMillis(epochMillis)) return null
        return formatOffsetIso(Instant.ofEpochMilli(epochMillis).atOffset(ZoneOffset.UTC))
    }

    /**
     * Parses a media creation date string to valid epoch milliseconds.
     * Returns null if parsing fails or the timestamp is an invalid epoch sentinel.
     */
    fun parseValidCreationMillis(dateStr: String?): Long? {
        if (dateStr.isNullOrBlank()) return null
        return parseToMillis(dateStr)?.takeIf(::isValidCreationEpochMillis)
    }

    /**
     * Adds a non-negative playback offset in microseconds to a valid creation date string,
     * preserving its original timezone offset (if any) and millisecond precision.
     * Returns null if [dateStr] is blank, unparseable, an invalid epoch sentinel, or overflows
     * the valid EXIF/creation timestamp range.
     */
    fun addOffsetToCreationDate(
        dateStr: String?,
        offsetUs: Long,
    ): String? {
        if (dateStr.isNullOrBlank()) return null
        val parsed = parseDateTime(dateStr) ?: return null
        val baseEpochMs = parsedToEpochMillis(parsed)
        if (!isValidCreationEpochMillis(baseEpochMs)) return null
        val clampedOffsetUs = maxOf(0L, offsetUs)
        if (clampedOffsetUs / 1000L > MAX_VALID_CREATION_EPOCH_MS - baseEpochMs) return null
        val adjusted =
            when (parsed) {
                is ParsedDateTime.Offset -> ParsedDateTime.Offset(parsed.value.plus(clampedOffsetUs, ChronoUnit.MICROS))
                is ParsedDateTime.Local -> ParsedDateTime.Local(parsed.value.plus(clampedOffsetUs, ChronoUnit.MICROS))
                is ParsedDateTime.DateOnly ->
                    ParsedDateTime.Local(parsed.value.atStartOfDay().plus(clampedOffsetUs, ChronoUnit.MICROS))
            }
        if (!isValidCreationEpochMillis(parsedToEpochMillis(adjusted))) return null
        if (toExifLocalDateTime(adjusted).year > MAX_EXIF_YEAR) return null
        return formatParsedToIso(adjusted)
    }

    /**
     * Resolves all EXIF 2.31 date/time components (`DateTime*`, 3-digit `SubSecTime*`, and
     * original `OffsetTime*` when present) from a valid creation date string in a single parse pass.
     *
     * Offset-bearing inputs preserve their original wall-clock time and UTC offset (`Z` as `+00:00`).
     * Local/date-only inputs keep their wall-clock time and omit the offset (`null`).
     */
    internal fun resolveCreationDateExifParts(dateStr: String?): ExifDateTimeParts? {
        if (dateStr.isNullOrBlank()) return null
        val parsed = parseDateTime(dateStr) ?: return null
        if (!isValidCreationEpochMillis(parsedToEpochMillis(parsed))) return null
        val localDateTime = toExifLocalDateTime(parsed)
        if (localDateTime.year > MAX_EXIF_YEAR) return null
        val offset =
            if (parsed is ParsedDateTime.Offset) {
                formatExifOffset(parsed.value.offset)
            } else {
                null
            }
        return ExifDateTimeParts(
            dateTime = EXIF_OUT_FORMATTER.format(localDateTime),
            subSec = formatExifSubSec(localDateTime.nano),
            offset = offset,
        )
    }

    /**
     * Converts a valid media creation date string to EXIF format (`yyyy:MM:dd HH:mm:ss`).
     * Preserves the original wall-clock time for offset-bearing timestamps.
     * Returns null if parsing fails or the timestamp is an invalid epoch sentinel.
     */
    fun convertCreationDateToExif(dateStr: String?): String? = resolveCreationDateExifParts(dateStr)?.dateTime

    /**
     * Extracts the 3-digit millisecond `SubSecTime` string (`000`..`999`) for a valid creation date.
     * Returns null if parsing fails or the timestamp is an invalid epoch sentinel.
     */
    fun extractCreationDateExifSubSec(dateStr: String?): String? = resolveCreationDateExifParts(dateStr)?.subSec

    /**
     * Extracts the EXIF 2.31 `OffsetTime` (`±HH:MM`, with UTC formatted as `+00:00`) corresponding
     * to the original UTC offset when [dateStr] carries an explicit offset.
     * Returns null for local/date-only inputs or invalid/sentinel timestamps.
     */
    fun extractCreationDateExifOffset(dateStr: String?): String? = resolveCreationDateExifParts(dateStr)?.offset

    /**
     * Normalizes a date string to ISO 8601 format.
     * Offset-bearing inputs preserve their original offset.
     * Local inputs remain local (no forced UTC conversion).
     * Returns the original string if parsing fails.
     */
    fun normalizeToIso(dateStr: String): String {
        if (dateStr.isBlank()) return dateStr
        val parsed = parseDateTime(dateStr) ?: return dateStr
        return formatParsedToIso(parsed)
    }

    /**
     * Converts an ISO date string to EXIF format (yyyy:MM:dd HH:mm:ss).
     * Returns null if parsing fails.
     */
    fun convertToExif(isoDate: String): String? {
        if (isoDate.isBlank()) return null
        val parsed = parseDateTime(isoDate) ?: return null
        return formatParsedToExif(parsed)
    }

    /**
     * Parses a date string to milliseconds since epoch.
     * Returns null if parsing fails.
     */
    fun parseToMillis(dateStr: String): Long? {
        if (dateStr.isBlank()) return null
        val parsed = parseDateTime(dateStr) ?: return null
        return parsedToEpochMillis(parsed)
    }

    private sealed class ParsedDateTime {
        data class Offset(
            val value: OffsetDateTime,
        ) : ParsedDateTime()

        data class Local(
            val value: LocalDateTime,
        ) : ParsedDateTime()

        data class DateOnly(
            val value: LocalDate,
        ) : ParsedDateTime()
    }

    private fun parsedToEpochMillis(parsed: ParsedDateTime): Long =
        when (parsed) {
            is ParsedDateTime.Offset -> parsed.value.toInstant().toEpochMilli()
            is ParsedDateTime.Local ->
                parsed.value
                    .atZone(systemZone)
                    .toInstant()
                    .toEpochMilli()
            is ParsedDateTime.DateOnly ->
                parsed.value
                    .atStartOfDay(systemZone)
                    .toInstant()
                    .toEpochMilli()
        }

    private fun formatParsedToIso(parsed: ParsedDateTime): String =
        when (parsed) {
            is ParsedDateTime.Offset -> formatOffsetIso(parsed.value)
            is ParsedDateTime.Local -> formatLocalIso(parsed.value)
            is ParsedDateTime.DateOnly -> ISO_LOCAL_OUT_FORMATTER.format(parsed.value.atStartOfDay())
        }

    private fun toExifLocalDateTime(parsed: ParsedDateTime): LocalDateTime =
        when (parsed) {
            is ParsedDateTime.Offset -> parsed.value.toLocalDateTime()
            is ParsedDateTime.Local -> parsed.value
            is ParsedDateTime.DateOnly -> parsed.value.atStartOfDay()
        }

    private fun formatParsedToExif(parsed: ParsedDateTime): String = EXIF_OUT_FORMATTER.format(toExifLocalDateTime(parsed))

    private fun parseDateTime(dateStr: String): ParsedDateTime? {
        val trimmed = dateStr.trim()
        if (trimmed.isEmpty()) return null

        val normalized = trimmed.replace('t', 'T').replace('z', 'Z')
        parseOffsetDateTime(normalized)?.let { return ParsedDateTime.Offset(it) }
        parseLocalDateTime(normalized)?.let { return ParsedDateTime.Local(it) }
        parseLocalDate(normalized)?.let { return ParsedDateTime.DateOnly(it) }
        return null
    }

    private fun parseOffsetDateTime(dateStr: String): OffsetDateTime? {
        // Fast path: if there is no timezone/offset indicator after 'T' or space, it's not an OffsetDateTime
        val tIndex = dateStr.indexOf('T').let { if (it < 0) dateStr.indexOf(' ') else it }
        if (tIndex < 0) return null

        val timePart = dateStr.substring(tIndex + 1)
        val hasOffset =
            timePart.endsWith("Z", ignoreCase = true) ||
                timePart.contains('+') ||
                timePart.contains('-')
        if (!hasOffset) return null

        val isSpaceSep = dateStr[tIndex] == ' '
        val datePartHasHyphen = dateStr.indexOf('-') in 0 until tIndex
        val hasDot = timePart.contains('.')

        val formatters =
            when {
                isSpaceSep -> FORMATTERS_OFFSET_SPACE
                datePartHasHyphen -> if (hasDot) FORMATTERS_OFFSET_ISO_MILLIS else FORMATTERS_OFFSET_ISO_STANDARD
                else -> FORMATTERS_OFFSET_COMPACT
            }

        for (formatter in formatters) {
            val pos = java.text.ParsePosition(0)
            val parsed = formatter.parseUnresolved(dateStr, pos)
            if (parsed != null && pos.errorIndex < 0 && pos.index == dateStr.length) {
                try {
                    return OffsetDateTime.parse(dateStr, formatter)
                } catch (_: DateTimeParseException) {
                    continue
                }
            }
        }
        return null
    }

    private fun parseLocalDateTime(dateStr: String): LocalDateTime? {
        val tIndex = dateStr.indexOf('T')
        val spaceIndex = if (tIndex < 0) dateStr.indexOf(' ') else -1

        // Use heuristics to select a subset of formatters, preventing performance degradation
        // caused by exception handling in sequential parsing loops for invalid/mismatched formats.
        val formatters =
            when {
                tIndex >= 0 -> {
                    val hasDot = dateStr.indexOf('.', startIndex = tIndex + 1) >= 0
                    val hasHyphen = dateStr.indexOf('-') in 0 until tIndex
                    when {
                        hasHyphen && hasDot -> FORMATTERS_LOCAL_ISO_MILLIS
                        hasHyphen -> FORMATTERS_LOCAL_ISO_STANDARD
                        hasDot -> FORMATTERS_LOCAL_COMPACT_MILLIS
                        else -> FORMATTERS_LOCAL_COMPACT
                    }
                }
                spaceIndex >= 0 -> {
                    val datePartHasColon = dateStr.indexOf(':') in 0 until spaceIndex
                    if (datePartHasColon) FORMATTERS_LOCAL_EXIF else FORMATTERS_LOCAL_SPACE_SEP
                }
                else -> FORMATTERS_LOCAL_COMPACT_NO_T
            }

        for (formatter in formatters) {
            val pos = java.text.ParsePosition(0)
            val parsed = formatter.parseUnresolved(dateStr, pos)
            if (parsed != null && pos.errorIndex < 0 && pos.index == dateStr.length) {
                try {
                    return LocalDateTime.parse(dateStr, formatter)
                } catch (_: DateTimeParseException) {
                    continue
                }
            }
        }
        return null
    }

    private fun parseLocalDate(dateStr: String): LocalDate? {
        val formatter =
            when {
                dateStr.contains('-') -> FMT_ISO_DATE_ONLY
                dateStr.contains(' ') -> FMT_SPACE_SEP_LOCAL
                else -> return null
            }
        val pos = java.text.ParsePosition(0)
        val parsed = formatter.parseUnresolved(dateStr, pos)
        if (parsed != null && pos.errorIndex < 0 && pos.index == dateStr.length) {
            try {
                return LocalDate.parse(dateStr, formatter)
            } catch (_: DateTimeParseException) {
                return null
            }
        }
        return null
    }

    private fun formatLocalIso(localDateTime: LocalDateTime): String {
        val formatter =
            if (localDateTime.nano / 1_000_000 > 0) {
                ISO_LOCAL_MILLIS_OUT_FORMATTER
            } else {
                ISO_LOCAL_OUT_FORMATTER
            }
        return formatter.format(localDateTime)
    }

    private fun formatOffsetIso(offsetDateTime: OffsetDateTime): String {
        val formatter =
            if (offsetDateTime.nano / 1_000_000 > 0) {
                ISO_OFFSET_MILLIS_OUT_FORMATTER
            } else {
                ISO_OFFSET_OUT_FORMATTER
            }
        val formatted = formatter.format(offsetDateTime)
        return if (formatted.endsWith("+00:00")) {
            formatted.removeSuffix("+00:00") + "Z"
        } else {
            formatted
        }
    }

    private fun formatExifSubSec(nano: Int): String = String.format(Locale.US, "%03d", (nano / 1_000_000).coerceIn(0, 999))

    private fun formatExifOffset(offset: ZoneOffset): String {
        val totalSeconds = offset.totalSeconds
        val sign = if (totalSeconds < 0) '-' else '+'
        val absSeconds = abs(totalSeconds)
        val hours = absSeconds / 3600
        val minutes = (absSeconds % 3600) / 60
        return String.format(Locale.US, "%c%02d:%02d", sign, hours, minutes)
    }
}
