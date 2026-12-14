package com.bunch.photo.application

import com.bunch.bunch.domain.BunchMembershipRepository
import com.bunch.bunch.domain.BunchRepository
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.image.ImageUrls
import com.bunch.member.domain.MemberRepository
import com.bunch.photo.api.dto.PhotoDetailResponse
import com.bunch.photo.api.dto.PhotoDetailUploader
import com.bunch.photo.api.dto.PhotoListItem
import com.bunch.photo.api.dto.PhotoListResponse
import com.bunch.photo.api.dto.PhotoUndatedItem
import com.bunch.photo.api.dto.PhotoUndatedResponse
import com.bunch.photo.domain.Photo
import com.bunch.photo.domain.PhotoListCursor
import com.bunch.photo.domain.PhotoRepository
import com.bunch.photo.domain.PhotoUndatedCursor
import org.springframework.data.domain.Limit
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/** Read-only photo box queries: dated/undated paging, photo details, and ready-photo selection. */
@Service
class PhotoQueryService(
    private val imageUrls: ImageUrls,
    private val members: MemberRepository,
    private val memberships: BunchMembershipRepository,
    private val bunches: BunchRepository,
    private val photos: PhotoRepository
) {
    @Transactional(readOnly = true)
    fun findReadyPhotosForBunch(
        bunchId: Long,
        photoIds: Collection<Long>
    ): List<Photo> {
        val requestedIds = PhotoSelectionSupport.normalizeIds(photoIds, allowEmpty = true)
        if (requestedIds.isEmpty()) return emptyList()
        if (!bunches.existsById(bunchId)) fail(ErrorCode.RESOURCE_NOT_FOUND)

        return PhotoSelectionSupport.validateReadySelection(
            bunchId = bunchId,
            requestedIds = requestedIds,
            found = photos.findAllByIdInOrderByIdAsc(requestedIds)
        )
    }

    // Reads only. The list is not kept in step with other members' uploads; the app asks again (3.1.1).
    @Transactional(readOnly = true)
    fun list(userId: Long, bunchId: Long, uploaderId: Long?, cursor: String?, size: Int): PhotoListResponse {
        requireListQuery(userId, bunchId, uploaderId, size)
        val after = cursor?.let(PhotoListCursor::decode)

        // One extra row tells whether another page follows.
        val position = after ?: PhotoListCursor.FIRST
        val limit = Limit.of(size + 1)
        val rows = if (uploaderId == null) {
            photos.findListPage(bunchId, position, limit)
        } else {
            photos.findListPageByUploader(bunchId, uploaderId, position, limit)
        }
        val page = rows.take(size)
        val pageIds = page.map { it.id }
        val uploaderIds = uploaderIdsOf(pageIds)
        val inDraft = draftBundlePhotoIdsOf(pageIds)
        val last = page.lastOrNull()
        val nextCursor = if (rows.size > size && last != null) {
            PhotoListCursor(last.capturedDate, last.capturedTime, last.id).encode()
        } else {
            null
        }
        return PhotoListResponse(
            // Every photo of the bunch, whatever its date or state: the 1,000 photo limit counts all of them.
            totalCount = photos.countByBunchId(bunchId),
            photos = page.map {
                PhotoListItem(
                    photoId = it.id,
                    thumbnailUrl = imageUrls.thumbnail(it.imageKey),
                    capturedDate = it.capturedDate,
                    capturedTime = it.capturedTime,
                    uploaderIds = uploaderIds[it.id].orEmpty(),
                    usedInDraftBundle = it.id in inDraft,
                    width = it.width,
                    height = it.height
                )
            },
            nextCursor = nextCursor
        )
    }

    // The "photos to date" area of the photo box and of bundle creation. Same paging as the list (3.1.5, 4.1.1).
    @Transactional(readOnly = true)
    fun listUndated(userId: Long, bunchId: Long, uploaderId: Long?, cursor: String?, size: Int): PhotoUndatedResponse {
        requireListQuery(userId, bunchId, uploaderId, size)
        val after = cursor?.let(PhotoUndatedCursor::decode)

        val position = after ?: PhotoUndatedCursor.FIRST
        val limit = Limit.of(size + 1)
        val rows = if (uploaderId == null) {
            photos.findUndatedPage(bunchId, position, limit)
        } else {
            photos.findUndatedPageByUploader(bunchId, uploaderId, position, limit)
        }
        val page = rows.take(size)
        val pageIds = page.map { it.id }
        val uploaderIds = uploaderIdsOf(pageIds)
        val inDraft = draftBundlePhotoIdsOf(pageIds)
        val last = page.lastOrNull()
        val nextCursor = if (rows.size > size && last != null) PhotoUndatedCursor(last.id).encode() else null
        // The "N" of the area follows the member filter (3.1.2) and not the page.
        val totalCount = if (uploaderId == null) {
            photos.countUndated(bunchId)
        } else {
            photos.countUndatedByUploader(bunchId, uploaderId)
        }
        return PhotoUndatedResponse(
            totalCount = totalCount,
            photos = page.map {
                PhotoUndatedItem(
                    photoId = it.id,
                    thumbnailUrl = imageUrls.thumbnail(it.imageKey),
                    uploaderIds = uploaderIds[it.id].orEmpty(),
                    usedInDraftBundle = it.id in inDraft,
                    width = it.width,
                    height = it.height
                )
            },
            nextCursor = nextCursor
        )
    }

    // A photo that is gone, of another bunch or not ready is not found (3.1.3 and 3.5.1 exceptions).
    @Transactional(readOnly = true)
    fun getDetail(userId: Long, bunchId: Long, photoId: Long): PhotoDetailResponse {
        requireMember(userId, bunchId)
        val photo = photos.findDetail(bunchId, photoId) ?: fail(ErrorCode.RESOURCE_NOT_FOUND)
        return PhotoDetailResponse(
            photoId = photo.id,
            imageUrl = imageUrls.full(photo.imageKey),
            capturedDate = photo.capturedDate,
            uploaders = photos.findUploaderProfiles(photoId)
                .map { PhotoDetailUploader(it.memberId, it.nickname, imageUrls.profile(it.imageKey)) },
            usedInDraftBundle = draftBundlePhotoIdsOf(listOf(photoId)).isNotEmpty(),
            width = photo.width,
            height = photo.height
        )
    }

    // The checks both lists start with: the caller, the page size and the member filter.
    private fun requireListQuery(userId: Long, bunchId: Long, uploaderId: Long?, size: Int) {
        requireMember(userId, bunchId)
        if (size !in 1..PhotoSelectionSupport.MAX_SIZE) fail(ErrorCode.INVALID_INPUT)
        // A filter on someone who is not a member could never be picked from the chips.
        if (uploaderId != null && !isMember(uploaderId, bunchId)) fail(ErrorCode.INVALID_INPUT)
    }

    // The uploaders of each photo in the order they uploaded, from one query for the whole page.
    private fun uploaderIdsOf(photoIds: List<Long>): Map<Long, List<Long>> =
        if (photoIds.isEmpty()) {
            emptyMap()
        } else {
            photos.findUploaderIdsByPhotoIds(photoIds).groupBy({ it.photoId }, { it.memberId })
        }

    // The photos among these that a draft bundle uses, from one query for the whole page. The app picks the delete
    // confirmation text from it (3.3.5): deleting such a photo also takes it out of the draft.
    private fun draftBundlePhotoIdsOf(photoIds: List<Long>): Set<Long> =
        if (photoIds.isEmpty()) emptySet() else photos.findDraftBundlePhotoIds(photoIds).toSet()

    private fun requireMember(userId: Long, bunchId: Long) {
        members.findById(userId).orElseThrow { BusinessException(ErrorCode.USER_NOT_FOUND) }.requireCompleted()
        if (!bunches.existsById(bunchId)) fail(ErrorCode.RESOURCE_NOT_FOUND)
        if (!isMember(userId, bunchId)) fail(ErrorCode.FORBIDDEN)
    }

    private fun isMember(memberId: Long, bunchId: Long) =
        memberships.findByMemberIdAndBunchIdAndStatus(memberId, bunchId) != null

    private fun fail(errorCode: ErrorCode): Nothing = throw BusinessException(errorCode)
}
