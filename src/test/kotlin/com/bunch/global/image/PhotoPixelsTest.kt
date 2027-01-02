package com.bunch.global.image

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.awt.image.BufferedImage
import java.awt.image.DataBufferByte
import java.io.ByteArrayOutputStream
import java.util.Random
import javax.imageio.ImageIO
import kotlin.math.log10

class PhotoPixelsTest {
    @Test
    fun `single decode preserves original subsampling, fingerprint and every quality measurement`() {
        val quality = ImageQuality()
        for ((w, h) in listOf(17 to 9, 1600 to 1200, 1031 to 2049, 3077 to 811, 4096 to 65)) {
            val bytes = jpeg(w, h)
            val pixels = PhotoThumbnail.decode(bytes)
            assertThat(ImageFingerprint.of(pixels)).isEqualTo(ImageFingerprint.of(bytes))
            assertThat(quality.measure(pixels)).isEqualTo(quality.measure(PhotoImage(bytes, w, h)))
        }
    }

    @Test
    fun `fast WebP preserves dimensions and stays within half a dB of default RGB fidelity`() {
        val source = PhotoThumbnail.decode(jpeg(801, 517)).raw
        for (quality in listOf(WebpEncoder.ORIGINAL_QUALITY, WebpEncoder.DEFAULT_QUALITY)) {
            val standard = WebpEncoder.encode(source, quality)
            val fast = WebpEncoder.encode(source, quality, fast = true)
            assertThat(psnr(source, fast)).isGreaterThanOrEqualTo(psnr(source, standard) - 0.5)
        }
    }

    private fun jpeg(width: Int, height: Int): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_3BYTE_BGR)
        Random(43).nextBytes((image.raster.dataBuffer as DataBufferByte).data)
        return ByteArrayOutputStream().use {
            ImageIO.write(image, "jpeg", it)
            it.toByteArray()
        }
    }

    private fun psnr(source: BufferedImage, encoded: ByteArray): Double {
        val result = ImageIO.read(encoded.inputStream())
        assertThat(result.width).isEqualTo(source.width)
        assertThat(result.height).isEqualTo(source.height)
        var squaredError = 0L
        for (y in 0 until source.height) {
            for (x in 0 until source.width) {
                val actual = result.getRGB(x, y)
                val expected = source.getRGB(x, y)
                for (shift in 0..16 step 8) {
                    val difference = ((actual shr shift) and 255) - ((expected shr shift) and 255)
                    squaredError += difference * difference
                }
            }
        }
        return 10 * log10(255.0 * 255 * 3 * source.width * source.height / squaredError)
    }
}
