package com.bunch.admin.application

import com.bunch.admin.api.dto.AdminSpotChange
import com.bunch.admin.api.dto.AdminSpotChangeType
import com.bunch.admin.api.dto.AdminSpotPerformance
import com.bunch.admin.api.dto.AdminSpotRequest
import com.bunch.admin.api.dto.AdminSpotResponse
import com.bunch.feed.domain.SpotMetricsRepository
import com.bunch.feed.domain.SpotPeriod
import com.bunch.feed.domain.SpotRepository
import com.bunch.feed.domain.SpotSaveMode
import com.bunch.feed.domain.SpotStatus
import com.bunch.feed.domain.RegisteredSpotRow
import com.bunch.feed.domain.SpotContent
import com.bunch.feed.domain.SpotDraftRow
import com.bunch.feed.domain.SpotPhoto
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.image.ImageUrls
import com.bunch.global.image.SpotImageStorage
import com.bunch.global.image.StoredImage
import com.bunch.image.domain.ImageAsset
import com.bunch.image.domain.ImageAssetRepository
import com.bunch.image.application.ImageAssetService
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.multipart.MultipartFile
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * Saves, registers and changes BUNCH SPOTs (admin specification 9.4.5~9.4.13). A photo is uploaded before the
 * transaction that keeps it, and is deleted again when nothing came to keep it.
 */
@Service
class AdminSpotService(
    private val spots: SpotRepository,
    private val metrics: SpotMetricsRepository,
    private val storage: SpotImageStorage,
    private val images: ImageAssetService,
    private val assets: ImageAssetRepository,
    private val imageUrls: ImageUrls,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager
) {
    private val transactions = TransactionTemplate(transactionManager)

    fun create(
        request: AdminSpotRequest,
        photo: MultipartFile?
    ): AdminSpotResponse {
        val content = AdminSpotInput.read(request)
        val now = now()
        if (request.mode == SpotSaveMode.REGISTER) {
            if (photo == null) AdminSpotInput.reject("photo")
            requireNotPast(content, now)
        } else if (photo == null && AdminSpotInput.isBlank(content)) {
            AdminSpotInput.reject("mode")
        }

        return keeping(photo) { uploaded ->
            val id = spots.nextId()
            val asset = uploaded?.let(images::store)
            if (request.mode == SpotSaveMode.DRAFT) {
                spots.insertDraft(id, content, asset?.id, now)
            } else {
                spots.register(id, content, uploadedPhoto(requireNotNull(asset)), now)
            }
            read(id, now)
        }
    }

    fun update(
        adminId: Long,
        spotId: Long,
        request: AdminSpotRequest,
        photo: MultipartFile?
    ): AdminSpotResponse {
        val content = AdminSpotInput.read(request)
        val now = now()
        // Nothing is uploaded for a spot that is not there.
        if (spotId <= 0 || (spots.findDraft(spotId) == null && spots.findRegistered(spotId) == null)) notFound()

        return keeping(photo) { uploaded ->
            // A draft that another request registers meanwhile is found as a registered spot.
            val draft = spots.findDraft(spotId, lock = true)
            if (draft != null) {
                saveDraft(draft, request, content, uploaded, now)
            } else {
                val spot = spots.findRegistered(spotId, lock = true) ?: notFound()
                change(adminId, spot, request, content, uploaded, now)
            }
            read(spotId, now)
        }
    }

    fun detail(spotId: Long): AdminSpotResponse =
        requireNotNull(transactions.execute { read(spotId, now()) })

    /**
     * Takes a registered spot out of the feed before its end (9.4.14). One that has ended cannot be stopped (9.4.13),
     * and a draft is not shown at all. The places that were kok-ed from it stay.
     */
    fun stop(spotId: Long) {
        if (spotId <= 0) notFound()
        transactions.executeWithoutResult {
            val now = now()
            val spot = spots.findRegistered(spotId, lock = true)
                ?: if (spots.findDraft(spotId) != null) conflict() else notFound()
            if (SpotStatus.registered(spot.active, spot.startsAt, spot.endsAt, now) == SpotStatus.ENDED) conflict()
            spots.stop(spot.id, now)
        }
    }

    // Saves a draft again, or registers it. It keeps its id.
    private fun saveDraft(
        draft: SpotDraftRow,
        request: AdminSpotRequest,
        content: SpotContent,
        uploaded: StoredImage?,
        now: Instant
    ) {
        val asset = uploaded?.let(images::store)
        val before = draft.photo?.assetId
        val kept = asset?.id ?: before?.takeUnless { request.removePhoto }
        if (request.mode == SpotSaveMode.DRAFT) {
            if (kept == null && AdminSpotInput.isBlank(content)) AdminSpotInput.reject("mode")
            spots.updateDraft(draft.id, content, kept, now)
        } else {
            if (kept == null) AdminSpotInput.reject("photo")
            requireNotPast(content, now)
            spots.register(draft.id, content, SpotPhoto(kept, null, null), now)
            spots.deleteDraft(draft.id)
        }
        if (before != kept) images.releaseAfterCommit(before)
    }

    // Edits a registered spot: it cannot go back to being a draft, and what is changed is written down.
    private fun change(
        adminId: Long,
        spot: RegisteredSpotRow,
        request: AdminSpotRequest,
        content: SpotContent,
        uploaded: StoredImage?,
        now: Instant
    ) {
        if (request.mode != SpotSaveMode.REGISTER) AdminSpotInput.reject("mode")
        // A registered spot always has a photo: it can only be replaced.
        if (request.removePhoto && uploaded == null) AdminSpotInput.reject("photo")
        if (content.startDate != spot.content.startDate) {
            val live = SpotStatus.registered(spot.active, spot.startsAt, spot.endsAt, now) == SpotStatus.LIVE
            // A spot without a period was made before periods; it is given its first one.
            if (live && spot.content.startDate != null) AdminSpotInput.reject("startDate")
            requireNotPast(content, now)
        }
        val changes = AdminSpotChanges.describe(spot.content, content, uploaded != null)
        if (changes.isEmpty()) return

        val photo = uploaded?.let { uploadedPhoto(images.store(it)) } ?: spot.photo
        spots.update(spot.id, content, photo, now)
        changes.forEach { spots.recordChange(spot.id, it, adminId, now) }
        if (uploaded != null) images.releaseAfterCommit(spot.photo.assetId)
    }

    private fun read(
        spotId: Long,
        now: Instant
    ): AdminSpotResponse {
        spots.findDraft(spotId)?.let {
            return response(it.id, SpotStatus.DRAFT, it.content, it.photo, it.createdAt, it.updatedAt)
        }
        val spot = spots.findRegistered(spotId) ?: notFound()
        val status = SpotStatus.registered(spot.active, spot.startsAt, spot.endsAt, now)
        val changes = spots.findChanges(spot.id).map {
            AdminSpotChange(it.changedAt, AdminSpotChangeType.EDIT, it.content)
        }
        val performance = AdminSpotPerformances.of(spot, status, metrics.find(spot.id), now)
        return response(
            spot.id, status, spot.content, spot.photo, spot.createdAt, spot.updatedAt, changes, performance
        )
    }

    private fun response(
        id: Long,
        status: SpotStatus,
        content: SpotContent,
        photo: SpotPhoto?,
        createdAt: Instant,
        updatedAt: Instant,
        changes: List<AdminSpotChange> = emptyList(),
        performance: AdminSpotPerformance? = null
    ) = AdminSpotResponse(
        id = id,
        status = status,
        name = content.name,
        introduction = content.introduction,
        tags = content.tags,
        locationGuide = content.locationGuide,
        externalLink = content.externalLink,
        place = content.place,
        startDate = content.startDate,
        endDate = content.endDate,
        photoUrl = photo?.objectKey?.let(imageUrls::full) ?: photo?.url,
        createdAt = createdAt,
        updatedAt = updatedAt,
        changes = changes,
        performance = performance
    )

    private fun <T : Any> keeping(
        photo: MultipartFile?,
        action: (StoredImage?) -> T
    ): T {
        val uploaded = photo?.let(storage::upload)
        try {
            return requireNotNull(transactions.execute { action(uploaded) })
        } catch (failure: Exception) {
            // A commit whose answer was lost may have kept the file after all.
            if (uploaded != null && !assets.existsByObjectKey(uploaded.objectKey)) storage.delete(uploaded.objectKey)
            throw failure
        }
    }

    private fun uploadedPhoto(asset: ImageAsset) = SpotPhoto(asset.id, asset.objectKey, null)

    // The first day cannot be before today (9.4.9).
    private fun requireNotPast(
        content: SpotContent,
        now: Instant
    ) {
        if (requireNotNull(content.startDate).isBefore(SpotPeriod.today(now))) AdminSpotInput.reject("startDate")
    }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private fun notFound(): Nothing = throw BusinessException(ErrorCode.RESOURCE_NOT_FOUND)

    private fun conflict(): Nothing = throw BusinessException(ErrorCode.SPOT_STATE_CONFLICT)
}
