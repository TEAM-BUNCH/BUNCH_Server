package com.bunch.photo.api

import com.bunch.global.common.ApiResponse
import com.bunch.photo.api.dto.PhotoCompleteBatchRequest
import com.bunch.photo.api.dto.PhotoCompleteRequest
import com.bunch.photo.api.dto.PhotoDateChangeRequest
import com.bunch.photo.api.dto.PhotoDeleteRequest
import com.bunch.photo.api.dto.PhotoPresignBatchRequest
import com.bunch.photo.api.dto.PhotoPresignBatchResponse
import com.bunch.photo.api.dto.PhotoPresignRequest
import com.bunch.photo.api.dto.PhotoPresignResponse
import com.bunch.photo.api.dto.PhotoUploadMetadataInput
import com.bunch.photo.api.dto.PhotoUploadMetadataValidator
import com.bunch.photo.api.dto.PhotoUploadRequest
import com.bunch.photo.api.dto.PhotoUploadResponse
import com.bunch.photo.api.dto.PhotoUploadStatusListResponse
import com.bunch.photo.api.dto.PhotoUploadStatusResponse
import com.bunch.photo.application.PhotoService
import com.bunch.photo.application.PhotoUploadCommand
import org.springframework.http.MediaType
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.ModelAttribute
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RequestPart
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile
import java.util.UUID

@RestController
@RequestMapping("/api/v1/bunches/{bunchId}/photos")
class PhotoController(
    private val photoService: PhotoService
) {
    @PostMapping(consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun upload(
        @AuthenticationPrincipal userId: String,
        @PathVariable bunchId: Long,
        @RequestPart photo: MultipartFile,
        @ModelAttribute request: PhotoUploadRequest
    ): ApiResponse<PhotoUploadResponse> {
        val command = toCommand(request, bunchId, userId.toLong())
        val result = photoService.upload(command, photo)
        return ApiResponse.ok(PhotoUploadResponse(result.photoId, result.kind))
    }

    @PostMapping("/presign")
    fun presign(
        @AuthenticationPrincipal userId: String,
        @PathVariable bunchId: Long,
        @RequestBody request: PhotoPresignRequest
    ): ApiResponse<PhotoPresignResponse> {
        val command = toCommand(request, bunchId, userId.toLong())
        return ApiResponse.ok(
            photoService.presignUpload(
                command = command,
                contentType = request.contentType,
                contentLength = request.contentLength,
                fileHash = request.fileHash
            )
        )
    }

    @PostMapping("/presign/batch")
    fun presignBatch(
        @AuthenticationPrincipal userId: String,
        @PathVariable bunchId: Long,
        @RequestBody request: PhotoPresignBatchRequest
    ): ApiResponse<PhotoPresignBatchResponse> =
        ApiResponse.ok(photoService.presignUploadBatch(userId.toLong(), bunchId, request))

    @PostMapping("/complete")
    fun complete(
        @AuthenticationPrincipal userId: String,
        @PathVariable bunchId: Long,
        @RequestBody request: PhotoCompleteRequest
    ): ApiResponse<PhotoUploadStatusResponse> =
        ApiResponse.ok(photoService.completeUpload(userId.toLong(), bunchId, request.uploadId))

    @PostMapping("/complete/batch")
    fun completeBatch(
        @AuthenticationPrincipal userId: String,
        @PathVariable bunchId: Long,
        @RequestBody request: PhotoCompleteBatchRequest
    ): ApiResponse<PhotoUploadStatusListResponse> =
        ApiResponse.ok(photoService.completeUploadBatch(userId.toLong(), bunchId, request.uploadIds))

    @GetMapping("/uploads/{uploadId}")
    fun uploadStatus(
        @AuthenticationPrincipal userId: String,
        @PathVariable bunchId: Long,
        @PathVariable uploadId: UUID
    ): ApiResponse<PhotoUploadStatusResponse> =
        ApiResponse.ok(photoService.getUploadStatus(userId.toLong(), bunchId, uploadId))

    @GetMapping("/uploads")
    fun uploadStatuses(
        @AuthenticationPrincipal userId: String,
        @PathVariable bunchId: Long,
        @RequestParam ids: List<UUID>
    ): ApiResponse<PhotoUploadStatusListResponse> =
        ApiResponse.ok(photoService.getUploadStatuses(userId.toLong(), bunchId, ids))

    private fun toCommand(
        request: PhotoUploadMetadataInput,
        bunchId: Long,
        memberId: Long
    ): PhotoUploadCommand {
        val metadata = PhotoUploadMetadataValidator.validate(request)
        return PhotoUploadCommand(
            bunchId = bunchId,
            memberId = memberId,
            uploadBatchId = metadata.uploadBatchId,
            capturedDate = metadata.capturedDate,
            capturedTime = metadata.capturedTime,
            originalFileHash = metadata.originalFileHash,
            capturedUtcOffset = metadata.capturedUtcOffset,
            sourceType = metadata.sourceType,
            capturedMillis = metadata.capturedMillis,
            deviceModel = metadata.deviceModel
        )
    }

    @GetMapping
    fun list(
        @AuthenticationPrincipal userId: String,
        @PathVariable bunchId: Long,
        @RequestParam(required = false) memberId: Long?,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(defaultValue = "${PhotoService.DEFAULT_SIZE}") size: Int
    ) = ApiResponse.ok(photoService.list(userId.toLong(), bunchId, memberId, cursor, size))

    @GetMapping("/undated")
    fun listUndated(
        @AuthenticationPrincipal userId: String,
        @PathVariable bunchId: Long,
        @RequestParam(required = false) memberId: Long?,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(defaultValue = "${PhotoService.DEFAULT_SIZE}") size: Int
    ) = ApiResponse.ok(photoService.listUndated(userId.toLong(), bunchId, memberId, cursor, size))

    @GetMapping("/{photoId}")
    fun detail(
        @AuthenticationPrincipal userId: String,
        @PathVariable bunchId: Long,
        @PathVariable photoId: Long
    ) = ApiResponse.ok(photoService.getDetail(userId.toLong(), bunchId, photoId))

    @PostMapping("/date")
    fun changeDate(
        @AuthenticationPrincipal userId: String,
        @PathVariable bunchId: Long,
        @RequestBody request: PhotoDateChangeRequest
    ) = ApiResponse.ok(photoService.changeDate(userId.toLong(), bunchId, request))

    @PostMapping("/delete")
    fun delete(
        @AuthenticationPrincipal userId: String,
        @PathVariable bunchId: Long,
        @RequestBody request: PhotoDeleteRequest
    ) = ApiResponse.ok(photoService.deletePhotos(userId.toLong(), bunchId, request.photoIds))
}
