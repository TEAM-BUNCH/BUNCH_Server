package com.bunch.report

import com.bunch.bunch.BunchIntegrationSupport
import com.bunch.social.domain.BunchReportReason
import com.bunch.bunch.domain.Visibility
import com.bunch.social.api.dto.BunchReportRequest
import com.bunch.social.application.BunchSocialService
import com.bunch.bundle.domain.Bundle
import com.bunch.bundle.domain.BundleRepository
import com.bunch.bundle.domain.BundleStatus
import com.bunch.report.infra.ReportRetentionPurger
import com.bunch.social.api.dto.CreateSocialCommentRequest
import com.bunch.social.api.dto.SocialContentReportRequest
import com.bunch.social.application.SocialCommentService
import com.bunch.social.application.SocialContentReportService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles
import java.sql.Timestamp
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

@SpringBootTest
@ActiveProfiles("test")
class ReportRetentionIntegrationTest : BunchIntegrationSupport() {
    @Autowired
    private lateinit var contentReports: SocialContentReportService

    @Autowired
    private lateinit var profileReports: BunchSocialService

    @Autowired
    private lateinit var comments: SocialCommentService

    @Autowired
    private lateinit var bundles: BundleRepository

    @Autowired
    private lateinit var purger: ReportRetentionPurger

    @BeforeEach
    fun removeHistoryOfOtherTests() {
        jdbc.update("DELETE FROM moderation_actions")
        jdbc.update("DELETE FROM bunch_suspensions")
        jdbc.update("DELETE FROM member_suspensions")
    }

    @Test
    fun `reports handled more than a year ago go with their snapshots and history`() {
        val scene = scene()
        val old = contentReports.bundle(scene.reporter, scene.bundle, reason()).reportId
        val comment = write(scene.owner, scene.bundle)
        val recent = contentReports.comment(scene.reporter, scene.bundle, comment, reason()).reportId
        val oldBunch = profileReports.report(
            scene.reporter,
            scene.reporterBunch,
            BunchReportRequest(scene.targetBunch, BunchReportReason.SPAM)
        ).reportId
        handle("social_content_reports", old, "ACTIONED", daysAgo = 367)
        handle("social_content_reports", recent, "DISMISSED", daysAgo = 300)
        handle("bunch_profile_reports", oldBunch, "DISMISSED", daysAgo = 367)
        act("BUNDLE", scene.bundle, daysAgo = 367)
        act("COMMENT", comment, daysAgo = 300)
        act("BUNCH", scene.targetBunch, daysAgo = 367)

        purger.purge()
        purger.purge()

        assertThat(ids("social_content_reports")).containsExactly(recent)
        assertThat(ids("bunch_profile_reports")).isEmpty()
        assertThat(count("report_snapshots")).isEqualTo(1)
        assertThat(actionKinds()).containsExactly("COMMENT")
    }

    @Test
    fun `a report that is not handled is kept and so is the history of its target`() {
        val scene = scene()
        val received = contentReports.bundle(scene.reporter, scene.bundle, reason()).reportId
        val reviewing = contentReports.bundle(scene.reporter, scene.bundle, reason()).reportId
        jdbc.update("UPDATE social_content_reports SET created_at = ?", at(900))
        jdbc.update("UPDATE social_content_reports SET status = 'REVIEWING' WHERE id = ?", reviewing)
        act("BUNDLE", scene.bundle, daysAgo = 900)

        purger.purge()

        assertThat(ids("social_content_reports")).containsExactlyInAnyOrder(received, reviewing)
        assertThat(actionKinds()).containsExactly("BUNDLE")
    }

    @Test
    fun `reports of a hidden bundle or comment are kept while it can be shown again`() {
        val scene = scene()
        val ofBundle = contentReports.bundle(scene.reporter, scene.bundle, reason()).reportId
        val comment = write(scene.owner, scene.bundle)
        val ofComment = contentReports.comment(scene.reporter, scene.bundle, comment, reason()).reportId
        handle("social_content_reports", ofBundle, "ACTIONED", daysAgo = 400)
        handle("social_content_reports", ofComment, "ACTIONED", daysAgo = 400)
        jdbc.update("UPDATE bundles SET hidden_at = now() WHERE id = ?", scene.bundle)
        jdbc.update("UPDATE social_comments SET hidden_at = now() WHERE id = ?", comment)

        purger.purge()

        assertThat(ids("social_content_reports")).containsExactlyInAnyOrder(ofBundle, ofComment)

        jdbc.update("UPDATE bundles SET hidden_at = NULL WHERE id = ?", scene.bundle)
        // A hidden comment its writer deleted cannot be shown again.
        comments.delete(scene.owner, scene.bundle, comment)
        purger.purge()

        assertThat(ids("social_content_reports")).isEmpty()
    }

    @Test
    fun `the suspensions of a bunch go a year after its last one ended and not before`() {
        // Replaced and then over by its time more than a year ago: all of them go.
        forBunch(9001, startedDaysAgo = 500, endsDaysAgo = 493, releasedDaysAgo = 490)
        forBunch(9001, startedDaysAgo = 490, endsDaysAgo = 461)
        // The last one ended recently, so the older one stays with it.
        forBunch(9002, startedDaysAgo = 520, endsDaysAgo = 513, releasedDaysAgo = 510)
        forBunch(9002, startedDaysAgo = 130, endsDaysAgo = 100)
        // One for good has no end.
        forBunch(9003, startedDaysAgo = 600, endsDaysAgo = null)
        // Released early more than a year ago, although its time had not come to an end then.
        forBunch(9004, startedDaysAgo = 430, endsDaysAgo = 401, releasedDaysAgo = 405)
        // Released early recently.
        forBunch(9005, startedDaysAgo = 40, endsDaysAgo = -50, releasedDaysAgo = 20)
        val gone = member()
        val kept = member()
        val forGood = member()
        suspension("member_suspensions", "member_id", gone, startedDaysAgo = 430, endsDaysAgo = 400)
        suspension("member_suspensions", "member_id", kept, startedDaysAgo = 60, endsDaysAgo = 30)
        suspension("member_suspensions", "member_id", forGood, startedDaysAgo = 700, endsDaysAgo = null)

        purger.purge()
        purger.purge()

        assertThat(ids("bunch_suspensions", "bunch_id")).containsExactlyInAnyOrder(9002L, 9002L, 9003L, 9005L)
        assertThat(ids("member_suspensions", "member_id")).containsExactlyInAnyOrder(kept, forGood)
    }

    @Test
    fun `a suspension for good of a member who withdrew goes a year after the withdrawal was seen`() {
        val withdrawn = member()
        val stays = member()
        suspension("member_suspensions", "member_id", withdrawn, startedDaysAgo = 700, endsDaysAgo = null)
        suspension("member_suspensions", "member_id", stays, startedDaysAgo = 700, endsDaysAgo = null)
        jdbc.update("UPDATE members SET account_status = 'WITHDRAWN' WHERE id = ?", withdrawn)

        // The withdrawal is noted the first time it is seen, and the suspension is kept for a year from then.
        purger.purge()

        assertThat(ids("member_suspensions", "member_id")).containsExactlyInAnyOrder(withdrawn, stays)
        assertThat(
            jdbc.queryForObject(
                "SELECT withdrawn_seen_at IS NOT NULL FROM member_suspensions WHERE member_id = ?",
                Boolean::class.java,
                withdrawn
            )
        ).isTrue()
        assertThat(
            jdbc.queryForObject(
                "SELECT withdrawn_seen_at IS NULL FROM member_suspensions WHERE member_id = ?",
                Boolean::class.java,
                stays
            )
        ).isTrue()

        jdbc.update("UPDATE member_suspensions SET withdrawn_seen_at = ? WHERE member_id = ?", at(366), withdrawn)
        purger.purge()

        assertThat(ids("member_suspensions", "member_id")).containsExactly(stays)
    }

    private fun scene(): Scene {
        val owner = member()
        val target = publicBunch(owner)
        val now = Instant.now()
        val bundle = bundles.saveAndFlush(
            Bundle(
                bunchId = target,
                createdBy = owner,
                status = BundleStatus.PUBLISHED,
                title = "신고 대상",
                visibility = Visibility.PUBLIC,
                createdAt = now,
                publishedAt = now
            )
        )
        val reporter = member()

        return Scene(owner, target, bundle.id, reporter, publicBunch(reporter))
    }

    private fun publicBunch(member: Long): Long = create(member).id.also {
        jdbc.update("UPDATE bunches SET visibility = 'PUBLIC' WHERE id = ?", it)
    }

    private fun write(
        author: Long,
        bundle: Long
    ): Long = comments.create(author, bundle, UUID.randomUUID(), CreateSocialCommentRequest("신고할 댓글", null)).id

    private fun reason() = SocialContentReportRequest(BunchReportReason.SPAM, null)

    private fun handle(
        table: String,
        reportId: Long,
        status: String,
        daysAgo: Long
    ) {
        jdbc.update("UPDATE $table SET status = ?, reviewed_at = ? WHERE id = ?", status, at(daysAgo), reportId)
    }

    private fun act(
        kind: String,
        targetId: Long,
        daysAgo: Long
    ) {
        jdbc.update(
            "INSERT INTO moderation_actions (action, target_kind, target_id, created_at) VALUES (?, ?, ?, ?)",
            "DISMISS",
            kind,
            targetId,
            at(daysAgo)
        )
    }

    private fun at(daysAgo: Long): Timestamp = Timestamp.from(Instant.now().minus(daysAgo, ChronoUnit.DAYS))

    private fun forBunch(
        bunch: Long,
        startedDaysAgo: Long,
        endsDaysAgo: Long?,
        releasedDaysAgo: Long? = null
    ) = suspension("bunch_suspensions", "bunch_id", bunch, startedDaysAgo, endsDaysAgo, releasedDaysAgo)

    private fun suspension(
        table: String,
        owner: String,
        ownerId: Long,
        startedDaysAgo: Long,
        endsDaysAgo: Long?,
        releasedDaysAgo: Long? = null
    ) {
        jdbc.update(
            "INSERT INTO $table ($owner, period, started_at, ends_at, released_at) VALUES (?, ?, ?, ?, ?)",
            ownerId,
            if (endsDaysAgo == null) "PERMANENT" else "DAYS_7",
            at(startedDaysAgo),
            endsDaysAgo?.let(::at),
            releasedDaysAgo?.let(::at)
        )
    }

    private fun ids(
        table: String,
        owner: String
    ): List<Long> = jdbc.queryForList("SELECT $owner FROM $table", Long::class.javaObjectType)

    private fun ids(table: String): List<Long> = jdbc.queryForList("SELECT id FROM $table", Long::class.javaObjectType)

    private fun actionKinds(): List<String> =
        jdbc.queryForList("SELECT target_kind FROM moderation_actions", String::class.java)

    private data class Scene(
        val owner: Long,
        val targetBunch: Long,
        val bundle: Long,
        val reporter: Long,
        val reporterBunch: Long
    )
}
