package com.bunch.admin

import com.bunch.social.domain.BunchReportReason
import com.bunch.bunch.domain.Visibility
import com.bunch.bundle.domain.Bundle
import com.bunch.bundle.domain.BundleRepository
import com.bunch.bundle.domain.BundleStatus
import com.bunch.report.domain.ModerationRepository
import com.bunch.social.api.dto.CreateSocialCommentRequest
import com.bunch.social.api.dto.SocialContentReportRequest
import com.bunch.social.application.SocialCommentService
import com.bunch.social.application.SocialContentReportService
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdminSuspendedManagementIntegrationTest : AdminIntegrationSupport() {
    @Autowired
    private lateinit var mvc: MockMvc

    @Autowired
    private lateinit var mapper: ObjectMapper

    @Autowired
    private lateinit var contentReports: SocialContentReportService

    @Autowired
    private lateinit var comments: SocialCommentService

    @Autowired
    private lateinit var bundles: BundleRepository

    @Autowired
    private lateinit var moderation: ModerationRepository

    @Autowired
    private lateinit var transactions: PlatformTransactionManager

    @AfterEach
    fun removeOwnData() {
        jdbc.update("DELETE FROM moderation_actions")
        jdbc.update("DELETE FROM bunch_suspensions")
        jdbc.update("DELETE FROM member_suspensions")
    }

    @Test
    fun `only the members who were suspended are listed with their latest suspension`() {
        val scene = scene()
        val writer = scene.writer
        val comment = write(scene, "나쁜 댓글")
        reportComment(scene, comment)
        assertThat(read("/members")["items"]).isEmpty()

        act(commentReportNo(comment), "SUSPEND", "DAYS_30")

        val listed = read("/members")
        assertThat(listed["totalCount"].asLong()).isEqualTo(1)
        assertThat(listed["tabCounts"]["members"].asLong()).isEqualTo(1)
        assertThat(listed["tabCounts"]["bunches"].asLong()).isZero()
        val row = listed["items"][0]
        assertThat(row["memberId"].asLong()).isEqualTo(writer)
        assertThat(row["accountStatus"].asText()).isEqualTo("SUSPENDED")
        assertThat(row["period"].asText()).isEqualTo("DAYS_30")
        assertThat(row["reason"].asText()).isEqualTo("SPAM")
        assertThat(row["releasedAt"].isNull).isTrue()
        assertThat(row["bunchName"].isTextual).isTrue()
        assertThat(read("/members?status=RELEASED")["items"]).isEmpty()
        val nickname = row["nickname"].asText()
        assertThat(read("/members?query=$nickname")["items"]).hasSize(1)
        assertThat(read("/members?query=없는닉네임")["items"]).isEmpty()

        release("/members/$writer")

        val released = read("/members?status=RELEASED")["items"][0]
        assertThat(released["accountStatus"].asText()).isEqualTo("NORMAL")
        assertThat(released["releasedAt"].isNull).isFalse()
        assertThat(read("/members?status=SUSPENDED")["items"]).isEmpty()

        jdbc.update("UPDATE members SET account_status = 'WITHDRAWN', nickname = NULL WHERE id = ?", writer)
        val withdrawn = read("/members?status=RELEASED")["items"][0]
        assertThat(withdrawn["accountStatus"].asText()).isEqualTo("WITHDRAWN")
        assertThat(withdrawn["nickname"].isNull).isTrue()
    }

    @Test
    fun `those suspended now are ordered by the nearest end with those for good last`() {
        val first = member()
        val second = member()
        val third = member()
        memberSuspension(first, "PERMANENT", startedDaysAgo = 1, endsInDays = null)
        memberSuspension(second, "DAYS_30", startedDaysAgo = 3, endsInDays = 27)
        memberSuspension(third, "DAYS_7", startedDaysAgo = 2, endsInDays = 5)

        val soon = read("/members?status=SUSPENDED&sort=RELEASE_SOON")["items"]
        assertThat(soon.map { it["memberId"].asLong() }).containsExactly(third, second, first)
        val latest = read("/members")["items"]
        assertThat(latest.map { it["memberId"].asLong() }).containsExactly(first, third, second)
        fails("/members?sort=RELEASE_SOON")
        fails("/members?status=RELEASED&sort=RELEASE_SOON")
        fails("/members?page=0")
    }

    @Test
    fun `the detail of a member tells the reports they received and the history of their suspensions`() {
        val scene = scene()
        val hidden = write(scene, "첫 댓글")
        val dismissed = write(scene, "둘째 댓글")
        val removed = write(scene, "셋째 댓글")
        reportComment(scene, hidden)
        reportComment(scene, hidden)
        reportComment(scene, dismissed)
        reportComment(scene, removed)
        // Its writer deletes it, and the report is closed by itself.
        comments.delete(scene.writer, scene.bundle, removed)
        closeRemoved()
        act(commentReportNo(dismissed), "DISMISS")
        act(commentReportNo(hidden), "SUSPEND", "DAYS_7")

        val detail = read("/members/${scene.writer}")
        val counts = detail["reportCounts"]
        assertThat(counts["total"].asInt()).isEqualTo(4)
        assertThat(counts["actioned"].asInt()).isEqualTo(3)
        assertThat(counts["dismissed"].asInt()).isEqualTo(1)
        assertThat(counts["duplicate"].asInt()).isEqualTo(1)
        // Deleted before the suspension started, which is what is told while it lasts.
        assertThat(counts["selfDeleted"].asInt()).isEqualTo(1)
        assertThat(detail["accountStatus"].asText()).isEqualTo("SUSPENDED")
        assertThat(detail["suspensionCount"].asInt()).isEqualTo(1)
        assertThat(detail["bunches"][0]["role"].asText()).isEqualTo("OWNER")
        assertThat(detail["history"].map { it["type"].asText() }).containsExactly("SUSPEND")
        assertThat(detail["latestReport"]["content"].asText()).isEqualTo("셋째 댓글")
        assertThat(detail["latestReport"]["result"].asText()).isEqualTo("AUTHOR_DELETED")

        release("/members/${scene.writer}")

        val after = read("/members/${scene.writer}")
        assertThat(after["lastSuspension"]["releaseType"].asText()).isEqualTo("ADMIN")
        assertThat(after["history"].map { it["type"].asText() }).containsExactly("SUSPEND_RELEASE", "SUSPEND")
        // The count starts again from the release.
        assertThat(after["reportCounts"]["selfDeleted"].asInt()).isZero()
        assertThat(after["reportCounts"]["total"].asInt()).isEqualTo(4)
    }

    @Test
    fun `the received reports are filtered and read page by page`() {
        val scene = scene()
        val first = write(scene, "첫 댓글")
        val second = write(scene, "둘째 댓글")
        reportComment(scene, first)
        reportComment(scene, second)
        act(commentReportNo(first), "SUSPEND", "DAYS_7")
        val path = "/members/${scene.writer}/reports"

        val page = read("$path?size=1")
        assertThat(page["totalCount"].asInt()).isEqualTo(2)
        assertThat(page["statusCounts"]["ACTIONED"].asInt()).isEqualTo(2)
        assertThat(page["items"][0]["content"].asText()).isEqualTo("둘째 댓글")
        assertThat(page["items"][0]["result"].asText()).isEqualTo("SUSPENDED_BULK")
        assertThat(page["items"][0]["reporterNickname"].isTextual).isTrue()
        val next = read("$path?size=1&cursor=${page["nextCursor"].asText()}")
        assertThat(next["items"][0]["content"].asText()).isEqualTo("첫 댓글")
        assertThat(next["items"][0]["result"].asText()).isEqualTo("SUSPENDED")
        assertThat(next["items"][0]["period"].asText()).isEqualTo("DAYS_7")
        assertThat(next["nextCursor"].isNull).isTrue()

        assertThat(read("$path?status=DISMISSED")["items"]).isEmpty()
        assertThat(read("$path?reason=HARASSMENT")["items"]).isEmpty()
        assertThat(read("$path?status=ACTIONED&reason=SPAM")["items"]).hasSize(2)
        fails("$path?cursor=wrong")
        mvc.perform(get("/api/v1/admin/members/${scene.owner}/reports").cookie(adminCookie()))
            .andExpect(status().isNotFound)
    }

    @Test
    fun `a suspended bunch keeps how many bundles were counted and stays listed when it is deleted`() {
        val scene = scene()
        val more = (1..3).map { published(scene.owner, scene.bunch, "번들 $it") }
        more.forEach { contentReports.bundle(scene.reporter, it, reason()) }
        act(bundleReportNo(more[0]), "HIDE")
        act(bundleReportNo(more[1]), "HIDE")
        // One is deleted by the bunch itself.
        jdbc.update("DELETE FROM bundles WHERE id = ?", more[2])
        closeRemoved()
        contentReports.bundle(scene.reporter, scene.bundle, reason())
        act(bundleReportNo(scene.bundle), "SUSPEND", "PERMANENT")

        val detail = read("/bunches/${scene.bunch}")
        assertThat(detail["lastSuspension"]["cumulativeCount"].asInt()).isEqualTo(2)
        assertThat(detail["reportCounts"]["total"].asInt()).isEqualTo(4)
        assertThat(detail["reportCounts"]["selfDeleted"].asInt()).isEqualTo(1)
        assertThat(detail["status"].asText()).isEqualTo("SUSPENDED")
        assertThat(detail["memberCount"].asInt()).isEqualTo(1)
        assertThat(detail["latestReport"]["type"].asText()).isEqualTo("BUNDLE")
        assertThat(read("/bunches/${scene.bunch}/reports")["items"]).hasSize(4)
        val name = detail["name"].asText()
        assertThat(read("/bunches?query=$name")["items"][0]["adminNickname"].isTextual).isTrue()

        // What goes with the bunch is not what the bunch deleted. A suspended bunch cannot be reported from outside.
        release("/bunches/${scene.bunch}")
        contentReports.bundle(scene.reporter, published(scene.owner, scene.bunch, "남은 번들"), reason())
        jdbc.update("DELETE FROM bundles WHERE bunch_id = ?", scene.bunch)
        jdbc.update("DELETE FROM bunch_memberships WHERE bunch_id = ?", scene.bunch)
        jdbc.update("DELETE FROM bunches WHERE id = ?", scene.bunch)
        closeRemoved()

        val deleted = read("/bunches/${scene.bunch}")
        assertThat(deleted["deleted"].asBoolean()).isTrue()
        assertThat(deleted["name"].asText()).isEqualTo(name)
        // Counted again from the release, and what went with the bunch is not counted.
        assertThat(deleted["reportCounts"]["selfDeleted"].asInt()).isZero()
        assertThat(count("moderation_actions WHERE action = 'AUTHOR_DELETED' AND self_deleted")).isEqualTo(1)
        assertThat(count("moderation_actions WHERE action = 'AUTHOR_DELETED' AND NOT self_deleted")).isEqualTo(1)
        assertThat(read("/bunches")["items"][0]["name"].asText()).isEqualTo(name)
    }

    @Test
    fun `a suspension that is over by its time is told of as released`() {
        val owner = member()
        val bunch = publicBunch(owner)
        jdbc.update(
            "INSERT INTO bunch_suspensions (bunch_id, period, started_at, ends_at) " +
                "VALUES (?, 'DAYS_7', now() - interval '10 days', now() - interval '3 days')",
            bunch
        )

        assertThat(read("/bunches?status=RELEASED")["items"]).hasSize(1)
        assertThat(read("/bunches?status=SUSPENDED")["items"]).isEmpty()
        val detail = read("/bunches/$bunch")
        assertThat(detail["status"].asText()).isEqualTo("NORMAL")
        assertThat(detail["lastSuspension"]["releaseType"].asText()).isEqualTo("EXPIRED")
        assertThat(detail["lastSuspension"]["cumulativeCount"].isNull).isTrue()
        assertThat(detail["latestReport"].isNull).isTrue()
        assertThat(detail["history"].map { it["type"].asText() }).containsExactly("SUSPEND_RELEASE", "SUSPEND")
    }

    @Test
    fun `a member who withdrew while suspended stays suspended until the end and then moves to released`() {
        val forTime = member()
        val forGood = member()
        memberSuspension(forTime, "DAYS_7", startedDaysAgo = 2, endsInDays = 5)
        memberSuspension(forGood, "PERMANENT", startedDaysAgo = 2, endsInDays = null)
        jdbc.update(
            "UPDATE members SET account_status = 'WITHDRAWN', nickname = NULL WHERE id IN (?, ?)",
            forTime,
            forGood
        )

        val suspended = read("/members?status=SUSPENDED")["items"]
        assertThat(suspended.map { it["memberId"].asLong() }).containsExactlyInAnyOrder(forTime, forGood)
        assertThat(suspended.map { it["accountStatus"].asText() }.toSet()).containsExactly("WITHDRAWN")
        assertThat(read("/members?status=RELEASED")["items"]).isEmpty()

        // The time of the suspension for a time comes, and the one for good stays where it is.
        jdbc.update("UPDATE member_suspensions SET ends_at = now() - interval '1 minute' WHERE member_id = ?", forTime)

        val after = read("/members?status=SUSPENDED")["items"]
        assertThat(after.map { it["memberId"].asLong() }).containsExactly(forGood)
        val released = read("/members?status=RELEASED")["items"]
        assertThat(released.map { it["memberId"].asLong() }).containsExactly(forTime)
        assertThat(released[0]["accountStatus"].asText()).isEqualTo("WITHDRAWN")
    }

    @Test
    fun `only an administrator reads them`() {
        listOf("/members", "/bunches", "/members/1", "/bunches/1/reports").forEach {
            mvc.perform(get("/api/v1/admin$it")).andExpect(status().isUnauthorized)
        }
    }

    private fun scene(): Scene {
        val owner = member()
        val bunch = publicBunch(owner)
        val writer = member()
        publicBunch(writer)
        val reporter = member()
        publicBunch(reporter)

        return Scene(owner, bunch, published(owner, bunch, "대상 번들"), writer, reporter)
    }

    private fun publicBunch(member: Long): Long = create(member).id.also {
        jdbc.update("UPDATE bunches SET visibility = 'PUBLIC' WHERE id = ?", it)
    }

    private fun published(
        owner: Long,
        bunch: Long,
        title: String
    ): Long {
        val now = Instant.now()
        return bundles.saveAndFlush(
            Bundle(
                bunchId = bunch,
                createdBy = owner,
                status = BundleStatus.PUBLISHED,
                title = title,
                visibility = Visibility.PUBLIC,
                createdAt = now,
                publishedAt = now
            )
        ).id
    }

    private fun write(
        scene: Scene,
        text: String
    ): Long = comments.create(scene.writer, scene.bundle, UUID.randomUUID(), CreateSocialCommentRequest(text, null)).id

    private fun reportComment(
        scene: Scene,
        comment: Long
    ) {
        contentReports.comment(scene.reporter, scene.bundle, comment, reason())
    }

    private fun closeRemoved() {
        TransactionTemplate(transactions).executeWithoutResult {
            moderation.closeReportsOfRemovedContent(Instant.now().truncatedTo(ChronoUnit.MICROS))
        }
    }

    private fun memberSuspension(
        member: Long,
        period: String,
        startedDaysAgo: Int,
        endsInDays: Int?
    ) {
        jdbc.update(
            "INSERT INTO member_suspensions (member_id, period, started_at, ends_at) " +
                "VALUES (?, ?, now() - make_interval(days => ?), now() + make_interval(days => ?))",
            member,
            period,
            startedDaysAgo,
            endsInDays
        )
    }

    private fun reason() = SocialContentReportRequest(BunchReportReason.SPAM, null)

    private fun commentReportNo(commentId: Long): Long = reportNo("COMMENT", commentId)

    private fun bundleReportNo(bundleId: Long): Long = reportNo("BUNDLE", bundleId)

    private fun reportNo(
        kind: String,
        targetId: Long
    ): Long = jdbc.queryForObject(
        "SELECT s.id FROM report_snapshots s JOIN social_content_reports r ON r.id = s.content_report_id " +
            "WHERE r.target_kind = ? AND r.target_id = ? ORDER BY s.id DESC LIMIT 1",
        Long::class.java,
        kind,
        targetId
    )!!

    private fun act(
        number: Long,
        action: String,
        period: String? = null
    ) {
        mvc.perform(
            post("/api/v1/admin/reports/$number/actions")
                .cookie(adminCookie())
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(mapOf("action" to action, "period" to period)))
        ).andExpect(status().isOk)
    }

    private fun release(path: String) {
        mvc.perform(post("/api/v1/admin$path/suspension/release").cookie(adminCookie()))
            .andExpect(status().isOk)
    }

    private fun read(path: String): JsonNode {
        val response = mvc.perform(get("/api/v1/admin$path").cookie(adminCookie()))
            .andExpect(status().isOk)
            .andReturn()
            .response
        return mapper.readTree(response.getContentAsString(Charsets.UTF_8))["data"]
    }

    private fun fails(path: String) {
        mvc.perform(get("/api/v1/admin$path").cookie(adminCookie()))
            .andExpect(status().isBadRequest)
    }

    private data class Scene(
        val owner: Long,
        val bunch: Long,
        val bundle: Long,
        val writer: Long,
        val reporter: Long
    )
}
