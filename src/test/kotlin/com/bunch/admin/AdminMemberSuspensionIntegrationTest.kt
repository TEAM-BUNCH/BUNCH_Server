package com.bunch.admin

import com.bunch.social.domain.BunchReportReason
import com.bunch.bunch.domain.Visibility
import com.bunch.bundle.domain.Bundle
import com.bunch.bundle.domain.BundleRepository
import com.bunch.bundle.domain.BundleStatus
import com.bunch.global.exception.ErrorCode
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
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdminMemberSuspensionIntegrationTest : AdminIntegrationSupport() {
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
    private lateinit var transactionManager: PlatformTransactionManager

    @AfterEach
    fun removeOwnData() {
        jdbc.update("DELETE FROM moderation_actions")
        jdbc.update("DELETE FROM member_suspensions")
    }

    @Test
    fun `a reported comment hides and suspends its writer and closes the reports of their other comments`() {
        val scene = scene()
        val number = reportNo(scene.first)
        assertThat(read("/api/v1/admin/reports/$number/suspension-preview")["bulkCount"].asInt()).isEqualTo(1)

        act(number, "SUSPEND", "내부 메모", "DAYS_30").andExpect(status().isOk)

        // The reported comment is hidden, the other one is not, and the reports of both are handled.
        assertThat(hidden(scene.first)).isTrue()
        assertThat(hidden(scene.second)).isFalse()
        assertThat(statusOf(scene.first)).containsExactly("ACTIONED")
        assertThat(statusOf(scene.second)).containsExactly("ACTIONED")
        // What another member wrote is left as it is.
        assertThat(statusOf(scene.stranger)).containsExactly("RECEIVED")
        val open = jdbc.queryForMap("SELECT * FROM member_suspensions WHERE released_at IS NULL")
        assertThat(open["member_id"]).isEqualTo(scene.writer)
        assertThat(open["period"]).isEqualTo("DAYS_30")
        assertThat(open["reason"]).isEqualTo("SPAM")
        assertThat(open["memo"]).isEqualTo("내부 메모")
        val kinds = jdbc.queryForList(
            "SELECT action || ':' || target_kind || ':' || target_id FROM moderation_actions ORDER BY id",
            String::class.java
        )
        assertThat(kinds).contains("SUSPEND:COMMENT:${scene.first}", "SUSPEND_BULK:COMMENT:${scene.second}")
        val detail = read("/api/v1/admin/reports/$number")
        assertThat(detail["actions"].first { it["action"].asText() == "SUSPEND" }["period"].asText())
            .isEqualTo("DAYS_30")
        assertThat(detail["comment"]["authorSuspension"]["period"].asText()).isEqualTo("DAYS_30")
        assertThat(read("/api/v1/admin/reports/${reportNo(scene.second)}")["actions"].map { it["action"].asText() })
            .containsExactly("SUSPEND_BULK")
    }

    @Test
    fun `a writer who is suspended already is not suspended again until it is released`() {
        val scene = scene()
        act(reportNo(scene.first), "SUSPEND", null, "DAYS_7").andExpect(status().isOk)
        contentReports.comment(scene.reporter2, scene.bundle, scene.first, reason(BunchReportReason.HARASSMENT))

        // Also one for good cannot take the place of it (9.3.20 logic 2).
        act(reportNo(scene.first), "SUSPEND", null, "PERMANENT").expectError(ErrorCode.REPORT_STATE_CONFLICT)

        assertThat(count("member_suspensions")).isEqualTo(1)
        assertThat(statusOf(scene.first)).containsExactly("ACTIONED", "RECEIVED")
        release(scene.writer).andExpect(status().isOk)
        act(reportNo(scene.first), "SUSPEND", null, "PERMANENT").andExpect(status().isOk)

        assertThat(count("member_suspensions")).isEqualTo(2)
        val open = jdbc.queryForMap("SELECT * FROM member_suspensions WHERE released_at IS NULL")
        assertThat(open["period"]).isEqualTo("PERMANENT")
        assertThat(open["ends_at"]).isNull()
    }

    @Test
    fun `a writer whose suspension is over by its time can be suspended again`() {
        val scene = scene()
        act(reportNo(scene.first), "SUSPEND", null, "DAYS_7").andExpect(status().isOk)
        jdbc.update("UPDATE member_suspensions SET ends_at = now() - interval '1 minute'")
        contentReports.comment(scene.reporter2, scene.bundle, scene.first, reason(BunchReportReason.HARASSMENT))

        act(reportNo(scene.first), "SUSPEND", null, "DAYS_30").andExpect(status().isOk)

        assertThat(count("member_suspensions")).isEqualTo(2)
        assertThat(
            jdbc.queryForObject(
                "SELECT period FROM member_suspensions WHERE released_at IS NULL",
                String::class.java
            )
        ).isEqualTo("DAYS_30")
    }

    @Test
    fun `a suspension needs its period and a writer who withdrew cannot be suspended`() {
        val scene = scene()
        val number = reportNo(scene.first)

        act(number, "SUSPEND", null, null).expectError(ErrorCode.INVALID_INPUT)
        act(number, "HIDE", null, "DAYS_7").expectError(ErrorCode.INVALID_INPUT)
        act(number, "SUSPEND_BULK", null, null).expectError(ErrorCode.INVALID_INPUT)
        jdbc.update("UPDATE members SET account_status = 'WITHDRAWN' WHERE id = ?", scene.writer)

        act(number, "SUSPEND", null, "DAYS_7").expectError(ErrorCode.REPORT_STATE_CONFLICT)

        assertThat(count("member_suspensions")).isZero()
        assertThat(hidden(scene.first)).isFalse()
        assertThat(statusOf(scene.first)).containsExactly("RECEIVED")
    }

    @Test
    fun `an administrator releases the suspension of a member before its end`() {
        val scene = scene()
        act(reportNo(scene.first), "SUSPEND", null, "PERMANENT").andExpect(status().isOk)

        release(scene.writer).andExpect(status().isOk)

        assertThat(jdbc.queryForObject("SELECT released_by FROM member_suspensions", Long::class.javaObjectType))
            .isEqualTo(admin!!.id)
        assertThat(
            jdbc.queryForList(
                "SELECT action FROM moderation_actions WHERE target_kind = 'MEMBER'",
                String::class.java
            )
        ).containsExactly("SUSPEND_RELEASE")
        val after = read("/api/v1/admin/reports/${reportNo(scene.first)}")
        assertThat(after["comment"]["authorSuspension"].isNull).isTrue()
        // Nothing is left to release, and a member who is not there is not found.
        release(scene.writer).expectError(ErrorCode.REPORT_STATE_CONFLICT)
        release(Long.MAX_VALUE).expectError(ErrorCode.RESOURCE_NOT_FOUND)
        mvc.perform(post("/api/v1/admin/members/${scene.writer}/suspension/release"))
            .andExpect(status().isUnauthorized)
    }

    @Test
    fun `the suspension of a member who withdrew cannot be released and stays as it was`() {
        val scene = scene()
        act(reportNo(scene.first), "SUSPEND", null, "PERMANENT").andExpect(status().isOk)
        jdbc.update("UPDATE members SET account_status = 'WITHDRAWN' WHERE id = ?", scene.writer)

        release(scene.writer).expectError(ErrorCode.REPORT_STATE_CONFLICT)

        assertThat(jdbc.queryForObject("SELECT released_at IS NULL FROM member_suspensions", Boolean::class.java))
            .isTrue()
        assertThat(
            jdbc.queryForList(
                "SELECT action FROM moderation_actions WHERE action = 'SUSPEND_RELEASE'",
                String::class.java
            )
        ).isEmpty()
    }

    @Test
    fun `a release that meets a withdrawal in progress waits for it and is refused`() {
        val scene = scene()
        act(reportNo(scene.first), "SUSPEND", null, "PERMANENT").andExpect(status().isOk)
        val locked = CountDownLatch(1)
        val commit = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val withdrawal = executor.submit {
                TransactionTemplate(transactionManager).executeWithoutResult {
                    // The withdrawal locks the member's row first, as the real one does.
                    jdbc.queryForList("SELECT id FROM members WHERE id = ? FOR UPDATE", scene.writer)
                    jdbc.update("UPDATE members SET account_status = 'WITHDRAWN' WHERE id = ?", scene.writer)
                    locked.countDown()
                    check(commit.await(10, TimeUnit.SECONDS))
                }
            }
            check(locked.await(10, TimeUnit.SECONDS))
            val request = executor.submit<ResultActions> { release(scene.writer) }
            awaitDatabaseLock()
            assertThat(request.isDone).isFalse()

            commit.countDown()
            withdrawal.get(15, TimeUnit.SECONDS)
            request.get(15, TimeUnit.SECONDS).expectError(ErrorCode.REPORT_STATE_CONFLICT)
        } finally {
            commit.countDown()
            executor.shutdownNow()
            check(executor.awaitTermination(10, TimeUnit.SECONDS))
        }

        assertThat(jdbc.queryForObject("SELECT released_at IS NULL FROM member_suspensions", Boolean::class.java))
            .isTrue()
        assertThat(
            jdbc.queryForList(
                "SELECT action FROM moderation_actions WHERE action = 'SUSPEND_RELEASE'",
                String::class.java
            )
        ).isEmpty()
    }

    @Test
    fun `a suspension that has ended is not one any more`() {
        val scene = scene()
        act(reportNo(scene.first), "SUSPEND", null, "DAYS_7").andExpect(status().isOk)
        jdbc.update("UPDATE member_suspensions SET ends_at = now() - interval '1 minute'")

        val detail = read("/api/v1/admin/reports/${reportNo(scene.first)}")

        assertThat(detail["comment"]["authorSuspension"].isNull).isTrue()
        release(scene.writer).expectError(ErrorCode.REPORT_STATE_CONFLICT)
    }

    private fun scene(): Scene {
        val owner = member()
        val bunch = publicBunch(owner)
        val bundle = published(owner, bunch)
        val writer = member()
        publicBunch(writer)
        val first = write(writer, bundle, "신고할 댓글")
        val second = write(writer, bundle, "다른 댓글")
        val stranger = write(owner, bundle, "다른 사람의 댓글")
        val reporter = member()
        publicBunch(reporter)
        val reporter2 = member()
        publicBunch(reporter2)

        contentReports.comment(reporter, bundle, first, reason(BunchReportReason.SPAM))
        contentReports.comment(reporter, bundle, second, reason(BunchReportReason.SPAM))
        contentReports.comment(reporter, bundle, stranger, reason(BunchReportReason.SPAM))

        return Scene(bundle, writer, first, second, stranger, reporter2)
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

    private fun write(
        author: Long,
        bundle: Long,
        text: String
    ): Long = comments.create(author, bundle, UUID.randomUUID(), CreateSocialCommentRequest(text, null)).id

    private fun reason(reason: BunchReportReason) = SocialContentReportRequest(reason, null)

    private fun reportNo(commentId: Long): Long = jdbc.queryForObject(
        "SELECT s.id FROM report_snapshots s JOIN social_content_reports r ON r.id = s.content_report_id " +
            "WHERE r.target_kind = 'COMMENT' AND r.target_id = ? ORDER BY s.id DESC LIMIT 1",
        Long::class.java,
        commentId
    )!!

    private fun statusOf(commentId: Long): List<String> = jdbc.queryForList(
        "SELECT status FROM social_content_reports WHERE target_kind = 'COMMENT' AND target_id = ?",
        String::class.java,
        commentId
    )

    private fun hidden(commentId: Long): Boolean = jdbc.queryForObject(
        "SELECT hidden_at IS NOT NULL FROM social_comments WHERE id = ?",
        Boolean::class.java,
        commentId
    )!!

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

    private fun awaitDatabaseLock() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            val waiting = jdbc.queryForObject(
                """SELECT count(*) FROM pg_stat_activity
                    WHERE datname = current_database() AND wait_event_type = 'Lock'""",
                Long::class.java
            )!!
            if (waiting > 0) return
            Thread.sleep(10)
        }
        error("the release did not reach its database lock")
    }

    private fun release(member: Long): ResultActions = mvc.perform(
        post("/api/v1/admin/members/$member/suspension/release").cookie(adminCookie())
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

    private data class Scene(
        val bundle: Long,
        val writer: Long,
        val first: Long,
        val second: Long,
        val stranger: Long,
        val reporter2: Long
    )
}
