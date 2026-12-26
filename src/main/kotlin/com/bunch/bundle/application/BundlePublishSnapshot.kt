package com.bunch.bundle.application

import com.bunch.bunch.domain.Visibility
import com.bunch.bundle.api.dto.BundleLocationInput
import java.time.Instant
import java.time.LocalDate

data class BundlePublishSnapshot(
    val title: String,
    val titleCrdt: ByteArray?,
    val date: LocalDate?,
    val visibility: Visibility,
    val participants: List<Participant>,
    val photos: List<Photo>,
    val locations: List<BundleLocationInput>
) {
    data class Participant(val participantId: Long, val memberId: Long, val comment: String)

    data class Photo(
        val bundlePhotoId: Long,
        val originalPhotoId: Long,
        val addedBy: Long,
        val addedAt: Instant,
        val pickedMemberIds: Set<Long>
    )
}
