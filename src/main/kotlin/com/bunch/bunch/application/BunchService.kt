package com.bunch.bunch.application

import com.bunch.global.image.ImageUrls
import com.bunch.bunch.domain.*
import com.bunch.bunch.api.dto.*
import com.bunch.global.common.ProfileText
import com.bunch.global.common.Sha256
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.image.ProfileImageStorage
import com.bunch.global.profanity.NameAvailabilityStatus
import com.bunch.global.profanity.ProfanityFilter
import com.bunch.image.application.ImageAssetService
import com.bunch.member.domain.MemberRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.multipart.MultipartFile
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

@Service
class BunchService(
    private val imageUrls: ImageUrls,
    private val bunches: BunchRepository,
    private val memberships: BunchMembershipRepository,
    private val members: MemberRepository,
    private val images: ProfileImageStorage,
    private val imageAssets: ImageAssetService,
    private val profanity: ProfanityFilter,
    transactionManager: PlatformTransactionManager
) {
    private val transactions = TransactionTemplate(transactionManager)

    @Transactional(readOnly = true)
    fun nameAvailability(userId: Long, name: String, excludeBunchId: Long? = null): NameAvailability {
        completed(userId)
        val normalized = ProfileText.name(name)
        if (excludeBunchId != null) {
            requireOwner(userId, excludeBunchId)
        }
        val status = when {
            profanity.contains(normalized) -> NameAvailabilityStatus.PROHIBITED_WORD
            excludeBunchId == null && bunches.existsByName(normalized) -> NameAvailabilityStatus.DUPLICATE
            excludeBunchId != null && bunches.existsByNameAndIdNot(normalized, excludeBunchId) ->
                NameAvailabilityStatus.DUPLICATE
            else -> NameAvailabilityStatus.AVAILABLE
        }
        return NameAvailability(normalized, status == NameAvailabilityStatus.AVAILABLE, status)
    }

    @Transactional(readOnly = true)
    fun validateIntroduction(userId: Long, introduction: String) {
        completed(userId)
        profanity.requireClean(mapOf("introduction" to ProfileText.introduction(introduction)))
    }

    @Transactional
    fun create(userId: Long, key: UUID, request: CreateBunchRequest): BunchResponse {
        val member = members
            .findLockedById(userId)
            ?.requireCompleted()
            ?: fail(ErrorCode.USER_NOT_FOUND)

        val name = ProfileText.name(request.name)
        val introduction = ProfileText.introduction(request.introduction)
        val fields = mapOf("name" to name, "introduction" to introduction)
        val fingerprint = Sha256.lengthPrefixed(name, introduction, request.visibility.name, request.characterType.name)
        val now = Instant.now()

        bunches.findByCreatedByAndCreationRequestKey(userId, key)?.let { previous ->
            if (previous.creationFingerprint != fingerprint) fail(ErrorCode.IDEMPOTENCY_CONFLICT)
            val membership = memberships.findByMemberIdAndBunchIdAndStatus(userId, previous.id)
                ?: fail(ErrorCode.FORBIDDEN)
            membership.lastUsedAt = now
            return BunchResponse.from(previous, imageUrls.profile(previous.imageKey))
        }

        if (memberships.countByMemberIdAndStatus(userId) >= 10) fail(ErrorCode.MEMBERSHIP_LIMIT_EXCEEDED)
        profanity.requireClean(fields)
        if (
            bunches.insertIfNameAvailable(
                userId,
                key,
                fingerprint,
                name,
                introduction,
                request.visibility.name,
                request.characterType.name,
                now
            ) == 0
        )
            fail(ErrorCode.BUNCH_NAME_TAKEN)

        val bunch = bunches.findByCreatedByAndCreationRequestKey(userId, key)!!
        memberships.save(
            BunchMembership(
                bunch = bunch,
                member = member,
                role = MembershipRole.OWNER,
                joinedAt = now
            )
        )

        bunch.membershipVersion++
        return BunchResponse.from(bunch, imageUrls.profile(bunch.imageKey))
    }

    @Transactional(readOnly = true)
    fun defaultBunchId(userId: Long): Long? =
        memberships.findFirstByMemberIdAndStatusOrderByLastUsedAtDescIdDesc(userId)?.bunch?.id

    @Transactional(readOnly = true)
    fun defaultBunch(userId: Long): BunchResponse? =
        memberships.findFirstByMemberIdAndStatusOrderByLastUsedAtDescIdDesc(userId)
            ?.let { BunchResponse.from(it.bunch, imageUrls.profile(it.bunch.imageKey)) }

    @Transactional
    fun updateLastUsed(userId: Long, bunchId: Long) {
        lockOwnerOrMember(userId, bunchId, ownerOnly = false)
        val membership = memberships.findByMemberIdAndBunchIdAndStatus(userId, bunchId) ?: fail(ErrorCode.FORBIDDEN)
        val latest = memberships.findFirstByMemberIdAndStatusOrderByLastUsedAtDescIdDesc(userId)?.lastUsedAt
        val now = Instant.now().truncatedTo(ChronoUnit.MICROS)
        membership.lastUsedAt = if (latest == null || now > latest) now else latest.plusNanos(1_000)
    }

    // Preflight avoids uploading for unauthorized callers. The second check protects against
    // membership changes while the external upload is in flight, without holding database locks.
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun updateProfileImage(userId: Long, bunchId: Long, photo: MultipartFile): BunchResponse {
        transactions.execute { lockOwnerOrMember(userId, bunchId, ownerOnly = true) }
        val uploaded = images.upload(photo)
        val result = try {
            transactions.execute {
                val current = lockOwnerOrMember(userId, bunchId, ownerOnly = true)
                val previousAssetId = current.profileImageAsset?.id
                current.profileImageAsset = imageAssets.store(uploaded)
                current.profileVersion++
                imageAssets.releaseAfterCommit(previousAssetId)
                bunches.flush()
                BunchResponse.from(current, imageUrls.profile(current.imageKey))
            }!!
        } catch (ex: Exception) {
            images.delete(uploaded.objectKey)
            throw ex
        }
        return result
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun resetProfileImage(userId: Long, bunchId: Long): BunchResponse {
        val result = transactions.execute {
            val current = lockOwnerOrMember(userId, bunchId, ownerOnly = true)
            val previousAssetId = current.profileImageAsset?.id
            if (previousAssetId != null) current.profileVersion++
            current.profileImageAsset = null
            imageAssets.releaseAfterCommit(previousAssetId)
            bunches.flush()
            BunchResponse.from(current, imageUrls.profile(current.imageKey))
        }!!
        return result
    }

    private fun completed(userId: Long) = members
        .findById(userId)
        .orElseThrow { BusinessException(ErrorCode.USER_NOT_FOUND) }
        .requireCompleted()

    private fun lockOwnerOrMember(userId: Long, bunchId: Long, ownerOnly: Boolean): Bunch {
        members.findLockedById(userId)?.requireCompleted() ?: fail(ErrorCode.USER_NOT_FOUND)
        val bunch = bunches.findLocked(bunchId) ?: fail(ErrorCode.RESOURCE_NOT_FOUND)
        val membership = memberships.findByMemberIdAndBunchIdAndStatus(userId, bunchId) ?: fail(ErrorCode.FORBIDDEN)
        if (ownerOnly && membership.role != MembershipRole.OWNER) fail(ErrorCode.FORBIDDEN)
        return bunch
    }

    private fun requireOwner(userId: Long, bunchId: Long) {
        memberships.findByMemberIdAndBunchIdAndStatus(userId, bunchId)?.let {
            if (it.role == MembershipRole.OWNER) return
        }
        if (!bunches.existsById(bunchId)) fail(ErrorCode.RESOURCE_NOT_FOUND)
        fail(ErrorCode.FORBIDDEN)
    }

    private fun fail(code: ErrorCode): Nothing = throw BusinessException(code)
}
