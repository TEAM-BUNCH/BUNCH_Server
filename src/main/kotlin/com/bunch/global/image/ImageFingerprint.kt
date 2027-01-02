package com.bunch.global.image

import java.awt.image.BufferedImage
import java.awt.image.DataBufferByte
import java.awt.image.PixelInterleavedSampleModel
import java.io.ByteArrayInputStream
import java.io.IOException
import javax.imageio.ImageIO

/**
 * A 64-bit value that sums up what an image looks like, so two shots of nearly the same scene can be told apart from
 * two different pictures (photo box 4.2.8 rule 1). It is a difference hash: the image is shrunk to a grid of 9 by 8
 * brightness values, and each bit tells whether a cell is brighter than the cell on its right. The values of two
 * similar images differ in only a few bits, so the number of different bits is the distance between them.
 *
 * No AI and no library is used, only the image reader of the JDK. The image is read at a reduced size, so a large
 * photo is not decoded in full.
 */
object ImageFingerprint {
    private const val COLUMNS = 9
    private const val ROWS = 8
    private const val READ_SIZE = 512

    /** The value of the image, or null when the bytes are not an image the JDK can read. */
    fun of(bytes: ByteArray): Long? = try {
        ImageDecodeLimiter.withPermit { read(bytes)?.let(::hash) }
    } catch (_: IOException) {
        null
    } catch (_: RuntimeException) {
        null
    }

    internal fun of(photo: PhotoPixels): Long {
        val raw = photo.raw
        return hash(raw, maxOf(1, maxOf(raw.width, raw.height) / READ_SIZE))
    }

    private fun read(bytes: ByteArray): BufferedImage? {
        val input = ImageIO.createImageInputStream(ByteArrayInputStream(bytes)) ?: return null
        return input.use {
            val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return null
            try {
                reader.input = input
                val step = maxOf(1, maxOf(reader.getWidth(0), reader.getHeight(0)) / READ_SIZE)
                val param = reader.defaultReadParam.apply { setSourceSubsampling(step, step, 0, 0) }
                reader.read(0, param)
            } finally {
                reader.dispose()
            }
        }
    }

    private fun hash(image: BufferedImage, step: Int = 1): Long {
        val cells = brightness(image, step)
        var value = 0L
        for (row in 0 until ROWS) {
            for (column in 0 until COLUMNS - 1) {
                value = value shl 1
                if (cells[row][column] > cells[row][column + 1]) value = value or 1L
            }
        }
        return value
    }

    // The mean brightness of each cell of the grid. Every cell covers at least one pixel, even in a tiny image.
    private fun brightness(image: BufferedImage, step: Int): Array<DoubleArray> {
        // Index the same subsampling grid directly instead of copying it into a second raster.
        val width = (image.width - 1) / step + 1
        val height = (image.height - 1) / step + 1
        val raster = image.raster
        val layout = raster.sampleModel as? PixelInterleavedSampleModel
        val bgr = if (image.type == BufferedImage.TYPE_3BYTE_BGR && layout != null &&
            layout.pixelStride == 3 && layout.scanlineStride == image.width * 3 &&
            raster.sampleModelTranslateX == 0 && raster.sampleModelTranslateY == 0 &&
            raster.dataBuffer.offset == 0 && image.colorModel.colorSpace.isCS_sRGB
        ) (raster.dataBuffer as DataBufferByte).data else null
        return Array(ROWS) { row ->
            val top = bound(row, ROWS, height)
            val bottom = maxOf(bound(row + 1, ROWS, height), top + 1)
            DoubleArray(COLUMNS) { column ->
                val left = bound(column, COLUMNS, width)
                val right = maxOf(bound(column + 1, COLUMNS, width), left + 1)
                mean(image, bgr, step, left, right, top, bottom)
            }
        }
    }

    // The first pixel of the part with this index when the length is cut into equal parts. The end is the length.
    private fun bound(index: Int, parts: Int, length: Int): Int = if (index >= parts) length else index * length / parts

    private fun mean(image: BufferedImage, bgr: ByteArray?, step: Int, left: Int, right: Int, top: Int, bottom: Int): Double {
        var sum = 0.0
        var count = 0
        for (y in top until minOf(bottom, image.height)) {
            for (x in left until minOf(right, image.width)) {
                if (bgr != null) {
                    val offset = (y * image.width + x) * step * 3
                    sum += 0.299 * (bgr[offset + 2].toInt() and 255) +
                        0.587 * (bgr[offset + 1].toInt() and 255) + 0.114 * (bgr[offset].toInt() and 255)
                } else {
                    val rgb = image.getRGB(x * step, y * step)
                    sum += 0.299 * (rgb shr 16 and 0xFF) + 0.587 * (rgb shr 8 and 0xFF) + 0.114 * (rgb and 0xFF)
                }
                count++
            }
        }
        return if (count == 0) 0.0 else sum / count
    }
}
