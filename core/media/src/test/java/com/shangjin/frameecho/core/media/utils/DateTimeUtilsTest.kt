package com.shangjin.frameecho.core.media.utils

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.TimeZone

class DateTimeUtilsTest {
    private var originalTimeZone: TimeZone? = null

    @Before
    fun setUp() {
        originalTimeZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
    }

    @After
    fun tearDown() {
        originalTimeZone?.let { TimeZone.setDefault(it) }
    }

    @Test
    fun normalizeToIso_withVariousFormats() {
        val testCases =
            mapOf(
                "20231027T103000.500Z" to "2023-10-27T10:30:00.500Z",
                "2023-10-27T10:30:00Z" to "2023-10-27T10:30:00Z",
                "2023-10-27T10:30:00+0000" to "2023-10-27T10:30:00Z",
                "2023-10-27T20:30:00+0800" to "2023-10-27T20:30:00+08:00",
                "2023-10-27T10:30:00.500+0000" to "2023-10-27T10:30:00.500Z",
                "20231027T103000" to "2023-10-27T10:30:00",
                "2023 10 27" to "2023-10-27T00:00:00",
                "2023-10-27T10:30:00" to "2023-10-27T10:30:00",
            )

        for ((input, expected) in testCases) {
            assertEquals("Failed for input: $input", expected, DateTimeUtils.normalizeToIso(input))
        }
    }

    @Test
    fun normalizeToIso_withInvalidInput() {
        assertEquals("invalid", DateTimeUtils.normalizeToIso("invalid"))
        assertEquals("", DateTimeUtils.normalizeToIso(""))
    }

    @Test
    fun convertToExif_withIsoDate() {
        assertEquals("2023:10:27 10:30:00", DateTimeUtils.convertToExif("2023-10-27T10:30:00Z"))
        assertEquals("2023:10:27 10:30:00", DateTimeUtils.convertToExif("20231027T103000.500Z"))
        assertEquals("2023:10:27 20:30:00", DateTimeUtils.convertToExif("2023-10-27T20:30:00+0800"))
    }

    @Test
    fun convertToExif_withInvalidInput() {
        assertNull(DateTimeUtils.convertToExif("invalid"))
        assertNull(DateTimeUtils.convertToExif(""))
    }

    @Test
    fun parseToMillis_withVariousFormats() {
        val expectedUtc = 1698402600000L // 2023-10-27T10:30:00Z
        val expectedLocal =
            LocalDateTime
                .of(2023, 10, 27, 10, 30)
                .atZone(ZoneId.of("Asia/Shanghai"))
                .toInstant()
                .toEpochMilli()
        val expectedOffset =
            LocalDateTime
                .of(2023, 10, 27, 20, 30)
                .atZone(ZoneId.of("Asia/Shanghai"))
                .toInstant()
                .toEpochMilli()

        assertEquals(expectedUtc, DateTimeUtils.parseToMillis("2023-10-27T10:30:00Z"))
        assertEquals(expectedLocal, DateTimeUtils.parseToMillis("20231027T103000"))
        assertEquals(expectedLocal, DateTimeUtils.parseToMillis("2023-10-27T10:30:00"))
        assertEquals(expectedOffset, DateTimeUtils.parseToMillis("2023-10-27T20:30:00+0800"))
        assertEquals(expectedUtc + 500, DateTimeUtils.parseToMillis("20231027T103000.500Z"))
    }

    @Test
    fun parseToMillis_withInvalidInput() {
        assertNull(DateTimeUtils.parseToMillis("invalid"))
        assertNull(DateTimeUtils.parseToMillis(""))
    }

    @Test
    fun benchmarkParsingPerformance() {
        val testInputs =
            listOf(
                "20231027T103000.500Z",
                "2023-10-27T10:30:00Z",
                "2023-10-27T10:30:00+0000",
                "2023-10-27T20:30:00+0800",
                "2023-10-27T10:30:00.500+0000",
                "20231027T103000",
                "2023 10 27",
                "2023-10-27T10:30:00",
                "2023-10-27T10:30:00+08:00",
                "invalid_date_format_test",
            )

        // Warmup
        repeat(10_000) {
            for (input in testInputs) {
                DateTimeUtils.normalizeToIso(input)
            }
        }

        val iterations = 100_000
        val startTime = System.nanoTime()
        repeat(iterations) {
            for (input in testInputs) {
                DateTimeUtils.normalizeToIso(input)
            }
        }
        val elapsedTimeMs = (System.nanoTime() - startTime) / 1_000_000.0
        println("BENCHMARK_RESULT: Total time for ${iterations * testInputs.size} operations: $elapsedTimeMs ms")
    }

    @Test
    fun normalizeToIso_supportsCompactWithoutMillisNegativeOffsetsSpaceOffsetsAndExif() {
        val testCases =
            mapOf(
                "20231027T103000Z" to "2023-10-27T10:30:00Z",
                "20231027T103000+0800" to "2023-10-27T10:30:00+08:00",
                "20231027T103000+08:00" to "2023-10-27T10:30:00+08:00",
                "20231027T103000.500-0500" to "2023-10-27T10:30:00.500-05:00",
                "20231027T103000-0500" to "2023-10-27T10:30:00-05:00",
                "20231027T103000.500" to "2023-10-27T10:30:00.500",
                "2023-10-27 10:30:00Z" to "2023-10-27T10:30:00Z",
                "2023-10-27 18:30:00+08:00" to "2023-10-27T18:30:00+08:00",
                "2023:10:27 10:30:00" to "2023-10-27T10:30:00",
                "2023-10-27" to "2023-10-27T00:00:00",
            )

        for ((input, expected) in testCases) {
            assertEquals("Failed for input: $input", expected, DateTimeUtils.normalizeToIso(input))
        }
    }

    @Test
    fun creationDateHelpers_rejectMp4AndUnixEpochSentinelsAcrossTimezones() {
        val sentinels =
            listOf(
                null,
                "",
                "   ",
                "invalid",
                "0000:00:00 00:00:00",
                "19040101T000000.000Z",
                "19040101T000000Z",
                "1904-01-01T00:00:00Z",
                "1904-01-01T05:00:00",
                "1903-12-31T19:00:00",
                "1904-01-01T00:02:15Z",
                "1970-01-01T00:00:00Z",
                "1970-01-01T00:00:00",
                "1970-01-01T08:00:00+08:00",
                "19700101T000000.000Z",
            )

        for (zoneId in listOf("UTC", "Asia/Shanghai", "Asia/Karachi", "America/New_York")) {
            TimeZone.setDefault(TimeZone.getTimeZone(zoneId))
            for (sentinel in sentinels) {
                assertNull("normalizeCreationDate should reject $sentinel in $zoneId", DateTimeUtils.normalizeCreationDate(sentinel))
                assertNull("convertCreationDateToExif should reject $sentinel in $zoneId", DateTimeUtils.convertCreationDateToExif(sentinel))
                assertNull("parseValidCreationMillis should reject $sentinel in $zoneId", DateTimeUtils.parseValidCreationMillis(sentinel))
                assertNull("extractCreationDateExifOffset should reject $sentinel in $zoneId", DateTimeUtils.extractCreationDateExifOffset(sentinel))
            }
        }
    }

    @Test
    fun creationDateHelpers_acceptValidDatesAndFormatOffsets() {
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
        assertEquals("2026-07-15T14:30:45Z", DateTimeUtils.normalizeCreationDate("20260715T143045.000Z"))
        assertEquals("2026:07:15 14:30:45", DateTimeUtils.convertCreationDateToExif("2026-07-15T14:30:45Z"))
        assertEquals("+00:00", DateTimeUtils.extractCreationDateExifOffset("2026-07-15T14:30:45Z"))
        assertEquals("000", DateTimeUtils.extractCreationDateExifSubSec("2026-07-15T14:30:45Z"))
        assertNull(DateTimeUtils.extractCreationDateExifOffset("2026-07-15T14:30:45"))

        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        assertEquals("+00:00", DateTimeUtils.extractCreationDateExifOffset("2026-07-15T14:30:45Z"))

        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
        assertEquals("+00:00", DateTimeUtils.extractCreationDateExifOffset("2026-07-15T14:30:45Z"))
        assertEquals("2026:07:15 14:30:45", DateTimeUtils.convertCreationDateToExif("2026-07-15T14:30:45Z"))

        assertNull(DateTimeUtils.formatEpochMillisToIso(0L))
        assertNull(DateTimeUtils.formatEpochMillisToIso(-2_082_844_800_000L))
        assertEquals("2023-10-27T10:30:00Z", DateTimeUtils.formatEpochMillisToIso(1_698_402_600_000L))
        assertEquals("2023-10-27T10:30:00.450Z", DateTimeUtils.formatEpochMillisToIso(1_698_402_600_450L))
    }

    @Test
    fun parseAndCreationHelpers_rejectInvalidCalendarDatesAndAcceptLeapDayAndVariants() {
        val invalidDates =
            listOf(
                "2023-02-29",
                "2023-02-29T12:00:00",
                "2023-02-29T12:00:00Z",
                "20230229T120000Z",
                "2024-02-30",
                "2026-04-31T10:00:00Z",
                "2026-03-15 24:00:00",
            )
        for (input in invalidDates) {
            assertNull("Expected null for invalid calendar date: $input", DateTimeUtils.parseToMillis(input))
            assertNull("Expected null from normalizeCreationDate for: $input", DateTimeUtils.normalizeCreationDate(input))
            assertNull("Expected null from convertCreationDateToExif for: $input", DateTimeUtils.convertCreationDateToExif(input))
        }

        assertEquals("2024-02-29T00:00:00", DateTimeUtils.normalizeCreationDate("2024-02-29"))
        assertEquals("2024-02-29T12:00:00Z", DateTimeUtils.normalizeCreationDate("2024-02-29T12:00:00Z"))
        assertEquals("2026-03-15T12:30:45Z", DateTimeUtils.normalizeCreationDate("2026-03-15t12:30:45z"))
        assertEquals("2026-03-15T12:30:45Z", DateTimeUtils.normalizeCreationDate("20260315t123045z"))
        assertEquals("2026-03-15T12:30:45Z", DateTimeUtils.normalizeCreationDate("2026-03-15 12:30:45z"))
        assertEquals("2026-03-15T12:30:45.500", DateTimeUtils.normalizeCreationDate("2026-03-15 12:30:45.500"))
    }

    @Test
    fun exifHelpers_rejectFiveDigitYearAfterOffsetAddition() {
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
        assertEquals("9999:12:31 23:59:59", DateTimeUtils.convertCreationDateToExif("9999-12-31T23:59:59Z"))
        assertEquals("+00:00", DateTimeUtils.extractCreationDateExifOffset("9999-12-31T23:59:59Z"))
        assertNull(DateTimeUtils.addOffsetToCreationDate("9999-12-31T23:59:59Z", 2_000_000L))
        assertNull(DateTimeUtils.addOffsetToCreationDate("9999-12-31T23:59:59Z", Long.MAX_VALUE))
    }

    @Test
    fun addOffsetAndExifParts_preserveOriginalTimezoneAndSubSecAcrossSystemTimezones() {
        val baseInput = "20260405T193000.450+0900"
        val baseEpochMs = DateTimeUtils.parseValidCreationMillis(baseInput)!!

        val cases =
            listOf(
                Triple(0L, "2026:04:05 19:30:00", "450"),
                Triple(350_000L, "2026:04:05 19:30:00", "800"),
                Triple(70_000_000L, "2026:04:05 19:31:10", "450"),
                Triple(1_725_000_000L, "2026:04:05 19:58:45", "450"),
            )

        for (zoneId in listOf("Asia/Shanghai", "America/Los_Angeles", "UTC")) {
            TimeZone.setDefault(TimeZone.getTimeZone(zoneId))
            for ((offsetUs, expectedWallClock, expectedSubSec) in cases) {
                val shiftedIso = DateTimeUtils.addOffsetToCreationDate(baseInput, offsetUs)!!
                assertEquals(
                    "Epoch ms mismatch for offsetUs=$offsetUs in $zoneId",
                    baseEpochMs + offsetUs / 1000L,
                    DateTimeUtils.parseValidCreationMillis(shiftedIso),
                )
                assertEquals(
                    "Wall-clock mismatch for offsetUs=$offsetUs in $zoneId",
                    expectedWallClock,
                    DateTimeUtils.convertCreationDateToExif(shiftedIso),
                )
                assertEquals(
                    "SubSec mismatch for offsetUs=$offsetUs in $zoneId",
                    expectedSubSec,
                    DateTimeUtils.extractCreationDateExifSubSec(shiftedIso),
                )
                assertEquals(
                    "Offset mismatch for offsetUs=$offsetUs in $zoneId",
                    "+09:00",
                    DateTimeUtils.extractCreationDateExifOffset(shiftedIso),
                )
            }
        }
    }

    @Test
    fun addOffsetToCreationDate_handlesLocalTimeNegativeOffsetAndSentinels() {
        assertEquals(
            "2026-04-05T19:30:00.800",
            DateTimeUtils.addOffsetToCreationDate("2026-04-05T19:30:00.450", 350_000L),
        )
        assertNull(DateTimeUtils.extractCreationDateExifOffset("2026-04-05T19:30:00.800"))
        assertEquals("800", DateTimeUtils.extractCreationDateExifSubSec("2026-04-05T19:30:00.800"))

        // Negative offset clamps to 0
        assertEquals(
            "2026-04-05T19:30:00.450+09:00",
            DateTimeUtils.addOffsetToCreationDate("20260405T193000.450+0900", -5_000_000L),
        )

        // Sentinel rejected even with positive offset
        assertNull(DateTimeUtils.addOffsetToCreationDate("1904-01-01T00:00:00Z", 1_000_000L))
        assertNull(DateTimeUtils.addOffsetToCreationDate("1970-01-01T00:00:00Z", 1_000_000L))
        assertNull(DateTimeUtils.addOffsetToCreationDate("invalid", 1_000_000L))
    }
}
