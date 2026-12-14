package com.bunch.report

import com.bunch.bunch.BunchIntegrationSupport
import com.bunch.social.domain.BunchReportReason
import com.bunch.bunch.domain.Visibility
import com.bunch.social.api.dto.BunchReportRequest
import com.bunch.social.application.BunchSocialService
import com.bunch.bundle.domain.Bundle
import com.bunch.bundle.domain.BundleRepository
import com.bunch.bundle.domain.BundleStatus
import com.bunch.member.application.MemberWithdrawalService
import com.bunch.report.infra.ReportSnapshotBackfill
import com.bunch.social.api.dto.CreateSocialCommentRequest
import com.bunch.social.api.dto.SocialContentReportRequest
import com.bunch.social.application.SocialCommentService
import com.bunch.social.application.SocialContentReportService
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@SpringBootTest
@ActiveProfiles("test")
class ReportSnapshotIntegrationTest : BunchIntegrationSupport() {
    @Autowired
    private lateinit var contentReports: SocialContentReportService

    @Autowired
    private lateinit var profileReports: BunchSocialService

    @Autowired
    private lateinit var comments: SocialCommentService

    @Autowired
    private lateinit var bundles: BundleRepository

    @Autowired
    private lateinit var backfill: ReportSnapshotBackfill

    @Autowired
    private lateinit var transaction: TransactionTemplate

    @Autowired
    private lateinit var mapper: ObjectMapper

    @Autowired
    private lateinit var withdrawal: MemberWithdrawalService

    @Test
    fun `a bundle report keeps the bundle after it is changed and deleted`() {
        val owner = member()
        val target = publicBunch(owner)
        val bundle = published(owner, target)
        jdbc.update("INSERT INTO bundle_participants (bundle_id, member_id, joined_at) VALUES (?, ?, now())",
            bundle.id, owner)
        val actor = member()
        val reporter = publicBunch(actor)

        val report = contentReports.bundle(actor, bundle.id, reason()).reportId
        jdbc.update("UPDATE bundles SET title = '바뀐 제목' WHERE id = ?", bundle.id)
        jdbc.update("DELETE FROM bundles WHERE id = ?", bundle.id)

        val snapshot = snapshot("content_report_id", report)
        assertThat(snapshot["target_kind"]).isEqualTo("BUNDLE")
        assertThat(snapshot["target_bunch_id"]).isEqualTo(target)
        assertThat(snapshot["target_bunch_name"]).isEqualTo(bunchName(target))
        assertThat(snapshot["reporter_bunch_name"]).isEqualTo(bunchName(reporter))
        assertThat(snapshot["backfilled"]).isEqualTo(false)
        val content = content(snapshot)
        assertThat(content["title"].asText()).isEqualTo("신고 대상")
        assertThat(content["photoCount"].asInt()).isZero()
        assertThat(members(snapshot)).containsExactlyInAnyOrder(
            "REPORTER" to actor,
            "PARTICIPANT" to owner
        )
    }

    @Test
    fun `a reply report keeps the reply, its parent and the number of the other replies`() {
        val owner = member()
        val bundle = published(owner, publicBunch(owner))
        val root = write(owner, bundle.id, "부모 댓글")
        val reply = write(owner, bundle.id, "신고할 답글", root)
        write(owner, bundle.id, "다른 답글", root)
        val actor = member()
        publicBunch(actor)

        val report = contentReports.comment(actor, bundle.id, reply, reason()).reportId
        comments.delete(owner, bundle.id, reply)

        val snapshot = snapshot("content_report_id", report)
        val content = content(snapshot)
        assertThat(content["text"].asText()).isEqualTo("신고할 답글")
        assertThat(content["reply"].asBoolean()).isTrue()
        assertThat(content["otherReplyCount"].asInt()).isEqualTo(1)
        assertThat(content["parent"]["text"].asText()).isEqualTo("부모 댓글")
        assertThat(content["bundle"]["title"].asText()).isEqualTo("신고 대상")
        assertThat(members(snapshot)).containsExactlyInAnyOrder(
            "REPORTER" to actor,
            "AUTHOR" to owner,
            "PARENT_AUTHOR" to owner
        )
    }

    @Test
    fun `a bunch report stays with its values when the bunches are gone`() {
        val owner = member()
        val target = publicBunch(owner)
        published(owner, target)
        val actor = member()
        val reporter = publicBunch(actor)
        val name = bunchName(target)
        val blocker = member()
        jdbc.update(
            "INSERT INTO bunch_blocks (blocker_bunch_id, blocked_bunch_id, created_by_member_id, created_at) " +
                "VALUES (?, ?, ?, now())",
            publicBunch(blocker),
            target,
            blocker
        )

        val report = profileReports.report(actor, reporter, BunchReportRequest(target, BunchReportReason.SPAM))
            .reportId
        jdbc.update("DELETE FROM bundles WHERE bunch_id IN (?, ?)", target, reporter)
        jdbc.update("DELETE FROM bunch_memberships WHERE bunch_id IN (?, ?)", target, reporter)
        jdbc.update("DELETE FROM bunch_invitations WHERE bunch_id IN (?, ?)", target, reporter)
        jdbc.update("DELETE FROM bunches WHERE id IN (?, ?)", target, reporter)

        assertThat(count("bunch_profile_reports")).isEqualTo(1)
        val snapshot = snapshot("profile_report_id", report)
        assertThat(snapshot["target_bunch_id"]).isEqualTo(target)
        assertThat(snapshot["target_bunch_name"]).isEqualTo(name)
        val content = content(snapshot)
        assertThat(content["introduction"].asText()).isEqualTo("함께 기록해요 📷")
        assertThat(content["visibility"].asText()).isEqualTo("PUBLIC")
        assertThat(content["memberCount"].asInt()).isEqualTo(1)
        assertThat(content["bundleCount"].asInt()).isEqualTo(1)
        assertThat(content["followerCount"].asInt()).isZero()
        assertThat(content["blockedByCount"].asInt()).isEqualTo(1)
        assertThat(members(snapshot)).containsExactlyInAnyOrder("REPORTER" to actor, "MAIN_ADMIN" to owner)
    }

    @Test
    fun `a withdrawal removes the nickname from a snapshot and keeps the reported text`() {
        val owner = member()
        val bundle = published(owner, publicBunch(owner))
        val author = member()
        publicBunch(author)
        val comment = write(author, bundle.id, "탈퇴할 사람의 댓글")
        val actor = member()
        publicBunch(actor)
        val report = contentReports.comment(actor, bundle.id, comment, reason()).reportId

        withdrawal.withdraw(author)

        val snapshot = snapshot("content_report_id", report)
        assertThat(content(snapshot)["text"].asText()).isEqualTo("탈퇴할 사람의 댓글")
        assertThat(nicknames(snapshot)["AUTHOR"]).isNull()
        assertThat(nicknames(snapshot)["REPORTER"]).isNotNull()
        assertThat(members(snapshot)).contains("AUTHOR" to author)
    }

    @Test
    fun `old reports are filled in once, also when the target is gone`() {
        val owner = member()
        val bundle = published(owner, publicBunch(owner))
        val actor = member()
        publicBunch(actor)
        val report = contentReports.bundle(actor, bundle.id, reason()).reportId
        jdbc.update("DELETE FROM report_snapshots")
        jdbc.update("DELETE FROM bundles WHERE id = ?", bundle.id)

        assertThat(backfill.run()).isEqualTo(1)
        assertThat(backfill.run()).isZero()

        val snapshot = snapshot("content_report_id", report)
        assertThat(snapshot["backfilled"]).isEqualTo(true)
        assertThat(content(snapshot).isEmpty).isTrue()
        assertThat(members(snapshot)).containsExactly("REPORTER" to actor)
    }

    @Test
    fun `a fill that runs while a member withdraws keeps no nickname of that member`() {
        val owner = member()
        val bundle = published(owner, publicBunch(owner))
        val author = member()
        publicBunch(author)
        val comment = write(author, bundle.id, "탈퇴할 사람의 댓글")
        val actor = member()
        publicBunch(actor)
        val report = contentReports.comment(actor, bundle.id, comment, reason()).reportId
        jdbc.update("DELETE FROM report_snapshots")
        val withdrawn = CountDownLatch(1)
        val commit = CountDownLatch(1)
        val threads = Executors.newFixedThreadPool(2)
        try {
            val withdrawalRun = threads.submit {
                transaction.executeWithoutResult {
                    withdrawal.withdraw(author)
                    withdrawn.countDown()
                    check(commit.await(10, TimeUnit.SECONDS))
                }
            }
            assertThat(withdrawn.await(10, TimeUnit.SECONDS)).isTrue()
            val fill = threads.submit { backfill.run() }
            // Long enough for a fill that does not wait to read the comment and finish.
            runCatching { fill.get(1, TimeUnit.SECONDS) }

            commit.countDown()
            withdrawalRun.get(10, TimeUnit.SECONDS)
            fill.get(10, TimeUnit.SECONDS)
        } finally {
            commit.countDown()
            threads.shutdownNow()
        }

        val snapshot = snapshot("content_report_id", report)
        assertThat(nicknames(snapshot)["AUTHOR"]).isNull()
    }

    private fun publicBunch(member: Long): Long = create(member).id.also {
        jdbc.update("UPDATE bunches SET visibility = 'PUBLIC' WHERE id = ?", it)
    }

    private fun published(
        owner: Long,
        bunch: Long
    ): Bundle {
        val now = Instant.now()
        return bundles.saveAndFlush(
            Bundle(
                bunchId = bunch,
                createdBy = owner,
                status = BundleStatus.PUBLISHED,
                title = "신고 대상",
                visibility = Visibility.PUBLIC,
                createdAt = now,
                publishedAt = now
            )
        )
    }

    private fun write(
        author: Long,
        bundle: Long,
        text: String,
        parent: Long? = null
    ): Long = comments.create(author, bundle, UUID.randomUUID(), CreateSocialCommentRequest(text, parent)).id

    private fun reason() = SocialContentReportRequest(BunchReportReason.SPAM, null)

    private fun bunchName(id: Long): String =
        jdbc.queryForObject("SELECT name FROM bunches WHERE id = ?", String::class.java, id)!!

    private fun snapshot(
        column: String,
        reportId: Long
    ): Map<String, Any?> = jdbc.queryForMap("SELECT * FROM report_snapshots WHERE $column = ?", reportId)

    private fun content(snapshot: Map<String, Any?>): JsonNode = mapper.readTree(snapshot["content"].toString())

    private fun members(snapshot: Map<String, Any?>): List<Pair<String, Long>> = jdbc.query(
        "SELECT role, member_id FROM report_snapshot_members WHERE snapshot_id = ?",
        { row, _ -> row.getString(1) to row.getLong(2) },
        snapshot["id"]
    )

    private fun nicknames(snapshot: Map<String, Any?>): Map<String, String?> = jdbc.query(
        "SELECT role, nickname FROM report_snapshot_members WHERE snapshot_id = ?",
        { row, _ -> row.getString(1) to row.getString(2) },
        snapshot["id"]
    ).toMap()
}
