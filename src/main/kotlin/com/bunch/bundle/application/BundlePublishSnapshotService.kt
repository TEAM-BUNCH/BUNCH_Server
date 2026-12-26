package com.bunch.bundle.application

import com.bunch.bunch.domain.Visibility
import com.bunch.bundle.api.dto.BundleLocationInput
import com.bunch.bundle.domain.Bundle
import com.bunch.bundle.domain.BundleCommentRepository
import com.bunch.bundle.domain.BundleParticipantRepository
import com.bunch.bundle.domain.BundlePhoto
import com.bunch.bundle.domain.BundlePhotoPick
import com.bunch.bundle.domain.BundlePhotoPickRepository
import com.bunch.bundle.domain.BundlePhotoRepository
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.image.application.ImageAssetService
import com.bunch.photo.domain.Photo
import org.springframework.stereotype.Service
import java.time.Clock

/** Captures and restores publication content under the caller's bunch and bundle locks. */
@Service
class BundlePublishSnapshotService(
    private val participants: BundleParticipantRepository,
    private val comments: BundleCommentRepository,
    private val photos: BundlePhotoRepository,
    private val picks: BundlePhotoPickRepository,
    private val locations: BundleLocationService,
    private val photoOrder: BundlePhotoOrderService,
    private val images: ImageAssetService,
    private val clock: Clock
) {
    fun capture(
        bundle: Bundle,
        visibility: Visibility,
        originalIdsByPhoto: Map<BundlePhoto, Long>
    ): BundlePublishSnapshot {
        val commentsByMember = comments.findAllByBundleIdOrderByIdAsc(bundle.id).associateBy { it.memberId }
        val pickedByPhoto = picks.findStatesByBundleId(bundle.id).filter { it.picked }.groupBy { it.bundlePhotoId }
        return BundlePublishSnapshot(
            title = bundle.title,
            titleCrdt = bundle.titleCrdt?.copyOf(),
            date = bundle.date,
            visibility = visibility,
            participants = participants.findAllByBundleIdOrderByJoinedAtAscIdAsc(bundle.id).map {
                BundlePublishSnapshot.Participant(it.id, it.memberId, commentsByMember.getValue(it.memberId).content)
            },
            photos = originalIdsByPhoto.map { (photo, originalId) ->
                BundlePublishSnapshot.Photo(
                    bundlePhotoId = photo.id,
                    originalPhotoId = originalId,
                    addedBy = photo.addedBy,
                    addedAt = photo.addedAt,
                    pickedMemberIds = pickedByPhoto[photo.id].orEmpty().map { pick -> pick.memberId }.toSet()
                )
            },
            locations = locations.listForBundles(listOf(bundle.id)).getValue(bundle.id).map {
                BundleLocationInput(it.provider, it.externalId, it.name, it.address, it.position)
            }
        )
    }

    fun apply(bundle: Bundle, snapshot: BundlePublishSnapshot, originalPhotos: List<Photo>) {
        restoreParticipantsAndComments(bundle, snapshot)
        restorePhotos(bundle, snapshot, originalPhotos)
        locations.replaceLocked(bundle, snapshot.locations)
        if (bundle.title != snapshot.title || !bundle.titleCrdt.contentEquals(snapshot.titleCrdt)) {
            bundle.title = snapshot.title
            bundle.titleCrdt = snapshot.titleCrdt?.copyOf()
            bundle.titleVersion++
        }
        if (bundle.date != snapshot.date) {
            bundle.date = snapshot.date
            bundle.dateVersion++
        }
        if (bundle.visibility != snapshot.visibility) {
            bundle.visibility = snapshot.visibility
            bundle.visibilityVersion++
        }
    }

    private fun restoreParticipantsAndComments(bundle: Bundle, snapshot: BundlePublishSnapshot) {
        val current = participants.findAllByBundleIdOrderByJoinedAtAscIdAsc(bundle.id)
        val currentByMember = current.associateBy { it.memberId }
        val commentsByMember = comments.findAllByBundleIdOrderByIdAsc(bundle.id).associateBy { it.memberId }
        // A new participation by the same member does not authorize restoring their earlier contribution.
        if (snapshot.participants.any {
                currentByMember[it.memberId]?.id != it.participantId || it.memberId !in commentsByMember
            }) {
            throw BusinessException(ErrorCode.BUNDLE_STATE_CONFLICT)
        }
        val capturedMembers = snapshot.participants.map { it.memberId }.toSet()
        val lateParticipants = current.filter { it.memberId !in capturedMembers }
        if (lateParticipants.isNotEmpty()) {
            comments.deleteAll(lateParticipants.mapNotNull { commentsByMember[it.memberId] })
            participants.deleteAll(lateParticipants)
            participants.flush()
        }
        snapshot.participants.forEach { saved ->
            val comment = commentsByMember.getValue(saved.memberId)
            if (comment.content != saved.comment) {
                comment.content = saved.comment
                comment.version++
                comment.updatedAt = maxOf(comment.updatedAt, clock.instant())
            }
        }
    }

    private fun restorePhotos(
        bundle: Bundle,
        snapshot: BundlePublishSnapshot,
        originalPhotos: List<Photo>
    ) {
        val originals = originalPhotos.associateBy { it.id }
        val current = photos.findAllByBundleIdOrderByPositionAscIdAsc(bundle.id)
        val capturedById = snapshot.photos.associateBy { it.bundlePhotoId }
        val retained = current.filter { capturedById[it.id]?.originalPhotoId == it.photoId && it.photoId != null }
            .associateBy { it.id }
        val removed = current.filter { it.id !in retained }
        if (removed.isNotEmpty()) {
            photoOrder.beforeRemoveLocked(bundle, removed)
            photos.deleteAll(removed)
            photos.flush()
            removed.map { it.imageAsset.id }.distinct().forEach(images::releaseAfterCommit)
        }

        val currentPicks = picks.findAllByBundleId(bundle.id).groupBy { it.bundlePhotoId }
        snapshot.photos.forEachIndexed { position, saved ->
            val row = retained[saved.bundlePhotoId] ?: photos.save(
                BundlePhoto(
                    bundleId = bundle.id,
                    photoId = saved.originalPhotoId,
                    imageAsset = originals.getValue(saved.originalPhotoId).imageAsset,
                    position = position,
                    addedBy = saved.addedBy,
                    addedAt = saved.addedAt
                )
            )
            row.position = position
            restorePicks(bundle, row, currentPicks[row.id].orEmpty(), saved.pickedMemberIds)
        }
    }

    private fun restorePicks(
        bundle: Bundle,
        photo: BundlePhoto,
        current: List<BundlePhotoPick>,
        pickedMembers: Set<Long>
    ) {
        val publicationRevision = bundle.revision + 1
        current.forEach { pick ->
            val picked = pick.memberId in pickedMembers
            if (pick.picked != picked) {
                pick.picked = picked
                pick.version = publicationRevision
            }
        }
        val newPicks = pickedMembers - current.map { it.memberId }.toSet()
        picks.saveAll(newPicks.map { memberId ->
            BundlePhotoPick(
                bundleId = bundle.id,
                bundlePhotoId = photo.id,
                memberId = memberId,
                picked = true,
                version = publicationRevision
            )
        })
    }
}
