package com.bunch.push.application

import com.bunch.push.api.dto.FcmDeviceRequest
import com.bunch.push.domain.PushAuthorizationStatus
import com.bunch.push.domain.PushProvider
import com.bunch.push.infra.PushFcmSettings
import com.bunch.push.infra.DeviceTokenCipher
import com.bunch.push.infra.PushApnsSettings
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.redis.RefreshTokenRepository
import com.bunch.member.domain.MemberRepository
import com.bunch.push.domain.PushDevice
import com.bunch.push.domain.PushDeviceRepository
import jakarta.persistence.EntityManager
import com.bunch.push.api.dto.PushDeviceRegistrationRequest
import com.bunch.push.api.dto.PushDeviceResponse
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.UUID

@Service
class PushDeviceService(
    private val members: MemberRepository,
    private val devices: PushDeviceRepository,
    private val jobs: PushJobWriter,
    private val sessions: RefreshTokenRepository,
    private val fcm: PushFcmSettings,
    private val settings: PushApnsSettings,
    private val cipher: DeviceTokenCipher,
    private val entityManager: EntityManager,
    private val clock: Clock
) {
    @Transactional
    fun register(
        memberId: Long,
        sessionId: UUID,
        installationId: UUID,
        request: PushDeviceRegistrationRequest
    ): PushDeviceResponse = bind(memberId, sessionId, installationId, request, PushProvider.APNS)

    @Transactional
    fun registerFcm(
        memberId: Long,
        sessionId: UUID,
        installationId: UUID,
        request: FcmDeviceRequest
    ): PushDeviceResponse {
        val provider = when (request.platform) {
            "ANDROID" -> PushProvider.FCM_ANDROID
            "IOS" -> PushProvider.FCM_IOS
            else -> throw BusinessException(ErrorCode.INVALID_INPUT)
        }
        val provisional = request.authorizationStatus == PushAuthorizationStatus.PROVISIONAL
        if (!fcm.configured() || request.environment.name != fcm.environment ||
            (provider == PushProvider.FCM_ANDROID && provisional) ||
            !request.fid.matches(FCM_IDENTIFIER)
        ) {
            throw BusinessException(ErrorCode.INVALID_INPUT)
        }
        return bind(
            memberId, sessionId, installationId,
            PushDeviceRegistrationRequest(request.fid, request.environment, request.authorizationStatus),
            provider
        )
    }

    private fun bind(
        memberId: Long,
        sessionId: UUID,
        installationId: UUID,
        request: PushDeviceRegistrationRequest,
        provider: PushProvider
    ): PushDeviceResponse {
        members.findLockedById(memberId)?.requireCompleted() ?: throw BusinessException(ErrorCode.USER_NOT_FOUND)
        requireActiveSession(memberId, sessionId)
        val apns = provider == PushProvider.APNS
        val token = if (apns) normalizeToken(request.deviceToken) else request.deviceToken
        val topic = if (apns) settings.topic(request.environment) else fcm.projectId
        val tokenHash = cipher.hash(token)
        // Preserve the advisory lock key used by old iOS writers during rollout.
        val lockTopic = if (apns) topic else "FCM:$topic"
        lockRegistration(installationId, request.environment.name, lockTopic, tokenHash)
        val registrations = devices.findForRegistrationLocked(
            installationId,
            if (apns) listOf(PushProvider.APNS) else PushProvider.FCM,
            request.environment,
            topic,
            tokenHash
        )
        val current = registrations.find { it.installationId == installationId }
        // A delayed legacy PUT must not reverse an upgrade or cancel its new jobs.
        if (apns && current != null && current.provider != PushProvider.APNS) {
            throw BusinessException(ErrorCode.INVALID_INPUT)
        }
        if (
            current != null && current.memberId == memberId && current.sessionId == sessionId &&
            current.provider == provider && current.environment == request.environment && current.topic == topic &&
            current.tokenHash == tokenHash && current.authorizationStatus == request.authorizationStatus
        ) {
            return PushDeviceResponse(
                installationId = current.installationId,
                environment = current.environment,
                authorizationStatus = current.authorizationStatus,
                registeredAt = current.registeredAt
            )
        }
        val registrationAt = nextRegistrationAt(clock.instant(), current?.registeredAt)

        registrations
            .filter { it.id != current?.id }
            .forEach { previous ->
                jobs.cancelPendingForDevice(previous.memberId, previous.id)
                devices.delete(previous)
            }
        devices.flush()

        val device = current ?: PushDevice(
            provider = provider,
            installationId = installationId,
            memberId = memberId,
            sessionId = sessionId,
            environment = request.environment,
            topic = topic,
            tokenCiphertext = cipher.encrypt(token),
            tokenHash = tokenHash,
            authorizationStatus = request.authorizationStatus,
            registeredAt = registrationAt
        )
        if (current != null) {
            jobs.cancelPendingForDevice(current.memberId, current.id)
            device.provider = provider
            device.memberId = memberId
            device.sessionId = sessionId
            device.environment = request.environment
            device.topic = topic
            device.tokenCiphertext = cipher.encrypt(token)
            device.tokenHash = tokenHash
            device.authorizationStatus = request.authorizationStatus
            device.registeredAt = registrationAt
        }
        val saved = devices.saveAndFlush(device)
        return PushDeviceResponse(
            installationId = saved.installationId,
            environment = saved.environment,
            authorizationStatus = saved.authorizationStatus,
            registeredAt = saved.registeredAt
        )
    }

    @Transactional
    fun unregister(memberId: Long, sessionId: UUID, installationId: UUID) {
        members.findLockedById(memberId)?.requireCompleted() ?: throw BusinessException(ErrorCode.USER_NOT_FOUND)
        requireActiveSession(memberId, sessionId)
        val device = devices.findByInstallationIdLocked(installationId) ?: return
        if (device.memberId != memberId || device.sessionId != sessionId) {
            throw BusinessException(ErrorCode.RESOURCE_NOT_FOUND)
        }
        jobs.cancelPendingForDevice(memberId, device.id)
        devices.delete(device)
        devices.flush()
    }

    // Called when the account is withdrawn: every device and every queued or finished push of the member goes (7.6.4).
    @Transactional(propagation = Propagation.MANDATORY)
    fun removeAllOf(memberId: Long) {
        jobs.deleteAllOf(memberId)
        devices.deleteByMemberId(memberId)
    }

    @Transactional
    fun logoutSession(memberId: Long, sessionId: UUID) {
        devices.findBySessionLocked(memberId, sessionId)
        jobs.cancelPendingForSession(memberId, sessionId)
        devices.deleteByMemberIdAndSessionId(memberId, sessionId)
    }

    private fun requireActiveSession(memberId: Long, sessionId: UUID) {
        if (!sessions.isActive(sessionId.toString(), memberId)) {
            throw BusinessException(ErrorCode.UNAUTHORIZED)
        }
    }

    private fun lockRegistration(
        installationId: UUID,
        environment: String,
        topic: String,
        tokenHash: String
    ) {
        listOf(
            "push-device:installation:$installationId",
            "push-device:token:$environment:$topic:$tokenHash"
        ).sorted().forEach { key ->
            entityManager.createNativeQuery(
                "SELECT 1 FROM pg_advisory_xact_lock(hashtextextended(:lockKey, 0))"
            ).setParameter("lockKey", key).singleResult
        }
    }

    private fun normalizeToken(value: String): String {
        if (
            value.length !in 2..4096 ||
            value.length % 2 != 0 ||
            !value.matches(HEX_TOKEN)
        ) {
            throw BusinessException(ErrorCode.INVALID_INPUT)
        }
        return value.lowercase(Locale.ROOT)
    }

    private fun nextRegistrationAt(now: Instant, previous: Instant?): Instant {
        val candidate = now.truncatedTo(ChronoUnit.MICROS)
        return if (previous != null && candidate <= previous) {
            previous.plus(1, ChronoUnit.MICROS)
        } else {
            candidate
        }
    }

    private companion object {
        val FCM_IDENTIFIER = Regex("[A-Za-z0-9_-]{22}")
        val HEX_TOKEN = Regex("[0-9a-fA-F]+")
    }
}
