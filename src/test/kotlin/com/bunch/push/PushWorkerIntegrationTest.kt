package com.bunch.push

import com.bunch.bunch.BunchIntegrationSupport
import com.bunch.social.domain.BunchBlock
import com.bunch.social.domain.BunchBlockRepository
import com.bunch.bunch.domain.Visibility
import com.bunch.global.redis.RefreshTokenRepository
import com.bunch.bundle.domain.Bundle
import com.bunch.bundle.domain.BundleComment
import com.bunch.bundle.domain.BundleCommentRepository
import com.bunch.bundle.domain.BundleParticipant
import com.bunch.bundle.domain.BundleParticipantRepository
import com.bunch.bundle.domain.BundleRepository
import com.bunch.bundle.domain.BundleStatus
import com.bunch.notification.domain.NotificationType
import com.bunch.notification.domain.NotificationTargetKind
import com.bunch.push.domain.PushAuthorizationStatus
import com.bunch.push.domain.PushDevice
import com.bunch.push.domain.PushDeviceEnvironment
import com.bunch.push.domain.PushDeviceRepository
import com.bunch.push.domain.PushJob
import com.bunch.push.domain.PushJobRepository
import com.bunch.push.domain.PushJobStatus
import com.bunch.push.domain.PushProvider
import com.bunch.push.api.dto.FcmDeviceRequest
import com.bunch.push.application.PushDeviceService
import com.bunch.push.infra.FcmClient
import com.bunch.push.infra.PushAttempt
import com.bunch.push.infra.PushResponse
import org.mockito.Mockito
import com.bunch.push.domain.PushAlert
import com.bunch.push.domain.PushAps
import com.bunch.push.domain.PushPayload
import com.bunch.push.infra.ApnsClient
import com.bunch.push.infra.DeviceTokenCipher
import com.bunch.push.application.PushPayloadFactory
import com.bunch.push.infra.PushWorker
import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@SpringBootTest(properties = [
    "notification.push.fcm.enabled=true",
    "notification.push.fcm.environment=SANDBOX",
    "notification.push.fcm.project-id=bunch-test",
    "notification.push.fcm.client-email=mock@example.test",
    "notification.push.fcm.private-key=unused",
    "notification.push.device-encryption-key=BwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwc="
])
@ActiveProfiles("test")
class PushWorkerIntegrationTest : BunchIntegrationSupport() {
    @Autowired
    private lateinit var worker: PushWorker

    @Autowired
    private lateinit var payloads: PushPayloadFactory

    @Autowired
    private lateinit var mapper: ObjectMapper

    @Autowired
    private lateinit var jobs: PushJobRepository

    @Autowired
    private lateinit var devices: PushDeviceRepository

    @Autowired
    private lateinit var cipher: DeviceTokenCipher

    @Autowired
    private lateinit var blocks: BunchBlockRepository

    @Autowired
    private lateinit var bundles: BundleRepository

    @Autowired
    private lateinit var participants: BundleParticipantRepository

    @Autowired
    private lateinit var comments: BundleCommentRepository

    @Autowired
    private lateinit var sessions: RefreshTokenRepository

    @MockitoBean
    private lateinit var apns: ApnsClient

    @MockitoBean
    private lateinit var fcm: FcmClient

    @MockitoBean
    private lateinit var clock: Clock

    private var now = Instant.parse("2026-11-02T01:00:00Z")
    private val ownSessions = mutableListOf<Pair<Long, UUID>>()

    @BeforeEach
    fun configureClock() {
        `when`(clock.instant()).thenAnswer { now }
        `when`(apns.configured()).thenReturn(true)
    }

    @AfterEach
    fun cleanOwnPushData() {
        jdbc.update("DELETE FROM push_jobs")
        jdbc.update("DELETE FROM push_devices")
        jdbc.update("DELETE FROM push_preferences")
        ownSessions.forEach { (memberId, sid) -> sessions.delete(sid.toString(), memberId) }
        ownSessions.clear()
    }

    @Test
    fun `attempt is committed before HTTP and accepted job is sent once`() {
        val job = fixture()
        respond(job, PushResponse(200, null)) {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse()
            assertThat(jobs.findById(job.id).orElseThrow().attempts).isEqualTo(1)
        }

        assertThat(worker.runOnce()).isEqualTo(1)
        assertThat(worker.runOnce()).isZero()

        val sent = jobs.findById(job.id).orElseThrow()
        assertThat(sent.status).isEqualTo(PushJobStatus.SENT)
        assertThat(sent.sentAt).isEqualTo(now)
        assertThat(sent.attempts).isEqualTo(1)
    }

    @Test
    fun `backfilled oversized pending payload is fitted before delivery with identity preserved`() {
        val job = fixture()
        job.payload = job.payload.copy(
            aps = job.payload.aps.copy(alert = job.payload.aps.alert.copy(body = "가".repeat(1500))),
            notificationId = 42,
            target = job.payload.target + ("parentCommentId" to null)
        )
        jobs.saveAndFlush(job)
        val fitted = payloads.fitForDelivery(job.payload)
        assertThat(mapper.writeValueAsBytes(job.payload).size).isGreaterThan(4096)
        val device = devices.findById(requireNotNull(job.deviceId)).orElseThrow()
        `when`(apns.send(
            device.environment, device.topic, cipher.decrypt(device.tokenCiphertext), job.id, fitted, job.expiresAt
        )).thenReturn(PushResponse(200, null))

        assertThat(worker.runOnce()).isEqualTo(1)

        org.mockito.Mockito.verify(apns).send(
            device.environment, device.topic, cipher.decrypt(device.tokenCiphertext), job.id, fitted, job.expiresAt
        )
        val sent = jobs.findById(job.id).orElseThrow()
        assertThat(sent.status).isEqualTo(PushJobStatus.SENT)
        assertThat(sent.payload).isEqualTo(fitted)
        assertThat(mapper.writeValueAsBytes(sent.payload).size).isLessThanOrEqualTo(4096)
    }

    @Test
    fun `unfittable backfilled payload fails without blocking next valid job`() {
        val invalid = fixture()
        invalid.payload = invalid.payload.copy(
            aps = invalid.payload.aps.copy(alert = invalid.payload.aps.alert.copy(title = "가".repeat(1500)))
        )
        jobs.saveAndFlush(invalid)
        now = now.plusSeconds(1)
        val valid = fixture()
        respond(valid, PushResponse(200, null))

        assertThat(worker.runOnce()).isEqualTo(1)

        val failed = jobs.findById(invalid.id).orElseThrow()
        assertThat(failed.status).isEqualTo(PushJobStatus.FAILED)
        assertThat(failed.lastErrorCode).isEqualTo("PayloadTooLarge")
        assertThat(failed.attempts).isZero()
        assertThat(jobs.findById(valid.id).orElseThrow().status).isEqualTo(PushJobStatus.SENT)
    }

    @Test
    fun `transient failures retry after fifteen minutes and stop at five attempts`() {
        val job = fixture()
        respond(job, PushResponse(503, "ServiceUnavailable"))
        repeat(5) { index ->
            assertThat(worker.runOnce()).isEqualTo(1)
            val current = jobs.findById(job.id).orElseThrow()
            assertThat(current.attempts).isEqualTo(index + 1)
            assertThat(current.status).isEqualTo(if (index == 4) PushJobStatus.FAILED else PushJobStatus.PENDING)
            assertThat(worker.runOnce()).isZero()
            now = now.plus(Duration.ofMinutes(15))
        }
    }

    @Test
    fun `retry after is respected and provider failure does not delete the device`() {
        val job = fixture()
        val next = now.plus(Duration.ofMinutes(40))
        respond(job, PushResponse(429, "TooManyRequests", next))
        worker.runOnce()
        assertThat(jobs.findById(job.id).orElseThrow().availableAt).isEqualTo(next)
        now = now.plus(Duration.ofMinutes(15))
        assertThat(worker.runOnce()).isZero()
        now = next
        respond(job, PushResponse(403, "InvalidProviderToken"))
        worker.runOnce()
        assertThat(jobs.findById(job.id).orElseThrow().status).isEqualTo(PushJobStatus.FAILED)
        assertThat(devices.existsById(requireNotNull(job.deviceId))).isTrue()
    }

    @Test
    fun `expired jobs and lost sessions never reach the provider`() {
        val expired = fixture(createdAt = now.minus(Duration.ofHours(25)))
        val signedOut = fixture()
        sessions.delete(signedOut.sessionId.toString(), signedOut.recipientMemberId)

        assertThat(worker.runOnce()).isZero()

        assertThat(jobs.findById(expired.id).orElseThrow().status).isEqualTo(PushJobStatus.FAILED)
        assertThat(jobs.findById(signedOut.id).orElseThrow().status).isEqualTo(PushJobStatus.CANCELLED)
        assertThat(jobs.findAll().sumOf { it.attempts }).isZero()
    }

    @Test
    fun `unregistered response removes only the token registration that was attempted`() {
        val job = fixture()
        respond(job, PushResponse(410, "Unregistered"))
        worker.runOnce()
        assertThat(devices.existsById(requireNotNull(job.deviceId))).isFalse()
        assertThat(jobs.findById(job.id).orElseThrow().status).isEqualTo(PushJobStatus.FAILED)
        assertThat(jobs.findById(job.id).orElseThrow().deviceId).isNull()
    }

    @Test
    fun `old provider response preserves a replacement registration`() {
        val job = fixture()
        respond(job, PushResponse(410, "Unregistered")) {
            val current = devices.findById(requireNotNull(job.deviceId)).orElseThrow()
            current.tokenHash = cipher.hash("ccdd")
            current.tokenCiphertext = cipher.encrypt("ccdd")
            current.registeredAt = current.registeredAt.plusSeconds(1)
            devices.saveAndFlush(current)
        }
        worker.runOnce()
        val current = devices.findById(requireNotNull(job.deviceId)).orElseThrow()
        assertThat(cipher.decrypt(current.tokenCiphertext)).isEqualTo("ccdd")
        assertThat(jobs.findById(job.id).orElseThrow().status).isEqualTo(PushJobStatus.FAILED)
    }

    @Test
    fun `missing provider configuration leaves pending jobs unconsumed`() {
        val job = fixture()
        `when`(apns.configured()).thenReturn(false)
        assertThat(worker.runOnce()).isZero()
        assertThat(jobs.findById(job.id).orElseThrow().attempts).isZero()
        assertThat(jobs.findById(job.id).orElseThrow().status).isEqualTo(PushJobStatus.PENDING)
    }

    @Test
    fun `left member job is cancelled before APNs`() {
        val job = fixture()
        jdbc.update(
            "UPDATE bunch_memberships SET status = 'LEFT' WHERE bunch_id = ? AND member_id = ?",
            requireNotNull(job.bunchId),
            job.recipientMemberId
        )

        assertThat(worker.runOnce()).isZero()
        assertCancelledWithoutProvider(job, "RecipientUnavailable")
    }

    @Test
    fun `job of a category switched off after it was queued is cancelled before APNs`() {
        val job = fixture(type = NotificationType.MEMBER_JOINED)
        preference(job.recipientMemberId, enabled = true, categories = """{"MEMBER_ROLE":false}""")

        assertThat(worker.runOnce()).isZero()
        assertCancelledWithoutProvider(job, "RecipientUnavailable")
    }

    @Test
    fun `job of another category is still sent when one category is off`() {
        val job = fixture(type = NotificationType.MEMBER_JOINED)
        preference(job.recipientMemberId, enabled = true, categories = """{"FOLLOW":false}""")
        respond(job, PushResponse(200, null))

        assertThat(worker.runOnce()).isEqualTo(1)
        assertThat(jobs.findById(job.id).orElseThrow().status).isEqualTo(PushJobStatus.SENT)
    }

    @Test
    fun `job of a member without settings is still sent`() {
        val job = fixture(type = NotificationType.MEMBER_JOINED)
        respond(job, PushResponse(200, null))

        assertThat(worker.runOnce()).isEqualTo(1)
        assertThat(jobs.findById(job.id).orElseThrow().status).isEqualTo(PushJobStatus.SENT)
    }

    @ParameterizedTest
    @EnumSource(
        value = NotificationType::class,
        names = ["MEMBER_REMOVED", "BUNCH_DELETED", "BUNCH_VISIBILITY_CHANGED"]
    )
    fun `always sent notices are sent while the app push is on even if every category is off`(
        type: NotificationType
    ) {
        val job = fixture(type = type)
        preference(
            job.recipientMemberId,
            enabled = true,
            categories = """{"BUNDLE_NEWS":false,"MEMBER_ROLE":false,"FOLLOW":false,"REACTION":false}"""
        )
        respond(job, PushResponse(200, null))

        assertThat(worker.runOnce()).isEqualTo(1)
        assertThat(jobs.findById(job.id).orElseThrow().status).isEqualTo(PushJobStatus.SENT)
    }

    @ParameterizedTest
    @EnumSource(
        value = NotificationType::class,
        names = ["MEMBER_REMOVED", "BUNCH_DELETED", "BUNCH_VISIBILITY_CHANGED"]
    )
    fun `always sent notices are cancelled when the app push is off`(type: NotificationType) {
        val job = fixture(type = type)
        preference(job.recipientMemberId, enabled = false, categories = "{}")

        assertThat(worker.runOnce()).isZero()
        assertCancelledWithoutProvider(job, "RecipientUnavailable")
    }

    @Test
    fun `the removed growth notice is never sent`() {
        val job = fixture(type = NotificationType.CHARACTER_GROWN) { _, bunchId ->
            mapOf("kind" to NotificationTargetKind.BUNCH_HOME.name, "bunchId" to bunchId)
        }

        assertThat(worker.runOnce()).isZero()
        assertCancelledWithoutProvider(job, "RecipientUnavailable")
    }

    @Test
    fun `reverse social block cancels other bunch profile job before APNs`() {
        val targetMemberId = member()
        val targetBunchId = create(targetMemberId).id
        val job = fixture(type = NotificationType.BUNCH_FOLLOWED) { _, bunchId ->
            mapOf(
                "kind" to NotificationTargetKind.OTHER_BUNCH_PROFILE.name,
                "bunchId" to bunchId,
                "targetBunchId" to targetBunchId
            )
        }
        blocks.saveAndFlush(
            BunchBlock(
                blockerBunchId = targetBunchId,
                blockedBunchId = requireNotNull(job.bunchId),
                createdByMemberId = targetMemberId,
                createdAt = now
            )
        )

        assertThat(worker.runOnce()).isZero()
        assertCancelledWithoutProvider(job, "RecipientUnavailable")
    }

    @Test
    fun `completed comment reminder is cancelled before APNs`() {
        val job = fixture(type = NotificationType.COMMENT_REMINDER) { memberId, bunchId ->
            val bundle = bundles.saveAndFlush(Bundle(bunchId = bunchId, createdBy = memberId))
            participants.saveAndFlush(BundleParticipant(bundleId = bundle.id, memberId = memberId))
            comments.saveAndFlush(
                BundleComment(bundleId = bundle.id, memberId = memberId, content = "작성 완료")
            )
            mapOf(
                "kind" to NotificationTargetKind.DRAFT.name,
                "bunchId" to bunchId,
                "bundleId" to bundle.id
            )
        }

        assertThat(worker.runOnce()).isZero()
        assertCancelledWithoutProvider(job, "RecipientUnavailable")
    }

    @Test
    fun `cancelled comment reminder is cancelled before APNs`() {
        val job = fixture(type = NotificationType.COMMENT_REMINDER) { memberId, bunchId ->
            val bundle = bundles.saveAndFlush(Bundle(bunchId = bunchId, createdBy = memberId))
            participants.saveAndFlush(
                BundleParticipant(
                    bundleId = bundle.id,
                    memberId = memberId,
                    remindersCancelledAt = now
                )
            )
            mapOf(
                "kind" to NotificationTargetKind.DRAFT.name,
                "bunchId" to bunchId,
                "bundleId" to bundle.id
            )
        }

        assertThat(worker.runOnce()).isZero()
        assertCancelledWithoutProvider(job, "RecipientUnavailable")
    }

    @Test
    fun `external reply delivery uses inbox context even after current bunch changes`() {
        val job = fixture(type = NotificationType.SOCIAL_COMMENT_CREATED) { recipient, inbox ->
            val owner = member()
            val ownerBunch = create(owner).id
            jdbc.update("UPDATE bunches SET visibility = 'PUBLIC' WHERE id = ?", ownerBunch)
            val bundle = bundles.saveAndFlush(
                Bundle(
                    bunchId = ownerBunch,
                    createdBy = owner,
                    status = BundleStatus.PUBLISHED,
                    visibility = Visibility.PUBLIC
                )
            )
            create(recipient)
            mapOf(
                "kind" to NotificationTargetKind.BUNDLE_COMMENTS.name,
                "bunchId" to inbox,
                "bundleId" to bundle.id,
                "targetBunchId" to ownerBunch,
                "sourceBunchId" to ownerBunch
            )
        }
        respond(job, PushResponse(200, null))

        assertThat(worker.runOnce()).isEqualTo(1)
        assertThat(jobs.findById(job.id).orElseThrow().status).isEqualTo(PushJobStatus.SENT)
    }

    @Test
    fun `source block after like enqueue cancels pending delivery`() {
        val sourceOwner = member()
        val source = create(sourceOwner).id
        val job = fixture(type = NotificationType.BUNDLE_LIKED) { recipient, inbox ->
            val bundle = bundles.saveAndFlush(
                Bundle(
                    bunchId = inbox,
                    createdBy = recipient,
                    status = BundleStatus.PUBLISHED,
                    visibility = Visibility.PUBLIC
                )
            )
            mapOf(
                "kind" to NotificationTargetKind.BUNDLE.name,
                "bunchId" to inbox,
                "bundleId" to bundle.id,
                "sourceBunchId" to source
            )
        }
        blocks.saveAndFlush(
            BunchBlock(
                blockerBunchId = source,
                blockedBunchId = requireNotNull(job.bunchId),
                createdByMemberId = sourceOwner,
                createdAt = now
            )
        )

        assertThat(worker.runOnce()).isZero()
        assertCancelledWithoutProvider(job, "RecipientUnavailable")
    }

    @Test
    fun `unconfigured FCM cannot block APNs and FCM can run alone with Retry-After`() {
        val android = fixture(provider = PushProvider.FCM_ANDROID)
        val ios = fixture()
        respond(ios, PushResponse(200, null))
        assertThat(worker.runOnce()).isEqualTo(1)
        assertThat(jobs.findById(ios.id).orElseThrow().status).isEqualTo(PushJobStatus.SENT)
        assertThat(jobs.findById(android.id).orElseThrow().attempts).isZero()

        `when`(apns.configured()).thenReturn(false)
        val next = now.plusSeconds(1800)
        respondFcm(android, PushResponse(429, "QUOTA_EXCEEDED", next))
        assertThat(worker.runOnce()).isEqualTo(1)
        assertThat(jobs.findById(android.id).orElseThrow().availableAt).isEqualTo(next)
        now = next
        respondFcm(android, PushResponse(403, "SENDER_ID_MISMATCH"))
        assertThat(worker.runOnce()).isEqualTo(1)
        assertThat(jobs.findById(android.id).orElseThrow().status).isEqualTo(PushJobStatus.FAILED)
        assertThat(devices.existsById(requireNotNull(android.deviceId))).isTrue()
    }

    @Test
    fun `mixed delivery invalidates only current unregistered Android device`() {
        val android = fixture(provider = PushProvider.FCM_ANDROID)
        val ios = fixture()
        respondFcm(android, PushResponse(404, "UNREGISTERED"))
        respond(ios, PushResponse(200, null))
        assertThat(worker.runOnce()).isEqualTo(2)
        assertThat(jobs.findById(ios.id).orElseThrow().status).isEqualTo(PushJobStatus.SENT)
        assertThat(devices.existsById(requireNotNull(android.deviceId))).isFalse()
    }

    @Test
    fun `FCM rechecks eligibility and expiration and preserves registration replaced during HTTP`() {
        val expired = fixture(createdAt = now.minus(Duration.ofDays(1)), provider = PushProvider.FCM_ANDROID)
        val muted = fixture(provider = PushProvider.FCM_ANDROID)
        preference(muted.recipientMemberId, false, "{}")
        val active = fixture(provider = PushProvider.FCM_ANDROID)
        respondFcm(active, PushResponse(404, "UNREGISTERED")) {
            val device = devices.findById(requireNotNull(active.deviceId)).orElseThrow()
            device.registeredAt = now.plusSeconds(1)
            devices.saveAndFlush(device)
        }
        assertThat(worker.runOnce()).isEqualTo(1)
        assertThat(devices.existsById(requireNotNull(active.deviceId))).isTrue()
        assertThat(jobs.findById(expired.id).orElseThrow().lastErrorCode).isEqualTo("Expired")
        assertThat(jobs.findById(muted.id).orElseThrow().status).isEqualTo(PushJobStatus.CANCELLED)
    }

    @Test
    fun `disabled FCM expires stale jobs without consuming live work even when APNs is off`() {
        val expired = fixture(createdAt = now.minus(Duration.ofHours(24)), provider = PushProvider.FCM_IOS)
        val live = fixture(provider = PushProvider.FCM_ANDROID)
        `when`(apns.configured()).thenReturn(false)
        assertThat(worker.runOnce()).isZero()
        val failed = jobs.findById(expired.id).orElseThrow()
        assertThat(failed.status).isEqualTo(PushJobStatus.FAILED)
        assertThat(failed.lastErrorCode).isEqualTo("Expired")
        assertThat(failed.attempts).isZero()
        assertThat(jobs.findById(live.id).orElseThrow().status).isEqualTo(PushJobStatus.PENDING)
        respondFcm(live, PushResponse(200, null))
        assertThat(worker.runOnce()).isEqualTo(1)
        assertThat(jobs.findById(live.id).orElseThrow().status).isEqualTo(PushJobStatus.SENT)
    }

    @Test
    fun `scheduled APNs polling continues while the FCM request is blocked`() {
        val android = fixture(provider = PushProvider.FCM_ANDROID)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        respondFcm(android, PushResponse(200, null)) {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        try {
            worker.poll()
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue()
            val ios = fixture()
            respond(ios, PushResponse(200, null))
            worker.poll()
            assertThat(jobs.findById(ios.id).orElseThrow().status).isEqualTo(PushJobStatus.SENT)
        } finally {
            release.countDown()
            val sender = org.springframework.test.util.ReflectionTestUtils.getField(worker, "fcmPoll") as Thread
            assertThat(sender.join(Duration.ofSeconds(5))).isTrue()
        }
        assertThat(jobs.findById(android.id).orElseThrow().status).isEqualTo(PushJobStatus.SENT)
    }

    @Autowired
    private lateinit var registrations: PushDeviceService

    @Test
    fun `late APNs invalidation after iOS upgrade leaves the new FCM registration intact`() {
        val job = fixture()
        val old = devices.findById(requireNotNull(job.deviceId)).orElseThrow()
        val fid = "cAbCdEfGhIjKlMnOpQrS01"
        respond(job, PushResponse(410, "Unregistered")) {
            registrations.registerFcm(
                old.memberId, old.sessionId, old.installationId,
                FcmDeviceRequest("IOS", fid, old.environment, old.authorizationStatus)
            )
        }
        assertThat(worker.runOnce()).isEqualTo(1)
        assertThat(jobs.findById(job.id).orElseThrow().status).isEqualTo(PushJobStatus.CANCELLED)
        val current = devices.findAllByMemberId(old.memberId).single()
        assertThat(current.provider).isEqualTo(PushProvider.FCM_IOS)
        assertThat(cipher.decrypt(current.tokenCiphertext)).isEqualTo(fid)
    }

    @Test
    fun `iOS FCM routes independently of direct APNs credentials`() {
        val job = fixture(provider = PushProvider.FCM_IOS)
        `when`(apns.configured()).thenReturn(false)
        respondFcm(job, PushResponse(200, null))
        assertThat(worker.runOnce()).isEqualTo(1)
        assertThat(jobs.findById(job.id).orElseThrow().status).isEqualTo(PushJobStatus.SENT)
    }

    @Test
    fun `late FCM unregistered cannot invalidate rotated iOS FID`() {
        val job = fixture(provider = PushProvider.FCM_IOS)
        val old = devices.findById(requireNotNull(job.deviceId)).orElseThrow()
        val fid = "eAbCdEfGhIjKlMnOpQrS03"
        respondFcm(job, PushResponse(404, "UNREGISTERED")) {
            registrations.registerFcm(
                old.memberId, old.sessionId, old.installationId,
                FcmDeviceRequest("IOS", fid, old.environment, old.authorizationStatus)
            )
        }
        assertThat(worker.runOnce()).isEqualTo(1)
        assertThat(jobs.findById(job.id).orElseThrow().status).isEqualTo(PushJobStatus.CANCELLED)
        assertThat(cipher.decrypt(devices.findById(old.id).orElseThrow().tokenCiphertext)).isEqualTo(fid)
    }

    private fun respondFcm(job: PushJob, response: PushResponse, duringHttp: () -> Unit = {}) {
        val device = devices.findById(requireNotNull(job.deviceId)).orElseThrow()
        val token = cipher.decrypt(device.tokenCiphertext)
        val fallback = PushAttempt(
            job.id, 1, device.id, device.memberId, device.tokenHash, device.registeredAt,
            device.environment, device.topic, device.tokenCiphertext, job.payload, job.expiresAt, device.provider
        )
        `when`(fcm.configured()).thenReturn(true)
        Mockito.doAnswer {
            val attempt = it.getArgument<PushAttempt>(0)
            assertThat(attempt.jobId).isEqualTo(job.id)
            assertThat(attempt.provider).isEqualTo(device.provider)
            assertThat(it.getArgument<String>(1)).isEqualTo(token)
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse()
            duringHttp()
            response
        }.`when`(fcm).send(Mockito.any() ?: fallback, Mockito.anyString())
    }

    private fun respond(job: PushJob, response: PushResponse, duringHttp: () -> Unit = {}) {
        `when`(apns.send(
            PushDeviceEnvironment.SANDBOX, "test.bunch",
            cipher.decrypt(devices.findById(requireNotNull(job.deviceId)).orElseThrow().tokenCiphertext),
            job.id, job.payload, job.expiresAt
        )).thenAnswer {
            duringHttp()
            response
        }
    }

    private fun preference(memberId: Long, enabled: Boolean, categories: String) {
        jdbc.update(
            "INSERT INTO push_preferences(member_id, enabled, categories, updated_at) " +
                "VALUES (?, ?, ?::jsonb, CURRENT_TIMESTAMP)",
            memberId,
            enabled,
            categories
        )
    }

    private fun assertCancelledWithoutProvider(job: PushJob, reason: String) {
        val current = jobs.findById(job.id).orElseThrow()
        assertThat(current.status).isEqualTo(PushJobStatus.CANCELLED)
        assertThat(current.lastErrorCode).isEqualTo(reason)
        val device = devices.findById(requireNotNull(current.deviceId)).orElseThrow()
        org.mockito.Mockito.verify(apns, org.mockito.Mockito.never()).send(
            device.environment,
            device.topic,
            cipher.decrypt(device.tokenCiphertext),
            current.id,
            current.payload,
            current.expiresAt
        )
    }

    private fun fixture(
        createdAt: Instant = now,
        provider: PushProvider = PushProvider.APNS,
        type: NotificationType = NotificationType.MEMBER_JOINED,
        target: (memberId: Long, bunchId: Long) -> Map<String, Any?> = { _, bunchId ->
            mapOf("kind" to NotificationTargetKind.MEMBERS.name, "bunchId" to bunchId)
        }
    ): PushJob {
        val memberId = member()
        val bunchId = create(memberId).id
        val sid = UUID.randomUUID()
        sessions.save(sid.toString(), memberId, "worker-test", 3600)
        ownSessions += memberId to sid
        val token = UUID.randomUUID().toString().replace("-", "")
        val device = devices.saveAndFlush(PushDevice(
            installationId = UUID.randomUUID(), memberId = memberId, sessionId = sid,
            provider = provider, environment = PushDeviceEnvironment.SANDBOX, topic = "test.bunch",
            tokenCiphertext = cipher.encrypt(token), tokenHash = cipher.hash(token),
            authorizationStatus = PushAuthorizationStatus.AUTHORIZED, registeredAt = now
        ))
        val id = UUID.randomUUID()
        jobs.saveAndFlush(PushJob(
            id = id, deviceId = device.id, recipientMemberId = memberId, sessionId = sid,
            bunchId = bunchId, notificationId = null, dedupeKey = "worker:$id", type = type,
            payload = PushPayload(
                PushAps(PushAlert("제목", "내용")), id, type, target(memberId, bunchId)
            ),
            availableAt = now, expiresAt = createdAt.plus(Duration.ofHours(24)), createdAt = createdAt
        ))
        return jobs.findById(id).orElseThrow()
    }
}
