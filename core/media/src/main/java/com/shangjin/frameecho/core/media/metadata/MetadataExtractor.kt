package com.shangjin.frameecho.core.media.metadata

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.shangjin.frameecho.core.media.utils.DateTimeUtils
import com.shangjin.frameecho.core.media.utils.ExifUtils
import com.shangjin.frameecho.core.media.utils.LogUtils
import com.shangjin.frameecho.core.media.utils.getIntegerOrNullSafe
import com.shangjin.frameecho.core.media.utils.getIntegerSafe
import com.shangjin.frameecho.core.media.utils.getLongOrNullSafe
import com.shangjin.frameecho.core.media.utils.getStringOrNullSafe
import com.shangjin.frameecho.core.model.VideoMetadata
import kotlinx.coroutines.CancellationException

/**
 * Extracts metadata from video files for lossless preservation in exported images.
 *
 * Uses [MediaMetadataRetriever], [MediaExtractor], and [ContentResolver] fallbacks to capture
 * the fullest possible set of original recording data:
 * - Creation date/time (validating against unset epoch sentinels like 1904-01-01 / 1970-01-01)
 * - GPS location (latitude, longitude, altitude)
 * - Device information (make, model)
 * - Camera settings (ISO, exposure time, f-number, focal length)
 * - Video technical details (resolution, frame rate, bitrate, codec, duration, rotation)
 */
object MetadataExtractor {
    private const val TAG = "MetadataExtractor"
    private const val MEDIA_DOCUMENTS_AUTHORITY = "com.android.providers.media.documents"
    private const val EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY = "com.android.externalstorage.documents"
    private const val MIN_VALID_CREATION_EPOCH_SEC = DateTimeUtils.MIN_VALID_CREATION_EPOCH_MS / 1000L
    private const val MAX_REASONABLE_EPOCH_SEC = 9_999_999_999L

    internal val KEYS_MAKE =
        arrayOf(
            "com.android.manufacturer",
            "com.apple.quicktime.make",
            "manufacturer",
            "make",
        )
    internal val KEYS_MODEL =
        arrayOf(
            "com.android.model",
            "com.apple.quicktime.model",
            "model",
        )
    internal val KEYS_CREATION_DATE =
        arrayOf(
            "com.apple.quicktime.creationdate",
            "creation-time",
            "creation_time",
        )
    private val GENERIC_DEVICE_PLACEHOLDERS =
        setOf(
            "android",
            "unknown",
            "generic",
            "none",
            "null",
            "n/a",
            "default",
        )

    internal val KEYS_ISO = arrayOf("iso", "iso-speed", "iso_speed", "com.android.iso")
    internal val KEYS_EXPOSURE_TIME =
        arrayOf(
            "exposure-time",
            "exposure_time",
            "shutter-speed",
            "shutter_speed",
            "com.android.exposure-time",
        )
    internal val KEYS_F_NUMBER =
        arrayOf(
            "f-number",
            "f_number",
            "aperture",
            "com.android.aperture",
        )
    internal val KEYS_FOCAL_LENGTH =
        arrayOf(
            "focal-length",
            "focal_length",
            "focal-length-mm",
            "com.android.focal-length",
        )

    /**
     * Extract all available metadata from a video file.
     *
     * @param context Android context
     * @param videoUri URI of the video file
     * @return VideoMetadata with all available fields populated
     */
    fun extract(
        context: Context,
        videoUri: Uri,
    ): VideoMetadata = extract(context, videoUri, null, null)

    /**
     * Optimized extract method that allows reusing existing MediaMetadataRetriever and MediaFormat.
     *
     * @param context Android context
     * @param videoUri URI of the video file
     * @param retriever Optional existing MediaMetadataRetriever (must be setDataSource'd)
     * @param mediaFormat Optional existing MediaFormat
     * @return VideoMetadata with all available fields populated
     */
    fun extract(
        context: Context,
        videoUri: Uri,
        retriever: MediaMetadataRetriever? = null,
        mediaFormat: MediaFormat? = null,
    ): VideoMetadata {
        val useRetriever = retriever ?: MediaMetadataRetriever()
        val shouldRelease = retriever == null

        return try {
            if (shouldRelease) {
                useRetriever.setDataSource(context, videoUri)
            }

            val format = mediaFormat ?: getVideoTrackFormat(context, videoUri)

            val base = extractFromRetriever(useRetriever, videoUri, format)
            // Enrich with MediaExtractor track-level data (explicit creation date, camera make/model,
            // frame rate, codec, etc.) before falling back to ContentResolver creation date.
            val enriched =
                if (format != null) {
                    enrichWithTrackFormat(base, format)
                } else {
                    base
                }
            if (enriched.dateTime == null) {
                val fallbackDate = queryContentResolverCreationDate(context, videoUri)
                if (fallbackDate != null) enriched.copy(dateTime = fallbackDate) else enriched
            } else {
                enriched
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogUtils.e(context, TAG, "Failed to extract metadata", e)
            val fallbackDate = queryContentResolverCreationDate(context, videoUri)
            VideoMetadata(
                dateTime = fallbackDate,
                sourceFileName = extractSafeSourceFileName(videoUri.lastPathSegment),
            )
        } finally {
            if (shouldRelease) {
                try {
                    useRetriever.release()
                } catch (e: Exception) {
                    LogUtils.w(context, TAG, "Failed to release retriever", e)
                }
            }
        }
    }

    // ── MediaMetadataRetriever pass ─────────────────────────────────────

    internal fun extractFromRetriever(
        retriever: MediaMetadataRetriever,
        videoUri: Uri,
        format: MediaFormat? = null,
    ): VideoMetadata {
        val dateTime =
            retriever
                .extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_DATE,
                )?.let { normalizeDateTime(it) }

        val location =
            retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_LOCATION,
            )
        val (latitude, longitude) = parseLocation(location)
        val altitude = parseAltitude(location)

        val formatWidth = format?.let { it.getIntegerOrNullSafe(MediaFormat.KEY_WIDTH) } ?: 0
        val width =
            if (formatWidth > 0) {
                formatWidth
            } else {
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            }

        val formatHeight = format?.let { it.getIntegerOrNullSafe(MediaFormat.KEY_HEIGHT) } ?: 0
        val height =
            if (formatHeight > 0) {
                formatHeight
            } else {
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            }

        val formatRotation = format?.let { it.getIntegerOrNullSafe(MediaFormat.KEY_ROTATION) } ?: -1
        val rotation =
            if (formatRotation >= 0) {
                formatRotation
            } else {
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            }

        val formatDuration =
            format?.let { (it.getLongOrNullSafe(MediaFormat.KEY_DURATION)?.let { d -> d / 1000 }) } ?: 0L
        val duration =
            if (formatDuration > 0) {
                formatDuration
            } else {
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
            }

        val formatBitrate = format?.let { it.getIntegerOrNullSafe(MediaFormat.KEY_BIT_RATE)?.toLong() } ?: 0L
        val bitrate =
            if (formatBitrate > 0) {
                formatBitrate
            } else {
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() ?: 0
            }

        // CAPTURE_FRAMERATE is the original sensor capture rate (if available)
        val captureFrameRate =
            retriever
                .extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE,
                )?.toFloatOrNull() ?: 0f

        val formatCodec = format?.let { it.getStringOrNullSafe(MediaFormat.KEY_MIME) }
        val codec = formatCodec ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)

        val trackDateTime =
            format
                ?.let { getStringFromKeyArray(it, KEYS_CREATION_DATE) }
                ?.let { normalizeDateTime(it) }
        val effectiveDateTime = trackDateTime ?: dateTime

        // Extract real camera make/model from track-level device keys instead of misusing
        // METADATA_KEY_AUTHOR / METADATA_KEY_WRITER.
        val make = format?.let { getStringFromKeyArray(it, KEYS_MAKE) }?.let(::sanitizeDeviceField)
        val model = format?.let { getStringFromKeyArray(it, KEYS_MODEL) }?.let(::sanitizeDeviceField)

        return VideoMetadata(
            dateTime = effectiveDateTime,
            latitude = latitude,
            longitude = longitude,
            altitude = altitude,
            make = make,
            model = model,
            rotation = rotation,
            videoWidth = width,
            videoHeight = height,
            frameRate = captureFrameRate,
            bitrate = bitrate,
            codec = codec,
            durationMs = duration,
            sourceFileName = extractSafeSourceFileName(videoUri.lastPathSegment),
        )
    }

    /**
     * Strips Android SAF volume prefixes (e.g. `primary:`, `1234-5678:`) and directory paths
     * from a URI's last path segment, returning only a safe basename for in-memory [VideoMetadata].
     *
     * This value is never written into exported EXIF metadata.
     */
    internal fun extractSafeSourceFileName(rawSegment: String?): String? {
        val withoutVolume = rawSegment?.takeIf { it.isNotBlank() }?.substringAfterLast(':') ?: return null
        val lastSeparatorIndex = withoutVolume.lastIndexOfAny(charArrayOf('/', '\\'))
        val candidate =
            if (lastSeparatorIndex >= 0) {
                withoutVolume.substring(lastSeparatorIndex + 1)
            } else {
                withoutVolume
            }
        val sanitized =
            candidate
                .filter { it >= ' ' && it != '\u007F' }
                .trim()
        return sanitized.takeIf { it.isNotEmpty() && it != "." && it != ".." }
    }

    // ── ContentResolver creation-date fallback ──────────────────────────

    /**
     * Queries [ContentResolver] for a valid creation date when embedded container metadata is
     * missing, unparseable, or an unset epoch sentinel (such as MP4 epoch zero `1904-01-01`).
     *
     * Priority:
     * 1. `MediaStore.Video.Media.DATE_TAKEN` (`"datetaken"`) — supported by Android Photo Picker
     *    (`PickVisualMedia`) and `MediaStore`.
     * 2. For trusted local gallery/storage providers (`media`, `media.documents`,
     *    `externalstorage.documents`), falls back to `DATE_MODIFIED` or `COLUMN_LAST_MODIFIED`
     *    (the same timestamp gallery apps display when `DATE_TAKEN` is absent). Third-party
     *    `FileProvider` URIs (e.g. share-sheet copies) deliberately skip modified-time fallback
     *    so stripped media never receives a fabricated copy timestamp.
     */
    internal fun queryContentResolverCreationDate(
        context: Context,
        videoUri: Uri,
    ): String? {
        if (videoUri.scheme != ContentResolver.SCHEME_CONTENT) return null

        queryTimestampColumn(
            context = context,
            uri = videoUri,
            columnName = MediaStore.Video.Media.DATE_TAKEN,
            defaultInSeconds = false,
        )?.let { millis ->
            return DateTimeUtils.formatEpochMillisToIso(millis)
        }

        val normalizedAuthority = videoUri.authority?.substringAfterLast('@') ?: return null
        val fallbackColumn =
            when (normalizedAuthority) {
                MediaStore.AUTHORITY -> MediaStore.MediaColumns.DATE_MODIFIED to true
                MEDIA_DOCUMENTS_AUTHORITY,
                EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY,
                -> DocumentsContract.Document.COLUMN_LAST_MODIFIED to false
                else -> return null
            }

        val fallbackMillis =
            queryTimestampColumn(
                context = context,
                uri = videoUri,
                columnName = fallbackColumn.first,
                defaultInSeconds = fallbackColumn.second,
            ) ?: return null

        return DateTimeUtils.formatEpochMillisToIso(fallbackMillis)
    }

    private fun queryTimestampColumn(
        context: Context,
        uri: Uri,
        columnName: String,
        defaultInSeconds: Boolean,
    ): Long? =
        try {
            val resolver = context.contentResolver ?: return null
            resolver.query(uri, arrayOf(columnName), null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                readCursorTimestampMillis(
                    cursor = cursor,
                    columnIndex = cursor.getColumnIndex(columnName),
                    defaultInSeconds = defaultInSeconds,
                )
            }
        } catch (ignored: IllegalArgumentException) {
            // Expected when a ContentProvider (e.g. Photo Picker or DocumentsProvider) does not
            // expose the probed column name in its projection.
            null
        } catch (ignored: UnsupportedOperationException) {
            // Expected on providers that do not support metadata queries.
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogUtils.w(context, TAG, "Failed to query $columnName from ContentResolver", e)
            null
        }

    private fun readCursorTimestampMillis(
        cursor: Cursor,
        columnIndex: Int,
        defaultInSeconds: Boolean,
    ): Long? {
        if (columnIndex < 0 || cursor.isNull(columnIndex)) return null
        val numericValue =
            try {
                cursor.getLong(columnIndex)
            } catch (e: CancellationException) {
                throw e
            } catch (ignored: Exception) {
                // Provider may store the timestamp column as text rather than an integer.
                null
            }
        if (numericValue != null && numericValue != 0L) {
            return normalizeProviderTimestampMillis(numericValue, defaultInSeconds)
        }
        val stringValue =
            try {
                cursor.getString(columnIndex)
            } catch (e: CancellationException) {
                throw e
            } catch (ignored: Exception) {
                // Column cannot be coerced to text.
                null
            } ?: return null
        stringValue.trim().toLongOrNull()?.let { parsedLong ->
            return normalizeProviderTimestampMillis(parsedLong, defaultInSeconds)
        }
        return DateTimeUtils.parseValidCreationMillis(stringValue)
    }

    internal fun normalizeProviderTimestampMillis(
        rawValue: Long,
        defaultInSeconds: Boolean,
    ): Long? {
        if (rawValue <= 0L) return null
        val candidateMillis =
            if (defaultInSeconds) {
                when {
                    rawValue in MIN_VALID_CREATION_EPOCH_SEC..MAX_REASONABLE_EPOCH_SEC -> rawValue * 1000L
                    DateTimeUtils.isValidCreationEpochMillis(rawValue) -> rawValue
                    else -> return null
                }
            } else {
                when {
                    DateTimeUtils.isValidCreationEpochMillis(rawValue) -> rawValue
                    rawValue in MIN_VALID_CREATION_EPOCH_SEC..MAX_REASONABLE_EPOCH_SEC -> rawValue * 1000L
                    else -> return null
                }
            }
        return candidateMillis.takeIf(DateTimeUtils::isValidCreationEpochMillis)
    }

    // ── MediaExtractor enrichment ───────────────────────────────────────

    /**
     * Enrich metadata with track-level information from MediaExtractor.
     * This gives us codec-mime, accurate frame rate, and more fields
     * that MediaMetadataRetriever sometimes misses.
     */
    internal fun enrichWithTrackFormat(
        base: VideoMetadata,
        format: MediaFormat,
    ): VideoMetadata {
        val mime = format.getStringOrNullSafe(MediaFormat.KEY_MIME) ?: base.codec
        val trackWidth = format.getIntegerSafe(MediaFormat.KEY_WIDTH, base.videoWidth)
        val trackHeight = format.getIntegerSafe(MediaFormat.KEY_HEIGHT, base.videoHeight)

        // Frame rate: prefer MediaExtractor's KEY_FRAME_RATE over capture rate
        // CAPTURE_FRAMERATE is the sensor rate (e.g. 240fps for slo-mo) which diverges
        // from the playback frame rate; use track frame rate when available.
        val trackFrameRate = format.getIntegerSafe(MediaFormat.KEY_FRAME_RATE, 0)
        val effectiveFrameRate =
            when {
                trackFrameRate > 0 -> trackFrameRate.toFloat()
                base.frameRate > 0f -> base.frameRate
                else -> 0f
            }

        // Bitrate from track
        val trackBitrate = format.getIntegerSafe(MediaFormat.KEY_BIT_RATE, 0).toLong()
        val effectiveBitrate = if (base.bitrate > 0) base.bitrate else trackBitrate

        // Rotation from track (container-level rotation)
        val trackRotation = format.getIntegerSafe(MediaFormat.KEY_ROTATION, base.rotation)

        val trackDateTime =
            getStringFromKeyArray(format, KEYS_CREATION_DATE)
                ?.let { normalizeDateTime(it) }
        val trackMake = getStringFromKeyArray(format, KEYS_MAKE)?.let(::sanitizeDeviceField)
        val trackModel = getStringFromKeyArray(format, KEYS_MODEL)?.let(::sanitizeDeviceField)

        val trackIso = getIntFromKeyArray(format, KEYS_ISO)
        val trackExposureTime =
            getStringFromKeyArray(format, KEYS_EXPOSURE_TIME)
                ?.takeIf { it.isNotBlank() }
        val trackFNumber = getFloatFromKeyArray(format, KEYS_F_NUMBER)
        val trackFocalLength = getFloatFromKeyArray(format, KEYS_FOCAL_LENGTH)

        return base.copy(
            dateTime = trackDateTime ?: base.dateTime,
            make = trackMake ?: sanitizeDeviceField(base.make),
            model = trackModel ?: sanitizeDeviceField(base.model),
            codec = mime ?: base.codec,
            videoWidth = if (trackWidth > 0) trackWidth else base.videoWidth,
            videoHeight = if (trackHeight > 0) trackHeight else base.videoHeight,
            frameRate = effectiveFrameRate,
            bitrate = effectiveBitrate,
            rotation = trackRotation,
            iso = base.iso ?: trackIso,
            exposureTime = base.exposureTime ?: ExifUtils.normalizeExposureTime(trackExposureTime),
            fNumber = base.fNumber ?: trackFNumber?.toDouble(),
            focalLength = base.focalLength ?: trackFocalLength?.toDouble(),
        )
    }

    internal fun sanitizeDeviceField(value: String?): String? {
        val trimmed = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.lowercase(java.util.Locale.US) in GENERIC_DEVICE_PLACEHOLDERS) return null
        return trimmed
    }

    internal fun getStringFromKeys(
        format: MediaFormat,
        vararg keys: String,
    ): String? = getStringFromKeyArray(format, keys)

    private fun getStringFromKeyArray(
        format: MediaFormat,
        keys: Array<out String>,
    ): String? {
        for (key in keys) {
            val value = format.getStringOrNullSafe(key) ?: continue
            if (value.isNotBlank()) return value
        }
        return null
    }

    internal fun getIntFromKeys(
        format: MediaFormat,
        vararg keys: String,
    ): Int? = getIntFromKeyArray(format, keys)

    private fun getIntFromKeyArray(
        format: MediaFormat,
        keys: Array<out String>,
    ): Int? {
        for (key in keys) {
            val value =
                try {
                    format.getInteger(key)
                } catch (ignored: Exception) {
                    null
                }
            if (value != null) return value
        }
        return null
    }

    internal fun getFloatFromKeys(
        format: MediaFormat,
        vararg keys: String,
    ): Float? = getFloatFromKeyArray(format, keys)

    private fun getFloatFromKeyArray(
        format: MediaFormat,
        keys: Array<out String>,
    ): Float? {
        for (key in keys) {
            val floatValue =
                try {
                    format.getFloat(key)
                } catch (ignored: Exception) {
                    null
                }
            if (floatValue != null) return floatValue

            val stringValue =
                try {
                    format.getString(key)
                } catch (ignored: Exception) {
                    null
                }
            val parsedFloat = stringValue?.toFloatOrNull()
            if (parsedFloat != null) return parsedFloat
        }
        return null
    }

    private fun parseAltitude(location: String?): Double? {
        if (location.isNullOrBlank()) return null
        val clean = location.trimEnd('/')
        val secondSignIndex = clean.indexOfAny(charArrayOf('+', '-'), startIndex = 1)
        if (secondSignIndex < 0) return null
        val thirdSignIndex = clean.indexOfAny(charArrayOf('+', '-'), startIndex = secondSignIndex + 1)
        if (thirdSignIndex < 0) return null
        return clean.substring(thirdSignIndex).toDoubleOrNull()
    }

    // ── GPS location parsing ────────────────────────────────────────────

    /**
     * Parse GPS location string from video metadata.
     * Format is typically "+DD.DDDD+DDD.DDDD/" or "+DD.DDDD-DDD.DDDD/"
     */
    internal fun parseLocation(location: String?): Pair<Double?, Double?> {
        if (location.isNullOrBlank()) return Pair(null, null)

        return try {
            val clean = location.trim().trimEnd('/')
            val secondSignIndex = clean.indexOfAny(charArrayOf('+', '-'), startIndex = 1)
            if (secondSignIndex < 0) return Pair(null, null)
            val thirdSignIndex = clean.indexOfAny(charArrayOf('+', '-'), startIndex = secondSignIndex + 1)

            val lat = clean.substring(0, secondSignIndex).toDoubleOrNull() ?: return Pair(null, null)
            val lon =
                if (thirdSignIndex > secondSignIndex) {
                    clean.substring(secondSignIndex, thirdSignIndex).toDoubleOrNull()
                } else {
                    clean.substring(secondSignIndex).toDoubleOrNull()
                }
            Pair(lat, lon)
        } catch (ignored: Exception) {
            Pair(null, null)
        }
    }

    // ── Date/time normalisation ─────────────────────────────────────────

    private fun normalizeDateTime(dateStr: String): String? = DateTimeUtils.normalizeCreationDate(dateStr)

    // ── Track format helpers ────────────────────────────────────────────

    /**
     * Get the MediaFormat for the first video track.
     */
    fun getVideoTrackFormat(
        context: Context,
        videoUri: Uri,
    ): MediaFormat? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, videoUri, null)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    return format
                }
            }
            null
        } catch (e: Exception) {
            LogUtils.w(context, "MetadataExtractor", "Failed to read video track format", e)
            null
        } finally {
            extractor.release()
        }
    }
}
