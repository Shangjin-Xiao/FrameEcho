package com.shangjin.frameecho.core.common

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import java.text.DecimalFormatSymbols
import java.util.Locale

/**
 * Tests for [FileUtils].
 */
class FileUtilsTest {
    private var defaultLocale: Locale? = null

    @Before
    fun setUp() {
        defaultLocale = Locale.getDefault()
        Locale.setDefault(Locale.US)
    }

    @After
    fun tearDown() {
        defaultLocale?.let { Locale.setDefault(it) }
    }

    // formatFileSize Tests

    @Test
    fun formatFileSize_negativeBytes_returnsNegativeB() {
        assertEquals("-1 B", FileUtils.formatFileSize(-1))
    }

    @Test
    fun formatFileSize_zeroBytes_returnsZeroB() {
        assertEquals("0 B", FileUtils.formatFileSize(0))
    }

    @Test
    fun formatFileSize_belowOneKB_returnsBytes() {
        assertEquals("1023 B", FileUtils.formatFileSize(1023))
    }

    @Test
    fun formatFileSize_exactOneKB_returnsOneKB() {
        assertEquals("1.0 KB", FileUtils.formatFileSize(1024))
    }

    @Test
    fun formatFileSize_oneAndHalfKB_returnsCorrectKB() {
        assertEquals("1.5 KB", FileUtils.formatFileSize(1536))
    }

    @Test
    fun formatFileSize_exactOneMB_returnsOneMB() {
        assertEquals("1.0 MB", FileUtils.formatFileSize(1048576))
    }

    @Test
    fun formatFileSize_justBelowOneMB_roundsToKB() {
        // 1048575 / 1024.0 = 1023.999... -> rounds to 1024.0
        assertEquals("1024.0 KB", FileUtils.formatFileSize(1048575))
    }

    @Test
    fun formatFileSize_exactOneGB_returnsOneGB() {
        assertEquals("1.0 GB", FileUtils.formatFileSize(1073741824))
    }

    @Test
    fun formatFileSize_justBelowOneGB_roundsToMB() {
        // 1073741823 / 1048576.0 = 1023.999... -> rounds to 1024.0
        assertEquals("1024.0 MB", FileUtils.formatFileSize(1073741823))
    }

    @Test
    fun formatFileSize_largeGB_returnsCorrectGB() {
        // 100 GB
        assertEquals("100.0 GB", FileUtils.formatFileSize(107374182400))
    }

    @Test
    fun formatFileSize_terabytes_returnsGB() {
        // 1 TB = 1024 GB. The current implementation caps at GB.
        assertEquals("1024.0 GB", FileUtils.formatFileSize(1099511627776))
    }

    // formatDuration Tests

    @Test
    fun formatDuration_negative_clampsToZero() {
        assertEquals("0:00", FileUtils.formatDuration(-1))
        assertEquals("0:00", FileUtils.formatDuration(-1000))
    }

    @Test
    fun formatDuration_zero_returnsZeroTime() {
        assertEquals("0:00", FileUtils.formatDuration(0))
    }

    @Test
    fun formatDuration_lessThanOneSecond_returnsZeroTime() {
        assertEquals("0:00", FileUtils.formatDuration(999))
    }

    @Test
    fun formatDuration_exactOneSecond_returnsOneSecond() {
        assertEquals("0:01", FileUtils.formatDuration(1000))
    }

    @Test
    fun formatDuration_singleDigitSeconds_padsCorrectly() {
        assertEquals("0:05", FileUtils.formatDuration(5000))
    }

    @Test
    fun formatDuration_fiftyNineSeconds_returnsCorrectTime() {
        assertEquals("0:59", FileUtils.formatDuration(59000))
    }

    @Test
    fun formatDuration_oneMinute_returnsCorrectTime() {
        assertEquals("1:00", FileUtils.formatDuration(60000))
    }

    @Test
    fun formatDuration_oneMinuteOneSecond_returnsCorrectTime() {
        assertEquals("1:01", FileUtils.formatDuration(61000))
    }

    @Test
    fun formatDuration_fiftyNineMinutesFiftyNineSeconds_returnsCorrectTime() {
        assertEquals("59:59", FileUtils.formatDuration(3599000))
    }

    @Test
    fun formatDuration_oneHour_returnsCorrectTime() {
        assertEquals("1:00:00", FileUtils.formatDuration(3600000))
    }

    @Test
    fun formatDuration_oneHourOneMinuteOneSecond_returnsCorrectTime() {
        assertEquals("1:01:01", FileUtils.formatDuration(3661000))
    }

    @Test
    fun formatDuration_oneHourFiveMinutesFiveSeconds_padsCorrectly() {
        // 1 * 3600 + 5 * 60 + 5 = 3600 + 300 + 5 = 3905 sec -> 3905000 ms
        assertEquals("1:05:05", FileUtils.formatDuration(3905000))
    }

    @Test
    fun formatDuration_largeDuration_returnsCorrectTime() {
        // 100 hours
        val duration = 100L * 3600 * 1000
        assertEquals("100:00:00", FileUtils.formatDuration(duration))
    }

    // formatDurationWithMillis Tests

    @Test
    fun formatDurationWithMillis_zero_returnsZeroWithMillis() {
        assertEquals("0:00.000", FileUtils.formatDurationWithMillis(0))
    }

    @Test
    fun formatDurationWithMillis_secondsAndMillis_returnsExpectedFormat() {
        assertEquals("0:01.234", FileUtils.formatDurationWithMillis(1234))
    }

    @Test
    fun formatDurationWithMillis_hourRange_returnsExpectedFormat() {
        assertEquals("1:01:01.234", FileUtils.formatDurationWithMillis(3_661_234))
    }

    @Test
    fun formatDurationWithMillis_negative_clampsToZero() {
        assertEquals("0:00.000", FileUtils.formatDurationWithMillis(-1))
        assertEquals("0:00.000", FileUtils.formatDurationWithMillis(Long.MIN_VALUE))
    }

    @Test
    fun formatDurationWithMillis_millisecondBoundaries_padsCorrectly() {
        assertEquals("0:00.001", FileUtils.formatDurationWithMillis(1L))
        assertEquals("0:00.009", FileUtils.formatDurationWithMillis(9L))
        assertEquals("0:00.010", FileUtils.formatDurationWithMillis(10L))
        assertEquals("0:00.099", FileUtils.formatDurationWithMillis(99L))
        assertEquals("0:00.100", FileUtils.formatDurationWithMillis(100L))
        assertEquals("0:00.999", FileUtils.formatDurationWithMillis(999L))
        assertEquals("0:01.000", FileUtils.formatDurationWithMillis(1_000L))
        assertEquals("0:59.999", FileUtils.formatDurationWithMillis(59_999L))
        assertEquals("1:00.000", FileUtils.formatDurationWithMillis(60_000L))
        assertEquals("10:05.009", FileUtils.formatDurationWithMillis(605_009L))
        assertEquals("59:59.999", FileUtils.formatDurationWithMillis(3_599_999L))
        assertEquals("1:00:00.000", FileUtils.formatDurationWithMillis(3_600_000L))
        assertEquals("100:00:00.005", FileUtils.formatDurationWithMillis(360_000_005L))
    }

    @Test
    fun formatDurationWithMillis_asciiAndLocalizedDigitLocales_matchesStringFormatExactly() {
        val sampleDurations =
            listOf(
                Long.MIN_VALUE,
                -500L,
                0L,
                1L,
                12L,
                123L,
                999L,
                1_000L,
                1_234L,
                59_999L,
                60_000L,
                605_009L,
                3_599_999L,
                3_600_000L,
                3_661_234L,
                360_000_005L,
                Long.MAX_VALUE,
            )
        val arabicIndicLocale = Locale.forLanguageTag("ar-EG-u-nu-arab")
        assertNotEquals(
            "Expected non-ASCII zero digit for ar-EG-u-nu-arab",
            '0',
            DecimalFormatSymbols.getInstance(arabicIndicLocale).zeroDigit,
        )

        val localesToVerify =
            listOf(
                Locale.US,
                Locale.SIMPLIFIED_CHINESE,
                Locale.JAPAN,
                Locale.forLanguageTag("es-ES"),
                arabicIndicLocale,
                Locale.forLanguageTag("ar-SA-u-nu-arab"),
                Locale.forLanguageTag("fa-IR-u-nu-ext"),
                Locale.forLanguageTag("bn-BD-u-nu-beng"),
                Locale.US, // Switch back to ASCII locale to verify cache invalidation in both directions
            )

        for (locale in localesToVerify) {
            Locale.setDefault(locale)
            for (durationMs in sampleDurations) {
                val expected = referenceFormatDurationWithMillis(locale, durationMs)
                val actual = FileUtils.formatDurationWithMillis(durationMs)
                assertEquals(
                    "Mismatch for locale=${locale.toLanguageTag()} durationMs=$durationMs",
                    expected,
                    actual,
                )
            }
        }

        // Explicit spot check of Arabic-Indic glyph output
        Locale.setDefault(arabicIndicLocale)
        assertEquals("٠:٠١.٢٣٤", FileUtils.formatDurationWithMillis(1_234L))
        assertEquals("١:٠١:٠١.٢٣٤", FileUtils.formatDurationWithMillis(3_661_234L))
    }

    private fun referenceFormatDurationWithMillis(
        locale: Locale,
        durationMs: Long,
    ): String {
        val safeDurationMs = durationMs.coerceAtLeast(0L)
        val totalSeconds = safeDurationMs / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        val millis = safeDurationMs % 1000L
        return if (hours > 0L) {
            String.format(locale, "%d:%02d:%02d.%03d", hours, minutes, seconds, millis)
        } else {
            String.format(locale, "%d:%02d.%03d", minutes, seconds, millis)
        }
    }
}
