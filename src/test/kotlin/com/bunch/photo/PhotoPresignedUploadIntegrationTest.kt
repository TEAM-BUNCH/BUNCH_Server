package com.bunch.photo

import com.bunch.global.common.Sha256
import com.bunch.global.exception.ErrorCode
import com.bunch.global.image.ImageObjectKeys
import com.bunch.global.image.R2TestServer
import com.bunch.global.image.WebpEncoder
import com.bunch.global.job.AsyncJobWorker
import com.bunch.photo.application.PhotoUploadLimits
import com.bunch.photo.domain.PhotoUploadKind
import com.bunch.photo.domain.PhotoUploadSessionStatus
import com.fasterxml.jackson.databind.JsonNode
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import javax.imageio.ImageIO

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PhotoPresignedUploadIntegrationTest : PhotoHttpTestSupport() {
    @Autowired
    private lateinit var asyncJobWorker: AsyncJobWorker

    private val httpClient: HttpClient = HttpClient.newHttpClient()

    @BeforeEach
    fun resetR2AndTables() {
        cleanUploadTables()
        r2.requests.clear()
        r2.objects.clear()
        r2.failPuts = false
        r2.failThumbnail = false
        r2.failDeletes = false
        r2.failHeads = false
        r2.failGets = false
    }

    @AfterEach
    fun cleanupAfterTest() {
        cleanUploadTables()
    }

    @Test
    fun `E2E presign, direct R2 PUT, complete, and async processing produce READY WebP photo and clean staging`() {
        val (ownerId, bunchId) = bunchWithOwner()
        val batchId = UUID.randomUUID()
        val originalHash = "0123456789abcdef".repeat(4)
        val jpegBytes = gradientJpeg(160, 120, brightLeft = true, quality = 0.9f)
        val fileHash = Sha256.hex(jpegBytes)

        val presignData = presign(
            memberId = ownerId,
            bunchId = bunchId,
            batchId = batchId,
            contentLength = jpegBytes.size.toLong(),
            fileHash = fileHash,
            capturedDate = "2026-10-03",
            capturedTime = "14:05:09",
            originalFileHash = originalHash,
            capturedUtcOffset = "+09:00",
            sourceType = "CAMERA",
            capturedMillis = "042",
            deviceModel = "iPhone16,2"
        ).andExpect(status().isOk)
            .andExpect(jsonPath("$.success").value(true))
            .andReturn().data()

        assertThat(presignData.path("status").asText()).isEqualTo("PRESIGNED")
        val uploadId = UUID.fromString(presignData.path("uploadId").asText())
        val presignedUrl = presignData.path("presignedUrl").asText()
        val headers = presignData.path("headers")
        assertThat(headers.path("Content-Type").asText()).isEqualTo("image/jpeg")
        assertThat(headers.path("Content-Length").asText()).isEqualTo(jpegBytes.size.toString())
        assertThat(headers.path("x-amz-checksum-sha256").asText()).isNotBlank()
        assertThat(r2.requests).isEmpty()

        val putResponse = putToR2(presignedUrl, headers, jpegBytes)
        assertThat(putResponse.statusCode()).isEqualTo(200)
        val stagingKey = ImageObjectKeys.stagingPhoto(uploadId)
        assertThat(r2.objects).containsKey("/bunch-test/$stagingKey")

        complete(ownerId, bunchId, uploadId)
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.uploadId").value(uploadId.toString()))
            .andExpect(jsonPath("$.data.status").value("PROCESSING"))

        assertThat(asyncJobWorker.runOnce(Instant.now().plusSeconds(1))).isEqualTo(1)

        val statusData = getStatus(ownerId, bunchId, uploadId)
            .andExpect(status().isOk)
            .andReturn().data()
        assertThat(statusData.path("status").asText()).isEqualTo(PhotoUploadSessionStatus.READY.name)
        assertThat(statusData.path("result").asText()).isEqualTo(PhotoUploadKind.STORED.name)
        val photoId = statusData.path("photoId").asLong()
        assertThat(photoId).isPositive()

        val photoRow = jdbc.queryForMap(
            """SELECT p.file_hash, p.original_file_hash, p.processing_status, p.captured_date::text AS d,
                      p.captured_time::text AS t, p.captured_millis, p.captured_utc_offset, p.width, p.height,
                      a.object_key
               FROM photos p JOIN image_assets a ON a.id = p.image_asset_id
               WHERE p.id = ?""",
            photoId
        )
        assertThat(photoRow["file_hash"]).isEqualTo(fileHash)
        assertThat(photoRow["original_file_hash"]).isEqualTo(originalHash)
        assertThat(photoRow["processing_status"]).isEqualTo("READY")
        assertThat(photoRow["d"]).isEqualTo("2026-10-03")
        assertThat(photoRow["t"]).isEqualTo("14:05:09")
        assertThat(photoRow["captured_millis"]).isEqualTo(42)
        assertThat(photoRow["captured_utc_offset"]).isEqualTo("+09:00")
        assertThat(photoRow["width"]).isEqualTo(160)
        assertThat(photoRow["height"]).isEqualTo(120)

        val objectKey = photoRow["object_key"] as String
        assertThat(objectKey).matches("photos/[a-f0-9-]+/original\\.webp")
        val thumbKey = ImageObjectKeys.thumbnail(objectKey)
        assertThat(r2.objects).containsKeys("/bunch-test/$objectKey", "/bunch-test/$thumbKey")
        assertThat(WebpEncoder.isWebp(r2.objects.getValue("/bunch-test/$objectKey").body)).isTrue()
        assertThat(WebpEncoder.isWebp(r2.objects.getValue("/bunch-test/$thumbKey").body)).isTrue()
        assertThat(r2.objects).doesNotContainKey("/bunch-test/$stagingKey")

        val recoRow = jdbc.queryForMap(
            "SELECT source, quality, device_model FROM photo_reco_feature WHERE photo_id = ?",
            photoId
        )
        assertThat(recoRow["source"]).isEqualTo("CAMERA")
        assertThat(recoRow["quality"]).isNotNull()
        assertThat(recoRow["device_model"]).isEqualTo("iPhone16,2")
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM photo_image_fingerprints WHERE photo_id = ?",
                Long::class.java,
                photoId
            )
        ).isEqualTo(1L)
    }

    @Test
    fun `presign short-circuits MERGED and ALREADY_UPLOADED without R2 calls when fileHash already exists`() {
        val (ownerId, bunchId) = bunchWithOwner()
        val otherId = joined(ownerId, bunchId)
        val jpegBytes = gradientJpeg(120, 90, brightLeft = true, quality = 0.9f)
        val fileHash = Sha256.hex(jpegBytes)

        val firstPresign = presign(ownerId, bunchId, UUID.randomUUID(), jpegBytes.size.toLong(), fileHash = fileHash)
            .andExpect(status().isOk).andReturn().data()
        val firstUploadId = UUID.fromString(firstPresign.path("uploadId").asText())
        putToR2(firstPresign.path("presignedUrl").asText(), firstPresign.path("headers"), jpegBytes)
        complete(ownerId, bunchId, firstUploadId).andExpect(status().isOk)
        asyncJobWorker.runOnce(Instant.now().plusSeconds(1))
        val storedPhotoId = getStatus(ownerId, bunchId, firstUploadId).andReturn().data().path("photoId").asLong()

        r2.requests.clear()

        val mergedData = presign(otherId, bunchId, UUID.randomUUID(), jpegBytes.size.toLong(), fileHash = fileHash)
            .andExpect(status().isOk)
            .andReturn().data()
        assertThat(mergedData.path("status").asText()).isEqualTo("READY")
        assertThat(mergedData.path("photoId").asLong()).isEqualTo(storedPhotoId)
        assertThat(mergedData.path("result").asText()).isEqualTo("MERGED")
        assertThat(mergedData.path("uploadId").isNull).isTrue()

        val alreadyData = presign(ownerId, bunchId, UUID.randomUUID(), jpegBytes.size.toLong(), fileHash = fileHash)
            .andExpect(status().isOk)
            .andReturn().data()
        assertThat(alreadyData.path("status").asText()).isEqualTo("READY")
        assertThat(alreadyData.path("photoId").asLong()).isEqualTo(storedPhotoId)
        assertThat(alreadyData.path("result").asText()).isEqualTo("ALREADY_UPLOADED")
        assertThat(r2.requests).isEmpty()
    }

    @Test
    fun `originalFileHash merges lookalike images asynchronously and splits unrelated images`() {
        val (ownerId, bunchId) = bunchWithOwner()
        val otherId = joined(ownerId, bunchId)
        val originalHash = "abcdef0123456789".repeat(4)
        val firstBytes = gradientJpeg(160, 120, brightLeft = true, quality = 0.95f)
        val lookalikeBytes = gradientJpeg(160, 120, brightLeft = true, quality = 0.45f)
        val unrelatedBytes = gradientJpeg(160, 120, brightLeft = false, quality = 0.95f)

        val firstId = uploadViaPresigned(ownerId, bunchId, firstBytes, originalFileHash = originalHash)
        val lookalikeId = uploadViaPresigned(otherId, bunchId, lookalikeBytes, originalFileHash = originalHash)
        val unrelatedId = uploadViaPresigned(otherId, bunchId, unrelatedBytes, originalFileHash = originalHash)

        asyncJobWorker.runOnce(Instant.now().plusSeconds(1))

        val firstStatus = getStatus(ownerId, bunchId, firstId).andReturn().data()
        val lookalikeStatus = getStatus(otherId, bunchId, lookalikeId).andReturn().data()
        val unrelatedStatus = getStatus(otherId, bunchId, unrelatedId).andReturn().data()

        assertThat(firstStatus.path("result").asText()).isEqualTo("STORED")
        assertThat(lookalikeStatus.path("result").asText()).isEqualTo("MERGED")
        assertThat(lookalikeStatus.path("photoId").asLong()).isEqualTo(firstStatus.path("photoId").asLong())
        assertThat(unrelatedStatus.path("result").asText()).isEqualTo("STORED")
        assertThat(unrelatedStatus.path("photoId").asLong()).isNotEqualTo(firstStatus.path("photoId").asLong())
    }

    @Test
    fun `invalid staged bytes such as GPS metadata, corrupt JPEG, or hash mismatch fail once and clean staging`() {
        val (ownerId, bunchId) = bunchWithOwner()
        val valid = gradientJpeg(80, 60, brightLeft = true, quality = 0.9f)
        val withGps = withSegment(valid, 0xe1, gpsExif())
        val corrupt = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05)
        val wrongHash = "ffffffffffffffff".repeat(4)

        val gpsUploadId = presignPutAndComplete(ownerId, bunchId, withGps)
        val corruptUploadId = presignPutAndComplete(ownerId, bunchId, corrupt)
        val hashMismatchId = presignPutAndComplete(ownerId, bunchId, valid, fileHash = wrongHash)

        asyncJobWorker.runOnce(Instant.now().plusSeconds(1))

        listOf(gpsUploadId, corruptUploadId, hashMismatchId).forEach { id ->
            val data = getStatus(ownerId, bunchId, id).andExpect(status().isOk).andReturn().data()
            assertThat(data.path("status").asText()).isEqualTo("FAILED")
            assertThat(data.path("errorCode").asText()).isEqualTo(ErrorCode.INVALID_INPUT.code)
            assertThat(r2.objects).doesNotContainKey("/bunch-test/${ImageObjectKeys.stagingPhoto(id)}")
            val jobRow = jdbc.queryForMap(
                "SELECT status, attempts FROM async_jobs WHERE job_type = 'PHOTO_UPLOAD_PROCESS' AND target_key = ?",
                id.toString()
            )
            assertThat(jobRow["status"]).isEqualTo("SUCCEEDED")
            assertThat(jobRow["attempts"]).isEqualTo(1)
        }
        assertThat(countPhotos(bunchId)).isZero()
    }

    @Test
    fun `enforces bunch, daily, and batch limits and rejects unauthorized, expired, missing, or size-mismatched completes`() {
        val (ownerId, bunchId) = bunchWithOwner()
        val otherId = joined(ownerId, bunchId)
        val strangerId = member()
        val jpegBytes = gradientJpeg(80, 60, brightLeft = true, quality = 0.9f)

        // Batch limit (50)
        val fullBatchId = UUID.randomUUID()
        seedPhotos(bunchId, PhotoUploadLimits.MAX_PHOTOS_PER_BATCH, uploaderId = ownerId, batchId = fullBatchId)
        presign(ownerId, bunchId, fullBatchId, jpegBytes.size.toLong())
            .expectError(ErrorCode.PHOTO_BATCH_LIMIT_EXCEEDED)

        // Daily limit (100)
        seedPhotos(
            bunchId,
            PhotoUploadLimits.MAX_PHOTOS_PER_MEMBER_PER_BUNCH_PER_DAY - PhotoUploadLimits.MAX_PHOTOS_PER_BATCH,
            uploaderId = ownerId
        )
        presign(ownerId, bunchId, UUID.randomUUID(), jpegBytes.size.toLong())
            .expectError(ErrorCode.PHOTO_DAILY_LIMIT_EXCEEDED)

        // Bunch limit (1000)
        seedPhotos(bunchId, PhotoUploadLimits.MAX_PHOTOS_PER_BUNCH - PhotoUploadLimits.MAX_PHOTOS_PER_MEMBER_PER_BUNCH_PER_DAY)
        presign(otherId, bunchId, UUID.randomUUID(), jpegBytes.size.toLong())
            .expectError(ErrorCode.PHOTO_BUNCH_LIMIT_EXCEEDED)

        // New bunch for complete validation checks
        val freshBunchId = create(ownerId).id
        val freshOtherId = joined(ownerId, freshBunchId)
        val p1 = presign(ownerId, freshBunchId, UUID.randomUUID(), jpegBytes.size.toLong()).andReturn().data()
        val u1 = UUID.fromString(p1.path("uploadId").asText())

        // Missing file in R2 -> 400 COMMON_001
        complete(ownerId, freshBunchId, u1).expectError(ErrorCode.INVALID_INPUT)

        // Wrong owner / stranger / wrong bunch
        complete(freshOtherId, freshBunchId, u1).expectError(ErrorCode.RESOURCE_NOT_FOUND)
        complete(strangerId, freshBunchId, u1).expectError(ErrorCode.FORBIDDEN)
        complete(ownerId, bunchId, u1).expectError(ErrorCode.RESOURCE_NOT_FOUND)

        // Size mismatch in R2
        putToR2(p1.path("presignedUrl").asText(), p1.path("headers"), jpegBytes + byteArrayOf(0x00))
        complete(ownerId, freshBunchId, u1).expectError(ErrorCode.INVALID_INPUT)

        // Expired session
        val p2 = presign(ownerId, freshBunchId, UUID.randomUUID(), jpegBytes.size.toLong()).andReturn().data()
        val u2 = UUID.fromString(p2.path("uploadId").asText())
        putToR2(p2.path("presignedUrl").asText(), p2.path("headers"), jpegBytes)
        jdbc.update("UPDATE photo_upload_sessions SET expires_at = now() - interval '1 minute' WHERE id = ?", u2)
        complete(ownerId, freshBunchId, u2).expectError(ErrorCode.INVALID_INPUT)
    }

    @Test
    fun `complete is idempotent and batch status endpoint preserves requested order for owned uploads`() {
        val (ownerId, bunchId) = bunchWithOwner()
        val otherId = joined(ownerId, bunchId)
        val bytes1 = gradientJpeg(90, 60, brightLeft = true, quality = 0.9f)
        val bytes2 = gradientJpeg(90, 60, brightLeft = false, quality = 0.9f)

        val u1 = presignPutAndComplete(ownerId, bunchId, bytes1)
        val u2 = presignPutAndComplete(ownerId, bunchId, bytes2)
        val otherUpload = presignPutAndComplete(otherId, bunchId, bytes1)

        // Repeated complete stays PROCESSING without duplicating async_jobs
        complete(ownerId, bunchId, u1)
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.status").value("PROCESSING"))
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM async_jobs WHERE job_type = 'PHOTO_UPLOAD_PROCESS' AND target_key = ?",
                Long::class.java,
                u1.toString()
            )
        ).isEqualTo(1L)

        asyncJobWorker.runOnce(Instant.now().plusSeconds(1))

        val listData = mvc.perform(
            get("/api/v1/bunches/$bunchId/photos/uploads")
                .header(HttpHeaders.AUTHORIZATION, bearer(ownerId))
                .param("ids", u2.toString(), otherUpload.toString(), u1.toString())
        ).andExpect(status().isOk).andReturn().data()

        val uploads = listData.path("uploads")
        assertThat(uploads).hasSize(2)
        assertThat(uploads[0].path("uploadId").asText()).isEqualTo(u2.toString())
        assertThat(uploads[0].path("status").asText()).isEqualTo("READY")
        assertThat(uploads[1].path("uploadId").asText()).isEqualTo(u1.toString())
        assertThat(uploads[1].path("status").asText()).isEqualTo("READY")
    }

    @Test
    fun `transient R2 outage retries and recovers, and final retry exhaustion marks session FAILED with PHOTO_007`() {
        val (ownerId, bunchId) = bunchWithOwner()
        val bytes1 = gradientJpeg(100, 80, brightLeft = true, quality = 0.9f)
        val bytes2 = gradientJpeg(100, 80, brightLeft = false, quality = 0.9f)

        // Case 1: transient outage recovers on retry
        val recoverId = presignPutAndComplete(ownerId, bunchId, bytes1)
        r2.failGets = true
        var now = Instant.now().plusSeconds(1)
        assertThat(asyncJobWorker.runOnce(now)).isEqualTo(1)
        assertThat(getStatus(ownerId, bunchId, recoverId).andReturn().data().path("status").asText())
            .isEqualTo("PROCESSING")

        r2.failGets = false
        now = now.plusSeconds(3600)
        assertThat(asyncJobWorker.runOnce(now)).isEqualTo(1)
        assertThat(getStatus(ownerId, bunchId, recoverId).andReturn().data().path("status").asText())
            .isEqualTo("READY")

        // Case 2: 5 consecutive R2 failures trigger onFinalFailure -> FAILED(PHOTO_007) and delete staging
        val failId = presignPutAndComplete(ownerId, bunchId, bytes2)
        r2.failPuts = true
        repeat(5) {
            now = now.plusSeconds(3600)
            assertThat(asyncJobWorker.runOnce(now)).isEqualTo(1)
        }
        val failedData = getStatus(ownerId, bunchId, failId).andReturn().data()
        assertThat(failedData.path("status").asText()).isEqualTo("FAILED")
        assertThat(failedData.path("errorCode").asText()).isEqualTo(ErrorCode.PHOTO_IMAGE_STORAGE_FAILED.code)
        assertThat(r2.objects).doesNotContainKey("/bunch-test/${ImageObjectKeys.stagingPhoto(failId)}")
    }

    private fun uploadViaPresigned(
        memberId: Long,
        bunchId: Long,
        bytes: ByteArray,
        originalFileHash: String? = null
    ): UUID = presignPutAndComplete(memberId, bunchId, bytes, originalFileHash = originalFileHash)

    private fun presignPutAndComplete(
        memberId: Long,
        bunchId: Long,
        bytes: ByteArray,
        fileHash: String? = null,
        originalFileHash: String? = null
    ): UUID {
        val presignData = presign(
            memberId = memberId,
            bunchId = bunchId,
            batchId = UUID.randomUUID(),
            contentLength = bytes.size.toLong(),
            fileHash = fileHash,
            originalFileHash = originalFileHash
        ).andExpect(status().isOk).andReturn().data()
        val uploadId = UUID.fromString(presignData.path("uploadId").asText())
        val putResponse = putToR2(presignData.path("presignedUrl").asText(), presignData.path("headers"), bytes)
        assertThat(putResponse.statusCode()).isEqualTo(200)
        complete(memberId, bunchId, uploadId)
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.status").value("PROCESSING"))
        return uploadId
    }

    private fun presign(
        memberId: Long,
        bunchId: Long,
        batchId: UUID,
        contentLength: Long,
        fileHash: String? = null,
        capturedDate: String? = null,
        capturedTime: String? = null,
        originalFileHash: String? = null,
        capturedUtcOffset: String? = null,
        sourceType: String? = null,
        capturedMillis: String? = null,
        deviceModel: String? = null
    ): ResultActions {
        val payload = linkedMapOf<String, Any?>(
            "uploadBatchId" to batchId.toString(),
            "contentType" to "image/jpeg",
            "contentLength" to contentLength
        ).apply {
            fileHash?.let { put("fileHash", it) }
            capturedDate?.let { put("capturedDate", it) }
            capturedTime?.let { put("capturedTime", it) }
            originalFileHash?.let { put("originalFileHash", it) }
            capturedUtcOffset?.let { put("capturedUtcOffset", it) }
            sourceType?.let { put("sourceType", it) }
            capturedMillis?.let { put("capturedMillis", it) }
            deviceModel?.let { put("deviceModel", it) }
        }
        return mvc.perform(
            post("/api/v1/bunches/$bunchId/photos/presign")
                .header(HttpHeaders.AUTHORIZATION, bearer(memberId))
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(payload))
        )
    }

    private fun complete(memberId: Long, bunchId: Long, uploadId: UUID): ResultActions =
        mvc.perform(
            post("/api/v1/bunches/$bunchId/photos/complete")
                .header(HttpHeaders.AUTHORIZATION, bearer(memberId))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"uploadId":"$uploadId"}""")
        )

    private fun getStatus(memberId: Long, bunchId: Long, uploadId: UUID): ResultActions =
        mvc.perform(
            get("/api/v1/bunches/$bunchId/photos/uploads/$uploadId")
                .header(HttpHeaders.AUTHORIZATION, bearer(memberId))
        )

    private fun putToR2(url: String, headers: JsonNode, bytes: ByteArray): HttpResponse<Void> {
        val builder = HttpRequest.newBuilder(URI(url))
        headers.properties().forEach { (name, value) ->
            if (!name.equals("Content-Length", ignoreCase = true)) {
                builder.header(name, value.asText())
            }
        }
        return httpClient.send(
            builder.PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)).build(),
            HttpResponse.BodyHandlers.discarding()
        )
    }

    private fun seedPhotos(
        bunchId: Long,
        count: Int,
        uploaderId: Long? = null,
        uploadedAt: Instant = Instant.now(),
        batchId: UUID? = null
    ) {
        val assetId = jdbc.queryForObject(
            "INSERT INTO image_assets (object_key, created_at) VALUES (?, now()) RETURNING id",
            Long::class.java,
            "photos/test-seed-${UUID.randomUUID()}/original.jpg"
        )!!
        val tag = UUID.randomUUID().toString()
        val insertPhotos = """INSERT INTO photos
            (bunch_id, image_asset_id, file_hash, processing_status, date_source, created_at)
            SELECT ?, ?, encode(sha256(convert_to(CAST(? AS text) || g::text, 'UTF8')), 'hex'),
                'READY', 'UNKNOWN', now()
            FROM generate_series(1, ?) AS g"""
        if (uploaderId == null) {
            jdbc.update(insertPhotos, bunchId, assetId, tag, count)
            return
        }
        val batch = if (batchId == null) "gen_random_uuid()" else "CAST(? AS uuid)"
        val sql = """WITH inserted AS ($insertPhotos RETURNING id)
            INSERT INTO photo_uploaders (photo_id, member_id, upload_batch_id, uploaded_at)
            SELECT id, ?, $batch, ? FROM inserted"""
        val args = listOfNotNull<Any>(
            bunchId,
            assetId,
            tag,
            count,
            uploaderId,
            batchId?.toString(),
            OffsetDateTime.ofInstant(uploadedAt, ZoneOffset.UTC)
        )
        jdbc.update(sql, *args.toTypedArray())
    }

    private fun countPhotos(bunchId: Long): Long =
        jdbc.queryForObject("SELECT count(*) FROM photos WHERE bunch_id = ?", Long::class.java, bunchId)!!

    private fun cleanUploadTables() {
        jdbc.update("DELETE FROM async_jobs")
        jdbc.update("DELETE FROM photo_upload_sessions")
        jdbc.update("DELETE FROM photo_uploaders")
        jdbc.update("DELETE FROM photos")
        jdbc.update("DELETE FROM image_assets WHERE object_key LIKE 'photos/%'")
    }

    private fun gradientJpeg(width: Int, height: Int, brightLeft: Boolean, quality: Float): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val ratio = x.toFloat() / width.toFloat()
                val luma = if (brightLeft) ((1f - ratio) * 240).toInt() else (ratio * 240).toInt()
                image.setRGB(x, y, Color(luma, luma, luma).rgb)
            }
        }
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val out = ByteArrayOutputStream()
        try {
            val param = writer.defaultWriteParam.apply {
                compressionMode = javax.imageio.ImageWriteParam.MODE_EXPLICIT
                compressionQuality = quality
            }
            ImageIO.createImageOutputStream(out).use { ios ->
                writer.output = ios
                writer.write(null, javax.imageio.IIOImage(image, null, null), param)
            }
        } finally {
            writer.dispose()
        }
        return out.toByteArray()
    }

    private fun withSegment(jpeg: ByteArray, marker: Int, body: ByteArray): ByteArray =
        jpeg.copyOfRange(0, 2) + byteArrayOf(0xff.toByte(), marker.toByte()) + body + jpeg.copyOfRange(2, jpeg.size)

    private fun gpsExif(): ByteArray {
        val payload = byteArrayOf(
            0x45, 0x78, 0x69, 0x66, 0, 0,
            0x49, 0x49, 0x2a, 0, 8, 0, 0, 0,
            1, 0, 0x25, 0x88.toByte(), 4, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0
        )
        val length = payload.size + 2
        return byteArrayOf((length shr 8).toByte(), length.toByte()) + payload
    }

    companion object {
        private val r2 = R2TestServer()

        @JvmStatic
        @DynamicPropertySource
        fun registerR2Properties(registry: DynamicPropertyRegistry) {
            registry.add("r2.endpoint") { r2.endpoint }
            registry.add("r2.bucket") { "bunch-test" }
            registry.add("r2.access-key-id") { "test-key" }
            registry.add("r2.secret-access-key") { "test-secret" }
        }

        @JvmStatic
        @AfterAll
        fun closeR2Server() {
            r2.close()
        }
    }
}
