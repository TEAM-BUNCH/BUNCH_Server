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
import com.bunch.feed.domain.SpotPhoto
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.image.ImageUrls
import com.bunch.global.image.SpotImageStorage
import com.bunch.global.image.StoredImage
import com.bunch.image.domain.ImageAssetRepository
import com.bunch.image.application.ImageAssetService
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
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
    private companion object {
        const val MAX_PHOTOS = 4
    }

    private val transactions = TransactionTemplate(transactionManager)

    fun create(
        request: AdminSpotRequest,
        files: List<MultipartFile>
    ): AdminSpotResponse {
        val content = AdminSpotInput.read(request)
        val now = now()
        if (request.mode == SpotSaveMode.REGISTER) {
            if (files.isEmpty()) AdminSpotInput.reject("photo")
            requireNotPast(content, now)
        } else if (files.isEmpty() && AdminSpotInput.isBlank(content)) {
            AdminSpotInput.reject("mode")
        }

        return keeping(request, files) { uploaded ->
            val id = spots.nextId()
            val photos = orderedPhotos(request, emptyList(), uploaded)
            val draft = request.mode == SpotSaveMode.DRAFT
            if (draft) {
                spots.insertDraft(id, content, photos.firstOrNull()?.assetId, now)
            } else {
                spots.register(id, content, photos.first(), now)
            }
            if (photos.size > 1) spots.replaceExtraPhotos(id, photos.drop(1), draft)
            read(id, now)
        }
    }

    fun update(
        adminId: Long,
        spotId: Long,
        request: AdminSpotRequest,
        files: List<MultipartFile>
    ): AdminSpotResponse {
        val input = AdminSpotInput.read(request)
        val now = now()
        if (spotId <= 0 || (spots.findDraft(spotId) == null && spots.findRegistered(spotId) == null)) notFound()

        return keeping(request, files) { uploaded ->
            // Reload under the parent lock: another request may have registered this draft during upload.
            val draft = spots.findDraft(spotId, lock = true)
            val spot = if (draft == null) spots.findRegistered(spotId, lock = true) ?: notFound() else null
            val previous = draft?.content ?: requireNotNull(spot).content
            val content = if (request.description == null) input.copy(description = previous.description) else input
            val before = listOfNotNull(draft?.photo ?: spot?.photo) + spots.extraPhotos(spotId)
            val photos = orderedPhotos(request, before, uploaded)
            val savingDraft = request.mode == SpotSaveMode.DRAFT
            if (spot != null) {
                if (savingDraft) AdminSpotInput.reject("mode")
                change(adminId, spot, content, before, photos, now)
            } else if (savingDraft) {
                if (photos.isEmpty() && AdminSpotInput.isBlank(content)) AdminSpotInput.reject("mode")
                spots.updateDraft(spotId, content, photos.firstOrNull()?.assetId, now)
            } else {
                requireNotPast(content, now)
                spots.register(spotId, content, photos.first(), now)
            }
            val registering = draft != null && !savingDraft
            if (before.drop(1) != photos.drop(1) || registering) {
                spots.replaceExtraPhotos(spotId, photos.drop(1), savingDraft)
            }
            if (registering) spots.deleteDraft(spotId)
            before.filterNot { it in photos }.forEach { images.releaseAfterCommit(it.assetId) }
            read(spotId, now)
        }
    }

    // The cover and extra photos must come from the same edit.
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun detail(spotId: Long): AdminSpotResponse = read(spotId, now())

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

    private fun change(
        adminId: Long,
        spot: RegisteredSpotRow,
        content: SpotContent,
        before: List<SpotPhoto>,
        photos: List<SpotPhoto>,
        now: Instant
    ) {
        if (content.startDate != spot.content.startDate) {
            val live = SpotStatus.registered(spot.active, spot.startsAt, spot.endsAt, now) == SpotStatus.LIVE
            // A spot without a period was made before periods; it is given its first one.
            if (live && spot.content.startDate != null) AdminSpotInput.reject("startDate")
            requireNotPast(content, now)
        }
        val changes = AdminSpotChanges.describe(
            spot.content, content, before.first() != photos.first(), before.drop(1) != photos.drop(1)
        )
        if (changes.isEmpty()) return
        spots.update(spot.id, content, photos.first(), now)
        changes.forEach { spots.recordChange(spot.id, it, adminId, now) }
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
    ): AdminSpotResponse {
        val photos = listOfNotNull(photo) + spots.extraPhotos(id)
        val urls = photos.map { it.objectKey?.let(imageUrls::full) ?: requireNotNull(it.url) }
        return AdminSpotResponse(
            id = id,
            status = status,
            name = content.name,
            introduction = content.introduction,
            description = content.description,
            tags = content.tags,
            locationGuide = content.locationGuide,
            externalLink = content.externalLink,
            place = content.place,
            startDate = content.startDate,
            endDate = content.endDate,
            photoUrl = urls.firstOrNull(),
            photoUrls = urls,
            photoIds = photos.map { it.reference() },
            createdAt = createdAt,
            updatedAt = updatedAt,
            changes = changes,
            performance = performance
        )
    }

    // A spot can have at most one pre-upload, external photo.
    private fun SpotPhoto.reference() = assetId?.toString() ?: "legacy"

    private fun orderedPhotos(
        request: AdminSpotRequest,
        before: List<SpotPhoto>,
        uploaded: List<StoredImage>
    ): List<SpotPhoto> {
        val order = request.photoOrder
        val fresh = uploaded.map { image ->
            val asset = images.store(image)
            SpotPhoto(asset.id, asset.objectKey, null)
        }
        val photos = when {
            order != null -> {
                val existing = before.associateBy { it.reference() }.toMutableMap()
                val files = fresh.iterator()
                order.map { id ->
                    if (id == "new") files.next() else existing.remove(id) ?: AdminSpotInput.reject("photoOrder")
                }
            }
            // A single file from the original form replaces only the cover.
            fresh.size == 1 -> fresh + before.drop(1)
            fresh.isNotEmpty() -> fresh
            request.removePhoto -> before.drop(1)
            else -> before
        }
        if (request.mode == SpotSaveMode.REGISTER && photos.isEmpty()) AdminSpotInput.reject("photo")
        return photos
    }

    private fun keeping(
        request: AdminSpotRequest,
        files: List<MultipartFile>,
        action: (List<StoredImage>) -> AdminSpotResponse
    ): AdminSpotResponse {
        if (files.size > MAX_PHOTOS) AdminSpotInput.reject("photo")
        request.photoOrder?.let { order ->
            if (request.removePhoto || order.size > MAX_PHOTOS || order.count { it == "new" } != files.size) {
                AdminSpotInput.reject("photoOrder")
            }
        }
        // Legacy removePhoto is draft-only without a replacement, even when another photo could become the cover.
        if (request.mode == SpotSaveMode.REGISTER && request.removePhoto && files.isEmpty()) {
            AdminSpotInput.reject("photo")
        }
        val uploaded = mutableListOf<StoredImage>()
        try {
            files.forEach { uploaded += storage.upload(it) }
            return requireNotNull(transactions.execute { action(uploaded) })
        } catch (failure: Exception) {
            // A commit whose answer was lost may have kept the files after all.
            uploaded.forEach {
                if (!assets.existsByObjectKey(it.objectKey)) storage.delete(it.objectKey)
            }
            throw failure
        }
    }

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
