package com.bunch.admin

import com.bunch.admin.domain.AdminAccount
import com.bunch.admin.domain.AdminAccountRepository
import com.bunch.admin.application.AdminBunchSuspensionService
import com.bunch.admin.application.AdminMemberSuspensionService
import com.bunch.admin.application.AdminReportActionService
import com.bunch.auth.application.AuthService
import com.bunch.bunch.BunchIntegrationSupport
import com.bunch.social.domain.BunchReportReason
import com.bunch.bunch.domain.MembershipStatus
import com.bunch.bunch.domain.Visibility
import com.bunch.social.api.dto.BunchReportRequest
import com.bunch.social.application.BunchSocialService
import com.bunch.bunch.application.BunchSuspensionGuard
import com.bunch.bundle.domain.Bundle
import com.bunch.bundle.domain.BundleRepository
import com.bunch.bundle.domain.BundleStatus
import com.bunch.global.redis.RefreshTokenRepository
import com.bunch.member.application.MemberSuspensionGuard
import com.bunch.notification.domain.NotificationType
import com.bunch.push.domain.PushAuthorizationStatus
import com.bunch.push.domain.PushDevice
import com.bunch.push.domain.PushDeviceEnvironment
import com.bunch.push.domain.PushDeviceRepository
import com.bunch.push.domain.PushJob
import com.bunch.push.domain.PushJobRepository
import com.bunch.push.domain.PushJobStatus
import com.bunch.push.infra.ApnsResponse
import com.bunch.push.domain.PushAlert
import com.bunch.push.domain.PushAps
import com.bunch.push.api.dto.PushDeviceRegistrationRequest
import com.bunch.push.domain.PushPayload
import com.bunch.push.infra.ApnsClient
import com.bunch.push.infra.DeviceTokenCipher
import com.bunch.push.application.PushDeviceService
import com.bunch.push.infra.PushWorker
import com.bunch.report.domain.ModerationActionType
import com.bunch.report.domain.SuspensionPeriod
import com.bunch.report.infra.SuspensionExpiryPushSweeper
import com.bunch.social.api.dto.CreateSocialCommentRequest
import com.bunch.social.api.dto.SocialContentReportRequest
import com.bunch.social.application.SocialCommentService
import com.bunch.social.application.SocialContentReportService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.never
import org.mockito.Mockito.reset
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

@SpringBootTest(
    properties = [
        "notification.push.apns.sandbox-topic=com.bunch.test",
        "notification.push.device-encryption-key=BwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwc="
    ]
)
@ActiveProfiles("test")
class SuspensionPushIntegrationTest : BunchIntegrationSupport() {
    @Autowired
    private lateinit var reportActions: AdminReportActionService

    @Autowired
    private lateinit var bunchReleases: AdminBunchSuspensionService

    @Autowired
    private lateinit var memberReleases: AdminMemberSuspensionService

    @Autowired
    private lateinit var expirySweeper: SuspensionExpiryPushSweeper

    @Autowired
    private lateinit var pushWorker: PushWorker

    @Autowired
    private lateinit var pushDevices: PushDeviceService

    @Autowired
    private lateinit var auth: AuthService

    @Autowired
    private lateinit var bunchGuard: BunchSuspensionGuard

    @Autowired
    private lateinit var memberGuard: MemberSuspensionGuard

    @Autowired
    private lateinit var accounts: AdminAccountRepository

    @Autowired
    private lateinit var contentReports: SocialContentReportService

    @Autowired
    private lateinit var profileReports: BunchSocialService

    @Autowired
    private lateinit var comments: SocialCommentService

    @Autowired
    private lateinit var bundles: BundleRepository

    @Autowired
    private lateinit var devices: PushDeviceRepository

    @Autowired
    private lateinit var jobs: PushJobRepository

    @Autowired
    private lateinit var sessions: RefreshTokenRepository

    @Autowired
    private lateinit var cipher: DeviceTokenCipher

    @MockitoBean
    private lateinit var apns: ApnsClient

    @MockitoBean
    private lateinit var clock: Clock

    private var now: Instant = Instant.parse("2026-11-01T01:00:00Z")
    private var admin: AdminAccount? = null
    private val ownSessions = mutableListOf<Pair<Long, UUID>>()

    @BeforeEach
    fun setupClockAndApns() {
        now = Instant.parse("2026-11-01T01:00:00Z")
        `when`(clock.instant()).thenAnswer { now }
        `when`(clock.zone).thenReturn(ZoneOffset.UTC)
        `when`(apns.configured()).thenReturn(true)
        stubApns(ApnsResponse(200, null))
    }

    @AfterEach
    fun cleanupPushAndSuspensionData() {
        jdbc.update("DELETE FROM push_jobs")
        jdbc.update("DELETE FROM push_devices")
        jdbc.update("DELETE FROM push_preferences")
        jdbc.update("DELETE FROM moderation_actions")
        jdbc.update("DELETE FROM bunch_suspensions")
        jdbc.update("DELETE FROM member_suspensions")
        ownSessions.forEach { (memberId, sid) -> sessions.delete(sid.toString(), memberId) }
        ownSessions.clear()
        admin?.let(accounts::delete)
        admin = null
        reset(apns)
    }

    @Test
    fun `bunch timed suspension, permanent suspension, admin release, and expiry push target active members with exact copy`() {
        val owner = member()
        val member2 = member()
        val leftMember = member()
        val outsider = member()
        val bunch = create(owner, "퇴근런클럽")
        val invitation = issue(owner, bunch.id)
        join(member2, invitation)
        join(leftMember, invitation)
        jdbc.update(
            "UPDATE bunch_memberships SET status = ? WHERE bunch_id = ? AND member_id = ?",
            MembershipStatus.LEFT.name,
            bunch.id,
            leftMember
        )
        create(outsider, "다른번치")

        registerDevice(owner)
        registerDevice(member2)
        registerDevice(leftMember)
        registerDevice(outsider)

        val adminId = ensureAdmin().id
        val reporter = member()
        val reporterBunch = publicBunch(reporter)
        val firstReport = reportBunch(reporter, reporterBunch, bunch.id)

        reportActions.act(adminId, firstReport, ModerationActionType.SUSPEND, "메모", SuspensionPeriod.DAYS_30)

        val suspendedJobs = jobs.findAll().filter { it.type == NotificationType.BUNCH_SUSPENDED }
        assertThat(suspendedJobs.map { it.recipientMemberId }).containsExactlyInAnyOrder(owner, member2)
        assertThat(suspendedJobs).allSatisfy { job ->
            assertThat(job.bunchId).isEqualTo(bunch.id)
            assertThat(job.notificationId).isNull()
            assertThat(job.payload.notificationId).isNull()
            assertThat(job.payload.aps.alert.title).isEqualTo("번치 이용 정지 안내")
            assertThat(job.payload.aps.alert.body)
                .isEqualTo("퇴근런클럽 번치가 운영 정책 위반으로 2026.11.30까지 이용 정지됐어요.")
            assertThat(job.payload.target).containsEntry("kind", "BUNCH_SUSPENSION")
            assertThat((job.payload.target["bunchId"] as Number).toLong()).isEqualTo(bunch.id)
        }
        assertThat(count("notifications WHERE type = 'BUNCH_SUSPENDED'")).isZero()
        assertThat(pushWorker.runOnce()).isEqualTo(2)
        assertThat(jobs.findAll().filter { it.type == NotificationType.BUNCH_SUSPENDED })
            .allSatisfy { assertThat(it.status).isEqualTo(PushJobStatus.SENT) }

        // Expiry time releases access immediately even before the sweeper runs.
        val endsAt = SuspensionPeriod.DAYS_30.endsAt(now)!!
        now = endsAt
        assertThat(bunchGuard.active(bunch.id)).isNull()

        assertThat(expirySweeper.sweep()).isEqualTo(1)
        val expiredReleaseJobs = jobs.findAll().filter { it.type == NotificationType.BUNCH_SUSPENSION_RELEASED }
        assertThat(expiredReleaseJobs.map { it.recipientMemberId }).containsExactlyInAnyOrder(owner, member2)
        assertThat(expiredReleaseJobs).allSatisfy { job ->
            assertThat(job.bunchId).isEqualTo(bunch.id)
            assertThat(job.notificationId).isNull()
            assertThat(job.payload.aps.alert.title).isEqualTo("번치 이용 정지 해제 안내")
            assertThat(job.payload.aps.alert.body)
                .isEqualTo("퇴근런클럽 번치의 이용 정지가 풀렸어요. 지금부터 다시 이용할 수 있어요.")
            assertThat(job.payload.target).containsEntry("kind", "BUNCH_HOME")
            assertThat((job.payload.target["bunchId"] as Number).toLong()).isEqualTo(bunch.id)
        }
        assertThat(pushWorker.runOnce()).isEqualTo(2)

        // Permanent suspension and admin release.
        now = now.plusSeconds(60)
        val secondReport = reportBunch(reporter, reporterBunch, bunch.id)
        reportActions.act(adminId, secondReport, ModerationActionType.SUSPEND, null, SuspensionPeriod.PERMANENT)

        val permanentJobs = jobs.findAll()
            .filter { it.type == NotificationType.BUNCH_SUSPENDED && it.status == PushJobStatus.PENDING }
        assertThat(permanentJobs.map { it.recipientMemberId }).containsExactlyInAnyOrder(owner, member2)
        assertThat(permanentJobs).allSatisfy {
            assertThat(it.payload.aps.alert.body)
                .isEqualTo("퇴근런클럽 번치가 운영 정책 위반으로 영구 이용 정지됐어요.")
        }
        assertThat(pushWorker.runOnce()).isEqualTo(2)

        now = now.plusSeconds(60)
        bunchReleases.release(adminId, bunch.id)
        val adminReleaseJobs = jobs.findAll()
            .filter { it.type == NotificationType.BUNCH_SUSPENSION_RELEASED && it.status == PushJobStatus.PENDING }
        assertThat(adminReleaseJobs.map { it.recipientMemberId }).containsExactlyInAnyOrder(owner, member2)
        assertThat(adminReleaseJobs).allSatisfy {
            assertThat(it.payload.aps.alert.body)
                .isEqualTo("퇴근런클럽 번치의 이용 정지가 풀렸어요. 지금부터 다시 이용할 수 있어요.")
        }
        assertThat(pushWorker.runOnce()).isEqualTo(2)
        assertThat(
            count("notifications WHERE type IN ('BUNCH_SUSPENDED', 'BUNCH_SUSPENSION_RELEASED')")
        ).isZero()
    }

    @Test
    fun `member suspension without bunch membership sends null-bunchId pushes for timed, permanent, admin release, and expiry`() {
        val owner = member()
        val bunchId = publicBunch(owner)
        val bundleId = publishedBundle(owner, bunchId)
        val writer = member()
        val writerTempBunch = publicBunch(writer)
        val commentId = comments.create(
            writer,
            bundleId,
            UUID.randomUUID(),
            CreateSocialCommentRequest("신고될 댓글", null)
        ).id
        val comment2 = comments.create(
            writer,
            bundleId,
            UUID.randomUUID(),
            CreateSocialCommentRequest("두 번째 댓글", null)
        ).id
        // Leave the bunch so the writer has zero active bunch memberships.
        jdbc.update(
            "UPDATE bunch_memberships SET status = ? WHERE bunch_id = ? AND member_id = ?",
            MembershipStatus.LEFT.name,
            writerTempBunch,
            writer
        )

        val reporter = member()
        publicBunch(reporter)
        registerDevice(writer)
        registerDevice(reporter)

        val adminId = ensureAdmin().id
        val firstReport = reportComment(reporter, bundleId, commentId)
        reportActions.act(adminId, firstReport, ModerationActionType.SUSPEND, null, SuspensionPeriod.DAYS_30)

        val suspendedJobs = jobs.findAll().filter { it.type == NotificationType.MEMBER_SUSPENDED }
        assertThat(suspendedJobs).hasSize(1)
        val suspendedJob = suspendedJobs.single()
        assertThat(suspendedJob.recipientMemberId).isEqualTo(writer)
        assertThat(suspendedJob.bunchId).isNull()
        assertThat(suspendedJob.notificationId).isNull()
        assertThat(suspendedJob.payload.notificationId).isNull()
        assertThat(suspendedJob.payload.aps.alert.title).isEqualTo("이용 정지 안내")
        assertThat(suspendedJob.payload.aps.alert.body)
            .isEqualTo("운영 정책 위반으로 2026.11.30까지 BUNCH 이용이 정지됐어요.")
        assertThat(suspendedJob.payload.target).containsExactlyEntriesOf(mapOf("kind" to "MEMBER_SUSPENSION"))
        assertThat(pushWorker.runOnce()).isEqualTo(1)
        assertThat(jobs.findById(suspendedJob.id).orElseThrow().status).isEqualTo(PushJobStatus.SENT)

        // Advance past 30 days; guard releases access immediately, sweeper enqueues expiry push.
        now = SuspensionPeriod.DAYS_30.endsAt(now)!!
        assertThat(memberGuard.active(writer)).isNull()

        assertThat(expirySweeper.sweep()).isEqualTo(1)
        val expiredReleaseJob = jobs.findAll().single { it.type == NotificationType.MEMBER_SUSPENSION_RELEASED }
        assertThat(expiredReleaseJob.recipientMemberId).isEqualTo(writer)
        assertThat(expiredReleaseJob.bunchId).isNull()
        assertThat(expiredReleaseJob.notificationId).isNull()
        assertThat(expiredReleaseJob.payload.aps.alert.title).isEqualTo("이용 정지 해제 안내")
        assertThat(expiredReleaseJob.payload.aps.alert.body)
            .isEqualTo("이용 정지가 풀렸어요. 지금부터 다시 BUNCH를 이용할 수 있어요.")
        assertThat(expiredReleaseJob.payload.target).containsExactlyEntriesOf(mapOf("kind" to "APP_HOME"))
        assertThat(pushWorker.runOnce()).isEqualTo(1)
        assertThat(jobs.findById(expiredReleaseJob.id).orElseThrow().status).isEqualTo(PushJobStatus.SENT)

        // Permanent suspension and admin release.
        now = now.plusSeconds(60)
        val secondReport = reportComment(reporter, bundleId, comment2)
        reportActions.act(adminId, secondReport, ModerationActionType.SUSPEND, null, SuspensionPeriod.PERMANENT)

        val permanentJob = jobs.findAll()
            .single { it.type == NotificationType.MEMBER_SUSPENDED && it.status == PushJobStatus.PENDING }
        assertThat(permanentJob.payload.aps.alert.body)
            .isEqualTo("운영 정책 위반으로 BUNCH 이용이 영구 정지됐어요.")
        assertThat(pushWorker.runOnce()).isEqualTo(1)

        now = now.plusSeconds(60)
        memberReleases.release(adminId, writer)
        val adminReleaseJob = jobs.findAll()
            .single { it.type == NotificationType.MEMBER_SUSPENSION_RELEASED && it.status == PushJobStatus.PENDING }
        assertThat(adminReleaseJob.payload.aps.alert.body)
            .isEqualTo("이용 정지가 풀렸어요. 지금부터 다시 BUNCH를 이용할 수 있어요.")
        assertThat(pushWorker.runOnce()).isEqualTo(1)
        assertThat(count("notifications")).isZero()
    }

    @Test
    fun `suspended member still receives suspension and release pushes after 14-day Redis session expires, while normal push is cancelled`() {
        val owner = member()
        val bunchId = publicBunch(owner)
        val bundleId = publishedBundle(owner, bunchId)
        val writer = member()
        val writerBunchId = publicBunch(writer)
        val commentId = comments.create(
            writer,
            bundleId,
            UUID.randomUUID(),
            CreateSocialCommentRequest("정지 대상", null)
        ).id
        val reporter = member()
        publicBunch(reporter)
        val sid = registerDevice(writer)

        val adminId = ensureAdmin().id
        reportActions.act(
            adminId,
            reportComment(reporter, bundleId, commentId),
            ModerationActionType.SUSPEND,
            null,
            SuspensionPeriod.DAYS_30
        )

        // Simulate 14-day Redis refresh session expiration while the member is suspended for 30 days.
        sessions.delete(sid.toString(), writer)

        assertThat(pushWorker.runOnce()).isEqualTo(1)
        val suspendedJob = jobs.findAll().single { it.type == NotificationType.MEMBER_SUSPENDED }
        assertThat(suspendedJob.status).isEqualTo(PushJobStatus.SENT)

        now = SuspensionPeriod.DAYS_30.endsAt(now)!!
        assertThat(expirySweeper.sweep()).isEqualTo(1)
        assertThat(pushWorker.runOnce()).isEqualTo(1)
        val releaseJob = jobs.findAll().single { it.type == NotificationType.MEMBER_SUSPENSION_RELEASED }
        assertThat(releaseJob.status).isEqualTo(PushJobStatus.SENT)

        // Normal pushes must still be cancelled when the Redis session is expired.
        val device = devices.findAllByMemberId(writer).single()
        val normalJobId = UUID.randomUUID()
        jobs.saveAndFlush(
            PushJob(
                id = normalJobId,
                deviceId = device.id,
                recipientMemberId = writer,
                sessionId = sid,
                bunchId = writerBunchId,
                notificationId = null,
                dedupeKey = "normal:$normalJobId",
                type = NotificationType.MEMBER_JOINED,
                payload = PushPayload(
                    PushAps(PushAlert("새 멤버", "참여")),
                    normalJobId,
                    NotificationType.MEMBER_JOINED,
                    mapOf("kind" to "MEMBERS", "bunchId" to writerBunchId)
                ),
                availableAt = now,
                expiresAt = now.plus(Duration.ofHours(24)),
                createdAt = now
            )
        )

        assertThat(pushWorker.runOnce()).isZero()
        val normalJob = jobs.findById(normalJobId).orElseThrow()
        assertThat(normalJob.status).isEqualTo(PushJobStatus.CANCELLED)
        assertThat(normalJob.lastErrorCode).isEqualTo("SessionEnded")
    }

    @Test
    fun `all categories off still allows suspension pushes when master is on, while master off or denied OS permission blocks them`() {
        val owner = member()
        val bunchId = publicBunch(owner)
        val bundleId = publishedBundle(owner, bunchId)

        val allCategoriesOffMember = member().also { publicBunch(it) }
        val masterOffMember = member().also { publicBunch(it) }
        val deniedDeviceMember = member().also { publicBunch(it) }
        val reporter = member()
        publicBunch(reporter)

        registerDevice(allCategoriesOffMember, PushAuthorizationStatus.AUTHORIZED)
        registerDevice(masterOffMember, PushAuthorizationStatus.AUTHORIZED)
        registerDevice(deniedDeviceMember, PushAuthorizationStatus.DENIED)

        preference(
            allCategoriesOffMember,
            enabled = true,
            categories = """{"BUNDLE_NEWS":false,"MEMBER_ROLE":false,"FOLLOW":false,"REACTION":false}"""
        )
        preference(masterOffMember, enabled = false, categories = """{}""")

        val comment1 = comments.create(
            allCategoriesOffMember,
            bundleId,
            UUID.randomUUID(),
            CreateSocialCommentRequest("댓글1", null)
        ).id
        val comment2 = comments.create(
            masterOffMember,
            bundleId,
            UUID.randomUUID(),
            CreateSocialCommentRequest("댓글2", null)
        ).id
        val comment3 = comments.create(
            deniedDeviceMember,
            bundleId,
            UUID.randomUUID(),
            CreateSocialCommentRequest("댓글3", null)
        ).id

        val adminId = ensureAdmin().id
        reportActions.act(
            adminId,
            reportComment(reporter, bundleId, comment1),
            ModerationActionType.SUSPEND,
            null,
            SuspensionPeriod.DAYS_7
        )
        reportActions.act(
            adminId,
            reportComment(reporter, bundleId, comment2),
            ModerationActionType.SUSPEND,
            null,
            SuspensionPeriod.DAYS_7
        )
        reportActions.act(
            adminId,
            reportComment(reporter, bundleId, comment3),
            ModerationActionType.SUSPEND,
            null,
            SuspensionPeriod.DAYS_7
        )

        val createdJobs = jobs.findAll()
        assertThat(createdJobs.map { it.recipientMemberId }).containsExactly(allCategoriesOffMember)
        assertThat(pushWorker.runOnce()).isEqualTo(1)
        assertThat(jobs.findById(createdJobs.single().id).orElseThrow().status).isEqualTo(PushJobStatus.SENT)

        // Turning master off after queueing cancels pending release push before APNs.
        memberReleases.release(adminId, allCategoriesOffMember)
        jdbc.update("UPDATE push_preferences SET enabled = false WHERE member_id = ?", allCategoriesOffMember)
        assertThat(pushWorker.runOnce()).isZero()
        val cancelled = jobs.findAll().single { it.type == NotificationType.MEMBER_SUSPENSION_RELEASED }
        assertThat(cancelled.status).isEqualTo(PushJobStatus.CANCELLED)
        assertThat(cancelled.lastErrorCode).isEqualTo("RecipientUnavailable")
    }

    @Test
    fun `repeated sweeps, admin release vs sweep race, and deleted bunches never enqueue duplicate release jobs`() {
        val owner = member()
        val bunch = create(owner, "경합번치")
        val member2 = member()
        val bunch2 = create(member2, "삭제번치")
        registerDevice(owner)
        registerDevice(member2)

        val adminId = ensureAdmin().id
        val reporter = member()
        val reporterBunch = publicBunch(reporter)

        reportActions.act(
            adminId,
            reportBunch(reporter, reporterBunch, bunch.id),
            ModerationActionType.SUSPEND,
            null,
            SuspensionPeriod.DAYS_7
        )
        reportActions.act(
            adminId,
            reportBunch(reporter, reporterBunch, bunch2.id),
            ModerationActionType.SUSPEND,
            null,
            SuspensionPeriod.DAYS_7
        )
        pushWorker.runOnce()

        // Delete bunch2 while its suspension exists; expiry sweep marks it notified without queuing a release job.
        jdbc.update("DELETE FROM bunch_memberships WHERE bunch_id = ?", bunch2.id)
        jdbc.update("DELETE FROM bunches WHERE id = ?", bunch2.id)

        // Advance to expiry and sweep concurrently twice.
        now = SuspensionPeriod.DAYS_7.endsAt(now)!!
        val concurrentSweeps = concurrently(listOf({ expirySweeper.sweep() }, { expirySweeper.sweep() }))
        assertThat(concurrentSweeps).allSatisfy { assertThat(it.isSuccess).isTrue() }
        assertThat(concurrentSweeps.sumOf { it.getOrThrow() }).isEqualTo(2)
        assertThat(expirySweeper.sweep()).isZero()

        val releaseJobs = jobs.findAll().filter { it.type == NotificationType.BUNCH_SUSPENSION_RELEASED }
        assertThat(releaseJobs).hasSize(1)
        assertThat(releaseJobs.single().recipientMemberId).isEqualTo(owner)

        // Race admin release vs expiry sweep on a member suspension around expiry.
        val bundleId = publishedBundle(reporter, reporterBunch)
        val writer = member().also { publicBunch(it) }
        registerDevice(writer)
        val commentId = comments.create(
            writer,
            bundleId,
            UUID.randomUUID(),
            CreateSocialCommentRequest("경합 댓글", null)
        ).id
        reportActions.act(
            adminId,
            reportComment(reporter, bundleId, commentId),
            ModerationActionType.SUSPEND,
            null,
            SuspensionPeriod.DAYS_7
        )
        pushWorker.runOnce()

        // Move to 1 second before expiry while racing release() and sweep().
        now = SuspensionPeriod.DAYS_7.endsAt(now)!!.minusSeconds(1)
        val race = concurrently(
            listOf(
                { memberReleases.release(adminId, writer) },
                { expirySweeper.sweep() }
            )
        )
        assertThat(race[0].isSuccess).isTrue()
        assertThat(race[1].isSuccess).isTrue()
        now = now.plusSeconds(2)
        expirySweeper.sweep()

        val writerReleases = jobs.findAll().filter {
            it.type == NotificationType.MEMBER_SUSPENSION_RELEASED && it.recipientMemberId == writer
        }
        assertThat(writerReleases).hasSize(1)
    }

    @Test
    fun `APNs transient failure keeps suspension state intact and retries with existing 15-minute backoff`() {
        val owner = member()
        val bunch = create(owner, "재시도번치")
        registerDevice(owner)
        val adminId = ensureAdmin().id
        val reporter = member()
        val reporterBunch = publicBunch(reporter)

        stubApns(ApnsResponse(503, "ServiceUnavailable"))

        reportActions.act(
            adminId,
            reportBunch(reporter, reporterBunch, bunch.id),
            ModerationActionType.SUSPEND,
            null,
            SuspensionPeriod.DAYS_7
        )

        assertThat(pushWorker.runOnce()).isEqualTo(1)
        // Suspension remains active even though APNs failed.
        assertThat(bunchGuard.active(bunch.id)).isNotNull()

        val retrying = jobs.findAll().single { it.type == NotificationType.BUNCH_SUSPENDED }
        assertThat(retrying.status).isEqualTo(PushJobStatus.PENDING)
        assertThat(retrying.attempts).isEqualTo(1)
        assertThat(retrying.availableAt).isEqualTo(now.plus(Duration.ofMinutes(15)))

        // Before 15 minutes pass, worker does not retry.
        now = now.plus(Duration.ofMinutes(10))
        assertThat(pushWorker.runOnce()).isZero()

        // After 15 minutes pass, APNs 200 marks it SENT.
        now = now.plus(Duration.ofMinutes(5))
        stubApns(ApnsResponse(200, null))
        assertThat(pushWorker.runOnce()).isEqualTo(1)
        assertThat(jobs.findById(retrying.id).orElseThrow().status).isEqualTo(PushJobStatus.SENT)
    }

    @Test
    fun `logout and device token reassignment cancel pending suspension pushes and prevent delivery to wrong member`() {
        val owner = member()
        val bunchId = publicBunch(owner)
        val bundleId = publishedBundle(owner, bunchId)
        val writer = member().also { publicBunch(it) }
        val otherMember = member()
        val reporter = member()
        publicBunch(reporter)

        val sharedInstallation = UUID.randomUUID()
        val sharedToken = "aa11bb22cc33dd44"
        val writerSid = registerDeviceViaService(writer, sharedInstallation, sharedToken)

        val comment1 = comments.create(
            writer,
            bundleId,
            UUID.randomUUID(),
            CreateSocialCommentRequest("재귀속 테스트", null)
        ).id
        val adminId = ensureAdmin().id
        reportActions.act(
            adminId,
            reportComment(reporter, bundleId, comment1),
            ModerationActionType.SUSPEND,
            null,
            SuspensionPeriod.DAYS_7
        )

        val jobBeforeReassign = jobs.findAll().single { it.type == NotificationType.MEMBER_SUSPENDED }

        // Reassign the device token to another member; pending suspension job for writer must be cancelled.
        registerDeviceViaService(otherMember, sharedInstallation, sharedToken)
        assertThat(jobs.findById(jobBeforeReassign.id).orElseThrow().status).isEqualTo(PushJobStatus.CANCELLED)
        assertThat(pushWorker.runOnce()).isZero()
        verifyNoApnsSend()

        // Register a fresh device for writer, queue release push, then logout via AuthService.
        val newSid = registerDeviceViaService(writer, UUID.randomUUID(), "1122334455667788")
        memberReleases.release(adminId, writer)
        val releaseJob = jobs.findAll().single { it.type == NotificationType.MEMBER_SUSPENSION_RELEASED }

        auth.logout(writer.toString(), newSid.toString())

        val afterLogout = jobs.findById(releaseJob.id).orElseThrow()
        assertThat(afterLogout.status).isEqualTo(PushJobStatus.CANCELLED)
        assertThat(afterLogout.lastErrorCode).isEqualTo("SESSION_ENDED")
        assertThat(devices.findAllByMemberId(writer)).isEmpty()
        assertThat(pushWorker.runOnce()).isZero()
        verifyNoApnsSend()

        // After logout, a subsequent suspension enqueues zero jobs for writer.
        val comment2 = comments.create(
            writer,
            bundleId,
            UUID.randomUUID(),
            CreateSocialCommentRequest("로그아웃 후 댓글", null)
        ).id
        reportActions.act(
            adminId,
            reportComment(reporter, bundleId, comment2),
            ModerationActionType.SUSPEND,
            null,
            SuspensionPeriod.DAYS_7
        )
        assertThat(jobs.findAll().filter {
            it.type == NotificationType.MEMBER_SUSPENDED && it.status == PushJobStatus.PENDING
        }).isEmpty()
        assertThat(mockingDetails(apns).invocations.count { it.method.name == "send" }).isZero()
        assertThat(writerSid).isNotEqualTo(newSid)
    }

    private fun registerDevice(
        memberId: Long,
        authStatus: PushAuthorizationStatus = PushAuthorizationStatus.AUTHORIZED
    ): UUID {
        val sid = UUID.randomUUID()
        sessions.save(sid.toString(), memberId, "test-refresh-$sid", 3600)
        ownSessions += memberId to sid
        val token = UUID.randomUUID().toString().replace("-", "")
        devices.saveAndFlush(
            PushDevice(
                installationId = UUID.randomUUID(),
                memberId = memberId,
                sessionId = sid,
                environment = PushDeviceEnvironment.SANDBOX,
                topic = "com.bunch.test",
                tokenCiphertext = cipher.encrypt(token),
                tokenHash = cipher.hash(token),
                authorizationStatus = authStatus,
                registeredAt = now
            )
        )
        return sid
    }

    private fun registerDeviceViaService(
        memberId: Long,
        installationId: UUID,
        token: String
    ): UUID {
        val sid = UUID.randomUUID()
        sessions.save(sid.toString(), memberId, "test-refresh-$sid", 3600)
        ownSessions += memberId to sid
        pushDevices.register(
            memberId,
            sid,
            installationId,
            PushDeviceRegistrationRequest(
                deviceToken = token,
                environment = PushDeviceEnvironment.SANDBOX,
                authorizationStatus = PushAuthorizationStatus.AUTHORIZED
            )
        )
        return sid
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

    private fun ensureAdmin(): AdminAccount = admin ?: accounts.saveAndFlush(
        AdminAccount(username = "admin-${UUID.randomUUID()}", passwordHash = "not-used")
    ).also { admin = it }

    private fun publicBunch(ownerId: Long): Long = create(ownerId).id.also {
        jdbc.update("UPDATE bunches SET visibility = 'PUBLIC' WHERE id = ?", it)
    }

    private fun publishedBundle(ownerId: Long, bunchId: Long): Long = bundles.saveAndFlush(
        Bundle(
            bunchId = bunchId,
            createdBy = ownerId,
            status = BundleStatus.PUBLISHED,
            title = "신고 대상 번들",
            visibility = Visibility.PUBLIC,
            createdAt = now,
            publishedAt = now
        )
    ).id

    private fun reportBunch(reporter: Long, reporterBunch: Long, targetBunch: Long): Long {
        profileReports.report(reporter, reporterBunch, BunchReportRequest(targetBunch, BunchReportReason.SPAM))
        return jdbc.queryForObject(
            "SELECT s.id FROM report_snapshots s JOIN bunch_profile_reports r ON r.id = s.profile_report_id " +
                "WHERE r.target_bunch_id = ? ORDER BY s.id DESC LIMIT 1",
            Long::class.java,
            targetBunch
        )!!
    }

    private fun stubApns(response: ApnsResponse) {
        `when`(
            apns.send(
                anyArg(PushDeviceEnvironment.SANDBOX),
                anyArg(""),
                anyArg(""),
                anyArg(UUID(0, 0)),
                anyArg(
                    PushPayload(
                        PushAps(PushAlert("", "")),
                        UUID(0, 0),
                        NotificationType.MEMBER_SUSPENDED,
                        emptyMap()
                    )
                ),
                anyArg(Instant.EPOCH)
            )
        ).thenReturn(response)
    }

    private fun verifyNoApnsSend() {
        verify(apns, never()).send(
            anyArg(PushDeviceEnvironment.SANDBOX),
            anyArg(""),
            anyArg(""),
            anyArg(UUID(0, 0)),
            anyArg(
                PushPayload(
                    PushAps(PushAlert("", "")),
                    UUID(0, 0),
                    NotificationType.MEMBER_SUSPENDED,
                    emptyMap()
                )
            ),
            anyArg(Instant.EPOCH)
        )
    }

    private fun <T> anyArg(fallback: T): T {
        any<T>()
        return fallback
    }

    private fun reportComment(reporter: Long, bundleId: Long, commentId: Long): Long {
        contentReports.comment(reporter, bundleId, commentId, SocialContentReportRequest(BunchReportReason.SPAM, null))
        return jdbc.queryForObject(
            "SELECT s.id FROM report_snapshots s JOIN social_content_reports r ON r.id = s.content_report_id " +
                "WHERE r.target_kind = 'COMMENT' AND r.target_id = ? ORDER BY s.id DESC LIMIT 1",
            Long::class.java,
            commentId
        )!!
    }
}
