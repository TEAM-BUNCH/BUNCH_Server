package com.bunch.photo.api.dto

import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.photo.domain.PhotoSourceType
import com.bunch.photo.domain.PhotoUploadKind
import com.bunch.photo.domain.PhotoUploadSessionStatus
import com.bunch.photo.domain.UtcOffset
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID

interface PhotoUploadMetadataInput {
    val uploadBatchId: UUID
    val capturedDate: LocalDate?
    val capturedTime: LocalTime?
    val originalFileHash: String?
    val capturedUtcOffset: String?
    val sourceType: String?
    val capturedMillis: String?
    val deviceModel: String?
}

data class ValidatedPhotoUploadMetadata(
    val uploadBatchId: UUID,
    val capturedDate: LocalDate?,
    val capturedTime: LocalTime?,
    val originalFileHash: String?,
    val capturedUtcOffset: String?,
    val sourceType: PhotoSourceType?,
    val capturedMillis: Int?,
    val deviceModel: String?
)

object PhotoUploadMetadataValidator {
    private val MILLIS = Regex("[0-9]{3}")
    private const val MAX_DEVICE_MODEL_LENGTH = 64

    fun validate(input: PhotoUploadMetadataInput): ValidatedPhotoUploadMetadata =
        ValidatedPhotoUploadMetadata(
            uploadBatchId = input.uploadBatchId,
            capturedDate = input.capturedDate,
            capturedTime = input.capturedTime,
            originalFileHash = input.originalFileHash,
            capturedUtcOffset = checkedUtcOffset(input.capturedUtcOffset),
            sourceType = checkedSourceType(input.sourceType),
            capturedMillis = checkedMillis(input.capturedMillis),
            deviceModel = checkedDeviceModel(input.deviceModel)
        )

    private fun checkedMillis(capturedMillis: String?): Int? {
        val text = capturedMillis?.takeIf { it.isNotEmpty() } ?: return null
        if (!MILLIS.matches(text)) throw BusinessException(ErrorCode.INVALID_INPUT)
        return text.toInt()
    }

    private fun checkedDeviceModel(deviceModel: String?): String? {
        val model = deviceModel?.trim { it.isWhitespace() || it.isISOControl() }?.takeIf { it.isNotEmpty() }
            ?: return null
        if (model.length > MAX_DEVICE_MODEL_LENGTH || model.any { it.isISOControl() }) return null
        return model
    }

    private fun checkedUtcOffset(capturedUtcOffset: String?): String? {
        val offset = capturedUtcOffset?.takeIf { it.isNotEmpty() } ?: return null
        if (!UtcOffset.isValid(offset)) throw BusinessException(ErrorCode.INVALID_INPUT)
        return offset
    }

    private fun checkedSourceType(sourceType: String?): PhotoSourceType? =
        when (sourceType?.takeIf { it.isNotEmpty() }) {
            null, "UNKNOWN" -> null
            "CAMERA" -> PhotoSourceType.CAMERA
            "SCREENSHOT" -> PhotoSourceType.SCREENSHOT
            "SAVED_IMAGE" -> PhotoSourceType.SAVED
            else -> throw BusinessException(ErrorCode.INVALID_INPUT)
        }
}

data class PhotoPresignRequest(
    override val uploadBatchId: UUID,
    val contentType: String,
    val contentLength: Long,
    val fileHash: String? = null,
    override val capturedDate: LocalDate? = null,
    override val capturedTime: LocalTime? = null,
    override val originalFileHash: String? = null,
    override val capturedUtcOffset: String? = null,
    override val sourceType: String? = null,
    override val capturedMillis: String? = null,
    override val deviceModel: String? = null
) : PhotoUploadMetadataInput

data class PhotoPresignResponse(
    val status: PhotoUploadSessionStatus,
    val uploadId: UUID? = null,
    val presignedUrl: String? = null,
    val headers: Map<String, String>? = null,
    val expiresAt: Instant? = null,
    val photoId: Long? = null,
    val result: PhotoUploadKind? = null
)

data class PhotoCompleteRequest(
    val uploadId: UUID
)

data class PhotoUploadStatusResponse(
    val uploadId: UUID,
    val status: PhotoUploadSessionStatus,
    val photoId: Long? = null,
    val result: PhotoUploadKind? = null,
    val errorCode: String? = null
)

data class PhotoUploadStatusListResponse(
    val uploads: List<PhotoUploadStatusResponse>
)

data class PhotoPresignBatchRequest(
    val uploadBatchId: UUID,
    val photos: List<PhotoPresignBatchItemRequest>
)

data class PhotoPresignBatchItemRequest(
    val clientKey: String,
    val contentType: String,
    val contentLength: Long,
    val fileHash: String? = null,
    val capturedDate: LocalDate? = null,
    val capturedTime: LocalTime? = null,
    val originalFileHash: String? = null,
    val capturedUtcOffset: String? = null,
    val sourceType: String? = null,
    val capturedMillis: String? = null,
    val deviceModel: String? = null
) {
    fun toMetadataInput(uploadBatchId: UUID): PhotoUploadMetadataInput =
        PhotoPresignRequest(
            uploadBatchId = uploadBatchId,
            contentType = contentType,
            contentLength = contentLength,
            fileHash = fileHash,
            capturedDate = capturedDate,
            capturedTime = capturedTime,
            originalFileHash = originalFileHash,
            capturedUtcOffset = capturedUtcOffset,
            sourceType = sourceType,
            capturedMillis = capturedMillis,
            deviceModel = deviceModel
        )
}

data class PhotoPresignBatchItemResponse(
    val clientKey: String,
    val status: PhotoUploadSessionStatus,
    val uploadId: UUID? = null,
    val presignedUrl: String? = null,
    val headers: Map<String, String>? = null,
    val expiresAt: Instant? = null,
    val photoId: Long? = null,
    val result: PhotoUploadKind? = null,
    val errorCode: String? = null
)

data class PhotoPresignBatchResponse(
    val results: List<PhotoPresignBatchItemResponse>
)

data class PhotoCompleteBatchRequest(
    val uploadIds: List<UUID>
)
