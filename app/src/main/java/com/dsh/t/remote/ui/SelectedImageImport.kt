package com.dsh.t.remote.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.sync.Mutex
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sqrt

/** Conservative fallback for Hosts that predate the imageIntake policy. */
internal const val DEFAULT_SELECTED_IMAGE_MAX_BYTES = 3_670_016
internal const val DEFAULT_SELECTED_IMAGE_MAX_DIMENSION = 2_000
internal const val DEFAULT_SELECTED_IMAGE_MAX_PIXELS = 40_000_000L
internal const val DEFAULT_SELECTED_IMAGE_SOURCE_MAX_DIMENSION = 65_535

/**
 * A picked source is bounded before it reaches a decoder. The source limit is intentionally much
 * smaller than the wire protocol's 512 MiB envelope so a malformed image cannot exhaust a phone.
 * Users can still send larger originals through the lossless file-transfer path.
 */
internal const val MAX_SELECTED_IMAGE_SOURCE_BYTES = 64 * 1024 * 1024
internal val selectedImageNormalizationMutex = Mutex()

internal class SelectedImageTooLargeException : IOException("selected image exceeds the import limit")
internal class SelectedImageDecodeException : IOException("selected image cannot be decoded")
internal class SelectedImageAnimatedException : IOException("animated images must be uploaded as files")
internal class SelectedImageUnsupportedException : IOException("selected image format is not supported")

/** Result passed to the ViewModel only after image bytes have been normalized. */
internal data class NormalizedSelectedImage(
    val bytes: ByteArray,
    val mediaType: String,
    val width: Int,
    val height: Int,
    val policyFingerprint: String? = null,
    val adapted: Boolean = false,
)

internal fun readSelectedImageBytes(input: InputStream, maxBytes: Int): ByteArray {
    require(maxBytes > 0)
    val output = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
    val buffer = ByteArray(16 * 1024)
    var total = 0
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        if (count == 0) continue
        if (total > maxBytes - count) throw SelectedImageTooLargeException()
        output.write(buffer, 0, count)
        total += count
    }
    return output.toByteArray()
}

/**
 * Streams a picked document into an app-private temporary file and always removes it. Large source
 * images therefore never coexist as two Java-heap byte arrays before sampled decoding starts.
 */
internal inline fun <T> withStagedSelectedImage(
    input: InputStream,
    directory: File,
    maxBytes: Long,
    block: (File) -> T,
): T {
    require(maxBytes > 0)
    if (!directory.exists() && !directory.mkdirs()) throw IOException("image staging directory is unavailable")
    val staged = File.createTempFile("dsh-image-", ".source", directory)
    try {
        FileOutputStream(staged).buffered().use { output ->
            val buffer = ByteArray(32 * 1024)
            var total = 0L
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0) continue
                if (total > maxBytes - count) throw SelectedImageTooLargeException()
                output.write(buffer, 0, count)
                total += count
            }
        }
        if (staged.length() <= 0L) throw SelectedImageDecodeException()
        return block(staged)
    } finally {
        staged.delete()
    }
}

internal fun resolveSelectedImageMediaType(declaredType: String?, bytes: ByteArray): String {
    sniffImageMediaType(bytes)?.let { return it }
    return declaredType
        ?.substringBefore(';')
        ?.trim()
        ?.lowercase(Locale.ROOT)
        ?.let { if (it == "image/jpg") "image/jpeg" else it }
        ?.takeIf { it.isNotEmpty() && it != "image/*" }
        ?: "application/octet-stream"
}

private fun readSelectedImagePrefix(file: File, maxBytes: Int = 1024 * 1024): ByteArray =
    file.inputStream().buffered().use { input ->
        val limit = minOf(maxBytes, file.length().coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        val output = ByteArrayOutputStream(minOf(limit, 64 * 1024))
        val buffer = ByteArray(16 * 1024)
        while (output.size() < limit) {
            val count = input.read(buffer, 0, minOf(buffer.size, limit - output.size()))
            if (count < 0) break
            if (count > 0) output.write(buffer, 0, count)
        }
        output.toByteArray()
    }

/** File-backed normalizer used by the document picker to avoid materializing the source in heap. */
internal fun normalizeSelectedImage(
    file: File,
    declaredMediaType: String?,
    maxBytes: Int,
    maxDimension: Int,
    maxPixels: Long,
    policyFingerprint: String? = null,
    acceptedMediaTypes: Set<String> = SUPPORTED_VISUAL_IMAGE_TYPES,
    sourceMaxDimension: Int = DEFAULT_SELECTED_IMAGE_SOURCE_MAX_DIMENSION,
): NormalizedSelectedImage {
    require(file.isFile && file.length() > 0L)
    require(maxBytes > 0)
    require(maxDimension > 0)
    require(maxPixels > 0)
    require(sourceMaxDimension > 0)

    val prefix = readSelectedImagePrefix(file)
    val mediaType = resolveSelectedImageMediaType(declaredMediaType, prefix)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw SelectedImageDecodeException()
    val exifOrientation = if (mediaType.equals("image/jpeg", ignoreCase = true)) readJpegExifOrientation(prefix) else 1
    val swapsAxes = exifOrientation in setOf(5, 6, 7, 8)
    val sourceWidth = if (swapsAxes) bounds.outHeight else bounds.outWidth
    val sourceHeight = if (swapsAxes) bounds.outWidth else bounds.outHeight
    if (sourceWidth > sourceMaxDimension || sourceHeight > sourceMaxDimension) throw SelectedImageTooLargeException()

    val (targetWidth, targetHeight) = selectedImageTargetSize(sourceWidth, sourceHeight, maxDimension, maxPixels)
    val normalizedMediaType = mediaType.trim().lowercase(Locale.ROOT)
    if (normalizedMediaType !in SUPPORTED_VISUAL_IMAGE_TYPES) throw SelectedImageUnsupportedException()
    val allowedMediaTypes = acceptedMediaTypes
        .map { it.trim().lowercase(Locale.ROOT) }
        .filter { it in SUPPORTED_VISUAL_IMAGE_TYPES }
        .toSet()
    if (allowedMediaTypes.isEmpty()) throw SelectedImageUnsupportedException()
    if (normalizedMediaType == "image/gif" && isAnimatedGif(file)) throw SelectedImageAnimatedException()

    val needsAdaptation =
        targetWidth != sourceWidth ||
            targetHeight != sourceHeight ||
            file.length() > maxBytes ||
            normalizedMediaType !in allowedMediaTypes
    if (!needsAdaptation) {
        val bytes = file.inputStream().use { readSelectedImageBytes(it, maxBytes) }
        return NormalizedSelectedImage(
            bytes = bytes,
            mediaType = normalizedMediaType,
            width = sourceWidth,
            height = sourceHeight,
            policyFingerprint = policyFingerprint,
            adapted = false,
        )
    }

    val outputTypes = outputTypesFor(allowedMediaTypes, normalizedMediaType)
    if (outputTypes.isEmpty()) throw SelectedImageUnsupportedException()
    val decoded = try {
        decodeTargetBitmap(file, targetWidth, targetHeight, bounds.outWidth, bounds.outHeight, exifOrientation)
    } catch (error: SelectedImageDecodeException) {
        throw error
    } catch (error: Throwable) {
        throw SelectedImageDecodeException().also { it.initCause(error) }
    }
    return encodeNormalizedBitmap(
        decoded = decoded,
        targetWidth = targetWidth,
        targetHeight = targetHeight,
        outputTypes = outputTypes,
        maxBytes = maxBytes,
        policyFingerprint = policyFingerprint,
    )
}

/**
 * Normalizes one image to a host policy. The decoder is intentionally invoked on a worker by the
 * caller. API 28+ uses ImageDecoder's target size before allocating pixels; older Android uses
 * BitmapFactory's bounds/sample pass and then an exact scale. At most one caller should invoke
 * this function at a time (the UI coordinator enforces that with a single permit).
 */
internal fun normalizeSelectedImage(
    bytes: ByteArray,
    mediaType: String,
    maxBytes: Int,
    maxDimension: Int,
    maxPixels: Long,
    policyFingerprint: String? = null,
    acceptedMediaTypes: Set<String> = SUPPORTED_VISUAL_IMAGE_TYPES,
    sourceMaxDimension: Int = DEFAULT_SELECTED_IMAGE_SOURCE_MAX_DIMENSION,
): NormalizedSelectedImage {
    require(bytes.isNotEmpty())
    require(maxBytes > 0)
    require(maxDimension > 0)
    require(maxPixels > 0)
    require(sourceMaxDimension > 0)

    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw SelectedImageDecodeException()
    val exifOrientation = if (mediaType.equals("image/jpeg", ignoreCase = true)) readJpegExifOrientation(bytes) else 1
    val swapsAxes = exifOrientation in setOf(5, 6, 7, 8)
    val sourceWidth = if (swapsAxes) bounds.outHeight else bounds.outWidth
    val sourceHeight = if (swapsAxes) bounds.outWidth else bounds.outHeight
    if (sourceWidth > sourceMaxDimension || sourceHeight > sourceMaxDimension) {
        throw SelectedImageTooLargeException()
    }

    val (targetWidth, targetHeight) = selectedImageTargetSize(
        sourceWidth,
        sourceHeight,
        maxDimension,
        maxPixels,
    )
    val normalizedMediaType = mediaType.trim().lowercase(Locale.ROOT)
    if (normalizedMediaType !in SUPPORTED_VISUAL_IMAGE_TYPES) {
        throw SelectedImageUnsupportedException()
    }
    val allowedMediaTypes = acceptedMediaTypes
        .map { it.trim().lowercase(Locale.ROOT) }
        .filter { it in SUPPORTED_VISUAL_IMAGE_TYPES }
        .toSet()
    if (allowedMediaTypes.isEmpty()) throw SelectedImageUnsupportedException()
    // Never silently flatten an animation, even when the original bytes fit.
    if (normalizedMediaType == "image/gif" && isAnimatedGif(bytes)) {
        throw SelectedImageAnimatedException()
    }
    val supportedOriginal = normalizedMediaType in allowedMediaTypes
    val needsAdaptation =
        targetWidth != sourceWidth ||
            targetHeight != sourceHeight ||
            bytes.size > maxBytes ||
            !supportedOriginal

    if (!needsAdaptation) {
        return NormalizedSelectedImage(
            bytes = bytes,
            mediaType = normalizedMediaType,
            width = sourceWidth,
            height = sourceHeight,
            policyFingerprint = policyFingerprint,
            adapted = false,
        )
    }

    val outputTypes = outputTypesFor(allowedMediaTypes, normalizedMediaType)
    if (outputTypes.isEmpty()) throw SelectedImageUnsupportedException()

    val decoded = try {
        decodeTargetBitmap(bytes, targetWidth, targetHeight, bounds.outWidth, bounds.outHeight, exifOrientation)
    } catch (error: SelectedImageDecodeException) {
        throw error
    } catch (error: Throwable) {
        throw SelectedImageDecodeException().also { it.initCause(error) }
    }
    return encodeNormalizedBitmap(
        decoded = decoded,
        targetWidth = targetWidth,
        targetHeight = targetHeight,
        outputTypes = outputTypes,
        maxBytes = maxBytes,
        policyFingerprint = policyFingerprint,
    )
}

private fun encodeNormalizedBitmap(
    decoded: Bitmap,
    targetWidth: Int,
    targetHeight: Int,
    outputTypes: List<String>,
    maxBytes: Int,
    policyFingerprint: String?,
): NormalizedSelectedImage {
    var working = scaleBitmap(decoded, targetWidth, targetHeight)
    if (working !== decoded) decoded.recycle()
    try {
        repeat(MAX_IMAGE_RESIZE_PASSES) {
            for (outputType in outputTypes) {
                val format = when (outputType) {
                    "image/png" -> Bitmap.CompressFormat.PNG
                    "image/webp" -> Bitmap.CompressFormat.WEBP
                    else -> Bitmap.CompressFormat.JPEG
                }
                var encodedBitmap = working
                if (format == Bitmap.CompressFormat.JPEG && working.hasAlpha()) {
                    encodedBitmap = Bitmap.createBitmap(working.width, working.height, Bitmap.Config.ARGB_8888)
                    Canvas(encodedBitmap).apply {
                        drawColor(Color.WHITE)
                        drawBitmap(working, 0f, 0f, null)
                    }
                }
                val qualities = if (format == Bitmap.CompressFormat.PNG) intArrayOf(100) else IMAGE_JPEG_QUALITIES
                for (quality in qualities) {
                    val encoded = ByteArrayOutputStream().use { output ->
                        if (!encodedBitmap.compress(format, quality, output)) {
                            throw SelectedImageDecodeException()
                        }
                        output.toByteArray()
                    }
                    if (encoded.size <= maxBytes) {
                        if (encodedBitmap !== working) encodedBitmap.recycle()
                        return NormalizedSelectedImage(
                            bytes = encoded,
                            mediaType = outputType,
                            width = working.width,
                            height = working.height,
                            policyFingerprint = policyFingerprint,
                            adapted = true,
                        )
                    }
                }
                if (encodedBitmap !== working) encodedBitmap.recycle()
            }
            val nextWidth = floor(working.width * IMAGE_RESIZE_FACTOR).toInt().coerceAtLeast(1)
            val nextHeight = floor(working.height * IMAGE_RESIZE_FACTOR).toInt().coerceAtLeast(1)
            if (nextWidth == working.width && nextHeight == working.height) {
                throw SelectedImageTooLargeException()
            }
            val smaller = Bitmap.createScaledBitmap(working, nextWidth, nextHeight, true)
            if (smaller !== working) working.recycle()
            working = smaller
        }
    } finally {
        working.recycle()
    }
    throw SelectedImageTooLargeException()
}

private fun outputTypesFor(acceptedMediaTypes: Set<String>, sourceMediaType: String): List<String> {
    val preferred = listOf("image/webp", "image/jpeg", "image/png")
    return preferred.filter { it in acceptedMediaTypes }.ifEmpty {
        listOf(sourceMediaType).filter { it in acceptedMediaTypes }
    }
}

private fun decodeTargetBitmap(
    bytes: ByteArray,
    targetWidth: Int,
    targetHeight: Int,
    sourceWidth: Int,
    sourceHeight: Int,
    exifOrientation: Int,
): Bitmap = if (Build.VERSION.SDK_INT >= 28) {
    decodeWithImageDecoder(bytes, targetWidth, targetHeight)
} else {
    val swapsAxes = exifOrientation in setOf(5, 6, 7, 8)
    val rawTargetWidth = if (swapsAxes) targetHeight else targetWidth
    val rawTargetHeight = if (swapsAxes) targetWidth else targetHeight
    val options = BitmapFactory.Options().apply {
        inSampleSize = decodeSampleSize(sourceWidth, sourceHeight, rawTargetWidth, rawTargetHeight)
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        ?: throw SelectedImageDecodeException()
    applyExifOrientation(decoded, exifOrientation)
}

private fun decodeTargetBitmap(
    file: File,
    targetWidth: Int,
    targetHeight: Int,
    sourceWidth: Int,
    sourceHeight: Int,
    exifOrientation: Int,
): Bitmap {
    if (Build.VERSION.SDK_INT >= 28) {
        runCatching { decodeWithImageDecoder(file, targetWidth, targetHeight) }
            .getOrNull()
            ?.let { return it }
    }
    // Some vendor decoders and Robolectric builds cannot create an ImageDecoder source from a
    // file. BitmapFactory still performs a bounds/sample decode and preserves the memory guard.
    val swapsAxes = exifOrientation in setOf(5, 6, 7, 8)
    val rawTargetWidth = if (swapsAxes) targetHeight else targetWidth
    val rawTargetHeight = if (swapsAxes) targetWidth else targetHeight
    val options = BitmapFactory.Options().apply {
        inSampleSize = decodeSampleSize(sourceWidth, sourceHeight, rawTargetWidth, rawTargetHeight)
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    val decoded = BitmapFactory.decodeFile(file.absolutePath, options) ?: throw SelectedImageDecodeException()
    return applyExifOrientation(decoded, exifOrientation)
}

@RequiresApi(28)
private fun decodeWithImageDecoder(bytes: ByteArray, targetWidth: Int, targetHeight: Int): Bitmap {
    val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
    return ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        decoder.setTargetSize(targetWidth, targetHeight)
    }
}

@RequiresApi(28)
private fun decodeWithImageDecoder(file: File, targetWidth: Int, targetHeight: Int): Bitmap {
    val source = ImageDecoder.createSource(file)
    return ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        decoder.setTargetSize(targetWidth, targetHeight)
    }
}

internal fun selectedImageTargetSize(
    width: Int,
    height: Int,
    maxDimension: Int,
    maxPixels: Long,
): Pair<Int, Int> {
    require(width > 0 && height > 0 && maxDimension > 0 && maxPixels > 0)
    var scale = min(1.0, maxDimension.toDouble() / maxOf(width, height).toDouble())
    val scaledPixels = width.toDouble() * height.toDouble() * scale * scale
    if (scaledPixels > maxPixels) scale *= sqrt(maxPixels.toDouble() / scaledPixels)
    var targetWidth = floor(width * scale).toInt().coerceAtLeast(1)
    var targetHeight = floor(height * scale).toInt().coerceAtLeast(1)
    while (targetWidth.toLong() * targetHeight > maxPixels) {
        if (targetWidth >= targetHeight && targetWidth > 1) {
            targetWidth--
        } else if (targetHeight > 1) {
            targetHeight--
        } else {
            break
        }
    }
    return targetWidth to targetHeight
}

private fun decodeSampleSize(width: Int, height: Int, targetWidth: Int, targetHeight: Int): Int {
    var sample = 1
    while (width / (sample * 2) >= targetWidth && height / (sample * 2) >= targetHeight) sample *= 2
    return sample
}

private fun scaleBitmap(bitmap: Bitmap, width: Int, height: Int): Bitmap = if (bitmap.width == width && bitmap.height == height) bitmap else Bitmap.createScaledBitmap(bitmap, width, height, true)

private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
    if (orientation !in 2..8) return bitmap
    val matrix = Matrix()
    when (orientation) {
        2 -> matrix.setScale(-1f, 1f)

        3 -> matrix.setRotate(180f)

        4 -> matrix.setScale(1f, -1f)

        5 -> {
            matrix.setRotate(90f)
            matrix.postScale(-1f, 1f)
        }

        6 -> matrix.setRotate(90f)

        7 -> {
            matrix.setRotate(-90f)
            matrix.postScale(-1f, 1f)
        }

        8 -> matrix.setRotate(-90f)
    }
    val oriented = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    if (oriented !== bitmap) bitmap.recycle()
    return oriented
}

/** Bounded EXIF IFD0 orientation parser used by the API 26-27 decode path. */
internal fun readJpegExifOrientation(bytes: ByteArray): Int {
    if (bytes.size < 4 || bytes.u8(0) != 0xFF || bytes.u8(1) != 0xD8) return 1
    var offset = 2
    while (offset + 4 <= bytes.size) {
        while (offset < bytes.size && bytes.u8(offset) != 0xFF) offset++
        while (offset < bytes.size && bytes.u8(offset) == 0xFF) offset++
        if (offset >= bytes.size) return 1
        val marker = bytes.u8(offset++)
        if (marker == 0xD8 || marker == 0xD9 || marker in 0xD0..0xD7) continue
        if (offset + 2 > bytes.size) return 1
        val segmentLength = bytes.u16Be(offset)
        if (segmentLength < 2 || offset + segmentLength > bytes.size) return 1
        if (
            marker == 0xE1 && segmentLength >= 16 &&
            bytes.matchesAscii(offset + 2, "Exif\u0000\u0000")
        ) {
            val tiff = offset + 8
            val littleEndian = when {
                bytes.matchesAscii(tiff, "II") -> true
                bytes.matchesAscii(tiff, "MM") -> false
                else -> return 1
            }
            if (bytes.u16(tiff + 2, littleEndian) != 42) return 1
            val ifdOffset = bytes.u32(tiff + 4, littleEndian)
            if (ifdOffset > Int.MAX_VALUE) return 1
            val ifd = tiff + ifdOffset.toInt()
            if (ifd < tiff || ifd + 2 > bytes.size) return 1
            val count = bytes.u16(ifd, littleEndian)
            for (index in 0 until count) {
                val entry = ifd + 2 + index * 12
                if (entry + 12 > bytes.size) return 1
                if (bytes.u16(entry, littleEndian) == 0x0112 && bytes.u16(entry + 2, littleEndian) == 3) {
                    val value = bytes.u16(entry + 8, littleEndian)
                    return value.takeIf { it in 1..8 } ?: 1
                }
            }
            return 1
        }
        offset += segmentLength
    }
    return 1
}

private fun ByteArray.u8(offset: Int): Int = if (offset in indices) this[offset].toInt() and 0xFF else -1

private fun ByteArray.u16Be(offset: Int): Int = (u8(offset) shl 8) or u8(offset + 1)

private fun ByteArray.u16(offset: Int, littleEndian: Boolean): Int = if (littleEndian) {
    u8(offset) or (u8(offset + 1) shl 8)
} else {
    u16Be(offset)
}

private fun ByteArray.u32(offset: Int, littleEndian: Boolean): Long {
    val a = u8(offset).toLong()
    val b = u8(offset + 1).toLong()
    val c = u8(offset + 2).toLong()
    val d = u8(offset + 3).toLong()
    return if (littleEndian) a or (b shl 8) or (c shl 16) or (d shl 24) else (a shl 24) or (b shl 16) or (c shl 8) or d
}

private fun ByteArray.matchesAscii(offset: Int, value: String): Boolean = offset >= 0 && size >= offset + value.length && value.indices.all { index -> u8(offset + index) == value[index].code }

private fun isAnimatedGif(bytes: ByteArray): Boolean {
    if (!bytes.startsWithAscii("GIF87a") && !bytes.startsWithAscii("GIF89a")) return false
    if (bytes.size < 13) return false
    var offset = 13
    val globalPacked = bytes.u8(10)
    if ((globalPacked and 0x80) != 0) offset += 3 * (1 shl ((globalPacked and 0x07) + 1))
    var frames = 0
    while (offset < bytes.size) {
        when (bytes.u8(offset++)) {
            0x2C -> {
                frames++
                if (frames > 1) return true
                if (offset + 9 > bytes.size) return false
                val localPacked = bytes.u8(offset + 8)
                offset += 9
                if ((localPacked and 0x80) != 0) offset += 3 * (1 shl ((localPacked and 0x07) + 1))
                if (offset >= bytes.size) return false
                offset++ // LZW minimum code size
                offset = skipGifSubBlocks(bytes, offset)
            }

            0x21 -> {
                if (offset >= bytes.size) return false
                offset++ // extension label
                offset = skipGifSubBlocks(bytes, offset)
            }

            0x3B -> return false

            else -> return false
        }
        if (offset < 0) return false
    }
    return false
}

private fun isAnimatedGif(file: File): Boolean = runCatching {
    BufferedInputStream(file.inputStream()).use { input ->
        val header = ByteArray(13)
        if (!input.readFullyOrFalse(header)) return@use false
        if (!header.startsWithAscii("GIF87a") && !header.startsWithAscii("GIF89a")) return@use false
        val globalPacked = header.u8(10)
        if ((globalPacked and 0x80) != 0) {
            val tableBytes = 3L * (1L shl ((globalPacked and 0x07) + 1))
            if (!input.skipFully(tableBytes)) return@use false
        }
        var frames = 0
        while (true) {
            when (input.read()) {
                0x2C -> {
                    frames++
                    if (frames > 1) return@use true
                    val descriptor = ByteArray(9)
                    if (!input.readFullyOrFalse(descriptor)) return@use false
                    val localPacked = descriptor.u8(8)
                    if ((localPacked and 0x80) != 0) {
                        val tableBytes = 3L * (1L shl ((localPacked and 0x07) + 1))
                        if (!input.skipFully(tableBytes)) return@use false
                    }
                    if (input.read() < 0 || !input.skipGifSubBlocks()) return@use false
                }

                0x21 -> {
                    if (input.read() < 0 || !input.skipGifSubBlocks()) return@use false
                }

                0x3B, -1 -> return@use false
                else -> return@use false
            }
        }
        @Suppress("UNREACHABLE_CODE")
        false
    }
}.getOrDefault(false)

private fun InputStream.readFullyOrFalse(buffer: ByteArray): Boolean {
    var offset = 0
    while (offset < buffer.size) {
        val count = read(buffer, offset, buffer.size - offset)
        if (count < 0) return false
        if (count == 0) continue
        offset += count
    }
    return true
}

private fun InputStream.skipFully(byteCount: Long): Boolean {
    var remaining = byteCount
    while (remaining > 0) {
        val skipped = skip(remaining)
        if (skipped > 0) {
            remaining -= skipped
        } else if (read() >= 0) {
            remaining--
        } else {
            return false
        }
    }
    return true
}

private fun InputStream.skipGifSubBlocks(): Boolean {
    while (true) {
        val size = read()
        if (size < 0) return false
        if (size == 0) return true
        if (!skipFully(size.toLong())) return false
    }
}

private fun skipGifSubBlocks(bytes: ByteArray, start: Int): Int {
    var offset = start
    while (offset < bytes.size) {
        val size = bytes.u8(offset++)
        if (size == 0) return offset
        if (offset + size > bytes.size) return -1
        offset += size
    }
    return -1
}

private fun sniffImageMediaType(bytes: ByteArray): String? = when {
    bytes.startsWith(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) -> "image/png"
    bytes.startsWith(0xFF, 0xD8, 0xFF) -> "image/jpeg"
    bytes.startsWithAscii("GIF87a") || bytes.startsWithAscii("GIF89a") -> "image/gif"
    bytes.size >= 12 && bytes.startsWithAscii("RIFF") && bytes.startsWithAscii("WEBP", offset = 8) -> "image/webp"
    else -> null
}

private fun ByteArray.startsWith(vararg signature: Int): Boolean = size >= signature.size && signature.indices.all { index -> this[index].toInt() and 0xFF == signature[index] }

private fun ByteArray.startsWithAscii(value: String, offset: Int = 0): Boolean = size >= offset + value.length && value.indices.all { index -> this[offset + index].toInt() == value[index].code }

internal val SUPPORTED_VISUAL_IMAGE_TYPES = setOf("image/png", "image/jpeg", "image/webp", "image/gif")
private val IMAGE_JPEG_QUALITIES = intArrayOf(92, 84, 74, 62)
private const val MAX_IMAGE_RESIZE_PASSES = 5
private const val IMAGE_RESIZE_FACTOR = 0.8
