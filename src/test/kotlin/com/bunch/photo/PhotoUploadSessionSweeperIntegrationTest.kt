package com.bunch.photo

import com.bunch.global.common.Sha256
import com.bunch.global.exception.ErrorCode
import com.bunch.global.image.ImageObjectKeys
import com.bunch.global.image.R2TestServer
import com.bunch.global.job.AsyncJobWorker
import com.bunch.photo.application.PhotoUploadLimits
import com.bunch.photo.infra.PhotoUploadSessionSweeper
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
class PhotoUploadSessionSweeperIntegrationTest : PhotoHttpTestSupport() {
    @Autowired
    private lateinit var sweeper: PhotoUploadSessionSweeper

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
    fun `sweep auto-confirms staged PRESIGNED session past MIN_AGE and stays idempotent with complete batch`() {
        val (ownerId, bunchId) = bunchWithOwner()
        val batchId = UUID.randomUUID()
        val bytes = gradientJpeg(120, 90, brightLeft = true, quality = 0.90f)
        val fileHash = Sha256.hex(bytes)

        val presigned = presignBatch(ownerId, bunchId, batchId, listOf("p-0" to bytes), fileHash)
            .andExpect(status().isOk)
            .andReturn()
            .data()
            .path("results")[0]
        val uploadId = UUID.fromString(presigned.path("uploadId").asText())
        val stagingKey = ImageObjectKeys.stagingPhoto(uploadId)

        assertThat(putToR2(presigned.path("presignedUrl").asText(), presigned.path("headers"), bytes).statusCode())
            .isEqualTo(200)
        r2.requests.clear()

        // Too young (< MIN_AGE): skipped without calling R2 HEAD
        assertThat(sweeper.sweep(Instant.now().plusSeconds(5))).isZero()
        assertThat(r2.requests).isEmpty()

        // Past MIN_AGE: promoted to PROCESSING + async job enqueued
        val sweepTime = Instant.now().plus(PhotoUploadSessionSweeper.MIN_AGE).plusSeconds(5)
        assertThat(sweeper.sweep(sweepTime)).isEqualTo(1)
        assertThat(r2.requests.count { it.method == "HEAD" }).isEqualTo(1)

        val processingStatus = getStatuses(ownerId, bunchId, listOf(uploadId))
            .andExpect(status().isOk).andReturn().data().path("uploads")[0]
        assertThat(processingStatus.path("status").asText()).isEqualTo("PROCESSING")

        assertThat(asyncJobWorker.runOnce(sweepTime.plusSeconds(1))).isEqualTo(1)
        assertThat(r2.objects).doesNotContainKey("/bunch-test/$stagingKey")

        // Subsequent complete/batch returns READY idempotently without touching R2 HEAD again
        r2.requests.clear()
        val completeAfterSweep = completeBatch(ownerId, bunchId, listOf(uploadId))
            .andExpect(status().isOk).andReturn().data().path("uploads")[0]
        assertThat(completeAfterSweep.path("status").asText()).isEqualTo("READY")
        assertThat(completeAfterSweep.path("result").asText()).isEqualTo("STORED")
        assertThat(completeAfterSweep.path("photoId").asLong()).isPositive()
        assertThat(r2.requests).isEmpty()
    }

    @Test
    fun `sweep leaves active missing or size-mismatched PRESIGNED session alone until valid bytes are uploaded`() {
        val (ownerId, bunchId) = bunchWithOwner()
        val bytes = gradientJpeg(100, 80, brightLeft = true, quality = 0.90f)
        val presigned = presignBatch(ownerId, bunchId, UUID.randomUUID(), listOf("p-0" to bytes))
            .andExpect(status().isOk).andReturn().data().path("results")[0]
        val uploadId = UUID.fromString(presigned.path("uploadId").asText())
        val stagingKey = ImageObjectKeys.stagingPhoto(uploadId)

        val sweepTime = Instant.now().plusSeconds(60)
        // Missing in R2 -> stays PRESIGNED
        assertThat(sweeper.sweep(sweepTime)).isZero()
        assertThat(sessionStatus(uploadId)).isEqualTo("PRESIGNED")

        // Wrong size in R2 while still active -> stays PRESIGNED
        r2.objects["/bunch-test/$stagingKey"] = R2TestServer.StoredObject(bytes + byteArrayOf(0x00), "image/jpeg")
        assertThat(sweeper.sweep(sweepTime.plusSeconds(10))).isZero()
        assertThat(sessionStatus(uploadId)).isEqualTo("PRESIGNED")

        // Valid upload arrives -> promoted
        r2.objects["/bunch-test/$stagingKey"] = R2TestServer.StoredObject(bytes, "image/jpeg")
        assertThat(sweeper.sweep(sweepTime.plusSeconds(20))).isEqualTo(1)
        assertThat(sessionStatus(uploadId)).isEqualTo("PROCESSING")
    }

    @Test
    fun `sweep promotes during EXPIRY_GRACE and retires abandoned sessions past EXPIRY_GRACE`() {
        val (ownerId, bunchId) = bunchWithOwner()
        val bytes1 = gradientJpeg(90, 70, brightLeft = true, quality = 0.88f)
        val bytes2 = gradientJpeg(95, 70, brightLeft = false, quality = 0.88f)
        val bytes3 = gradientJpeg(100, 70, brightLeft = true, quality = 0.88f)

        val results = presignBatch(
            ownerId,
            bunchId,
            UUID.randomUUID(),
            listOf("grace-ok" to bytes1, "abandoned-missing" to bytes2, "abandoned-wrong-size" to bytes3)
        ).andExpect(status().isOk).andReturn().data().path("results")

        val uGraceOk = UUID.fromString(results[0].path("uploadId").asText())
        val uAbandonedMissing = UUID.fromString(results[1].path("uploadId").asText())
        val uAbandonedWrongSize = UUID.fromString(results[2].path("uploadId").asText())

        putToR2(results[0].path("presignedUrl").asText(), results[0].path("headers"), bytes1)
        val wrongSizeKey = ImageObjectKeys.stagingPhoto(uAbandonedWrongSize)
        r2.objects["/bunch-test/$wrongSizeKey"] = R2TestServer.StoredObject(byteArrayOf(1, 2, 3), "image/jpeg")

        // Set created_at in the past and expires_at to 5 minutes ago (still inside 10m EXPIRY_GRACE)
        val now = Instant.now()
        val oldCreated = OffsetDateTime.ofInstant(now.minusSeconds(3600), ZoneOffset.UTC)
        val fiveMinAgo = OffsetDateTime.ofInstant(now.minusSeconds(300), ZoneOffset.UTC)
        jdbc.update(
            "UPDATE photo_upload_sessions SET created_at = ?, expires_at = ?",
            oldCreated,
            fiveMinAgo
        )

        // Inside EXPIRY_GRACE: uGraceOk is promoted, abandoned ones stay PRESIGNED until grace expires
        assertThat(sweeper.sweep(now)).isEqualTo(1)
        assertThat(sessionStatus(uGraceOk)).isEqualTo("PROCESSING")
        assertThat(sessionStatus(uAbandonedMissing)).isEqualTo("PRESIGNED")
        assertThat(sessionStatus(uAbandonedWrongSize)).isEqualTo("PRESIGNED")

        // Past EXPIRY_GRACE (11m after expiresAt): abandoned ones become FAILED(COMMON_001) and wrong-size staging deleted
        val pastGrace = now.plusSeconds(360)
        assertThat(sweeper.sweep(pastGrace)).isZero()
        assertThat(sessionStatus(uAbandonedMissing)).isEqualTo("FAILED")
        assertThat(sessionErrorCode(uAbandonedMissing)).isEqualTo(ErrorCode.INVALID_INPUT.code)
        assertThat(sessionStatus(uAbandonedWrongSize)).isEqualTo("FAILED")
        assertThat(sessionErrorCode(uAbandonedWrongSize)).isEqualTo(ErrorCode.INVALID_INPUT.code)
        assertThat(r2.objects).doesNotContainKey("/bunch-test/$wrongSizeKey")

        // Subsequent sweep does not re-scan retired FAILED sessions
        r2.requests.clear()
        assertThat(sweeper.sweep(pastGrace.plusSeconds(60))).isZero()
        assertThat(r2.requests).isEmpty()
    }

    @Test
    fun `sweep preserves PRESIGNED session on transient R2 HEAD outage even past grace and recovers`() {
        val (ownerId, bunchId) = bunchWithOwner()
        val bytes = gradientJpeg(105, 75, brightLeft = true, quality = 0.90f)
        val presigned = presignBatch(ownerId, bunchId, UUID.randomUUID(), listOf("p-0" to bytes))
            .andExpect(status().isOk).andReturn().data().path("results")[0]
        val uploadId = UUID.fromString(presigned.path("uploadId").asText())
        putToR2(presigned.path("presignedUrl").asText(), presigned.path("headers"), bytes)

        val now = Instant.now()
        jdbc.update(
            "UPDATE photo_upload_sessions SET created_at = ?, expires_at = ? WHERE id = ?",
            OffsetDateTime.ofInstant(now.minusSeconds(3600), ZoneOffset.UTC),
            OffsetDateTime.ofInstant(now.minusSeconds(1200), ZoneOffset.UTC),
            uploadId
        )

        r2.failHeads = true
        assertThat(sweeper.sweep(now)).isZero()
        assertThat(sessionStatus(uploadId)).isEqualTo("PRESIGNED")

        r2.failHeads = false
        assertThat(sweeper.sweep(now.plusSeconds(30))).isEqualTo(1)
        assertThat(sessionStatus(uploadId)).isEqualTo("PROCESSING")
    }

    @Test
    fun `sweep uses keyset pagination without starvation when more than BATCH_SIZE unuploaded sessions precede uploaded one`() {
        val (ownerId, bunchId) = bunchWithOwner()
        val bytes = gradientJpeg(80, 60, brightLeft = true, quality = 0.90f)
        val oldCreated = Instant.now().minusSeconds(600)

        // Seed 55 unuploaded PRESIGNED sessions with earlier expires_at
        val firstBatch = (0 until 50).map { "a-$it" to bytes }
        val secondBatch = (0 until 5).map { "b-$it" to bytes }
        presignBatch(ownerId, bunchId, UUID.randomUUID(), firstBatch).andExpect(status().isOk)
        presignBatch(ownerId, bunchId, UUID.randomUUID(), secondBatch).andExpect(status().isOk)
        jdbc.update(
            "UPDATE photo_upload_sessions SET created_at = ?, expires_at = ?",
            OffsetDateTime.ofInstant(oldCreated, ZoneOffset.UTC),
            OffsetDateTime.ofInstant(Instant.now().plusSeconds(1800), ZoneOffset.UTC)
        )

        // Create 56th session with later expires_at and upload it to R2
        val targetPresigned = presignBatch(ownerId, bunchId, UUID.randomUUID(), listOf("target" to bytes))
            .andExpect(status().isOk).andReturn().data().path("results")[0]
        val targetId = UUID.fromString(targetPresigned.path("uploadId").asText())
        putToR2(targetPresigned.path("presignedUrl").asText(), targetPresigned.path("headers"), bytes)
        jdbc.update(
            "UPDATE photo_upload_sessions SET created_at = ?, expires_at = ? WHERE id = ?",
            OffsetDateTime.ofInstant(oldCreated, ZoneOffset.UTC),
            OffsetDateTime.ofInstant(Instant.now().plusSeconds(3600), ZoneOffset.UTC),
            targetId
        )

        assertThat(sweeper.sweep(Instant.now())).isEqualTo(1)
        assertThat(sessionStatus(targetId)).isEqualTo("PROCESSING")
    }

    @Test
    fun `concurrent multi-device uploads passing presign fail excess photo with PHOTO_002 on async confirmation`() {
        val (ownerId, bunchId) = bunchWithOwner()
        // Seed 99 daily photos -> 1 remaining in today's 100-photo limit
        seedPhotos(bunchId, PhotoUploadLimits.MAX_PHOTOS_PER_MEMBER_PER_BUNCH_PER_DAY - 1, uploaderId = ownerId)

        val bytes1 = gradientJpeg(110, 80, brightLeft = true, quality = 0.90f)
        val bytes2 = gradientJpeg(115, 80, brightLeft = false, quality = 0.90f)

        // Two devices both pass presign independently before either is stored
        val device1 = presignBatch(ownerId, bunchId, UUID.randomUUID(), listOf("d1" to bytes1))
            .andExpect(status().isOk).andReturn().data().path("results")[0]
        val device2 = presignBatch(ownerId, bunchId, UUID.randomUUID(), listOf("d2" to bytes2))
            .andExpect(status().isOk).andReturn().data().path("results")[0]

        val u1 = UUID.fromString(device1.path("uploadId").asText())
        val u2 = UUID.fromString(device2.path("uploadId").asText())
        putToR2(device1.path("presignedUrl").asText(), device1.path("headers"), bytes1)
        putToR2(device2.path("presignedUrl").asText(), device2.path("headers"), bytes2)

        val sweepTime = Instant.now().plusSeconds(40)
        assertThat(sweeper.sweep(sweepTime)).isEqualTo(2)
        assertThat(asyncJobWorker.runOnce(sweepTime.plusSeconds(1))).isEqualTo(2)

        val statuses = getStatuses(ownerId, bunchId, listOf(u1, u2))
            .andExpect(status().isOk).andReturn().data().path("uploads")
        val byStatus = statuses.groupBy { it.path("status").asText() }
        assertThat(byStatus["READY"]).hasSize(1)
        assertThat(byStatus["FAILED"]).hasSize(1)
        assertThat(byStatus.getValue("FAILED")[0].path("errorCode").asText())
            .isEqualTo(ErrorCode.PHOTO_DAILY_LIMIT_EXCEEDED.code)
        assertThat(r2.objects).doesNotContainKey("/bunch-test/${ImageObjectKeys.stagingPhoto(u1)}")
        assertThat(r2.objects).doesNotContainKey("/bunch-test/${ImageObjectKeys.stagingPhoto(u2)}")
    }

    private fun presignBatch(
        memberId: Long,
        bunchId: Long,
        batchId: UUID,
        items: List<Pair<String, ByteArray>>,
        fileHash: String? = null
    ): ResultActions {
        val photos = items.map { (key, bytes) ->
            linkedMapOf<String, Any>(
                "clientKey" to key,
                "contentType" to MediaType.IMAGE_JPEG_VALUE,
                "contentLength" to bytes.size.toLong()
            ).apply {
                fileHash?.let { put("fileHash", it) }
            }
        }
        return mvc.perform(
            post("/api/v1/bunches/$bunchId/photos/presign/batch")
                .header(HttpHeaders.AUTHORIZATION, bearer(memberId))
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(mapOf("uploadBatchId" to batchId.toString(), "photos" to photos)))
        )
    }

    private fun completeBatch(memberId: Long, bunchId: Long, uploadIds: List<UUID>): ResultActions =
        mvc.perform(
            post("/api/v1/bunches/$bunchId/photos/complete/batch")
                .header(HttpHeaders.AUTHORIZATION, bearer(memberId))
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(mapOf("uploadIds" to uploadIds.map { it.toString() })))
        )

    private fun getStatuses(memberId: Long, bunchId: Long, uploadIds: List<UUID>): ResultActions =
        mvc.perform(
            get("/api/v1/bunches/$bunchId/photos/uploads")
                .header(HttpHeaders.AUTHORIZATION, bearer(memberId))
                .param("ids", *uploadIds.map { it.toString() }.toTypedArray())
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

    private fun sessionStatus(uploadId: UUID): String =
        jdbc.queryForObject("SELECT status FROM photo_upload_sessions WHERE id = ?", String::class.java, uploadId)!!

    private fun sessionErrorCode(uploadId: UUID): String? =
        jdbc.queryForObject(
            "SELECT error_code FROM photo_upload_sessions WHERE id = ?",
            String::class.java,
            uploadId
        )

    private fun seedPhotos(bunchId: Long, count: Int, uploaderId: Long) {
        val assetId = jdbc.queryForObject(
            "INSERT INTO image_assets (object_key, created_at) VALUES (?, now()) RETURNING id",
            Long::class.java,
            "photos/test-seed-${UUID.randomUUID()}/original.jpg"
        )!!
        val tag = UUID.randomUUID().toString()
        val sql = """WITH inserted AS (
            INSERT INTO photos (bunch_id, image_asset_id, file_hash, processing_status, date_source, created_at)
            SELECT ?, ?, encode(sha256(convert_to(CAST(? AS text) || g::text, 'UTF8')), 'hex'),
                'READY', 'UNKNOWN', now()
            FROM generate_series(1, ?) AS g
            RETURNING id
        )
        INSERT INTO photo_uploaders (photo_id, member_id, upload_batch_id, uploaded_at)
        SELECT id, ?, gen_random_uuid(), now() FROM inserted"""
        jdbc.update(sql, bunchId, assetId, tag, count, uploaderId)
    }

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
