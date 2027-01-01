package com.bunch.global.image

import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.S3Configuration
import software.amazon.awssdk.services.s3.model.S3Exception
import software.amazon.awssdk.http.SdkHttpMethod
import software.amazon.awssdk.http.SdkHttpRequest
import software.amazon.awssdk.http.auth.aws.signer.AwsV4HttpSigner
import software.amazon.awssdk.http.auth.aws.signer.AwsV4FamilyHttpSigner.AuthLocation
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/** R2 only. Signing uses the local credentials and never performs a HEAD or GET. */
@Service
class R2ObjectStorage(
    @Value("\${r2.endpoint:}")
    private val endpoint: String = "",
    @Value("\${r2.bucket:}")
    private val bucket: String = "",
    @Value("\${r2.access-key-id:}")
    private val accessKeyId: String = "",
    @Value("\${r2.secret-access-key:}")
    private val secretAccessKey: String = "",
    private val clock: Clock = Clock.systemUTC()
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val signer = AwsV4HttpSigner.create()
    private val clientDelegate = lazy {
        S3Client.builder()
            .endpointOverride(validEndpoint())
            .credentialsProvider(credentials())
            .region(Region.of("auto"))
            .serviceConfiguration(
                S3Configuration.builder()
                    .pathStyleAccessEnabled(true)
                    .chunkedEncodingEnabled(false)
                    .build()
            )
            .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
            .overrideConfiguration {
                it.apiCallTimeout(Duration.ofSeconds(60)).apiCallAttemptTimeout(Duration.ofSeconds(30))
            }
            .build()
    }

    // Construct the SDK client before the first upload without sending a request to R2.
    @PostConstruct
    fun initializeClient() {
        if (endpoint.isBlank() || bucket.isBlank() || accessKeyId.isBlank() || secretAccessKey.isBlank()) return
        try {
            clientDelegate.value
        } catch (ex: Exception) {
            // Preserve lazy retry for deployments that start without usable storage.
            logger.warn("R2 client initialization deferred: {}", ex.javaClass.simpleName)
        }
    }

    fun put(key: String, bytes: ByteArray) {
        val contentType = ImageObjectKeys.contentType(key)
        clientDelegate.value.putObject(
            {
                it.bucket(bucket)
                    .key(key)
                    .contentType(contentType)
                    .cacheControl(IMAGE_CACHE_CONTROL)
            },
            // The encoded array stays immutable until this synchronous PUT finishes, including retries.
            RequestBody.fromContentProvider({ bytes.inputStream() }, bytes.size.toLong(), contentType)
        )
    }

    fun sign(key: String): String {
        ImageObjectKeys.requireImage(key)
        val request = SdkHttpRequest.builder()
            .uri(validEndpoint().resolve("/$bucket/$key"))
            .method(SdkHttpMethod.GET)
            .appendRawQueryParameter("response-cache-control", IMAGE_CACHE_CONTROL)
            .apply {
                // Separate full-frame thumbnails from previously cached square images without changing object keys.
                if (key.startsWith("photos/") && key.endsWith("/thumbnail.jpg")) {
                    appendRawQueryParameter("response-content-disposition", "inline; filename=\"thumbnail-fit.jpg\"")
                }
            }
            .build()
        val signingTime = clock.instant().truncatedTo(ChronoUnit.HOURS)
        return signer.sign {
            it.identity(credentials().resolveCredentials())
                .request(request)
                .putProperty(AwsV4HttpSigner.SERVICE_SIGNING_NAME, "s3")
                .putProperty(AwsV4HttpSigner.REGION_NAME, "auto")
                .putProperty(AwsV4HttpSigner.DOUBLE_URL_ENCODE, false)
                .putProperty(AwsV4HttpSigner.NORMALIZE_PATH, false)
                .putProperty(AwsV4HttpSigner.PAYLOAD_SIGNING_ENABLED, false)
                .putProperty(AwsV4HttpSigner.AUTH_LOCATION, AuthLocation.QUERY_STRING)
                .putProperty(AwsV4HttpSigner.EXPIRATION_DURATION, Duration.ofHours(2))
                .putProperty(AwsV4HttpSigner.SIGNING_CLOCK, Clock.fixed(signingTime, ZoneOffset.UTC))
        }.request().getUri().toString()
    }

    /** Signs a short-lived single-object PUT into the staging prefix without touching R2 over the network. */
    fun signPut(
        key: String,
        contentLength: Long,
        contentType: String = JPEG_CONTENT_TYPE,
        sha256Base64: String? = null,
        expiresIn: Duration = DEFAULT_PUT_EXPIRATION
    ): PresignedPut {
        ImageObjectKeys.requireStaging(key)
        require(contentLength > 0) { "Content length must be positive" }
        require(contentType == JPEG_CONTENT_TYPE) { "Staging PUT only supports image/jpeg" }
        require(!expiresIn.isZero && !expiresIn.isNegative && expiresIn <= MAX_PUT_EXPIRATION) {
            "Invalid presigned PUT expiration"
        }
        if (sha256Base64 != null) {
            require(sha256Base64.isNotBlank()) { "SHA-256 checksum must not be blank" }
        }

        val now = clock.instant().truncatedTo(ChronoUnit.SECONDS)
        val request = SdkHttpRequest.builder()
            .uri(validEndpoint().resolve("/$bucket/$key"))
            .method(SdkHttpMethod.PUT)
            .putHeader("Content-Type", contentType)
            .putHeader("Content-Length", contentLength.toString())
            .apply {
                sha256Base64?.let { putHeader("x-amz-checksum-sha256", it) }
            }
            .build()
        val signedUrl = signer.sign {
            it.identity(credentials().resolveCredentials())
                .request(request)
                .putProperty(AwsV4HttpSigner.SERVICE_SIGNING_NAME, "s3")
                .putProperty(AwsV4HttpSigner.REGION_NAME, "auto")
                .putProperty(AwsV4HttpSigner.DOUBLE_URL_ENCODE, false)
                .putProperty(AwsV4HttpSigner.NORMALIZE_PATH, false)
                .putProperty(AwsV4HttpSigner.PAYLOAD_SIGNING_ENABLED, false)
                .putProperty(AwsV4HttpSigner.AUTH_LOCATION, AuthLocation.QUERY_STRING)
                .putProperty(AwsV4HttpSigner.EXPIRATION_DURATION, expiresIn)
                .putProperty(AwsV4HttpSigner.SIGNING_CLOCK, Clock.fixed(now, ZoneOffset.UTC))
        }.request().getUri().toString()

        val headers = linkedMapOf(
            "Content-Type" to contentType,
            "Content-Length" to contentLength.toString()
        ).apply {
            sha256Base64?.let { put("x-amz-checksum-sha256", it) }
        }
        return PresignedPut(
            url = signedUrl,
            headers = headers,
            expiresAt = now.plus(expiresIn)
        )
    }

    /** Returns null only when R2 confirms 404; provider/network errors propagate to the caller. */
    fun headStaging(key: String): StagingObjectHead? {
        ImageObjectKeys.requireStaging(key)
        return try {
            val response = clientDelegate.value.headObject { it.bucket(bucket).key(key) }
            StagingObjectHead(
                contentLength = response.contentLength(),
                contentType = response.contentType()
            )
        } catch (ex: S3Exception) {
            if (ex.statusCode() == 404) null else throw ex
        }
    }

    /** Reads at most [maxBytes] + 1 bytes so oversized staged objects can be rejected without buffering unbounded streams. */
    fun getStagingBytes(key: String, maxBytes: Int): ByteArray? {
        ImageObjectKeys.requireStaging(key)
        require(maxBytes > 0)
        return try {
            clientDelegate.value.getObject { it.bucket(bucket).key(key) }.use { stream ->
                // A matching GET length lets us fill the final array without collecting and copying chunks.
                val length = stream.response().contentLength()
                if (length == maxBytes.toLong()) {
                    val bytes = ByteArray(maxBytes)
                    val read = stream.readNBytes(bytes, 0, maxBytes)
                    if (read < maxBytes) return bytes.copyOf(read)
                    val extra = stream.read()
                    if (extra < 0) bytes else bytes + extra.toByte()
                } else {
                    stream.readNBytes(maxBytes + 1)
                }
            }
        } catch (ex: S3Exception) {
            if (ex.statusCode() == 404) null else throw ex
        }
    }

    fun deleteStaging(key: String?) {
        if (key.isNullOrBlank()) return
        try {
            ImageObjectKeys.requireStaging(key)
        } catch (_: Exception) {
            logger.warn("Staging deletion rejected an invalid object key")
            return
        }
        try {
            clientDelegate.value.deleteObject { it.bucket(bucket).key(key) }
        } catch (_: Exception) {
            // Never log HTTP exceptions, signed URLs, credentials or provider response bodies.
            logger.warn("Staging object deletion failed: objectKey={}", key)
        }
    }

    fun deleteImage(key: String?) {
        if (key.isNullOrBlank()) return
        val keys = try {
            ImageObjectKeys.requireImage(key)
            if (key.startsWith("photos/")) listOf(key, ImageObjectKeys.thumbnail(key)) else listOf(key)
        } catch (_: Exception) {
            logger.warn("Image deletion rejected an invalid object key")
            return
        }
        keys.forEach { objectKey ->
            try {
                clientDelegate.value.deleteObject { it.bucket(bucket).key(objectKey) }
            } catch (_: Exception) {
                // Never log HTTP exceptions, signed URLs, credentials or provider response bodies.
                logger.warn("Image object deletion failed: objectKey={}", objectKey)
            }
        }
    }

    private fun validEndpoint(): URI {
        val uri = URI(endpoint)
        val local = uri.scheme == "http" && uri.host in setOf("localhost", "127.0.0.1", "[::1]")
        val r2Host = uri.host?.matches(Regex("[a-f0-9]{32}\\.r2\\.cloudflarestorage\\.com")) == true
        require(local || (uri.scheme == "https" && r2Host))
        require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null)
        require(uri.rawPath.isNullOrEmpty() || uri.rawPath == "/")
        require(bucket.matches(Regex("[a-z0-9][a-z0-9-]{1,61}[a-z0-9]")))
        return uri
    }

    private fun credentials(): StaticCredentialsProvider {
        require(accessKeyId.isNotBlank() && secretAccessKey.isNotBlank())
        return StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKeyId, secretAccessKey))
    }

    @PreDestroy
    fun close() {
        if (clientDelegate.isInitialized()) clientDelegate.value.close()
    }

    private companion object {
        const val IMAGE_CACHE_CONTROL = "private, max-age=3600"
        const val JPEG_CONTENT_TYPE = "image/jpeg"
        val DEFAULT_PUT_EXPIRATION: Duration = Duration.ofMinutes(10)
        val MAX_PUT_EXPIRATION: Duration = Duration.ofHours(6)
    }
}
