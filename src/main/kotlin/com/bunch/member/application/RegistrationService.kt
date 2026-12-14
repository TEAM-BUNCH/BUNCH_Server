package com.bunch.member.application

import com.bunch.global.image.ImageUrls
import com.bunch.global.common.ProfileText
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.image.ProfileImageStorage
import com.bunch.global.image.StoredImage
import com.bunch.global.profanity.NameAvailabilityStatus
import com.bunch.global.profanity.ProfanityFilter
import com.bunch.image.application.ImageAssetService
import com.bunch.member.domain.*
import com.bunch.member.api.dto.*
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.multipart.MultipartFile
import java.security.MessageDigest
import java.sql.SQLException
import java.time.Instant

@Service
class RegistrationService(
    private val imageUrls: ImageUrls,
    private val members: MemberRepository,
    private val consents: MemberConsentRepository,
    private val terms: TermsService,
    private val images: ProfileImageStorage,
    private val imageAssets: ImageAssetService,
    private val profanity: ProfanityFilter,
    transactionManager: PlatformTransactionManager
) {
    private val transaction = TransactionTemplate(transactionManager)

    fun nicknameAvailable(memberId: Long, nickname: String): NameAvailability {
        members
            .findById(memberId)
            .orElseThrow { BusinessException(ErrorCode.USER_NOT_FOUND) }
            .requireActive()
        val name = ProfileText.name(nickname)
        val status = when {
            profanity.contains(name) -> NameAvailabilityStatus.PROHIBITED_WORD
            members.existsByNickname(name) -> NameAvailabilityStatus.DUPLICATE
            else -> NameAvailabilityStatus.AVAILABLE
        }
        return NameAvailability(name, status == NameAvailabilityStatus.AVAILABLE, status)
    }

    fun complete(memberId: Long, request: RegistrationRequest, photo: MultipartFile?): RegistrationResponse {
        val nickname = ProfileText.name(request.nickname)
        if (request.birthYear != null && !BirthYearRule.isValid(request.birthYear))
            invalid()
        if (
            request.demographicsConsentVersion == null &&
                (request.birthYear != null || request.gender != null)
        )
            invalid()
        val photoHash = photo?.takeIf { !it.isEmpty }?.let {
            if (it.size <= 5L * 1024 * 1024) digest(it.bytes) else "oversize:${it.size}"
        }
        val fingerprint = digest(
            "$nickname|${request.birthYear}|${request.gender}|${request.demographicsConsentVersion}|$photoHash".toByteArray()
        )
        var uploaded: StoredImage? = null
        var attached = false
        // Check the same policy before external I/O and again while attaching the object.
        val replay = transaction.execute {
            val member = members.findLockedById(memberId)?.requireActive()
                ?: throw BusinessException(ErrorCode.USER_NOT_FOUND)
            if (member.signupStatus == SignupStatus.COMPLETED) {
                if (member.registrationFingerprint != fingerprint) throw BusinessException(ErrorCode.REGISTRATION_CONFLICT)
                response(member)
            } else {
                if (!terms.accepted(memberId)) throw BusinessException(ErrorCode.SIGNUP_INCOMPLETE)
                if (request.demographicsConsentVersion != null &&
                    request.demographicsConsentVersion != terms.version(TermType.DEMOGRAPHICS)) {
                    throw BusinessException(ErrorCode.TERMS_VERSION_MISMATCH)
                }
                profanity.requireClean(mapOf("nickname" to nickname))
                if (members.existsByNickname(nickname)) throw BusinessException(ErrorCode.NICKNAME_TAKEN)
                null
            }
        }
        if (replay != null) return replay

        try {
            uploaded = photo?.takeIf { !it.isEmpty }?.let {
                try {
                    images.upload(it)
                } catch (_: BusinessException) {
                    null
                }
            }
            val result = transaction.execute {
                val member = members
                    .findLockedById(memberId)
                    ?.requireActive()
                    ?: throw BusinessException(ErrorCode.USER_NOT_FOUND)

                if (member.signupStatus == SignupStatus.COMPLETED) {
                    if (member.registrationFingerprint != fingerprint)
                        throw BusinessException(ErrorCode.REGISTRATION_CONFLICT)
                    return@execute response(member)
                }

                if (!terms.accepted(memberId))
                    throw BusinessException(ErrorCode.SIGNUP_INCOMPLETE)
                if (
                    request.demographicsConsentVersion != null &&
                        request.demographicsConsentVersion != terms.version(TermType.DEMOGRAPHICS)
                ) {
                    throw BusinessException(ErrorCode.TERMS_VERSION_MISMATCH)
                }

                profanity.requireClean(mapOf("nickname" to nickname))
                if (members.existsByNickname(nickname))
                    throw BusinessException(ErrorCode.NICKNAME_TAKEN)
                member.nickname = nickname
                member.birthYear = request.birthYear
                member.gender = request.gender
                val previousAssetId = member.profileImageAsset?.id
                member.profileImageAsset = uploaded?.let(imageAssets::store)
                imageAssets.releaseAfterCommit(previousAssetId)
                member.signupStatus = SignupStatus.COMPLETED
                member.completedAt = Instant.now()
                member.registrationFingerprint = fingerprint
                attached = uploaded != null

                if (
                    request.demographicsConsentVersion != null &&
                        consents.findAllByMemberId(memberId).none {
                            it.type == TermType.DEMOGRAPHICS && it.version == request.demographicsConsentVersion
                        }
                ) {
                    consents.save(
                        MemberConsent(
                            memberId = memberId,
                            type = TermType.DEMOGRAPHICS,
                            version = request.demographicsConsentVersion,
                            agreed = true
                        )
                    )
                }

                members.saveAndFlush(member)
                response(member)
            }!!
            if (!attached) images.delete(uploaded?.objectKey)
            return result
        } catch (e: RuntimeException) {
            images.delete(uploaded?.objectKey)
            if (
                e is DataIntegrityViolationException &&
                    (e.mostSpecificCause as? SQLException)?.sqlState == "23505"
            ) {
                throw BusinessException(ErrorCode.NICKNAME_TAKEN)
            }
            throw e
        }
    }

    private fun response(member: Member) = RegistrationResponse(
        member.id,
        member.signupStatus,
        member.nickname!!,
        imageUrls.profile(member.imageKey)
    )

    private fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private fun invalid(): Nothing = throw BusinessException(ErrorCode.INVALID_INPUT)
}
