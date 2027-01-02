package com.bunch.photo

import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.image.PhotoImage
import com.bunch.global.image.PhotoImageStorage
import com.bunch.global.image.PhotoUploadMetrics
import com.bunch.global.image.R2TestServer
import com.bunch.photo.application.PhotoUploadAsyncJobHandler
import com.bunch.photo.application.PhotoUploadCommand
import com.bunch.photo.application.PhotoUploadResult
import com.bunch.photo.application.PhotoUploadService
import com.bunch.photo.domain.PhotoUploadKind
import com.bunch.photo.domain.PhotoUploadSession
import com.bunch.photo.domain.PhotoUploadSessionRepository
import com.bunch.photo.domain.PhotoUploadSessionStatus
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.SimpleTransactionStatus
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Optional
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

class PhotoUploadMetricsTest {
    private val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
    private val metrics = PhotoUploadMetrics(registry)
    private val now = Instant.parse("2026-01-01T00:00:00Z")
    private val session = PhotoUploadSession(
        id = UUID.randomUUID(), bunchId = 1, memberId = 2, stagingObjectKey = "staging/test",
        contentType = "image/jpeg", contentLength = 1, uploadBatchId = UUID.randomUUID(),
        status = PhotoUploadSessionStatus.PROCESSING, expiresAt = now.plusSeconds(60),
        createdAt = now.minusSeconds(125), updatedAt = now.minusSeconds(15)
    )
    private val storage = mock(PhotoImageStorage::class.java)
    private val upload = mock(PhotoUploadService::class.java)

    private fun handler(): PhotoUploadAsyncJobHandler {
        val sessions = mock(PhotoUploadSessionRepository::class.java)
        `when`(sessions.findById(session.id)).thenReturn(Optional.of(session))
        val transactions = mock(PlatformTransactionManager::class.java)
        `when`(transactions.getTransaction(org.mockito.ArgumentMatchers.any())).thenAnswer { SimpleTransactionStatus() }
        return PhotoUploadAsyncJobHandler(sessions, storage, upload, metrics, transactions, Clock.fixed(now, ZoneOffset.UTC))
    }

    private fun timer(stage: String) = registry.get("photo.upload.stage").tag("stage", stage).timer()

    @Test
    fun `ready records both wait windows once even on redelivery`() {
        val bytes = byteArrayOf(1)
        val image = PhotoImage(bytes, 1, 1)
        val command = PhotoUploadCommand(session.bunchId, session.memberId, session.uploadBatchId)
        `when`(storage.readStaging(session.stagingObjectKey, session.contentLength.toInt())).thenReturn(bytes)
        `when`(storage.inspectBytes(bytes, session.contentType)).thenReturn(image)
        val expected = org.mockito.ArgumentMatchers.eq(command) ?: command
        val input = org.mockito.ArgumentMatchers.eq(image) ?: image
        val callback = org.mockito.ArgumentMatchers.any<(PhotoUploadResult) -> Unit>() ?: { _: PhotoUploadResult -> }
        `when`(upload.upload(expected, input, callback)).thenAnswer { invocation ->
            val finish = invocation.getArgument<(PhotoUploadResult) -> Unit>(2)
            PhotoUploadResult(7, PhotoUploadKind.STORED).also(finish)
        }
        val handler = handler()
        repeat(2) { handler.handle(session.id.toString()) { true } }

        for (stage in listOf("processing", "r2_read", "cleanup", "processing_to_ready", "session_to_ready")) {
            assertEquals(1L, timer(stage).count(), stage)
        }
        assertEquals(15.0, timer("processing_to_ready").totalTime(TimeUnit.SECONDS))
        assertEquals(125.0, timer("session_to_ready").totalTime(TimeUnit.SECONDS))
        assertTrue(registry.scrape().contains("photo_upload_stage_seconds_bucket"))
        assertTrue(registry.meters.all { it.id.tags.map { tag -> tag.key } == listOf("stage") })
    }

    @Test
    fun `expired attempt cannot fail a session or delete staging after takeover`() {
        val handler = handler()
        handler.handle(session.id.toString()) { false }
        assertEquals(PhotoUploadSessionStatus.PROCESSING, session.status)
        assertEquals(0L, timer("cleanup").count())
        handler.handle(session.id.toString()) { true }
        assertEquals(PhotoUploadSessionStatus.FAILED, session.status)
        assertEquals(1L, timer("cleanup").count())
    }

    @Test
    fun `retryable read failure records attempt without cleanup or ready`() {
        `when`(storage.readStaging(session.stagingObjectKey, session.contentLength.toInt()))
            .thenThrow(BusinessException(ErrorCode.PHOTO_IMAGE_STORAGE_FAILED))
        assertThrows(BusinessException::class.java) { handler().handle(session.id.toString()) { true } }
        assertEquals(1L, timer("r2_read").count())
        assertEquals(1L, timer("processing").count())
        assertEquals(0L, timer("cleanup").count())
        assertEquals(0L, timer("session_to_ready").count())
        assertEquals(0L, timer("processing_to_ready").count())
    }

    @Test
    fun `thumbnail failure times both writes and rollback cleanup`() {
        val bytes = ByteArrayOutputStream().also {
            ImageIO.write(BufferedImage(80, 60, BufferedImage.TYPE_INT_RGB), "jpeg", it)
        }.toByteArray()
        R2TestServer().use { stub ->
            stub.failThumbnail = true
            val images = PhotoImageStorage(stub.storage, metrics = metrics)
            assertThrows(BusinessException::class.java) { images.upload(images.inspectBytes(bytes)) }
        }
        for (stage in listOf("webp", "r2_write_original", "r2_write_thumbnail", "cleanup")) {
            assertEquals(1L, timer(stage).count(), stage)
        }
    }
}
