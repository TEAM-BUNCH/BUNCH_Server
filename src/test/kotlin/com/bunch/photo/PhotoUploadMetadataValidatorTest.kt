package com.bunch.photo

import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.photo.api.dto.PhotoPresignRequest
import com.bunch.photo.api.dto.PhotoUploadMetadataValidator
import com.bunch.photo.domain.PhotoSourceType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

class PhotoUploadMetadataValidatorTest {
    private val request = PhotoPresignRequest(UUID.randomUUID(), "image/jpeg", 1024)

    @Test
    fun `presign maps saved images and trims device names`() {
        val metadata = PhotoUploadMetadataValidator.validate(
            request.copy(sourceType = "SAVED_IMAGE", deviceModel = "  iPhone15,2  ")
        )

        assertEquals(PhotoSourceType.SAVED, metadata.sourceType)
        assertEquals("iPhone15,2", metadata.deviceModel)
    }

    @Test
    fun `unknown source empty fields and unusable device names are omitted`() {
        val metadata = PhotoUploadMetadataValidator.validate(
            request.copy(sourceType = "UNKNOWN", capturedUtcOffset = "", capturedMillis = "", deviceModel = "x".repeat(65))
        )

        assertNull(metadata.sourceType)
        assertNull(metadata.capturedUtcOffset)
        assertNull(metadata.capturedMillis)
        assertNull(metadata.deviceModel)
    }

    @Test
    fun `presign rejects malformed milliseconds offsets and source types`() {
        for (invalid in listOf(
            request.copy(capturedMillis = "12"),
            request.copy(capturedMillis = "00x"),
            request.copy(capturedUtcOffset = "+15:00"),
            request.copy(sourceType = "camera")
        )) {
            val error = assertThrows(BusinessException::class.java) { PhotoUploadMetadataValidator.validate(invalid) }
            assertEquals(ErrorCode.INVALID_INPUT, error.errorCode)
        }
    }
}
