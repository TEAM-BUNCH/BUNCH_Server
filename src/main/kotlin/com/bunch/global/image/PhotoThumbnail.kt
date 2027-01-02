package com.bunch.global.image

import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.CompletableFuture
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import kotlin.math.roundToInt

/** Creates the private, metadata-free WebP images stored for a photo. */
public object PhotoThumbnail {
    private const val MAX_INPUT_BYTES = 30 * 1024 * 1024
    private const val MAX_DIMENSION = 4096
    private const val MAX_SIDE = 1080
    private const val JPEG_MARKER = 0xff
    private const val JPEG_SOI = 0xd8
    private const val JPEG_EOI = 0xd9

    /**
     * Decodes a validated JPEG once inside [ImageDecodeLimiter] and produces both the EXIF-oriented
     * full-resolution WebP original and the 1080px-fit WebP thumbnail.
     *
     * Invalid, truncated, warning-producing, oversized, or over-dimensioned images are rejected with
     * [IllegalArgumentException].
     */
    @JvmStatic
    public fun createPair(bytes: ByteArray): EncodedPhotoPair =
        ImageDecodeLimiter.withPermit { encode(decode(bytes)) }

    internal fun decode(bytes: ByteArray, maxPixels: Long = MAX_DIMENSION.toLong() * MAX_DIMENSION): PhotoPixels {
        require(bytes.isNotEmpty()) { "Image bytes must not be empty" }
        require(bytes.size <= MAX_INPUT_BYTES) { "Image is larger than 30 MiB" }
        return try {
            readJpeg(bytes, maxPixels)
        } catch (invalid: IllegalArgumentException) {
            throw invalid
        } catch (io: IOException) {
            throw IllegalArgumentException("Image could not be decoded", io)
        } catch (failure: RuntimeException) {
            throw IllegalArgumentException("Image could not be decoded", failure)
        }
    }

    private fun readJpeg(bytes: ByteArray, maxPixels: Long): PhotoPixels {
        val orientation = JpegOrientation.read(bytes)
        requireJpegTerminated(bytes)

        val input = MemoryCacheImageInputStream(ByteArrayInputStream(bytes))
        input.use { imageInput ->
            val reader = ImageIO.getImageReaders(imageInput).asSequence().firstOrNull()
                ?: throw IllegalArgumentException("Unsupported image format")
            try {
                require(reader.formatName.equals("JPEG", ignoreCase = true)) { "JPEG input is required" }
                var warning = false
                reader.addIIOReadWarningListener { _, _ -> warning = true }
                reader.setInput(imageInput, false, false)

                // getWidth/getHeight only inspect the image header. Keep this check before any pixel read.
                val width = reader.getWidth(0)
                val height = reader.getHeight(0)
                require(width in 1..MAX_DIMENSION && height in 1..MAX_DIMENSION) {
                    "Image dimensions exceed 4096px"
                }
                require(!warning) { "Image decoder reported a warning" }
                require(width.toLong() * height <= maxPixels) { "JPEG exceeds reserved pixel count" }
                require(reader.getNumImages(true) == 1) { "Image must contain exactly one frame" }
                require(!warning) { "Image decoder reported a warning" }

                val decoded = reader.read(0)
                    ?: throw IllegalArgumentException("Image decoder returned no pixels")
                require(!warning) { "Image decoder reported a warning" }
                require(decoded.width in 1..MAX_DIMENSION && decoded.height in 1..MAX_DIMENSION) {
                    "Decoded image dimensions are invalid"
                }

                return PhotoPixels(decoded, orientation)
            } finally {
                reader.dispose()
            }
        }
    }

    internal fun encode(photo: PhotoPixels): EncodedPhotoPair {
        val source = photo.raw
        val oriented = orient(source, photo.orientation)
        val scaled = resizeToFit(oriented, source.width, source.height, photo.orientation)
        // Avoid allocating two additional native RGB buffers concurrently on small heaps.
        if (Runtime.getRuntime().maxMemory() < 768L * 1024 * 1024) {
            return EncodedPhotoPair(
                WebpEncoder.encode(oriented, WebpEncoder.ORIGINAL_QUALITY, fast = true),
                WebpEncoder.encode(scaled, WebpEncoder.DEFAULT_QUALITY, fast = true)
            )
        }
        // Both encoders share one decode permit, including on failure.
        val thumbnail = CompletableFuture.supplyAsync {
            WebpEncoder.encode(scaled, WebpEncoder.DEFAULT_QUALITY, fast = true)
        }
        val original: ByteArray
        val preview: ByteArray
        try {
            original = WebpEncoder.encode(oriented, WebpEncoder.ORIGINAL_QUALITY, fast = true)
        } finally {
            preview = thumbnail.join()
        }
        return EncodedPhotoPair(original, preview)
    }

    private fun resizeToFit(
        oriented: BufferedImage,
        rawWidth: Int,
        rawHeight: Int,
        orientation: Int
    ): BufferedImage {
        val scale = minOf(1.0, MAX_SIDE.toDouble() / maxOf(rawWidth, rawHeight))
        val targetWidth = maxOf(1, (rawWidth * scale).roundToInt())
        val targetHeight = maxOf(1, (rawHeight * scale).roundToInt())
        return if (orientation >= 5) {
            resize(oriented, targetHeight, targetWidth)
        } else {
            resize(oriented, targetWidth, targetHeight)
        }
    }

    private fun requireJpegTerminated(bytes: ByteArray) {
        if (bytes.size < 2 || (bytes[0].toInt() and 0xff) != JPEG_MARKER ||
            (bytes[1].toInt() and 0xff) != JPEG_SOI
        ) {
            return
        }

        var position = 2
        var scans = 0
        while (position < bytes.size) {
            require(unsigned(bytes, position) == JPEG_MARKER) { "Invalid JPEG marker" }
            while (position < bytes.size && unsigned(bytes, position) == JPEG_MARKER) position++
            require(position < bytes.size) { "Truncated JPEG marker" }
            val marker = unsigned(bytes, position++)
            require(marker != 0 && marker != JPEG_SOI) { "Invalid JPEG marker" }
            if (marker == JPEG_EOI) {
                require(scans > 0 && position == bytes.size) { "JPEG is truncated or has trailing data" }
                return
            }
            if (marker == 0x01 || marker in 0xd0..0xd7) continue

            require(position + 2 <= bytes.size) { "Truncated JPEG segment" }
            val length = (unsigned(bytes, position) shl 8) or unsigned(bytes, position + 1)
            require(length >= 2 && position + length <= bytes.size) { "Truncated JPEG segment" }
            position += length
            if (marker == 0xda) {
                scans++
                position = nextJpegMarker(bytes, position)
            }
        }
        throw IllegalArgumentException("JPEG has no complete end marker")
    }

    private fun nextJpegMarker(bytes: ByteArray, from: Int): Int {
        var position = from
        while (position < bytes.size - 1) {
            if (unsigned(bytes, position) != JPEG_MARKER) {
                position++
                continue
            }
            val next = unsigned(bytes, position + 1)
            if (next == 0 || next in 0xd0..0xd7) {
                position += 2
                continue
            }
            return position
        }
        throw IllegalArgumentException("Truncated JPEG scan")
    }

    private fun orient(source: BufferedImage, orientation: Int): BufferedImage {
        require(orientation in 1..8)
        if (orientation == 1) return WebpEncoder.toOpaqueRgb(source)
        val destinationWidth = if (orientation >= 5) source.height else source.width
        val destinationHeight = if (orientation >= 5) source.width else source.height
        val destination = BufferedImage(destinationWidth, destinationHeight, BufferedImage.TYPE_INT_RGB)

        for (y in 0 until destinationHeight) {
            for (x in 0 until destinationWidth) {
                val sourceX: Int
                val sourceY: Int
                when (orientation) {
                    2 -> {
                        sourceX = source.width - 1 - x
                        sourceY = y
                    }
                    3 -> {
                        sourceX = source.width - 1 - x
                        sourceY = source.height - 1 - y
                    }
                    4 -> {
                        sourceX = x
                        sourceY = source.height - 1 - y
                    }
                    5 -> {
                        sourceX = y
                        sourceY = x
                    }
                    6 -> {
                        sourceX = y
                        sourceY = source.height - 1 - x
                    }
                    7 -> {
                        sourceX = source.width - 1 - y
                        sourceY = source.height - 1 - x
                    }
                    8 -> {
                        sourceX = source.width - 1 - y
                        sourceY = x
                    }
                    else -> error("Unreachable EXIF orientation")
                }
                destination.setRGB(x, y, opaqueRgb(source.getRGB(sourceX, sourceY)))
            }
        }
        return destination
    }

    private fun resize(source: BufferedImage, width: Int, height: Int): BufferedImage {
        require(width > 0 && height > 0)
        if (source.width == width && source.height == height) return source
        val result = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val graphics = result.createGraphics()
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            graphics.drawImage(source, 0, 0, width, height, null)
        } finally {
            graphics.dispose()
        }
        return result
    }

    private fun opaqueRgb(argb: Int): Int {
        val alpha = (argb ushr 24) and 0xff
        if (alpha == 0xff) return argb
        val inverse = 0xff - alpha
        val red = (((argb ushr 16) and 0xff) * alpha + 0xff * inverse + 127) / 0xff
        val green = (((argb ushr 8) and 0xff) * alpha + 0xff * inverse + 127) / 0xff
        val blue = ((argb and 0xff) * alpha + 0xff * inverse + 127) / 0xff
        return (0xff shl 24) or (red shl 16) or (green shl 8) or blue
    }

    private fun unsigned(bytes: ByteArray, index: Int): Int = bytes[index].toInt() and 0xff
}
