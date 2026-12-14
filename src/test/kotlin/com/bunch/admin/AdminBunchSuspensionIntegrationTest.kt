package com.bunch.admin

import com.bunch.admin.domain.AdminAccount
import com.bunch.admin.domain.AdminAccountRepository
import com.bunch.bunch.BunchIntegrationSupport
import com.bunch.social.domain.BunchReportReason
import com.bunch.bunch.domain.Visibility
import com.bunch.social.api.dto.BunchReportRequest
import com.bunch.social.application.BunchSocialService
import com.bunch.bundle.domain.Bundle
import com.bunch.bundle.domain.BundleRepository
import com.bunch.bundle.domain.BundleStatus
import com.bunch.global.exception.ErrorCode
import com.bunch.global.redis.AdminSessionRedisRepository
import com.bunch.global.security.AdminSessionCookie
import com.bunch.global.security.AdminTokens
import com.bunch.report.domain.SuspensionPeriod
import com.bunch.social.api.dto.CreateSocialCommentRequest
import com.bunch.social.api.dto.SocialContentReportRequest
import com.bunch.social.application.SocialCommentService
import com.bunch.social.application.SocialContentReportService
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.http.Cookie
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.Instant
import java.util.UUID

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdminBunchSuspensionIntegrationTest : BunchIntegrationSupport() {
    @Autowired
    private lateinit var mvc: MockMvc

    @Autowired
    private lateinit var mapper: ObjectMapper

    @Autowired
    private lateinit var accounts: AdminAccountRepository

    @Autowired
    private lateinit var sessions: AdminSessionRedisRepository

    @Autowired
    private lateinit var contentReports: SocialContentReportService

    @Autowired
    private lateinit var profileReports: BunchSocialService

    @Autowired
    private lateinit var comments: SocialCommentService

    @Autowired
    private lateinit var bundles: BundleRepository

    private var admin: AdminAccount? = null
    private var token: String? = null

    @AfterEach
    fun removeOwnData() {
        jdbc.update("DELETE FROM moderation_actions")
        jdbc.update("DELETE FROM bunch_suspensions")
        token?.let { sessions.delete(AdminTokens.hash(it)) }
        admin?.let(accounts::delete)
    }

    @Test
    fun `a reported bunch is suspended and the reports of it, its bundles and their comments are closed`() {
        val scene = scene()
        val bunchReport = reportNo("BUNCH", scene.bunch)
        assertThat(read("/api/v1/admin/reports/$bunchReport/suspension-preview")["bulkCount"].asInt()).isEqualTo(3)

        act(bunchReport, "SUSPEND", "내부 메모", "DAYS_7").andExpect(status().isOk)

        assertThat(statusOf("social_content_reports", scene.first)).containsExactly("ACTIONED")
        assertThat(statusOf("social_content_reports", scene.second)).containsExactly("ACTIONED")
        assertThat(statusOf("social_content_reports", scene.comment)).containsExactly("ACTIONED")
        assertThat(jdbc.queryForList("SELECT status FROM bunch_profile_reports", String::class.java))
            .containsExactly("ACTIONED")
        // What is of another bunch is left as it is.
        assertThat(statusOf("social_content_reports", scene.otherBundle)).containsExactly("RECEIVED")
        val open = jdbc.queryForMap("SELECT * FROM bunch_suspensions WHERE released_at IS NULL")
        assertThat(open["bunch_id"]).isEqualTo(scene.bunch)
        assertThat(open["period"]).isEqualTo("DAYS_7")
        assertThat(open["reason"]).isEqualTo("SPAM")
        assertThat(open["memo"]).isEqualTo("내부 메모")
        val startedAt = (open["started_at"] as java.sql.Timestamp).toInstant()
        val endsAt = (open["ends_at"] as java.sql.Timestamp).toInstant()
        assertThat(endsAt).isEqualTo(SuspensionPeriod.DAYS_7.endsAt(startedAt))

        val detail = read("/api/v1/admin/reports/$bunchReport")
        assertThat(detail["actions"].map { it["action"].asText() }).contains("SUSPEND")
        val suspend = detail["actions"].first { it["action"].asText() == "SUSPEND" }
        assertThat(suspend["period"].asText()).isEqualTo("DAYS_7")
        assertThat(detail["bunch"]["suspension"]["period"].asText()).isEqualTo("DAYS_7")
        val bundleDetail = read("/api/v1/admin/reports/${reportNo("BUNDLE", scene.first)}")
        assertThat(bundleDetail["actions"].map { it["action"].asText() }).containsExactly("SUSPEND_BULK")
        assertThat(bundleDetail["bundle"]["suspension"]["period"].asText()).isEqualTo("DAYS_7")
        assertThat(count("bundles WHERE id = ${scene.first}")).isEqualTo(1)
    }

    @Test
    fun `suspending for a reported bundle deletes it and closes the other reports of the bunch`() {
        val scene = scene()
        val number = reportNo("BUNDLE", scene.first)
        // The bunch report, the other bundle and the comment under it.
        assertThat(read("/api/v1/admin/reports/$number/suspension-preview")["bulkCount"].asInt()).isEqualTo(3)

        act(number, "SUSPEND", null, "DAYS_30").andExpect(status().isOk)

        assertThat(count("bundles WHERE id = ${scene.first}")).isZero()
        assertThat(count("bundles WHERE id = ${scene.second}")).isEqualTo(1)
        // The reports of the deleted bundle stay, as handled.
        assertThat(statusOf("social_content_reports", scene.first)).containsExactly("ACTIONED")
        assertThat(statusOf("social_content_reports", scene.comment))
            .containsExactly("ACTIONED")
        assertThat(jdbc.queryForList("SELECT status FROM bunch_profile_reports", String::class.java))
            .containsExactly("ACTIONED")
        assertThat(statusOf("social_content_reports", scene.otherBundle)).containsExactly("RECEIVED")
        val kinds = jdbc.queryForList(
            "SELECT action || ':' || target_kind FROM moderation_actions ORDER BY id",
            String::class.java
        )
        assertThat(kinds)
            .contains("SUSPEND:BUNDLE", "SUSPEND_BULK:BUNDLE", "SUSPEND_BULK:COMMENT", "SUSPEND_BULK:BUNCH")
        assertThat(kinds).doesNotContain("AUTHOR_DELETED:COMMENT")
        assertThat(jdbc.queryForObject("SELECT period FROM bunch_suspensions", String::class.java)).isEqualTo("DAYS_30")
    }

    @Test
    fun `a bunch that is suspended already is not suspended again until it is released`() {
        val scene = scene()
        act(reportNo("BUNCH", scene.bunch), "SUSPEND", null, "DAYS_7").andExpect(status().isOk)
        profileReports.report(
            scene.reporter2,
            scene.reporterBunch2,
            BunchReportRequest(scene.bunch, BunchReportReason.HARASSMENT)
        )

        // Also one for good cannot take the place of it (9.3.20 logic 2).
        act(reportNo("BUNCH", scene.bunch), "SUSPEND", null, "PERMANENT").expectError(ErrorCode.REPORT_STATE_CONFLICT)

        assertThat(count("bunch_suspensions")).isEqualTo(1)
        assertThat(jdbc.queryForList("SELECT status FROM bunch_profile_reports ORDER BY id", String::class.java))
            .containsExactly("ACTIONED", "RECEIVED")
        // It can be dismissed, and suspended again once the suspension is released.
        release(scene.bunch).andExpect(status().isOk)
        act(reportNo("BUNCH", scene.bunch), "SUSPEND", null, "PERMANENT").andExpect(status().isOk)

        assertThat(count("bunch_suspensions")).isEqualTo(2)
        val open = jdbc.queryForMap("SELECT * FROM bunch_suspensions WHERE released_at IS NULL")
        assertThat(open["period"]).isEqualTo("PERMANENT")
        assertThat(open["ends_at"]).isNull()
        assertThat(open["reason"]).isEqualTo("HARASSMENT")
    }

    @Test
    fun `a bunch whose suspension is over by its time can be suspended again`() {
        val scene = scene()
        act(reportNo("BUNCH", scene.bunch), "SUSPEND", null, "DAYS_7").andExpect(status().isOk)
        jdbc.update("UPDATE bunch_suspensions SET ends_at = now() - interval '1 minute'")
        profileReports.report(
            scene.reporter2,
            scene.reporterBunch2,
            BunchReportRequest(scene.bunch, BunchReportReason.HARASSMENT)
        )

        act(reportNo("BUNCH", scene.bunch), "SUSPEND", null, "DAYS_30").andExpect(status().isOk)

        assertThat(count("bunch_suspensions")).isEqualTo(2)
        assertThat(
            jdbc.queryForObject(
                "SELECT period FROM bunch_suspensions WHERE released_at IS NULL",
                String::class.java
            )
        ).isEqualTo("DAYS_30")
        // The time that was up is closed by itself, not by an administrator.
        assertThat(
            jdbc.queryForObject(
                "SELECT released_by FROM bunch_suspensions WHERE released_at IS NOT NULL",
                Long::class.javaObjectType
            )
        ).isNull()
    }

    @Test
    fun `a bunch report can be dismissed and the wrong requests are refused`() {
        val scene = scene()
        val bunchReport = reportNo("BUNCH", scene.bunch)
        val comment = reportNo("COMMENT", scene.comment)

        act(bunchReport, "SUSPEND", null, null).expectError(ErrorCode.INVALID_INPUT)
        act(bunchReport, "HIDE", null, null).expectError(ErrorCode.INVALID_INPUT)
        act(bunchReport, "DELETE", null, null).expectError(ErrorCode.INVALID_INPUT)
        act(bunchReport, "DISMISS", null, "DAYS_7").expectError(ErrorCode.INVALID_INPUT)
        act(comment, "SUSPEND_BULK", null, null).expectError(ErrorCode.INVALID_INPUT)
        mvc.perform(
            post("/api/v1/admin/reports/$bunchReport/unhide").cookie(adminCookie())
        ).andExpect(status().isBadRequest)
        assertThat(count("bunch_suspensions")).isZero()

        act(bunchReport, "DISMISS", "문제 없음", null).andExpect(status().isOk)

        assertThat(jdbc.queryForList("SELECT status FROM bunch_profile_reports", String::class.java))
            .containsExactly("DISMISSED")
        assertThat(count("bunch_suspensions")).isZero()
        assertThat(statusOf("social_content_reports", scene.first)).containsExactly("RECEIVED")
        act(bunchReport, "DISMISS", null, null).expectError(ErrorCode.REPORT_STATE_CONFLICT)
    }

    @Test
    fun `a bunch that is gone cannot be suspended`() {
        val scene = scene()
        val bunchReport = reportNo("BUNCH", scene.bunch)
        jdbc.update("DELETE FROM bundles WHERE bunch_id = ?", scene.bunch)
        jdbc.update("DELETE FROM bunch_memberships WHERE bunch_id = ?", scene.bunch)
        jdbc.update("DELETE FROM bunch_invitations WHERE bunch_id = ?", scene.bunch)
        jdbc.update("DELETE FROM bunches WHERE id = ?", scene.bunch)

        act(bunchReport, "SUSPEND", null, "DAYS_7").expectError(ErrorCode.REPORT_STATE_CONFLICT)

        assertThat(count("bunch_suspensions")).isZero()
    }

    @Test
    fun `an administrator releases a suspension before its end`() {
        val scene = scene()
        act(reportNo("BUNCH", scene.bunch), "SUSPEND", null, "PERMANENT").andExpect(status().isOk)

        release(scene.bunch).andExpect(status().isOk)

        assertThat(jdbc.queryForObject("SELECT released_by FROM bunch_suspensions", Long::class.javaObjectType))
            .isEqualTo(admin!!.id)
        val history = jdbc.queryForList(
            "SELECT action FROM moderation_actions WHERE target_kind = 'BUNCH' ORDER BY id",
            String::class.java
        )
        assertThat(history).contains("SUSPEND", "SUSPEND_RELEASE")
        val after = read("/api/v1/admin/reports/${reportNo("BUNCH", scene.bunch)}")
        assertThat(after["bunch"]["suspension"].isNull).isTrue()
        // Nothing is left to release, and a bunch that is not there is not found.
        release(scene.bunch).expectError(ErrorCode.REPORT_STATE_CONFLICT)
        release(Long.MAX_VALUE).expectError(ErrorCode.RESOURCE_NOT_FOUND)
        mvc.perform(post("/api/v1/admin/bunches/${scene.bunch}/suspension/release")).andExpect(status().isUnauthorized)
    }

    @Test
    fun `a suspension that has ended is not one any more`() {
        val scene = scene()
        act(reportNo("BUNCH", scene.bunch), "SUSPEND", null, "DAYS_7").andExpect(status().isOk)
        jdbc.update("UPDATE bunch_suspensions SET ends_at = now() - interval '1 minute'")

        assertThat(read("/api/v1/admin/reports/${reportNo("BUNCH", scene.bunch)}")["bunch"]["suspension"].isNull)
            .isTrue()
        release(scene.bunch).expectError(ErrorCode.REPORT_STATE_CONFLICT)
    }

    private fun scene(): Scene {
        val owner = member()
        val bunch = publicBunch(owner)
        val first = published(owner, bunch)
        val second = published(owner, bunch)
        val comment = comments.create(owner, second, UUID.randomUUID(), CreateSocialCommentRequest("신고할 댓글", null)).id
        val reporter = member()
        val reporterBunch = publicBunch(reporter)
        val reporter2 = member()
        val reporterBunch2 = publicBunch(reporter2)
        val other = member()
        val otherBundle = published(other, publicBunch(other))

        contentReports.bundle(reporter, first, reason(BunchReportReason.SPAM))
        contentReports.bundle(reporter, second, reason(BunchReportReason.OTHER))
        contentReports.comment(reporter, second, comment, reason(BunchReportReason.SPAM))
        contentReports.bundle(reporter, otherBundle, reason(BunchReportReason.SPAM))
        profileReports.report(reporter, reporterBunch, BunchReportRequest(bunch, BunchReportReason.SPAM))

        return Scene(bunch, first, second, comment, otherBundle, reporter2, reporterBunch2)
    }

    private fun publicBunch(member: Long): Long = create(member).id.also {
        jdbc.update("UPDATE bunches SET visibility = 'PUBLIC' WHERE id = ?", it)
    }

    private fun published(
        owner: Long,
        bunch: Long
    ): Long {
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
        ).id
    }

    // The reason OTHER asks for a text.
    private fun reason(reason: BunchReportReason) =
        SocialContentReportRequest(reason, if (reason == BunchReportReason.OTHER) "기타 사유예요" else null)

    private fun reportNo(
        kind: String,
        targetId: Long
    ): Long = if (kind == "BUNCH") {
        jdbc.queryForObject(
            "SELECT s.id FROM report_snapshots s JOIN bunch_profile_reports r ON r.id = s.profile_report_id " +
                "WHERE r.target_bunch_id = ? ORDER BY s.id DESC LIMIT 1",
            Long::class.java,
            targetId
        )!!
    } else {
        jdbc.queryForObject(
            "SELECT s.id FROM report_snapshots s JOIN social_content_reports r ON r.id = s.content_report_id " +
                "WHERE r.target_kind = ? AND r.target_id = ? ORDER BY s.id DESC LIMIT 1",
            Long::class.java,
            kind,
            targetId
        )!!
    }

    private fun statusOf(
        table: String,
        targetId: Long
    ): List<String> = jdbc.queryForList("SELECT status FROM $table WHERE target_id = ?", String::class.java, targetId)

    private fun act(
        number: Long,
        action: String,
        memo: String?,
        period: String?
    ): ResultActions = mvc.perform(
        post("/api/v1/admin/reports/$number/actions")
            .cookie(adminCookie())
            .contentType(MediaType.APPLICATION_JSON)
            .content(mapper.writeValueAsString(mapOf("action" to action, "memo" to memo, "period" to period)))
    )

    private fun release(bunch: Long): ResultActions = mvc.perform(
        post("/api/v1/admin/bunches/$bunch/suspension/release").cookie(adminCookie())
    )

    private fun ResultActions.expectError(error: ErrorCode) {
        andExpect(status().`is`(error.status)).andExpect(jsonPath("$.error.code").value(error.code))
    }

    private fun read(path: String): JsonNode {
        val response = mvc.perform(get(path).cookie(adminCookie()))
            .andExpect(status().isOk)
            .andReturn()
            .response
        return mapper.readTree(response.getContentAsString(Charsets.UTF_8))["data"]
    }

    private fun adminCookie(): Cookie {
        token?.let { return Cookie(AdminSessionCookie.NAME, it) }
        val account = accounts.saveAndFlush(
            AdminAccount(username = "admin-${UUID.randomUUID()}", passwordHash = "not-used")
        )
        val created = AdminTokens.generate()
        sessions.create(AdminTokens.hash(created), account.id)
        admin = account
        token = created
        return Cookie(AdminSessionCookie.NAME, created)
    }

    private data class Scene(
        val bunch: Long,
        val first: Long,
        val second: Long,
        val comment: Long,
        val otherBundle: Long,
        val reporter2: Long,
        val reporterBunch2: Long
    )
}
