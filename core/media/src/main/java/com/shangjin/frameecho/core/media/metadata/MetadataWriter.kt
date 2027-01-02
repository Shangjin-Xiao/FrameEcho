package com.shangjin.frameecho.core.media.metadata

import android.content.Context
import androidx.exifinterface.media.ExifInterface
import com.shangjin.frameecho.core.media.utils.DateTimeUtils
import com.shangjin.frameecho.core.media.utils.ExifUtils
import com.shangjin.frameecho.core.media.utils.LogUtils
import com.shangjin.frameecho.core.model.VideoMetadata
import java.io.File

/**
 * Writes video metadata into exported image EXIF data.
 *
 * Preserves original video information including:
 * - Date/time of recording
 * - GPS coordinates
 * - Device information
 * - Camera settings (ISO, exposure, etc.)
 * - Generic capture source and non-sensitive technical parameters (excluding source filenames/paths)
 */
object MetadataWriter {
    /**
     * Write video metadata to an image file's EXIF data.
     *
     * @param context The context for debuggable checking in logs
     * @param imageFile The exported image file
     * @param metadata Video metadata to write
     */
    fun writeMetadata(
        context: Context,
        imageFile: File,
        metadata: VideoMetadata,
        outputWidth: Int? = null,
        outputHeight: Int? = null,
    ) {
        try {
            val exif = ExifInterface(imageFile)
            writeExifData(exif, metadata, outputWidth = outputWidth, outputHeight = outputHeight)
            exif.saveAttributes()
        } catch (e: Exception) {
            // Log but don't fail the export
            LogUtils.w(context, "MetadataWriter", "Failed to write EXIF metadata", e)
        }
    }

    /**
     * Write EXIF attributes from [metadata] into an already-opened [ExifInterface].
     *
     * This is the single source of truth for EXIF attribute population and is
     * called both from [writeMetadata] (file-based) and from [FrameExporter]
     * (URI / byte-array based).
     *
     * **Note:** the caller is responsible for calling [ExifInterface.saveAttributes]
     * after this method returns.
     */
    internal fun writeExifData(
        exif: ExifInterface,
        metadata: VideoMetadata,
        outputWidth: Int? = null,
        outputHeight: Int? = null,
    ) {
        // Date/Time (ignore unset epoch sentinels such as 1904-01-01 / 1970-01-01)
        metadata.dateTime?.let { dateTime ->
            DateTimeUtils.resolveCreationDateExifParts(dateTime)?.let { parts ->
                exif.setAttribute(ExifInterface.TAG_DATETIME, parts.dateTime)
                exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, parts.dateTime)
                exif.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, parts.dateTime)
                exif.setAttribute(ExifInterface.TAG_SUBSEC_TIME, parts.subSec)
                exif.setAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, parts.subSec)
                exif.setAttribute(ExifInterface.TAG_SUBSEC_TIME_DIGITIZED, parts.subSec)
                parts.offset?.let { offset ->
                    exif.setAttribute(ExifInterface.TAG_OFFSET_TIME, offset)
                    exif.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, offset)
                    exif.setAttribute(ExifInterface.TAG_OFFSET_TIME_DIGITIZED, offset)
                }
            }
        }

        // GPS Location
        val latitude = metadata.latitude
        val longitude = metadata.longitude
        if (latitude != null && longitude != null) {
            exif.setLatLong(latitude, longitude)
        }

        // GPS Altitude
        metadata.altitude?.let { alt ->
            exif.setAttribute(ExifInterface.TAG_GPS_ALTITUDE, ExifUtils.formatRational(alt))
            exif.setAttribute(
                ExifInterface.TAG_GPS_ALTITUDE_REF,
                if (alt >= 0) "0" else "1",
            )
        }

        // Device info
        metadata.make?.let { raw ->
            sanitizeMetadataString(raw).takeIf { it.isNotEmpty() }?.let {
                exif.setAttribute(ExifInterface.TAG_MAKE, it)
            }
        }
        metadata.model?.let { raw ->
            sanitizeMetadataString(raw).takeIf { it.isNotEmpty() }?.let {
                exif.setAttribute(ExifInterface.TAG_MODEL, it)
            }
        }

        // Camera settings
        metadata.iso?.let {
            // TAG_ISO_SPEED_RATINGS is deprecated in favor of TAG_PHOTOGRAPHIC_SENSITIVITY
            exif.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, it.toString())
        }
        metadata.exposureTime?.let { raw ->
            val normalized = ExifUtils.normalizeExposureTime(raw)
            if (normalized != null) {
                exif.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, normalized)
            }
        }
        metadata.fNumber?.let {
            exif.setAttribute(ExifInterface.TAG_F_NUMBER, it.toString())
        }
        metadata.focalLength?.let {
            exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, ExifUtils.formatRational(it))
        }

        // Image dimensions (prefer actual exported dimensions; fall back to rotated source video dimensions)
        val rotatedSourceWidth: Int
        val rotatedSourceHeight: Int
        if (metadata.rotation == 90 || metadata.rotation == 270) {
            rotatedSourceWidth = metadata.videoHeight
            rotatedSourceHeight = metadata.videoWidth
        } else {
            rotatedSourceWidth = metadata.videoWidth
            rotatedSourceHeight = metadata.videoHeight
        }
        val effectiveWidth = outputWidth?.takeIf { it > 0 } ?: rotatedSourceWidth
        val effectiveHeight = outputHeight?.takeIf { it > 0 } ?: rotatedSourceHeight
        if (effectiveWidth > 0) {
            val widthStr = effectiveWidth.toString()
            exif.setAttribute(ExifInterface.TAG_IMAGE_WIDTH, widthStr)
            exif.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, widthStr)
        }
        if (effectiveHeight > 0) {
            val heightStr = effectiveHeight.toString()
            exif.setAttribute(ExifInterface.TAG_IMAGE_LENGTH, heightStr)
            exif.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, heightStr)
        }

        // Software tag
        exif.setAttribute(ExifInterface.TAG_SOFTWARE, "FrameEcho")

        // User comment with non-sensitive video source and technical info (never includes source filename/path)
        val comment = buildUserComment(metadata)
        exif.setAttribute(ExifInterface.TAG_USER_COMMENT, comment)
    }

    /**
     * Build the user comment string with sanitized non-sensitive technical metadata values.
     * Source filenames and storage paths are intentionally excluded to prevent leaking
     * original file names or directory structures in exported EXIF data.
     * Exposed as internal for testing to avoid Android framework dependencies.
     */
    internal fun buildUserComment(metadata: VideoMetadata): String =
        buildString {
            append("Source: video frame capture")
            metadata.codec?.let { raw ->
                sanitizeMetadataString(raw).takeIf { it.isNotEmpty() }?.let {
                    append("; Codec: $it")
                }
            }
            metadata.frameRate.takeIf { it > 0 }?.let { append("; FPS: $it") }
        }

    /**
     * Sanitize metadata strings to prevent injection or corruption.
     * - Removes control characters (including newlines)
     * - Truncates excessively long strings
     */
    private fun sanitizeMetadataString(value: String): String {
        return value
            .filter { it >= ' ' && it != '\u007F' } // Keep only printable ASCII/Unicode (remove < 32 and DEL)
            .trim()
            .take(100) // Truncate to 100 chars
    }
}
