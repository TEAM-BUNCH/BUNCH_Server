package com.bunch.global.image

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.imageio.ImageIO

class ImageBudgetTest {
    @Test
    fun `one maximum and four quarter-sized jobs share the full budget and release it on failure`() {
        val budget = ImageBudget(100, heapBytes = 1024L * 1024 * 1024)
        val pool = Executors.newFixedThreadPool(6)
        val entered = CountDownLatch(5)
        val release = CountDownLatch(1)
        try {
            val running = listOf(100L, 25L, 25L, 25L, 25L).map { weight ->
                pool.submit {
                    budget.withPermit(weight) {
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }
                }
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val next = pool.submit<Int> { budget.withPermit(1) { 42 } }
            assertThrows(TimeoutException::class.java) { next.get(100, TimeUnit.MILLISECONDS) }
            release.countDown()
            running.forEach { it.get(3, TimeUnit.SECONDS) }
            assertEquals(42, next.get(3, TimeUnit.SECONDS))
            assertThrows(IllegalStateException::class.java) { budget.withPermit { error("test") } }
            val recovered = pool.submit<Int> { budget.withPermit { budget.withPermit { 42 } } }
            assertEquals(42, recovered.get(3, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `small heaps reserve the whole budget for one maximum sized job`() {
        val budget = ImageBudget(100, heapBytes = 512L * 1024 * 1024)
        assertThrows(IllegalArgumentException::class.java) { budget.withPermit(101) { } }
        Executors.newSingleThreadExecutor().use { pool ->
            val next = budget.withPermit {
                pool.submit<Int> { budget.withPermit(1) { 42 } }.also { waiting ->
                    assertThrows(TimeoutException::class.java) { waiting.get(100, TimeUnit.MILLISECONDS) }
                }
            }
            assertEquals(42, next.get(3, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `reject staging objects replaced after HEAD with longer or shorter bytes`() {
        R2TestServer().use { stub ->
            val key = ImageObjectKeys.stagingPhoto(UUID.randomUUID())
            val storage = PhotoImageStorage(stub.storage)
            stub.objects["/bunch-test/$key"] = R2TestServer.StoredObject(ByteArray(80), "image/jpeg")
            assertEquals(80, storage.readStaging(key, 80)?.size)
            for (length in listOf(16, 81)) {
                assertThrows(PhotoImageRejectedException::class.java) { storage.readStaging(key, length) }
            }
        }
    }

    @Test
    fun `decoder rejects larger dimensions than the inspected pixel reservation`() {
        val jpeg = ByteArrayOutputStream().use {
            ImageIO.write(BufferedImage(20, 20, BufferedImage.TYPE_INT_RGB), "jpeg", it)
            it.toByteArray()
        }
        assertThrows(IllegalArgumentException::class.java) { PhotoThumbnail.decode(jpeg, 399) }
        assertEquals(20, PhotoThumbnail.decode(jpeg, 400).raw.width)
    }
}
