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
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PhotoPresignedBatchUploadIntegrationTest : PhotoHttpTestSupport() {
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
    fun `E2E batch presign with 30m expiry, R2 PUT, batch complete, and async processing produce READY photos`() {
        val (ownerId, bunchId) = bunchWithOwner()
        val batchId = UUID.randomUUID()
        val items = (0 until 4).map { index ->
            val bytes = gradientJpeg(120 + index * 10, 90, brightLeft = index % 2 == 0, quality = 0.85f + index * 0.02f)
            BatchItem(
                clientKey = "item-$index",
                bytes = bytes,
                fileHash = Sha256.hex(bytes),
                capturedDate = "2026-10-03",
                capturedTime = "14:05:0$index",
                capturedUtcOffset = "+09:00",
                sourceType = "CAMERA"
            )
        }

        val before = Instant.now()
        val presignResults = presignBatch(ownerId, bunchId, batchId, items)
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.success").value(true))
            .andReturn()
            .data()
            .path("results")
        assertThat(presignResults).hasSize(4)
        assertThat(r2.requests).isEmpty()

        val uploadIds = mutableListOf<UUID>()
        presignResults.forEachIndexed { index, node ->
            assertThat(node.path("clientKey").asText()).isEqualTo("item-$index")
            assertThat(node.path("status").asText()).isEqualTo("PRESIGNED")
            assertThat(node.path("errorCode").isNull).isTrue()
            val uploadId = UUID.fromString(node.path("uploadId").asText())
            uploadIds += uploadId

            val url = node.path("presignedUrl").asText()
            assertThat(URI(url).rawQuery).contains("X-Amz-Expires=1800")
            val expiresAt = Instant.parse(node.path("expiresAt").asText())
            assertThat(Duration.between(before, expiresAt).toMinutes()).isBetween(29L, 31L)

            val putResp = putToR2(url, node.path("headers"), items[index].bytes)
            assertThat(putResp.statusCode()).isEqualTo(200)
        }

        val completeData = completeBatch(ownerId, bunchId, uploadIds)
            .andExpect(status().isOk)
            .andReturn()
            .data()
            .path("uploads")
        assertThat(completeData).hasSize(4)
        completeData.forEachIndexed { index, node ->
            assertThat(node.path("uploadId").asText()).isEqualTo(uploadIds[index].toString())
            assertThat(node.path("status").asText()).isEqualTo("PROCESSING")
            assertThat(node.path("errorCode").isNull).isTrue()
        }

        assertThat(asyncJobWorker.runOnce(Instant.now().plusSeconds(1))).isEqualTo(4)

        val statusList = getStatuses(ownerId, bunchId, uploadIds)
            .andExpect(status().isOk)
            .andReturn()
            .data()
            .path("uploads")
        assertThat(statusList).hasSize(4)
        statusList.forEachIndexed { index, node ->
            assertThat(node.path("uploadId").asText()).isEqualTo(uploadIds[index].toString())
            assertThat(node.path("status").asText()).isEqualTo("READY")
            assertThat(node.path("result").asText()).isEqualTo("STORED")
            val photoId = node.path("photoId").asLong()
            assertThat(photoId).isPositive()
            val stagingKey = ImageObjectKeys.stagingPhoto(uploadIds[index])
            assertThat(r2.objects).doesNotContainKey("/bunch-test/$stagingKey")
            val objectKey = jdbc.queryForObject(
                "SELECT a.object_key FROM photos p JOIN image_assets a ON a.id = p.image_asset_id WHERE p.id = ?",
                String::class.java,
                photoId
            )!!
            assertThat(WebpEncoder.isWebp(r2.objects.getValue("/bunch-test/$objectKey").body)).isTrue()
        }
    }

    @Test
    fun `presign batch isolates per-item validation errors without failing valid siblings or consuming quota`() {
        val (ownerId, bunchId) = bunchWithOwner()
        val batchId = UUID.randomUUID()
        val validBytes1 = gradientJpeg(100, 80, brightLeft = true, quality = 0.9f)
        val validBytes2 = gradientJpeg(100, 80, brightLeft = false, quality = 0.9f)

        val items = listOf(
            BatchItem(clientKey = "ok-0", bytes = validBytes1, fileHash = Sha256.hex(validBytes1)),
            BatchItem(clientKey = "bad-type", bytes = validBytes1, contentType = "image/png"),
            BatchItem(clientKey = "bad-length", bytes = validBytes1, contentLength = 0L),
            BatchItem(clientKey = "bad-hash", bytes = validBytes1, fileHash = "not-sha256"),
            BatchItem(clientKey = "time-no-date", bytes = validBytes1, capturedTime = "12:00:00"),
            BatchItem(clientKey = "bad-source", bytes = validBytes1, sourceType = "INVALID_SOURCE"),
            BatchItem(clientKey = "ok-1", bytes = validBytes2, fileHash = Sha256.hex(validBytes2))
        )

        val results = presignBatch(ownerId, bunchId, batchId, items)
            .andExpect(status().isOk)
            .andReturn()
            .data()
            .path("results")

        assertThat(results).hasSize(7)
        assertThat(results[0].path("status").asText()).isEqualTo("PRESIGNED")
        assertThat(results[6].path("status").asText()).isEqualTo("PRESIGNED")
        (1..5).forEach { idx ->
            assertThat(results[idx].path("status").asText()).isEqualTo("FAILED")
            assertThat(results[idx].path("errorCode").asText()).isEqualTo(ErrorCode.INVALID_INPUT.code)
            assertThat(results[idx].path("uploadId").isNull).isTrue()
        }
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM photo_upload_sessions WHERE upload_batch_id = ?",
                Long::class.java,
                batchId
            )
        ).isEqualTo(2L)
    }

    @Test
    fun `presign batch enforces bunch, daily, and batch limits from the exact overflowing index while allowing dedup`() {
        // 1. Bunch limit (1000): 997 existing + 1 ALREADY_UPLOADED + 1 MERGED + 5 new
        val (ownerId, bunchId1) = bunchWithOwner()
        val otherId1 = joined(ownerId, bunchId1)
        val ownBytes = gradientJpeg(90, 70, brightLeft = true, quality = 0.88f)
        val otherBytes = gradientJpeg(90, 70, brightLeft = false, quality = 0.88f)
        val ownPhotoId = seedPhotoWithHash(bunchId1, ownerId, Sha256.hex(ownBytes))
        val otherPhotoId = seedPhotoWithHash(bunchId1, otherId1, Sha256.hex(otherBytes))
        seedPhotos(bunchId1, PhotoUploadLimits.MAX_PHOTOS_PER_BUNCH - 5) // total 997 photos

        val batch1Items = listOf(
            BatchItem("new-0", gradientJpeg(80, 60, true, 0.80f)),
            BatchItem("already", ownBytes, fileHash = Sha256.hex(ownBytes)),
            BatchItem("new-1", gradientJpeg(80, 60, true, 0.82f)),
            BatchItem("merged", otherBytes, fileHash = Sha256.hex(otherBytes)),
            BatchItem("new-2", gradientJpeg(80, 60, true, 0.84f)),
            BatchItem("over-3", gradientJpeg(80, 60, true, 0.86f)),
            BatchItem("over-4", gradientJpeg(80, 60, true, 0.88f))
        )
        val res1 = presignBatch(ownerId, bunchId1, UUID.randomUUID(), batch1Items)
            .andExpect(status().isOk).andReturn().data().path("results")
        assertThat(res1[0].path("status").asText()).isEqualTo("PRESIGNED")
        assertThat(res1[1].path("status").asText()).isEqualTo("READY")
        assertThat(res1[1].path("result").asText()).isEqualTo("ALREADY_UPLOADED")
        assertThat(res1[1].path("photoId").asLong()).isEqualTo(ownPhotoId)
        assertThat(res1[2].path("status").asText()).isEqualTo("PRESIGNED")
        assertThat(res1[3].path("status").asText()).isEqualTo("READY")
        assertThat(res1[3].path("result").asText()).isEqualTo("MERGED")
        assertThat(res1[3].path("photoId").asLong()).isEqualTo(otherPhotoId)
        assertThat(res1[4].path("status").asText()).isEqualTo("PRESIGNED")
        assertThat(res1[5].path("status").asText()).isEqualTo("FAILED")
        assertThat(res1[5].path("errorCode").asText()).isEqualTo(ErrorCode.PHOTO_BUNCH_LIMIT_EXCEEDED.code)
        assertThat(res1[6].path("status").asText()).isEqualTo("FAILED")
        assertThat(res1[6].path("errorCode").asText()).isEqualTo(ErrorCode.PHOTO_BUNCH_LIMIT_EXCEEDED.code)

        // 2. Daily limit (100): 97 today + 1 ALREADY_UPLOADED + 5 new -> 3 PRESIGNED, 2 PHOTO_002
        val (owner2, bunchId2) = bunchWithOwner()
        val ownBytes2 = gradientJpeg(95, 70, brightLeft = true, quality = 0.88f)
        seedPhotoWithHash(bunchId2, owner2, Sha256.hex(ownBytes2))
        seedPhotos(bunchId2, PhotoUploadLimits.MAX_PHOTOS_PER_MEMBER_PER_BUNCH_PER_DAY - 4, uploaderId = owner2)

        val batch2Items = listOf(
            BatchItem("already", ownBytes2, fileHash = Sha256.hex(ownBytes2)),
            BatchItem("new-0", gradientJpeg(82, 60, true, 0.80f)),
            BatchItem("new-1", gradientJpeg(82, 60, true, 0.82f)),
            BatchItem("new-2", gradientJpeg(82, 60, true, 0.84f)),
            BatchItem("over-3", gradientJpeg(82, 60, true, 0.86f)),
            BatchItem("over-4", gradientJpeg(82, 60, true, 0.88f))
        )
        val res2 = presignBatch(owner2, bunchId2, UUID.randomUUID(), batch2Items)
            .andExpect(status().isOk).andReturn().data().path("results")
        assertThat(res2[0].path("result").asText()).isEqualTo("ALREADY_UPLOADED")
        assertThat(res2[1].path("status").asText()).isEqualTo("PRESIGNED")
        assertThat(res2[2].path("status").asText()).isEqualTo("PRESIGNED")
        assertThat(res2[3].path("status").asText()).isEqualTo("PRESIGNED")
        assertThat(res2[4].path("status").asText()).isEqualTo("FAILED")
        assertThat(res2[4].path("errorCode").asText()).isEqualTo(ErrorCode.PHOTO_DAILY_LIMIT_EXCEEDED.code)
        assertThat(res2[5].path("status").asText()).isEqualTo("FAILED")
        assertThat(res2[5].path("errorCode").asText()).isEqualTo(ErrorCode.PHOTO_DAILY_LIMIT_EXCEEDED.code)

        // 3. Batch limit (50): 47 in batch + 5 new -> 3 PRESIGNED, 2 PHOTO_003
        val (owner3, bunchId3) = bunchWithOwner()
        val batchId3 = UUID.randomUUID()
        seedPhotos(bunchId3, PhotoUploadLimits.MAX_PHOTOS_PER_BATCH - 3, uploaderId = owner3, batchId = batchId3)
        val batch3Items = (0 until 5).map { idx ->
            BatchItem("item-$idx", gradientJpeg(84, 60, true, 0.80f + idx * 0.02f))
        }
        val res3 = presignBatch(owner3, bunchId3, batchId3, batch3Items)
            .andExpect(status().isOk).andReturn().data().path("results")
        (0..2).forEach { assertThat(res3[it].path("status").asText()).isEqualTo("PRESIGNED") }
        (3..4).forEach {
            assertThat(res3[it].path("status").asText()).isEqualTo("FAILED")
            assertThat(res3[it].path("errorCode").asText()).isEqualTo(ErrorCode.PHOTO_BATCH_LIMIT_EXCEEDED.code)
        }
    }

    @Test
    fun `presign batch supports idempotent replay across PRESIGNED, shifted clientKey, no fileHash, PROCESSING, READY, FAILED, and expired states`() {
        val (ownerId, bunchId) = bunchWithOwner()
        val batchId = UUID.randomUUID()

        // 1. Full 50-photo batch replay returns same uploadIds without triggering PHOTO_003
        val fiftyItems = (0 until 50).map { idx ->
            val bytes = gradientJpeg(60 + idx, 50, idx % 2 == 0, 0.85f)
            BatchItem("k-$idx", bytes, fileHash = Sha256.hex(bytes))
        }
        val first50 = presignBatch(ownerId, bunchId, batchId, fiftyItems)
            .andExpect(status().isOk).andReturn().data().path("results")
        val firstIds = first50.map { it.path("uploadId").asText() }
        assertThat(first50.all { it.path("status").asText() == "PRESIGNED" }).isTrue()

        val replayed50 = presignBatch(ownerId, bunchId, batchId, fiftyItems)
            .andExpect(status().isOk).andReturn().data().path("results")
        assertThat(replayed50.map { it.path("uploadId").asText() }).isEqualTo(firstIds)
        assertThat(replayed50.all { it.path("status").asText() == "PRESIGNED" }).isTrue()

        // 2. Partial retry with shifted clientKey matches by fileHash
        val shiftedItems = listOf(
            fiftyItems[1].copy(clientKey = "0"),
            fiftyItems[3].copy(clientKey = "1")
        )
        val shiftedRes = presignBatch(ownerId, bunchId, batchId, shiftedItems)
            .andExpect(status().isOk).andReturn().data().path("results")
        assertThat(shiftedRes[0].path("clientKey").asText()).isEqualTo("0")
        assertThat(shiftedRes[0].path("uploadId").asText()).isEqualTo(firstIds[1])
        assertThat(shiftedRes[1].path("clientKey").asText()).isEqualTo("1")
        assertThat(shiftedRes[1].path("uploadId").asText()).isEqualTo(firstIds[3])

        // 3. Replay without fileHash matches by clientKey, and PROCESSING / READY / FAILED / expired transitions
        val smallBatchId = UUID.randomUUID()
        val bytesA = gradientJpeg(110, 80, true, 0.90f)
        val bytesB = gradientJpeg(115, 80, false, 0.90f)
        val bytesNoHash = gradientJpeg(120, 80, true, 0.90f)
        val badGpsBytes = withSegment(gradientJpeg(125, 80, false, 0.90f), 0xe1, gpsExif())
        val initialItems = listOf(
            BatchItem("a", bytesA, fileHash = Sha256.hex(bytesA)),
            BatchItem("b", bytesB, fileHash = Sha256.hex(bytesB)),
            BatchItem("no-hash", bytesNoHash, fileHash = null),
            BatchItem("bad-gps", badGpsBytes, fileHash = Sha256.hex(badGpsBytes))
        )
        val initRes = presignBatch(ownerId, bunchId, smallBatchId, initialItems)
            .andExpect(status().isOk).andReturn().data().path("results")
        val idA = UUID.fromString(initRes[0].path("uploadId").asText())
        val idB = UUID.fromString(initRes[1].path("uploadId").asText())
        val idNoHash = UUID.fromString(initRes[2].path("uploadId").asText())
        val idBadGps = UUID.fromString(initRes[3].path("uploadId").asText())

        putToR2(initRes[0].path("presignedUrl").asText(), initRes[0].path("headers"), bytesA)
        putToR2(initRes[1].path("presignedUrl").asText(), initRes[1].path("headers"), bytesB)
        putToR2(initRes[3].path("presignedUrl").asText(), initRes[3].path("headers"), badGpsBytes)

        // Complete A and BadGps -> run worker so A=READY, BadGps=FAILED; complete B -> PROCESSING
        completeBatch(ownerId, bunchId, listOf(idA, idBadGps)).andExpect(status().isOk)
        assertThat(asyncJobWorker.runOnce(Instant.now().plusSeconds(1))).isEqualTo(2)
        completeBatch(ownerId, bunchId, listOf(idB)).andExpect(status().isOk)

        // Expire no-hash PRESIGNED session in DB
        val expiredAt = Instant.now().minusSeconds(60)
        jdbc.update(
            "UPDATE photo_upload_sessions SET expires_at = ? WHERE id = ?",
            OffsetDateTime.ofInstant(expiredAt, ZoneOffset.UTC),
            idNoHash
        )

        val replayMix = presignBatch(ownerId, bunchId, smallBatchId, initialItems)
            .andExpect(status().isOk).andReturn().data().path("results")
        // A -> READY with same uploadId & photoId
        assertThat(replayMix[0].path("status").asText()).isEqualTo("READY")
        assertThat(replayMix[0].path("uploadId").asText()).isEqualTo(idA.toString())
        assertThat(replayMix[0].path("photoId").asLong()).isPositive()
        assertThat(replayMix[0].path("result").asText()).isEqualTo("STORED")
        // B -> PROCESSING with same uploadId
        assertThat(replayMix[1].path("status").asText()).isEqualTo("PROCESSING")
        assertThat(replayMix[1].path("uploadId").asText()).isEqualTo(idB.toString())
        // no-hash -> same uploadId with refreshed expiresAt
        assertThat(replayMix[2].path("status").asText()).isEqualTo("PRESIGNED")
        assertThat(replayMix[2].path("uploadId").asText()).isEqualTo(idNoHash.toString())
        assertThat(Instant.parse(replayMix[2].path("expiresAt").asText())).isAfter(Instant.now().plusSeconds(600))
        // bad-gps (was FAILED) -> brand new uploadId
        assertThat(replayMix[3].path("status").asText()).isEqualTo("PRESIGNED")
        assertThat(UUID.fromString(replayMix[3].path("uploadId").asText())).isNotEqualTo(idBadGps)
    }

    @Test
    fun `presign batch and complete batch enforce whole-request validation and membership access`() {
        val (ownerId, bunchId) = bunchWithOwner()
        val strangerId = member()
        val batchId = UUID.randomUUID()
        val bytes = gradientJpeg(80, 60, true, 0.9f)
        val validItem = BatchItem("ok", bytes, fileHash = Sha256.hex(bytes))

        // presign/batch whole-request errors
        presignBatch(ownerId, bunchId, batchId, emptyList()).expectError(ErrorCode.INVALID_INPUT)
        presignBatch(
            ownerId,
            bunchId,
            batchId,
            (0 until 51).map { BatchItem("k-$it", bytes) }
        ).expectError(ErrorCode.INVALID_INPUT)
        presignBatch(ownerId, bunchId, batchId, listOf(BatchItem("  ", bytes))).expectError(ErrorCode.INVALID_INPUT)
        presignBatch(
            ownerId,
            bunchId,
            batchId,
            listOf(BatchItem("dup", bytes), BatchItem("dup", bytes))
        ).expectError(ErrorCode.INVALID_INPUT)
        presignBatch(strangerId, bunchId, batchId, listOf(validItem)).expectError(ErrorCode.FORBIDDEN)
        presignBatch(ownerId, 999_999L, batchId, listOf(validItem)).expectError(ErrorCode.RESOURCE_NOT_FOUND)

        // complete/batch whole-request errors
        completeBatch(ownerId, bunchId, emptyList()).expectError(ErrorCode.INVALID_INPUT)
        completeBatch(ownerId, bunchId, (0 until 51).map { UUID.randomUUID() }).expectError(ErrorCode.INVALID_INPUT)
        completeBatch(strangerId, bunchId, listOf(UUID.randomUUID())).expectError(ErrorCode.FORBIDDEN)
        completeBatch(ownerId, 999_999L, listOf(UUID.randomUUID())).expectError(ErrorCode.RESOURCE_NOT_FOUND)
    }

    @Test
    fun `complete batch handles partial failures, mixed idempotent states, duplicates, order, and R2 HEAD retry`() {
        val (ownerId, bunchId) = bunchWithOwner()
        val otherId = joined(ownerId, bunchId)
        val batchId = UUID.randomUUID()
        val bytes1 = gradientJpeg(90, 70, true, 0.90f)
        val bytes2 = gradientJpeg(90, 70, false, 0.90f)
        val bytes3 = gradientJpeg(95, 70, true, 0.90f)
        val bytes4 = gradientJpeg(100, 70, false, 0.90f)

        val presignResults = presignBatch(
            ownerId,
            bunchId,
            batchId,
            listOf(
                BatchItem("ready-one", bytes1, fileHash = Sha256.hex(bytes1)),
                BatchItem("proc-one", bytes2, fileHash = Sha256.hex(bytes2)),
                BatchItem("missing-r2", bytes3, fileHash = Sha256.hex(bytes3)),
                BatchItem("transient-r2", bytes4, fileHash = Sha256.hex(bytes4))
            )
        ).andExpect(status().isOk).andReturn().data().path("results")

        val uReady = UUID.fromString(presignResults[0].path("uploadId").asText())
        val uProc = UUID.fromString(presignResults[1].path("uploadId").asText())
        val uMissing = UUID.fromString(presignResults[2].path("uploadId").asText())
        val uTransient = UUID.fromString(presignResults[3].path("uploadId").asText())
        val unknownId = UUID.randomUUID()
        val otherMemberUpload = UUID.fromString(
            presignBatch(
                otherId,
                bunchId,
                UUID.randomUUID(),
                listOf(BatchItem("other", bytes1))
            ).andReturn().data().path("results")[0].path("uploadId").asText()
        )

        putToR2(presignResults[0].path("presignedUrl").asText(), presignResults[0].path("headers"), bytes1)
        putToR2(presignResults[1].path("presignedUrl").asText(), presignResults[1].path("headers"), bytes2)
        putToR2(presignResults[3].path("presignedUrl").asText(), presignResults[3].path("headers"), bytes4)

        // Make uReady -> READY, uProc -> PROCESSING
        completeBatch(ownerId, bunchId, listOf(uReady)).andExpect(status().isOk)
        assertThat(asyncJobWorker.runOnce(Instant.now().plusSeconds(1))).isEqualTo(1)
        completeBatch(ownerId, bunchId, listOf(uProc)).andExpect(status().isOk)

        // Mixed statuses, missing R2 object, unauthorized/unknown IDs, and duplicates (with R2 healthy)
        val mixedIds = listOf(uReady, unknownId, uMissing, uProc, otherMemberUpload, uReady)
        val mixedRes = completeBatch(ownerId, bunchId, mixedIds)
            .andExpect(status().isOk)
            .andReturn()
            .data()
            .path("uploads")

        // Duplicates deduplicated -> size 5, order preserved
        assertThat(mixedRes).hasSize(5)
        assertThat(mixedRes[0].path("uploadId").asText()).isEqualTo(uReady.toString())
        assertThat(mixedRes[0].path("status").asText()).isEqualTo("READY")
        assertThat(mixedRes[0].path("result").asText()).isEqualTo("STORED")

        assertThat(mixedRes[1].path("uploadId").asText()).isEqualTo(unknownId.toString())
        assertThat(mixedRes[1].path("status").asText()).isEqualTo("FAILED")
        assertThat(mixedRes[1].path("errorCode").asText()).isEqualTo(ErrorCode.RESOURCE_NOT_FOUND.code)

        assertThat(mixedRes[2].path("uploadId").asText()).isEqualTo(uMissing.toString())
        assertThat(mixedRes[2].path("status").asText()).isEqualTo("FAILED")
        assertThat(mixedRes[2].path("errorCode").asText()).isEqualTo(ErrorCode.INVALID_INPUT.code)

        assertThat(mixedRes[3].path("uploadId").asText()).isEqualTo(uProc.toString())
        assertThat(mixedRes[3].path("status").asText()).isEqualTo("PROCESSING")

        assertThat(mixedRes[4].path("uploadId").asText()).isEqualTo(otherMemberUpload.toString())
        assertThat(mixedRes[4].path("status").asText()).isEqualTo("FAILED")
        assertThat(mixedRes[4].path("errorCode").asText()).isEqualTo(ErrorCode.RESOURCE_NOT_FOUND.code)

        // Simulate transient R2 HEAD outage for uTransient alongside already-completed uReady
        r2.failHeads = true
        val transientRes = completeBatch(ownerId, bunchId, listOf(uTransient, uReady))
            .andExpect(status().isOk)
            .andReturn()
            .data()
            .path("uploads")
        assertThat(transientRes).hasSize(2)
        assertThat(transientRes[0].path("uploadId").asText()).isEqualTo(uTransient.toString())
        assertThat(transientRes[0].path("status").asText()).isEqualTo("FAILED")
        assertThat(transientRes[0].path("errorCode").asText()).isEqualTo(ErrorCode.PHOTO_IMAGE_STORAGE_FAILED.code)
        assertThat(transientRes[1].path("status").asText()).isEqualTo("READY")

        // DB state of uTransient and uMissing must remain PRESIGNED so retry succeeds after recovery
        assertThat(
            jdbc.queryForObject(
                "SELECT status FROM photo_upload_sessions WHERE id = ?",
                String::class.java,
                uTransient
            )
        ).isEqualTo("PRESIGNED")

        // R2 recovers -> retry complete/batch succeeds for uTransient
        r2.failHeads = false
        val retryRes = completeBatch(ownerId, bunchId, listOf(uTransient, uReady))
            .andExpect(status().isOk)
            .andReturn()
            .data()
            .path("uploads")
        assertThat(retryRes[0].path("status").asText()).isEqualTo("PROCESSING")
        assertThat(retryRes[1].path("status").asText()).isEqualTo("READY")
    }

    @Test
    fun `concurrent presign batch calls with identical uploadBatchId return identical uploadIds without duplicates`() {
        val (ownerId, bunchId) = bunchWithOwner()
        val batchId = UUID.randomUUID()
        val items = (0 until 5).map { idx ->
            val bytes = gradientJpeg(90 + idx * 5, 60, idx % 2 == 0, 0.90f)
            BatchItem("c-$idx", bytes, fileHash = Sha256.hex(bytes))
        }
        val auth1 = bearer(ownerId)
        val auth2 = bearer(ownerId)
        val body = presignBatchBody(batchId, items)

        val ready = CountDownLatch(2)
        val go = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val futures = listOf(auth1, auth2).map { auth ->
                pool.submit(
                    Callable {
                        ready.countDown()
                        assertThat(go.await(5, TimeUnit.SECONDS)).isTrue()
                        mvc.perform(
                            post("/api/v1/bunches/$bunchId/photos/presign/batch")
                                .header(HttpHeaders.AUTHORIZATION, auth)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body)
                        ).andExpect(status().isOk).andReturn().data().path("results")
                    }
                )
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue()
            go.countDown()

            val r1 = futures[0].get(15, TimeUnit.SECONDS)
            val r2Results = futures[1].get(15, TimeUnit.SECONDS)
            assertThat(r1.map { it.path("uploadId").asText() })
                .isEqualTo(r2Results.map { it.path("uploadId").asText() })
            assertThat(
                jdbc.queryForObject(
                    "SELECT count(*) FROM photo_upload_sessions WHERE upload_batch_id = ?",
                    Long::class.java,
                    batchId
                )
            ).isEqualTo(5L)
        } finally {
            pool.shutdownNow()
        }
    }

    private data class BatchItem(
        val clientKey: String,
        val bytes: ByteArray,
        val contentType: String = MediaType.IMAGE_JPEG_VALUE,
        val contentLength: Long = bytes.size.toLong(),
        val fileHash: String? = null,
        val capturedDate: String? = null,
        val capturedTime: String? = null,
        val capturedUtcOffset: String? = null,
        val sourceType: String? = null
    )

    private fun presignBatch(
        memberId: Long,
        bunchId: Long,
        batchId: UUID,
        items: List<BatchItem>
    ): ResultActions = mvc.perform(
        post("/api/v1/bunches/$bunchId/photos/presign/batch")
            .header(HttpHeaders.AUTHORIZATION, bearer(memberId))
            .contentType(MediaType.APPLICATION_JSON)
            .content(presignBatchBody(batchId, items))
    )

    private fun presignBatchBody(batchId: UUID, items: List<BatchItem>): String {
        val photos = items.map { item ->
            linkedMapOf<String, Any>(
                "clientKey" to item.clientKey,
                "contentType" to item.contentType,
                "contentLength" to item.contentLength
            ).apply {
                item.fileHash?.let { put("fileHash", it) }
                item.capturedDate?.let { put("capturedDate", it) }
                item.capturedTime?.let { put("capturedTime", it) }
                item.capturedUtcOffset?.let { put("capturedUtcOffset", it) }
                item.sourceType?.let { put("sourceType", it) }
            }
        }
        return mapper.writeValueAsString(mapOf("uploadBatchId" to batchId.toString(), "photos" to photos))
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

    private fun seedPhotoWithHash(bunchId: Long, uploaderId: Long, fileHash: String): Long {
        val assetId = jdbc.queryForObject(
            "INSERT INTO image_assets (object_key, created_at) VALUES (?, now()) RETURNING id",
            Long::class.java,
            "photos/test-seed-${UUID.randomUUID()}/original.jpg"
        )!!
        val photoId = jdbc.queryForObject(
            """INSERT INTO photos (bunch_id, image_asset_id, file_hash, processing_status, date_source, created_at)
               VALUES (?, ?, ?, 'READY', 'UNKNOWN', now()) RETURNING id""",
            Long::class.java,
            bunchId,
            assetId,
            fileHash
        )!!
        jdbc.update(
            """INSERT INTO photo_uploaders (photo_id, member_id, upload_batch_id, uploaded_at)
               VALUES (?, ?, CAST(? AS uuid), now())""",
            photoId,
            uploaderId,
            UUID.randomUUID().toString()
        )
        return photoId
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
