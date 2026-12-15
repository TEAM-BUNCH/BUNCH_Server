package com.bunch.photo.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID

@Entity
@Table(name = "photo_upload_sessions")
class PhotoUploadSession(
    @Id
    val id: UUID,

    @Column(name = "bunch_id", nullable = false)
    val bunchId: Long,

    @Column(name = "member_id", nullable = false)
    val memberId: Long,

    @Column(name = "staging_object_key", nullable = false, unique = true, columnDefinition = "text")
    val stagingObjectKey: String,

    @Column(name = "content_type", nullable = false, length = 32)
    val contentType: String,

    @Column(name = "content_length", nullable = false)
    val contentLength: Long,

    @Column(name = "expected_file_hash", length = 64)
    val expectedFileHash: String? = null,

    @Column(name = "upload_batch_id", nullable = false)
    val uploadBatchId: UUID,

    @Column(name = "client_key", length = 128)
    var clientKey: String? = null,

    @Column(name = "captured_date")
    val capturedDate: LocalDate? = null,

    @Column(name = "captured_time")
    val capturedTime: LocalTime? = null,

    @Column(name = "captured_millis")
    val capturedMillis: Int? = null,

    @Column(name = "captured_utc_offset", length = 6)
    val capturedUtcOffset: String? = null,

    @Column(name = "original_file_hash", length = 64)
    val originalFileHash: String? = null,

    @Enumerated(EnumType.STRING)
    @Column(name = "source_type", length = 16)
    val sourceType: PhotoSourceType? = null,

    @Column(name = "device_model", length = 64)
    val deviceModel: String? = null,

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    var status: PhotoUploadSessionStatus = PhotoUploadSessionStatus.PRESIGNED,

    @Column(name = "photo_id")
    var photoId: Long? = null,

    @Enumerated(EnumType.STRING)
    @Column(name = "upload_result", length = 32)
    var uploadResult: PhotoUploadKind? = null,

    @Column(name = "error_code", length = 32)
    var errorCode: String? = null,

    @Column(name = "expires_at", nullable = false)
    var expiresAt: Instant,

    @Column(name = "created_at", nullable = false)
    val createdAt: Instant = Instant.now(),

    @Column(name = "updated_at", nullable = false)
    var updatedAt: Instant = createdAt
) {
    init {
        require(contentLength > 0) { "contentLength must be positive" }
        require(expectedFileHash.let { it == null || Photo.isSha256Hex(it) }) {
            "expectedFileHash must be a lowercase SHA-256 hexadecimal value"
        }
        require(originalFileHash.let { it == null || Photo.isSha256Hex(it) }) {
            "originalFileHash must be a lowercase SHA-256 hexadecimal value"
        }
        require(capturedTime == null || capturedDate != null) {
            "capturedTime requires capturedDate"
        }
        require(capturedMillis == null || (capturedMillis in 0..Photo.MAX_MILLIS && capturedTime != null)) {
            "capturedMillis must be from 0 to 999 and needs a capturedTime"
        }
        require(capturedUtcOffset.let { it == null || UtcOffset.isValid(it) }) {
            "capturedUtcOffset must be a UTC offset from -12:00 to +14:00"
        }
        require(isValidClientKey(clientKey)) {
            "clientKey must be non-blank and at most $MAX_CLIENT_KEY_LENGTH characters without control characters"
        }
    }

    fun refreshExpiration(expiresAt: Instant, now: Instant = Instant.now()) {
        this.expiresAt = expiresAt
        this.updatedAt = now
    }

    fun markReady(photoId: Long, result: PhotoUploadKind, now: Instant = Instant.now()) {
        status = PhotoUploadSessionStatus.READY
        this.photoId = photoId
        this.uploadResult = result
        this.errorCode = null
        this.updatedAt = now
    }

    fun markFailed(errorCode: String, now: Instant = Instant.now()) {
        status = PhotoUploadSessionStatus.FAILED
        this.photoId = null
        this.uploadResult = null
        this.errorCode = errorCode
        this.updatedAt = now
    }

    companion object {
        const val MAX_CLIENT_KEY_LENGTH = 128

        fun isValidClientKey(value: String?): Boolean =
            value == null || (
                value.isNotBlank() &&
                    value.length <= MAX_CLIENT_KEY_LENGTH &&
                    value.none { it.isISOControl() }
                )
    }
}
