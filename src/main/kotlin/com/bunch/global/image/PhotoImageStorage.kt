package com.bunch.global.image

import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import io.micrometer.core.instrument.Metrics
import jakarta.annotation.PostConstruct
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.MediaType
import org.springframework.stereotype.Service
import java.awt.image.BufferedImage
import java.time.Duration
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.CompletableFuture

@Service
class PhotoImageStorage(
    private val objects: R2ObjectStorage = R2ObjectStorage(),
    @Value("\${photo-image.max-dimension:4096}")
    private val maxDimension: Int = 4096,
    private val metrics: PhotoUploadMetrics = PhotoUploadMetrics(Metrics.globalRegistry)
) {
    // Load the native codec before worker threads race to initialize it on the first batch.
    @PostConstruct
    fun initializePhotoCodec() {
        WebpEncoder.encode(BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB), fast = true)
    }

    fun inspectBytes(bytes: ByteArray, contentType: String? = MediaType.IMAGE_JPEG_VALUE): PhotoImage {
        if (!contentType.equals(MediaType.IMAGE_JPEG_VALUE, ignoreCase = true)) {
            reject(PhotoImageRejection.UNSUPPORTED_FORMAT)
        }
        if (bytes.size > MAX_BYTES) reject(PhotoImageRejection.TOO_LARGE)
        if (bytes.size < 4 || bytes[bytes.lastIndex - 1] != 0xff.toByte() || bytes.last() != 0xd9.toByte()) {
            reject(PhotoImageRejection.UNSUPPORTED_FORMAT)
        }
        val header = try {
            JpegHeaderInspector.inspect(bytes)
        } catch (_: RuntimeException) {
            reject(PhotoImageRejection.UNSUPPORTED_FORMAT)
        }
        if (maxOf(header.width, header.height) > maxDimension) reject(PhotoImageRejection.RESOLUTION_EXCEEDED)
        if (header.hasLocationMetadata) reject(PhotoImageRejection.LOCATION_METADATA)
        val orientation = try {
            JpegOrientation.read(bytes)
        } catch (_: IllegalArgumentException) {
            reject(PhotoImageRejection.UNSUPPORTED_FORMAT)
        }
        return if (orientation >= 5) {
            PhotoImage(bytes, header.height, header.width)
        } else {
            PhotoImage(bytes, header.width, header.height)
        }
    }

    fun signStagingPut(
        key: String,
        contentLength: Long,
        sha256Hex: String? = null,
        expiresIn: Duration = DEFAULT_PUT_EXPIRATION
    ): PresignedPut = try {
        val sha256Base64 = sha256Hex?.let {
            Base64.getEncoder().encodeToString(HexFormat.of().parseHex(it))
        }
        objects.signPut(
            key = key,
            contentLength = contentLength,
            contentType = MediaType.IMAGE_JPEG_VALUE,
            sha256Base64 = sha256Base64,
            expiresIn = expiresIn
        )
    } catch (_: Exception) {
        throw BusinessException(ErrorCode.PHOTO_IMAGE_STORAGE_FAILED)
    }

    fun headStaging(key: String): StagingObjectHead? = try {
        metrics.r2Head { objects.headStaging(key) }
    } catch (_: Exception) {
        throw BusinessException(ErrorCode.PHOTO_IMAGE_STORAGE_FAILED)
    }

    fun readStaging(key: String, expectedBytes: Int): ByteArray? {
        require(expectedBytes in 1..MAX_BYTES)
        val bytes = try {
            objects.getStagingBytes(key, expectedBytes)
        } catch (_: Exception) {
            throw BusinessException(ErrorCode.PHOTO_IMAGE_STORAGE_FAILED)
        } ?: return null
        // A staging object may change after HEAD. Never buffer more than the reserved size plus one byte.
        if (bytes.size > MAX_BYTES) reject(PhotoImageRejection.TOO_LARGE)
        if (bytes.size != expectedBytes) reject(PhotoImageRejection.UNSUPPORTED_FORMAT)
        return bytes
    }

    fun deleteStaging(key: String?) = objects.deleteStaging(key)

    fun upload(image: PhotoImage): StoredImage {
        val pair = try {
            metrics.webp { PhotoThumbnail.createPair(image.bytes) }
        } catch (_: Exception) {
            reject(PhotoImageRejection.UNSUPPORTED_FORMAT)
        }
        return upload(pair)
    }

    fun upload(pair: EncodedPhotoPair?): StoredImage {
        if (pair == null) reject(PhotoImageRejection.UNSUPPORTED_FORMAT)
        val key = "photos/${UUID.randomUUID()}/original.webp"
        try {
            val thumbnail = CompletableFuture.runAsync(
                { metrics.writeThumbnail { objects.put(ImageObjectKeys.thumbnail(key), pair.thumbnail) } },
                { task -> Thread.startVirtualThread(task) }
            )
            try {
                metrics.writeOriginal { objects.put(key, pair.original) }
            } finally {
                // A late PUT must never recreate an object after compensation.
                thumbnail.join()
            }
            return StoredImage(key)
        } catch (_: Exception) {
            // PUT may have succeeded before its response was lost. Attempt both objects independently.
            metrics.cleanup { objects.deleteImage(key) }
            throw BusinessException(ErrorCode.PHOTO_IMAGE_STORAGE_FAILED)
        }
    }

    fun delete(objectKey: String?) = objects.deleteImage(objectKey)

    private fun reject(reason: PhotoImageRejection): Nothing = throw PhotoImageRejectedException(reason)

    companion object {
        const val MAX_BYTES = 30 * 1024 * 1024
        val DEFAULT_PUT_EXPIRATION: Duration = Duration.ofMinutes(10)
        val BATCH_PUT_EXPIRATION: Duration = Duration.ofHours(6)
    }
}
