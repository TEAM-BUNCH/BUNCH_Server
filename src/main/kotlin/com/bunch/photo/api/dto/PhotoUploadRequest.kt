package com.bunch.photo.api.dto

import org.springframework.format.annotation.DateTimeFormat
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID

/**
 * The metadata that travels with the photo file in the multipart request.
 * The file itself stays a separate part.
 *
 * `capturedUtcOffset` (`±HH:mm`) and `sourceType` are read as text and checked when building the upload command,
 * so a wrong value is a plain 400 that does not tell the reason (3.2.2 detail 4). An empty value counts as not sent,
 * like an empty date.
 */
data class PhotoUploadRequest(
    override val uploadBatchId: UUID,
    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
    override val capturedDate: LocalDate? = null,
    @DateTimeFormat(iso = DateTimeFormat.ISO.TIME)
    override val capturedTime: LocalTime? = null,
    // The SHA-256 of the original file in lowercase hexadecimal, computed by the app before it shrinks the photo.
    override val originalFileHash: String? = null,
    override val capturedUtcOffset: String? = null,
    override val sourceType: String? = null,
    // The milliseconds of the capture time (0 to 999) and the model of the camera. The app leaves them out when the
    // device did not record them; a default such as 0 or "unknown" would be taken for a real value.
    override val capturedMillis: String? = null,
    override val deviceModel: String? = null
) : PhotoUploadMetadataInput
