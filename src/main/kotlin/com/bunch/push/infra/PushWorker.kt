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
import com.bunch.push.domain.PushProvider
import jakarta.annotation.PreDestroy
import com.bunch.notification.domain.NotificationTarget
import org.slf4j.LoggerFactory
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
    private val fcm: FcmClient,
    private val clock: Clock,
    private val publishedAccess: PublishedNotificationAccess,
    private val payloads: PushPayloadFactory,
    transactionManager: PlatformTransactionManager
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val transactions = TransactionTemplate(transactionManager)

    private var fcmPoll: Thread? = null

    @Synchronized
    @Scheduled(fixedDelayString = "\${notification.push.poll-interval-ms:15000}")
    fun poll() {
        // A stalled OAuth or FCM request must not occupy Spring's shared scheduler.
        if (fcm.configured() && fcmPoll?.isAlive != true) {
            fcmPoll = Thread.startVirtualThread { pollBatch(FCM) }
        }
        if (apns.configured()) pollBatch(APNS)
        if (!fcm.configured()) expireDisabledFcm()
    }

    @Synchronized
    @PreDestroy
    fun stopPolling() {
        fcmPoll?.interrupt()
    }

    private fun pollBatch(providers: List<String>) {
        try {
            runBatch(providers)
        } catch (ex: RuntimeException) {
            logger.warn("Push polling failed for {}: {}", providers, ex.javaClass.simpleName)
        }
    }

    fun runOnce(): Int {
        val ios = if (apns.configured()) runBatch(APNS) else 0
        if (fcm.configured()) return ios + runBatch(FCM)
        expireDisabledFcm()
        return ios
    }

    private fun expireDisabledFcm() {
        transactions.executeWithoutResult {
            jobs.expirePending(FCM, clock.instant())
            if (!apns.configured()) jobs.deleteFinishedBefore(clock.instant().minus(Duration.ofDays(30)))
        }
    }

    private fun runBatch(providers: List<String>): Int {
        var attempted = 0
        repeat(50) {
            if (Thread.currentThread().isInterrupted) return attempted
            var found = false
            val snapshot = transactions.execute {
                val now = clock.instant()
                val job = jobs.nextPending(providers, now) ?: return@execute null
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
                    when (snapshot.provider) {
                        PushProvider.APNS -> apns.send(
                            snapshot.environment, snapshot.topic, token,
                            snapshot.jobId, snapshot.payload, snapshot.expiresAt
                        )
                        PushProvider.FCM_ANDROID, PushProvider.FCM_IOS -> fcm.send(snapshot, token)
                    }
                } catch (_: Exception) {
                    PushResponse(400, "ProviderConfigurationFailure")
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
            job.payload = payloads.fitForDelivery(job.payload, device.provider)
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
            device.environment, device.topic, device.tokenCiphertext.copyOf(), job.payload, job.expiresAt, device.provider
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
                bundle.bunchId == bunchId && bundle.status == BundleStatus.DRAFT &&
                    (job.type != NotificationType.COMMENT_REMINDER ||
                        (participant.remindersCancelledAt == null &&
                            comments.findByBundleIdAndMemberId(bundleId, job.recipientMemberId)?.content?.isBlank() != false))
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

    private fun finish(attempt: PushAttempt, response: PushResponse, now: Instant) {
        val invalidatesDevice = when (attempt.provider) {
            PushProvider.APNS -> response.reason in setOf("Unregistered", "BadDeviceToken", "DeviceTokenNotForTopic")
            PushProvider.FCM_ANDROID, PushProvider.FCM_IOS -> response.status == 404 && response.reason == "UNREGISTERED"
        }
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
        val APNS = listOf(PushProvider.APNS.name)
        val FCM = PushProvider.FCM.map { it.name }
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
