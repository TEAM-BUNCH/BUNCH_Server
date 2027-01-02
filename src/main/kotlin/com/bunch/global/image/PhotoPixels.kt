package com.bunch.global.image

import java.awt.image.BufferedImage

/** Validated JPEG raster before EXIF rotation. Analysis uses the original coordinate system. */
internal class PhotoPixels(val raw: BufferedImage, val orientation: Int) {
    // Match ImageReadParam.setSourceSubsampling(step, step, 0, 0), including the last partial row.
    internal fun sample(longSide: Int): BufferedImage {
        val step = maxOf(1, maxOf(raw.width, raw.height) / longSide)
        if (step == 1) return raw
        val width = (raw.width - 1) / step + 1
        val height = (raw.height - 1) / step + 1
        val source = raw.raster
        val target = source.createCompatibleWritableRaster(width, height)
        var pixel: Any? = null
        for (y in 0 until height) {
            for (x in 0 until width) {
                pixel = source.getDataElements(x * step, y * step, pixel)
                target.setDataElements(x, y, pixel)
            }
        }
        return BufferedImage(raw.colorModel, target, raw.isAlphaPremultiplied, null)
    }
}
