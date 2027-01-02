package com.bunch.photo

import com.bunch.global.common.Sha256
import com.bunch.global.exception.ErrorCode
import com.bunch.global.image.ImageObjectKeys
import com.bunch.global.image.R2TestServer
import com.bunch.global.image.WebpEncoder
import com.bunch.photo.application.PhotoUploadAsyncJobHandler
import com.bunch.global.job.AsyncJobTrigger
import com.bunch.global.job.AsyncJobWorker
import com.bunch.global.job.workerSlots
import com.bunch.photo.application.PhotoUploadLimits
import com.fasterxml.jackson.databind.JsonNode
import io.micrometer.core.instrument.MeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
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
import java.lang.management.ManagementFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.imageio.ImageIO

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PhotoPresignedBatchUploadIntegrationTest : PhotoHttpTestSupport() {
    @Autowired
    private lateinit var asyncJobWorker: AsyncJobWorker

    @Autowired
    private lateinit var registry: MeterRegistry

    @Value("\${async-job.worker.parallelism:7}")
    private var parallelism: Int = 0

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
    fun `twenty presigned uploads become READY on one parallel worker wakeup`() {
        val large = System.getenv("PHOTO_BENCHMARK") == "true"
        val items = (0 until 20).map { index ->
            val bytes = if (large) benchmarkJpeg(index) else gradientJpeg(120 + index * 10, 90, index % 2 == 0, 0.85f)
            BatchItem(
                clientKey = "item-$index",
                bytes = bytes,
                fileHash = Sha256.hex(bytes),
                capturedDate = "2026-10-03",
                capturedTime = "14:05:${index.toString().padStart(2, '0')}",
                capturedUtcOffset = "+09:00",
                sourceType = "CAMERA"
            )
        }

        val stages = listOf("r2_head", "jpeg_decode", "fingerprint", "quality", "webp")
        fun count(stage: String) = registry.get("photo.upload.stage").tag("stage", stage).timer().count()
        val runs = if (large) System.getenv("PHOTO_BENCHMARK_RUNS")?.toInt() ?: 1 else 1
        require(runs in 1..10)
        repeat(runs) { index ->
            if (index > 0) resetR2AndTables()
            val (ownerId, bunchId) = bunchWithOwner()
            val batchId = UUID.randomUUID()
            val baseline = stages.associateWith(::count)
            if (large) {
                measureHeap { runBatch(ownerId, bunchId, batchId, items, true) }
            } else {
                runBatch(ownerId, bunchId, batchId, items, false)
            }
            stages.forEach { stage ->
                assertThat(count(stage) - baseline.getValue(stage)).describedAs(stage).isEqualTo(items.size.toLong())
            }
        }
    }

    private fun measureHeap(action: () -> Unit) {
        val memory = ManagementFactory.getMemoryMXBean()
        val cpu = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
        val cpuStart = cpu.processCpuTime
        val initial = memory.heapMemoryUsage
        val peak = AtomicLong(initial.used)
        val collectors = ManagementFactory.getGarbageCollectorMXBeans()
        val gcBefore = collectors.sumOf { it.collectionTime }
        val sampler = Executors.newSingleThreadScheduledExecutor()
        try {
            sampler.scheduleAtFixedRate({
                peak.accumulateAndGet(memory.heapMemoryUsage.used, ::maxOf)
            }, 0, 10, TimeUnit.MILLISECONDS)
            action()
        } finally {
            sampler.shutdownNow()
            val gcMillis = collectors.sumOf { it.collectionTime } - gcBefore
            println("Heap MiB start=${initial.used shr 20} peak=${peak.get() shr 20} max=${initial.max shr 20} CPU_ms=${(cpu.processCpuTime - cpuStart) / 1000000} GC_ms=$gcMillis")
        }
    }

    private fun runBatch(ownerId: Long, bunchId: Long, batchId: UUID, items: List<BatchItem>, large: Boolean) {
        val timers = registry.find("photo.upload.stage").timers()
        val initial = timers.associateWith { it.count() to it.totalTime(TimeUnit.MILLISECONDS) }
        val before = Instant.now()
        val presignResults = presignBatch(ownerId, bunchId, batchId, items)
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.success").value(true))
            .andReturn()
            .data()
            .path("results")
        assertThat(presignResults).hasSize(items.size)
        assertThat(r2.requests).isEmpty()

        val uploadIds = mutableListOf<UUID>()
        presignResults.forEachIndexed { index, node ->
            assertThat(node.path("clientKey").asText()).isEqualTo("item-$index")
            assertThat(node.path("status").asText()).isEqualTo("PRESIGNED")
            assertThat(node.path("errorCode").isNull).isTrue()
            val uploadId = UUID.fromString(node.path("uploadId").asText())
            uploadIds += uploadId

            val url = node.path("presignedUrl").asText()
            assertThat(URI(url).rawQuery).contains("X-Amz-Expires=21600")
            val expiresAt = Instant.parse(node.path("expiresAt").asText())
            assertThat(Duration.between(before, expiresAt).toMinutes()).isBetween(359L, 361L)

            val putResp = putToR2(url, node.path("headers"), items[index].bytes)
            assertThat(putResp.statusCode()).isEqualTo(200)
        }

        val completeData = completeBatch(ownerId, bunchId, uploadIds)
            .andExpect(status().isOk)
            .andReturn()
            .data()
            .path("uploads")
        assertThat(completeData).hasSize(items.size)
        completeData.forEachIndexed { index, node ->
            assertThat(node.path("uploadId").asText()).isEqualTo(uploadIds[index].toString())
            assertThat(node.path("status").asText()).isEqualTo("PROCESSING")
            assertThat(node.path("errorCode").isNull).isTrue()
        }

        val slots = if (large) System.getenv("PHOTO_BENCHMARK_SLOTS")?.toInt() ?: parallelism else parallelism
        val trigger = AsyncJobTrigger(asyncJobWorker, slots)
        try {
            trigger.poll()
            await().atMost(Duration.ofSeconds(30)).until {
                jdbc.queryForObject(
                    "SELECT count(*) FROM async_jobs WHERE status = 'SUCCEEDED'", Int::class.java
                ) == items.size
            }
        } finally {
            trigger.shutdown()
        }
        val elapsed = jdbc.queryForObject(
            "SELECT extract(epoch FROM max(updated_at) - min(created_at)) FROM photo_upload_sessions",
            Double::class.java
        )
        if (large) {
            val actualSlots = workerSlots(slots, Runtime.getRuntime().maxMemory())
            println("20 JPEGs, ${items.sumOf { it.bytes.size }} bytes, local R2 stub, $actualSlots slots, first session to last READY: $elapsed seconds")
            timers.forEach { timer ->
                val (count, total) = initial.getValue(timer)
                val samples = timer.count() - count
                if (samples > 0) {
                    val mean = (timer.totalTime(TimeUnit.MILLISECONDS) - total) / samples
                    println("Stage ${timer.id.getTag("stage")} mean ms: $mean")
                }
            }
        }

        val statusList = getStatuses(ownerId, bunchId, uploadIds)
            .andExpect(status().isOk)
            .andReturn()
            .data()
            .path("uploads")
        assertThat(statusList).hasSize(items.size)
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
            val stored = r2.objects.getValue("/bunch-test/$objectKey").body
            assertThat(WebpEncoder.isWebp(stored)).isTrue()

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
    fun `retrying presign batch with same uploadBatchId issues a new uploadId until stored, then short-circuits READY`() {
        val (ownerId, bunchId) = bunchWithOwner()
        val batchId = UUID.randomUUID()
        val bytes = gradientJpeg(110, 80, true, 0.90f)
        val fileHash = Sha256.hex(bytes)
        val items = listOf(BatchItem("k-0", bytes, fileHash = fileHash))

        val first = presignBatch(ownerId, bunchId, batchId, items)
            .andExpect(status().isOk)
            .andReturn()
            .data()
            .path("results")[0]
        val firstUploadId = UUID.fromString(first.path("uploadId").asText())
        assertThat(first.path("status").asText()).isEqualTo("PRESIGNED")

        val retryBeforeStore = presignBatch(ownerId, bunchId, batchId, items)
            .andExpect(status().isOk)
            .andReturn()
            .data()
            .path("results")[0]
        val secondUploadId = UUID.fromString(retryBeforeStore.path("uploadId").asText())
        assertThat(retryBeforeStore.path("status").asText()).isEqualTo("PRESIGNED")
        assertThat(secondUploadId).isNotEqualTo(firstUploadId)

        putToR2(retryBeforeStore.path("presignedUrl").asText(), retryBeforeStore.path("headers"), bytes)
        completeBatch(ownerId, bunchId, listOf(secondUploadId)).andExpect(status().isOk)
        assertThat(asyncJobWorker.runOnce(Instant.now().plusSeconds(1))).isEqualTo(1)

        val afterStore = presignBatch(ownerId, bunchId, batchId, items)
            .andExpect(status().isOk)
            .andReturn()
            .data()
            .path("results")[0]
        assertThat(afterStore.path("status").asText()).isEqualTo("READY")
        assertThat(afterStore.path("result").asText()).isEqualTo("ALREADY_UPLOADED")
        assertThat(afterStore.path("photoId").asLong()).isPositive()
        assertThat(afterStore.path("uploadId").isNull).isTrue()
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
    fun `superseded attempt rolls back photo and keeps staging for current worker`(
        @Autowired handler: PhotoUploadAsyncJobHandler
    ) {
        val (owner, bunch) = bunchWithOwner()
        val bytes = gradientJpeg(120, 90, true, 0.85f)
        val signed = presignBatch(owner, bunch, UUID.randomUUID(), listOf(BatchItem("a", bytes)))
            .andReturn().data().path("results")[0]
        val id = UUID.fromString(signed.path("uploadId").asText())
        assertThat(putToR2(signed.path("presignedUrl").asText(), signed.path("headers"), bytes).statusCode())
            .isEqualTo(200)
        completeBatch(owner, bunch, listOf(id)).andExpect(status().isOk)

        org.junit.jupiter.api.assertThrows<IllegalStateException> { handler.handle(id.toString()) { false } }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM photos WHERE bunch_id = ?", Int::class.java, bunch))
            .isZero()
        assertThat(r2.objects.keys.toList()).containsExactly("/bunch-test/staging/photos/$id.jpg")
        assertThat(getStatuses(owner, bunch, listOf(id)).andReturn().data().path("uploads")[0].path("status").asText())
            .isEqualTo("PROCESSING")

        assertThat(asyncJobWorker.runOnce(Instant.now().plusSeconds(1))).isEqualTo(1)
        assertThat(getStatuses(owner, bunch, listOf(id)).andReturn().data().path("uploads")[0].path("status").asText())
            .isEqualTo("READY")
        assertThat(r2.objects).hasSize(2)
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

    private fun cleanUploadTables() {
        jdbc.update("DELETE FROM async_jobs")
        jdbc.update("DELETE FROM photo_upload_sessions")
        jdbc.update("DELETE FROM photo_uploaders")
        jdbc.update("DELETE FROM photos")
        jdbc.update("DELETE FROM image_assets WHERE object_key LIKE 'photos/%'")
    }

    // Deterministic high-detail input for the optional local CPU benchmark. Generation is outside the timer.
    private fun benchmarkJpeg(seed: Int): ByteArray {
        val image = BufferedImage(1600, 1200, BufferedImage.TYPE_3BYTE_BGR)
        val pixels = image.raster.dataBuffer as java.awt.image.DataBufferByte
        java.util.Random(seed.toLong()).nextBytes(pixels.data)
        return ByteArrayOutputStream().use { out ->
            ImageIO.write(image, "jpeg", out)
            out.toByteArray()
        }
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
