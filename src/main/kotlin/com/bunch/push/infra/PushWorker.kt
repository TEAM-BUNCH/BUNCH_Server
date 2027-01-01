package com.bunch.push.infra

import com.bunch.notification.application.PublishedNotificationAccess
import com.bunch.push.application.PushPayloadFactory
import com.bunch.social.domain.BunchBlockRepository
import com.bunch.bunch.domain.BunchMembershipRepository
import com.bunch.bunch.domain.BunchRepository
import com.bunch.bundle.domain.BundleCommentRepository
import com.bunch.bundle.domain.BundleParticipantRepository
import com.bunch.bundle.domain.BundleRepository
import com.bunch.bundle.domain.BundleStatus
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.redis.RefreshTokenRepository
import com.bunch.member.domain.AccountStatus
import com.bunch.member.domain.MemberRepository
import com.bunch.member.domain.SignupStatus
import com.bunch.notification.domain.NotificationTargetKind
import com.bunch.notification.domain.NotificationType
import com.bunch.push.domain.PushDeviceRepository
import com.bunch.push.domain.PushJob
import com.bunch.push.domain.PushJobRepository
import com.bunch.push.domain.PushJobStatus
import com.bunch.push.domain.PushPreference
import com.bunch.push.domain.PushPreferenceRepository
import com.bunch.notification.domain.NotificationTarget
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Duration
import java.time.Instant

@Component
class PushWorker(
    private val jobs: PushJobRepository,
    private val devices: PushDeviceRepository,
    private val preferences: PushPreferenceRepository,
    private val members: MemberRepository,
    private val memberships: BunchMembershipRepository,
    private val bunches: BunchRepository,
    private val blocks: BunchBlockRepository,
    private val bundles: BundleRepository,
    private val participants: BundleParticipantRepository,
    private val comments: BundleCommentRepository,
    private val sessions: RefreshTokenRepository,
    private val cipher: DeviceTokenCipher,
    private val apns: ApnsClient,
    private val clock: Clock,
    private val publishedAccess: PublishedNotificationAccess,
    private val payloads: PushPayloadFactory,
    transactionManager: PlatformTransactionManager
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val transactions = TransactionTemplate(transactionManager)

    @Scheduled(fixedDelayString = "\${notification.push.poll-interval-ms:15000}")
    fun poll() {
        try {
            runOnce()
        } catch (ex: RuntimeException) {
            logger.warn("Push polling failed: {}", ex.javaClass.simpleName)
        }
    }

    @Synchronized
    fun runOnce(): Int {
        if (!apns.configured()) return 0
        var attempted = 0
        repeat(50) {
            var found = false
            val snapshot = transactions.execute {
                val now = clock.instant()
                val job = jobs.findFirstByStatusAndAvailableAtLessThanEqualOrderByAvailableAtAscCreatedAtAscIdAsc(
                    PushJobStatus.PENDING,
                    now
                ) ?: return@execute null
                found = true
                reserve(job, now)
            }
            if (!found) {
                transactions.executeWithoutResult { jobs.deleteFinishedBefore(clock.instant().minus(Duration.ofDays(30))) }
                return attempted
            }
            if (snapshot != null) {
                // The attempt and next retry time are committed before external HTTP.
                val result = try {
                    val token = cipher.decrypt(snapshot.ciphertext)
                    // A comment can cancel the reserved knock after the transaction commits.
                    if (snapshot.payload.type == NotificationType.COMMENT_KNOCK &&
                        !jobs.existsByIdAndStatusAndAttempts(snapshot.jobId, PushJobStatus.PENDING, snapshot.attempt)
                    ) return@repeat
                    apns.send(
                        snapshot.environment, snapshot.topic, token,
                        snapshot.jobId, snapshot.payload, snapshot.expiresAt
                    )
                } catch (ex: DataAccessException) {
                    throw ex // Leave the reserved retry intact on DB failure.
                } catch (_: RuntimeException) {
                    ApnsResponse(400, "ProviderConfigurationFailure")
                }
                transactions.executeWithoutResult { finish(snapshot, result, clock.instant()) }
                attempted++
            }
        }
        return attempted
    }

    private fun reserve(job: PushJob, now: Instant): PushAttempt? {
        if (now >= job.expiresAt || job.attempts >= MAX_ATTEMPTS) {
            job.status = PushJobStatus.FAILED
            job.lastErrorCode = if (now >= job.expiresAt) "Expired" else "AttemptsExhausted"
            return null
        }
        val device = job.deviceId?.let { devices.findById(it).orElse(null) }
        if (device == null || device.memberId != job.recipientMemberId || device.sessionId != job.sessionId ||
            !device.authorizationStatus.canReceive
        ) {
            cancel(job, "DeviceUnavailable")
            return null
        }
        val preference = preferences.findById(job.recipientMemberId).orElse(null)
        if (!PushPreference.allows(preference, job.type) || !eligible(job)) {
            cancel(job, "RecipientUnavailable")
            return null
        }
        // Admin suspension notices must still reach a suspended member after the 14-day Redis session expires
        // (e.g. a 30-day suspension); logout, withdrawal and token reassignment already delete/cancel push_devices.
        if (job.type !in ADMIN_SUSPENSION_TYPES) {
            val sessionActive = try {
                sessions.isActive(job.sessionId.toString(), job.recipientMemberId)
            } catch (_: RuntimeException) {
                job.availableAt = now.plus(RETRY_DELAY)
                job.lastErrorCode = "SessionStoreUnavailable"
                return null
            }
            if (!sessionActive) {
                cancel(job, "SessionEnded")
                return null
            }
        }
        try {
            job.payload = payloads.fitForDelivery(job.payload)
        } catch (ex: BusinessException) {
            if (ex.errorCode != ErrorCode.INVALID_INPUT) throw ex
            job.status = PushJobStatus.FAILED
            job.lastErrorCode = "PayloadTooLarge"
            return null
        }
        job.attempts++
        job.availableAt = now.plus(RETRY_DELAY)
        return PushAttempt(
            job.id, job.attempts, device.id, device.memberId, device.tokenHash, device.registeredAt,
            device.environment, device.topic, device.tokenCiphertext.copyOf(), job.payload, job.expiresAt
        )
    }

    private fun eligible(job: PushJob): Boolean {
        val member = members.findById(job.recipientMemberId).orElse(null) ?: return false
        if (member.accountStatus != AccountStatus.ACTIVE || member.signupStatus != SignupStatus.COMPLETED) return false
        if (job.type in DETACHED_NON_BUNCH_TYPES) return true
        val bunchId = job.bunchId ?: return false
        if (memberships.findByMemberIdAndBunchIdAndStatus(job.recipientMemberId, bunchId) == null) return false
        if (job.type == NotificationType.BUNCH_SUSPENDED || job.type == NotificationType.BUNCH_SUSPENSION_RELEASED) {
            return true
        }
        val target = job.payload.target
        val kind = target["kind"]?.toString() ?: return false
        return when (kind) {
            NotificationTargetKind.DRAFT.name -> {
                val bundleId = (target["bundleId"] as? Number)?.toLong() ?: return false
                val bundle = bundles.findById(bundleId).orElse(null) ?: return false
                val participant = participants.findByBundleIdAndMemberId(bundleId, job.recipientMemberId)
                    ?: return false
                if (bundle.bunchId != bunchId || bundle.status != BundleStatus.DRAFT) return false
                if (job.type == NotificationType.COMMENT_REMINDER && participant.remindersCancelledAt != null) return false
                when (job.type) {
                    NotificationType.COMMENT_REMINDER, NotificationType.COMMENT_KNOCK ->
                        comments.findByBundleIdAndMemberId(bundleId, job.recipientMemberId)?.content.isNullOrBlank()
                    else -> true
                }
            }
            NotificationTargetKind.BUNDLE.name, NotificationTargetKind.BUNDLE_COMMENTS.name -> {
                val bundleId = (target["bundleId"] as? Number)?.toLong() ?: return false
                publishedAccess.canDeliver(
                    bunchId,
                    NotificationTarget(
                        kind = NotificationTargetKind.valueOf(kind),
                        bunchId = bunchId,
                        bundleId = bundleId,
                        targetBunchId = (target["targetBunchId"] as? Number)?.toLong(),
                        sourceBunchId = (target["sourceBunchId"] as? Number)?.toLong(),
                        commentId = (target["commentId"] as? Number)?.toLong()
                    )
                )
            }
            NotificationTargetKind.OTHER_BUNCH_PROFILE.name -> {
                val targetId = (target["targetBunchId"] as? Number)?.toLong() ?: return false
                bunches.existsById(targetId) && !blocks.blocked(bunchId, targetId)
            }
            NotificationTargetKind.BUNCH_HOME.name, NotificationTargetKind.MEMBERS.name,
            NotificationTargetKind.ROLE_PERMISSIONS.name, NotificationTargetKind.DRAFT_LIST.name -> true
            else -> false
        }
    }

    private fun finish(attempt: PushAttempt, response: ApnsResponse, now: Instant) {
        val invalidatesDevice = response.reason in setOf("Unregistered", "BadDeviceToken", "DeviceTokenNotForTopic")
        // Registration also locks device before cancelling its jobs.
        val current = if (invalidatesDevice) devices.findLocked(attempt.deviceId) else null
        val job = jobs.findLocked(attempt.jobId) ?: return
        if (job.status != PushJobStatus.PENDING || job.attempts != attempt.attempt) return
        job.lastErrorCode = response.reason
        if (response.status == 200) {
            job.status = PushJobStatus.SENT
            job.sentAt = now
            return
        }
        if (invalidatesDevice) {
            if (current?.memberId == attempt.memberId && current.tokenHash == attempt.tokenHash &&
                current.registeredAt == attempt.registeredAt
            ) {
                jobs.cancelPendingForDevice(attempt.memberId, attempt.deviceId, "DeviceInvalidated")
                devices.deleteIfCurrent(attempt.deviceId, attempt.memberId, attempt.tokenHash, attempt.registeredAt)
                job.deviceId = null
            }
            job.status = PushJobStatus.FAILED
            return
        }
        val transient = response.status == 429 || response.status >= 500 || response.reason == "ExpiredProviderToken"
        val next = maxOf(now.plus(RETRY_DELAY), response.retryAfter ?: now)
        if (transient && job.attempts < MAX_ATTEMPTS && next < job.expiresAt) {
            job.availableAt = next
        } else {
            job.status = PushJobStatus.FAILED
        }
    }

    private fun cancel(job: PushJob, reason: String) {
        job.status = PushJobStatus.CANCELLED
        job.lastErrorCode = reason
    }

    private companion object {
        const val MAX_ATTEMPTS = 5
        val RETRY_DELAY: Duration = Duration.ofMinutes(15)
        val ADMIN_SUSPENSION_TYPES = setOf(
            NotificationType.BUNCH_SUSPENDED,
            NotificationType.BUNCH_SUSPENSION_RELEASED,
            NotificationType.MEMBER_SUSPENDED,
            NotificationType.MEMBER_SUSPENSION_RELEASED
        )
        val DETACHED_NON_BUNCH_TYPES = setOf(
            NotificationType.MEMBER_REMOVED,
            NotificationType.BUNCH_DELETED,
            NotificationType.MEMBER_SUSPENDED,
            NotificationType.MEMBER_SUSPENSION_RELEASED
        )
    }
}
