package com.bunch.global.image

import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

class R2ObjectStorageTest {
    @Test
    fun `official R2 endpoint signs locally without opening the bucket`() {
        val objects = R2ObjectStorage("https://67e6dbcbc1d362cf8d959c8b3131593f.r2.cloudflarestorage.com",
            "bunch-dev", "test-key", "test-secret")
        try {
            val uri = URI(objects.sign("photos/42/original.jpg"))
            assertEquals("/bunch-dev/photos/42/original.jpg", uri.path)
            assertEquals("67e6dbcbc1d362cf8d959c8b3131593f.r2.cloudflarestorage.com", uri.host)
            assertTrue(validSignature(uri, "GET"))
        } finally {
            objects.close()
        }
    }

    @Test
    fun `direct wire PUT uses a compatible S3 client configuration`() {
        R2TestServer().use {
            it.storage.put("profiles/probe/profile.jpg", byteArrayOf(1, 2, 3))
            it.storage.put("profiles/probe/profile.webp", byteArrayOf(1, 2, 3))
            assertEquals("private, max-age=3600", it.requests[0].cacheControl)
            assertEquals("image/jpeg", it.requests[0].contentType)
            assertEquals("private, max-age=3600", it.requests[1].cacheControl)
            assertEquals("image/webp", it.requests[1].contentType)
        }
    }

    @Test
    fun `object keys support both legacy jpg and webp extensions`() {
        assertEquals("photos/42/thumbnail.jpg", ImageObjectKeys.thumbnail("photos/42/original.jpg"))
        assertEquals("photos/42/thumbnail.webp", ImageObjectKeys.thumbnail("photos/42/original.webp"))
        assertEquals("image/jpeg", ImageObjectKeys.contentType("photos/42/original.jpg"))
        assertEquals("image/webp", ImageObjectKeys.contentType("photos/42/original.webp"))
        assertEquals("image/webp", ImageObjectKeys.contentType("profiles/7/profile.webp"))
        assertEquals("image/webp", ImageObjectKeys.contentType("spots/7/photo.webp"))
        assertThrows(IllegalArgumentException::class.java) { ImageObjectKeys.thumbnail("profiles/7/profile.webp") }
        assertThrows(IllegalArgumentException::class.java) { ImageObjectKeys.requireImage("photos/42/original.png") }
    }

    @Test
    fun `signatures are local use GET and expire two hours after the signing hour`() {
        R2TestServer().use { stub ->
            val urls = ImageUrls(stub.storage)
            val full = URI(urls.full("photos/42/original.jpg"))
            val thumb = URI(urls.thumbnail("photos/42/original.jpg"))
            val profile = URI(urls.profile("profiles/7/profile.jpg")!!)
            val webpFull = URI(urls.full("photos/42/original.webp"))
            val webpThumb = URI(urls.thumbnail("photos/42/original.webp"))
            val webpProfile = URI(urls.profile("profiles/7/profile.webp")!!)
            assertEquals("/bunch-test/photos/42/original.jpg", full.path)
            assertEquals("/bunch-test/photos/42/thumbnail.jpg", thumb.path)
            assertEquals("/bunch-test/profiles/7/profile.jpg", profile.path)
            assertEquals("/bunch-test/photos/42/original.webp", webpFull.path)
            assertEquals("/bunch-test/photos/42/thumbnail.webp", webpThumb.path)
            assertEquals("/bunch-test/profiles/7/profile.webp", webpProfile.path)
            assertTrue(full.query.contains("X-Amz-Expires=7200"))
            assertTrue(full.query.contains("X-Amz-Algorithm=AWS4-HMAC-SHA256"))
            assertTrue(full.query.contains("X-Amz-SignedHeaders=host"))
            assertFalse(full.query.contains("x-amz-checksum"))
            assertEquals("private, max-age=3600", parameter(full, "response-cache-control"))
            assertEquals("inline; filename=\"thumbnail-fit.jpg\"", parameter(thumb, "response-content-disposition"))
            assertFalse(full.query.contains("response-content-disposition"))
            assertFalse(profile.query.contains("response-content-disposition"))
            assertFalse(webpThumb.query.contains("response-content-disposition"))
            assertTrue(validSignature(thumb, "GET"))
            assertTrue(validSignature(webpThumb, "GET"))
            assertFalse(validSignature(URI(thumb.toString().replace("thumbnail-fit", "thumbnail-square")), "GET"))
            assertNull(urls.profile(null))
            assertTrue(validSignature(full, "GET"))
            assertFalse(validSignature(full, "PUT"))
            assertFalse(validSignature(URI(full.toString().replace("/42/", "/43/")), "GET"))
            assertFalse(validSignature(URI(full.toString().replace("3600", "7200")), "GET"))
            assertTrue(stub.requests.isEmpty())
        }
    }

    @Test
    fun `separate instances return identical URLs within the same hour`() {
        listOf("photos/42/original.jpg", "photos/42/thumbnail.jpg", "profiles/7/profile.jpg").forEach { key ->
            val first = signedAt(key, "2026-11-25T11:00:00Z")
            val later = signedAt(key, "2026-11-25T11:59:59.999999999Z")
            assertEquals(first, later)
            assertEquals("20261125T110000Z", parameter(first, "X-Amz-Date"))
            assertTrue(validSignature(first, "GET"))
        }
    }

    @Test
    fun `hour and UTC date boundaries rotate URLs and credential dates`() {
        val key = "photos/42/thumbnail.jpg"
        val beforeHour = signedAt(key, "2026-11-25T22:59:59Z")
        val nextHour = signedAt(key, "2026-11-25T23:00:00Z")
        val beforeMidnight = signedAt(key, "2026-11-25T23:59:59Z")
        val midnight = signedAt(key, "2026-11-26T00:00:00Z")
        assertNotEquals(beforeHour, nextHour)
        assertEquals(nextHour, beforeMidnight)
        assertNotEquals(beforeMidnight, midnight)
        assertEquals("20261126T000000Z", parameter(midnight, "X-Amz-Date"))
        assertTrue(parameter(midnight, "X-Amz-Credential").contains("/20261126/auto/s3/aws4_request"))
        assertTrue(validSignature(midnight, "GET"))
    }

    @Test
    fun `responses retain at least one hour of signature validity`() {
        val formatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssX").withZone(ZoneOffset.UTC)
        listOf("2026-11-25T11:00:00Z", "2026-11-25T11:59:59.999999999Z").forEach { time ->
            val url = signedAt("photos/42/original.jpg", time)
            val signed = Instant.from(formatter.parse(parameter(url, "X-Amz-Date")))
            val expires = signed.plusSeconds(parameter(url, "X-Amz-Expires").toLong())
            assertEquals(Instant.parse("2026-11-25T13:00:00Z"), expires)
            val remaining = Duration.between(Instant.parse(time), expires)
            assertTrue(remaining > Duration.ofHours(1))
            assertTrue(remaining <= Duration.ofHours(2))
        }
    }

    @Test
    fun `buckets original thumbnails and profiles remain separate cache identities`() {
        val time = "2026-11-25T11:01:00Z"
        val original = signedAt("photos/42/original.jpg", time)
        val thumbnail = signedAt("photos/42/thumbnail.jpg", time)
        val profile = signedAt("profiles/42/profile.jpg", time)
        val otherBucket = signedAt("photos/42/original.jpg", time, "other-test")
        assertEquals(4, setOf(original, thumbnail, profile, otherBucket).size)
    }

    @Test
    fun `external URLs traversal archive and malformed keys are never signed`() {
        R2TestServer().use { stub ->
            listOf("https://elsewhere/image.jpg", "photos/../original.jpg", "archive/a.jpg", "profiles/a/thumbnail.jpg")
                .forEach { assertThrows(IllegalArgumentException::class.java) { stub.storage.sign(it) } }
            assertTrue(stub.requests.isEmpty())
        }
    }

    @Test
    fun `photo PUT encodes oriented original and thumbnail as webp`() {
        R2TestServer().use { stub ->
            val storage = PhotoImageStorage(stub.storage)
            val bytes = jpeg()
            val stored = storage.upload(storage.inspectBytes(bytes))
            assertTrue(stored.objectKey.matches(Regex("photos/[a-f0-9-]+/original.webp")))
            val puts = stub.requests.filter { it.method == "PUT" }
            assertEquals(2, puts.size)
            assertTrue(puts.all { it.contentType == "image/webp" })
            for (key in listOf(stored.objectKey, ImageObjectKeys.thumbnail(stored.objectKey))) {
                val body = puts.single { it.path == "/bunch-test/$key" }.body
                assertTrue(WebpEncoder.isWebp(body))
                val image = ImageIO.read(body.inputStream())
                assertEquals(800, image.width)
                assertEquals(600, image.height)
            }
        }
    }

    @Test
    fun `both photo PUTs arrive before either can succeed`() {
        val arrivals = CountDownLatch(2)
        val pair = EncodedPhotoPair(byteArrayOf(1), byteArrayOf(2))
        R2TestServer {
            arrivals.countDown()
            !arrivals.await(5, TimeUnit.SECONDS)
        }.use { stub ->
            val key = PhotoImageStorage(stub.storage).upload(pair).objectKey
            assertArrayEquals(pair.original, stub.objects.getValue("/bunch-test/$key").body)
            val thumbnail = stub.objects.getValue("/bunch-test/${ImageObjectKeys.thumbnail(key)}")
            assertArrayEquals(pair.thumbnail, thumbnail.body)
        }
    }

    @Test
    fun `failed original waits for the late thumbnail before deleting both objects`() {
        SimpleMeterRegistry().let { registry ->
            val metrics = PhotoUploadMetrics(registry)
            fun count(stage: String) = registry.get("photo.upload.stage").tag("stage", stage).timer().count()
            val thumbnailReleased = CountDownLatch(1)
            R2TestServer { request ->
                if (request.path.endsWith("/original.webp")) {
                    true
                } else {
                    await().atMost(Duration.ofSeconds(5)).until { count("r2_write_original") == 1L }
                    thumbnailReleased.countDown()
                    false
                }
            }.use { stub ->
                val storage = PhotoImageStorage(stub.storage, metrics = metrics)
                val error = assertThrows(BusinessException::class.java) {
                    storage.upload(EncodedPhotoPair(byteArrayOf(1), byteArrayOf(2)))
                }
                assertEquals(ErrorCode.PHOTO_IMAGE_STORAGE_FAILED, error.errorCode)
                assertEquals(0L, thumbnailReleased.count)
                assertEquals(listOf("PUT", "PUT", "DELETE", "DELETE"), stub.requests.map { it.method })
                assertTrue(stub.objects.isEmpty())
                for (stage in listOf("r2_write_original", "r2_write_thumbnail", "cleanup")) {
                    assertEquals(1L, count(stage))
                }
            }
        }
    }

    @Test
    fun `partial photo upload compensates both objects even when first delete fails`() {
        R2TestServer().use { stub ->
            stub.failThumbnail = true
            stub.failDeletes = true
            val storage = PhotoImageStorage(stub.storage)
            val bytes = jpeg()
            val error = assertThrows(BusinessException::class.java) {
                storage.upload(storage.inspectBytes(bytes))
            }
            assertEquals(ErrorCode.PHOTO_IMAGE_STORAGE_FAILED, error.errorCode)
            assertEquals(2, stub.requests.count { it.method == "DELETE" })
            assertTrue(stub.requests.any { it.method == "DELETE" && it.path.endsWith("thumbnail.webp") })
        }
    }

    @Test
    fun `both PUT failures still compensate unknown remote outcomes for the pair`() {
        R2TestServer().use { stub ->
            stub.failPuts = true
            val storage = PhotoImageStorage(stub.storage)
            val bytes = jpeg()
            assertThrows(BusinessException::class.java) {
                storage.upload(storage.inspectBytes(bytes))
            }
            assertEquals(2, stub.requests.count { it.method == "PUT" })
            assertEquals(2, stub.requests.count { it.method == "DELETE" })
        }
    }

    @Test
    fun `deletion failures log only object paths without upstream bodies or exceptions`() {
        val logger = org.slf4j.LoggerFactory.getLogger(R2ObjectStorage::class.java) as ch.qos.logback.classic.Logger
        val events = ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>().apply { start() }
        logger.addAppender(events)
        try {
            R2TestServer().use { stub ->
                stub.failDeletes = true
                stub.storage.deleteImage("photos/42/original.jpg")
                assertEquals(2, events.list.size)
                events.list.forEach {
                    assertNull(it.throwableProxy)
                    assertTrue(it.formattedMessage.startsWith("Image object deletion failed: objectKey=photos/42/"))
                    assertFalse(it.formattedMessage.contains("AccessDenied"))
                }
            }
        } finally {
            logger.detachAppender(events)
            events.stop()
        }
    }

    @Test
    fun `shared asset deletion entry point removes photo pair and profile alone`() {
        R2TestServer().use { stub ->
            val storage = ProfileImageStorage(stub.storage)
            storage.delete("photos/42/original.jpg")
            storage.delete("profiles/7/profile.jpg")
            storage.delete("photos/43/original.webp")
            storage.delete("profiles/8/profile.webp")
            storage.delete(null)
            assertEquals(
                listOf(
                    "/bunch-test/photos/42/original.jpg",
                    "/bunch-test/photos/42/thumbnail.jpg",
                    "/bunch-test/profiles/7/profile.jpg",
                    "/bunch-test/photos/43/original.webp",
                    "/bunch-test/photos/43/thumbnail.webp",
                    "/bunch-test/profiles/8/profile.webp"
                ),
                stub.requests.map { it.path }
            )
        }
    }

    @Test
    fun `unsafe or bucket-qualified endpoints fail before any network request`() {
        listOf("http://example.com", "https://user:secret@00000000000000000000000000000000.r2.cloudflarestorage.com",
            "https://00000000000000000000000000000000.r2.cloudflarestorage.com/bunch-test",
            "https://00000000000000000000000000000000.r2.cloudflarestorage.com?x=y").forEach { endpoint ->
            val storage = R2ObjectStorage(endpoint, "bunch-test", "test-key", "test-secret")
            assertThrows(Exception::class.java) { storage.sign("photos/42/original.jpg") }
            storage.close()
        }
    }

    @Test
    fun `missing configuration permits construction and blocks remote operations`() {
        val storage = R2ObjectStorage()
        assertThrows(Exception::class.java) { storage.sign("photos/42/original.jpg") }
        assertDoesNotThrow { storage.deleteImage("photos/42/original.jpg") }
        assertDoesNotThrow { storage.deleteStaging("staging/photos/42.jpg") }
        storage.close()
    }

    @Test
    fun `staging keys are isolated from permanent image keys`() {
        val id = java.util.UUID.randomUUID()
        val stagingKey = ImageObjectKeys.stagingPhoto(id)
        assertEquals("staging/photos/$id.jpg", stagingKey)
        assertDoesNotThrow { ImageObjectKeys.requireStaging(stagingKey) }
        assertThrows(IllegalArgumentException::class.java) { ImageObjectKeys.requireImage(stagingKey) }
        assertThrows(IllegalArgumentException::class.java) { ImageObjectKeys.requireStaging("photos/$id/original.webp") }
        assertThrows(IllegalArgumentException::class.java) { ImageObjectKeys.requireStaging("staging/photos/../x.jpg") }
    }

    @Test
    fun `signPut signs content headers checksum and round-trips through R2 stub`() {
        R2TestServer().use { stub ->
            val key = ImageObjectKeys.stagingPhoto(java.util.UUID.randomUUID())
            val payload = jpeg()
            val sha256Base64 = java.util.Base64.getEncoder().encodeToString(
                java.security.MessageDigest.getInstance("SHA-256").digest(payload)
            )
            val presigned = stub.storage.signPut(
                key = key,
                contentLength = payload.size.toLong(),
                sha256Base64 = sha256Base64,
                expiresIn = Duration.ofMinutes(10)
            )
            val uri = URI(presigned.url)
            assertEquals("/bunch-test/$key", uri.path)
            assertEquals("600", parameter(uri, "X-Amz-Expires"))
            val signedHeaders = parameter(uri, "X-Amz-SignedHeaders")
            assertTrue(signedHeaders.contains("content-length"))
            assertTrue(signedHeaders.contains("content-type"))
            assertTrue(signedHeaders.contains("x-amz-checksum-sha256"))
            assertEquals("image/jpeg", presigned.headers["Content-Type"])
            assertEquals(payload.size.toString(), presigned.headers["Content-Length"])
            assertEquals(sha256Base64, presigned.headers["x-amz-checksum-sha256"])

            // Java HttpClient treats Content-Length as a restricted header and sets it from BodyPublishers.
            val client = java.net.http.HttpClient.newHttpClient()
            val putRequest = java.net.http.HttpRequest.newBuilder(uri)
                .apply {
                    presigned.headers.forEach { (name, value) ->
                        if (!name.equals("Content-Length", ignoreCase = true)) header(name, value)
                    }
                }
                .PUT(java.net.http.HttpRequest.BodyPublishers.ofByteArray(payload))
                .build()
            val putResponse = client.send(putRequest, java.net.http.HttpResponse.BodyHandlers.discarding())
            assertEquals(200, putResponse.statusCode())

            val head = stub.storage.headStaging(key)
            assertNotNull(head)
            assertEquals(payload.size.toLong(), head!!.contentLength)
            assertEquals("image/jpeg", head.contentType)
            assertArrayEquals(payload, stub.storage.getStagingBytes(key, 1024 * 1024))
            assertArrayEquals(payload, stub.storage.getStagingBytes(key, payload.size))
            assertArrayEquals(payload.copyOf(11), stub.storage.getStagingBytes(key, 10))

            stub.storage.deleteStaging(key)
            assertNull(stub.storage.headStaging(key))
            assertNull(stub.storage.getStagingBytes(key, 1024 * 1024))
        }
    }

    private fun signedAt(key: String, time: String, bucket: String = "bunch-test"): URI {
        val storage = R2ObjectStorage(
            "https://00000000000000000000000000000000.r2.cloudflarestorage.com",
            bucket,
            "test-key",
            "test-secret",
            Clock.fixed(Instant.parse(time), ZoneOffset.UTC)
        )
        return try {
            URI(storage.sign(key))
        } finally {
            storage.close()
        }
    }

    private fun parameter(uri: URI, name: String): String = java.net.URLDecoder.decode(
        uri.rawQuery.split('&').first { it.substringBefore('=') == name }.substringAfter('='),
        Charsets.UTF_8
    )

    private fun validSignature(uri: URI, method: String): Boolean {
        val parameters = uri.rawQuery.split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
        val credential = java.net.URLDecoder.decode(parameters.getValue("X-Amz-Credential"), Charsets.UTF_8)
        val scope = credential.substringAfter('/')
        val timestamp = parameters.getValue("X-Amz-Date")
        val query = parameters.filterKeys { it != "X-Amz-Signature" }.toSortedMap()
            .entries.joinToString("&") { "${it.key}=${it.value}" }
        val canonical = listOf(method, uri.rawPath, query, "host:${uri.rawAuthority}\n", "host", "UNSIGNED-PAYLOAD")
            .joinToString("\n")
        val canonicalHash = java.security.MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray()).hex()
        val toSign = "AWS4-HMAC-SHA256\n$timestamp\n$scope\n$canonicalHash"
        val parts = scope.split('/')
        var key = "AWS4test-secret".toByteArray()
        parts.forEach { key = hmac(key, it) }
        return hmac(key, toSign).hex() == parameters.getValue("X-Amz-Signature")
    }

    private fun hmac(key: ByteArray, value: String): ByteArray = javax.crypto.Mac.getInstance("HmacSHA256").run {
        init(javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"))
        doFinal(value.toByteArray())
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun jpeg() = ByteArrayOutputStream().also {
        ImageIO.write(BufferedImage(800, 600, BufferedImage.TYPE_INT_RGB), "jpeg", it)
    }.toByteArray()

}
