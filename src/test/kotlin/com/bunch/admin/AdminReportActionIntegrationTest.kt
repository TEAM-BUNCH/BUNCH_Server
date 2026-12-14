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
import com.bunch.member.application.MemberWithdrawalService
import com.bunch.global.security.AdminSessionCookie
import com.bunch.global.security.AdminTokens
import com.bunch.notification.application.NotificationService
import com.bunch.report.infra.RemovedTargetReportSweeper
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
class AdminReportActionIntegrationTest : BunchIntegrationSupport() {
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
    private lateinit var comments: SocialCommentService

    @Autowired
    private lateinit var withdrawal: MemberWithdrawalService

    @Autowired
    private lateinit var bundles: BundleRepository

    @Autowired
    private lateinit var sweeper: RemovedTargetReportSweeper

    @Autowired
    private lateinit var profileReports: BunchSocialService

    @Autowired
    private lateinit var notifications: NotificationService

    private var admin: AdminAccount? = null
    private var token: String? = null

    @AfterEach
    fun removeAdmin() {
        jdbc.update("DELETE FROM moderation_actions")
        token?.let { sessions.delete(AdminTokens.hash(it)) }
        admin?.let(accounts::delete)
    }

    @Test
    fun `hiding covers only the reported reply and showing it again brings its text back`() {
        val scene = scene()
        report(scene, scene.reply)
        report(scene, scene.reply)
        val number = number()

        act(number, "HIDE", "내부 메모").andExpect(status().isOk)

        val replies = comments.list(scene.reporter, scene.bundle, scene.root).items
        assertThat(replies.single().hidden).isTrue()
        assertThat(replies.single().content).isEqualTo("운영 정책에 따라 숨겨진 답글이에요.")
        assertThat(replies.single().canReport).isTrue()
        val root = comments.list(scene.reporter, scene.bundle).items.single()
        assertThat(root.content).isEqualTo("부모 댓글")
        assertThat(root.replyCount).isEqualTo(1)
        // Every report of the target is handled at once.
        assertThat(statuses()).containsExactly("ACTIONED", "ACTIONED")
        val detail = detail(number)
        assertThat(detail["comment"]["comments"][1]["content"].asText()).isEqualTo("신고할 답글")
        assertThat(detail["comment"]["comments"][1]["hidden"].asBoolean()).isTrue()
        assertThat(detail["comment"]["comments"][1]["authorMemberId"].asLong()).isEqualTo(scene.owner)
        assertThat(detail["actions"][0]["action"].asText()).isEqualTo("HIDE")
        assertThat(detail["actions"][0]["memo"].asText()).isEqualTo("내부 메모")
        assertThat(detail["actions"][0]["reason"].asText()).isEqualTo("SPAM")

        unhide(number).andExpect(status().isOk)

        assertThat(comments.list(scene.reporter, scene.bundle, scene.root).items.single().content)
            .isEqualTo("신고할 답글")
        assertThat(statuses()).containsExactly("ACTIONED", "ACTIONED")
        assertThat(detail(number)["actions"].map { it["action"].asText() }).containsExactly("UNHIDE", "HIDE")
        unhide(number).expectError(ErrorCode.REPORT_STATE_CONFLICT)
    }

    @Test
    fun `a new report of a hidden comment brings it back to the received ones`() {
        val scene = scene()
        report(scene, scene.reply)
        act(number(), "HIDE").andExpect(status().isOk)

        // It can be reported as before (9.3.3 logic 4).
        report(scene, scene.reply)

        val number = number()
        // Opening the detail starts the review of the new report.
        assertThat(detail(number)["status"].asText()).isEqualTo("REVIEWING")
        assertThat(detail(number)["unhandledCount"].asInt()).isEqualTo(1)
        act(number, "DISMISS").andExpect(status().isOk)
        assertThat(detail(number)["comment"]["comments"][1]["hidden"].asBoolean()).isTrue()
    }

    @Test
    fun `a notification of a hidden comment keeps the notice after its writer deletes it`() {
        val scene = scene()
        // A comment of another bunch, which the members who made the bundle are told of.
        jdbc.update(
            "INSERT INTO bundle_participants (bundle_id, member_id, joined_at) VALUES (?, ?, now())",
            scene.bundle,
            scene.owner
        )
        val deleted = write(scene.reporter, scene.bundle, "알림에 담긴 댓글")
        val writer = member()
        publicBunch(writer)
        val withdrawn = write(writer, scene.bundle, "탈퇴한 사람의 댓글")
        val third = member()
        publicBunch(third)
        listOf(deleted, withdrawn).forEach {
            contentReports.comment(third, scene.bundle, it, reason())
            act(number(), "HIDE").andExpect(status().isOk)
        }
        val ownerBunch = jdbc.queryForObject(
            "SELECT bunch_id FROM bundles WHERE id = ?",
            Long::class.java,
            scene.bundle
        )!!

        comments.delete(scene.reporter, scene.bundle, deleted)
        withdrawal.withdraw(writer)

        assertThat(notifications.list(scene.owner, ownerBunch, 0, 20).items.map { it.body })
            .noneMatch { "알림에 담긴 댓글" in it || "탈퇴한 사람의 댓글" in it }
    }

    @Test
    fun `a notification of a hidden comment shows the notice until it is shown again`() {
        val scene = scene()
        // A comment of another bunch, which the members who made the bundle are told of.
        jdbc.update(
            "INSERT INTO bundle_participants (bundle_id, member_id, joined_at) VALUES (?, ?, now())",
            scene.bundle,
            scene.owner
        )
        val comment = write(scene.reporter, scene.bundle, "알림에 담긴 댓글")
        val third = member()
        publicBunch(third)
        contentReports.comment(third, scene.bundle, comment, reason())
        val ownerBunch = jdbc.queryForObject(
            "SELECT bunch_id FROM bundles WHERE id = ?",
            Long::class.java,
            scene.bundle
        )!!
        val body = { notifications.list(scene.owner, ownerBunch, 0, 20).items.map { it.body } }
        assertThat(body()).anyMatch { "알림에 담긴 댓글" in it }
        val number = number()

        act(number, "HIDE").andExpect(status().isOk)

        assertThat(body()).contains("운영 정책에 따라 숨겨진 댓글이에요.").noneMatch { "알림에 담긴 댓글" in it }

        unhide(number).andExpect(status().isOk)

        assertThat(body()).anyMatch { "알림에 담긴 댓글" in it }
    }

    @Test
    fun `deleting a parent keeps its replies and dismissing changes nothing`() {
        val scene = scene()
        report(scene, scene.root)
        report(scene, scene.reply)
        val rootNumber = number("COMMENT")
        val replyNumber = number("REPLY")

        act(rootNumber, "DELETE").andExpect(status().isOk)
        act(replyNumber, "DISMISS").andExpect(status().isOk)

        val root = comments.list(scene.reporter, scene.bundle).items.single()
        assertThat(root.deleted).isTrue()
        assertThat(root.content).isEqualTo("삭제된 댓글입니다")
        assertThat(comments.list(scene.reporter, scene.bundle, scene.root).items.single().content)
            .isEqualTo("신고할 답글")
        assertThat(statuses()).containsExactly("ACTIONED", "DISMISSED")
        act(rootNumber, "DISMISS").expectError(ErrorCode.REPORT_STATE_CONFLICT)
        act(replyNumber, "HIDE").expectError(ErrorCode.REPORT_STATE_CONFLICT)
    }

    @Test
    fun `hiding is noted with the reason reported most, and the latest of those as often`() {
        val scene = scene()
        val other = member()
        publicBunch(other)
        report(scene, scene.reply, BunchReportReason.HARASSMENT)
        report(scene, scene.reply, BunchReportReason.HARASSMENT)
        contentReports.comment(other, scene.bundle, scene.reply, reason(BunchReportReason.SPAM))
        val number = number()

        act(number, "HIDE").andExpect(status().isOk)

        assertThat(detail(number)["actions"][0]["reason"].asText()).isEqualTo("HARASSMENT")
        // As often reported: the one reported last.
        contentReports.comment(other, scene.bundle, scene.root, reason(BunchReportReason.SPAM))
        report(scene, scene.root, BunchReportReason.INAPPROPRIATE)
        val root = number("COMMENT")
        act(root, "DELETE").andExpect(status().isOk)
        assertThat(detail(root)["actions"][0]["reason"].asText()).isEqualTo("INAPPROPRIATE")
    }

    @Test
    fun `a new report after a dismissal is handled by itself`() {
        val scene = scene()
        report(scene, scene.reply)
        act(number(), "DISMISS").andExpect(status().isOk)

        report(scene, scene.reply)
        act(number(), "HIDE").andExpect(status().isOk)

        assertThat(statuses()).containsExactly("DISMISSED", "ACTIONED")
    }

    @Test
    fun `reports of a comment its writer deleted are closed once`() {
        val scene = scene()
        report(scene, scene.reply)
        val number = number()
        comments.delete(scene.owner, scene.bundle, scene.reply)

        sweeper.sweep()
        sweeper.sweep()

        assertThat(statuses()).containsExactly("ACTIONED")
        val actions = detail(number)["actions"]
        assertThat(actions.map { it["action"].asText() }).containsExactly("AUTHOR_DELETED")
        assertThat(
            jdbc.queryForObject("SELECT target_member_id FROM moderation_actions", Long::class.java)
        ).isEqualTo(scene.owner)
        act(number, "HIDE").expectError(ErrorCode.REPORT_STATE_CONFLICT)
    }

    @Test
    fun `reports of a deleted bundle and its comments are closed`() {
        val scene = scene()
        report(scene, scene.reply)
        contentReports.bundle(scene.reporter, scene.bundle, reason())
        jdbc.update("DELETE FROM bundles WHERE id = ?", scene.bundle)

        sweeper.sweep()

        assertThat(statuses()).containsExactly("ACTIONED", "ACTIONED")
        assertThat(count("moderation_actions")).isEqualTo(2)
    }

    @Test
    fun `wrong actions, long memos, other targets and other callers are refused`() {
        val scene = scene()
        report(scene, scene.reply)
        val target = jdbc.queryForObject(
            "SELECT bunch_id FROM bundles WHERE id = ?",
            Long::class.java,
            scene.bundle
        )!!
        val reporterBunch = jdbc.queryForObject(
            "SELECT bunch_id FROM bunch_memberships WHERE member_id = ?",
            Long::class.java,
            scene.reporter
        )!!
        profileReports.report(scene.reporter, reporterBunch, BunchReportRequest(target, BunchReportReason.SPAM))
        val reply = number("REPLY")

        act(reply, "UNHIDE").expectError(ErrorCode.INVALID_INPUT)
        act(reply, "HIDE", "가".repeat(201)).expectError(ErrorCode.INVALID_INPUT)
        // A reported bunch is not handled this way.
        act(number("BUNCH"), "HIDE").expectError(ErrorCode.INVALID_INPUT)
        act(999_999_999, "HIDE").expectError(ErrorCode.RESOURCE_NOT_FOUND)
        mvc.perform(
            post("/api/v1/admin/reports/$reply/actions")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"action":"HIDE"}""")
        ).andExpect(status().isUnauthorized)
        assertThat(statuses()).containsExactly("RECEIVED")
        act(reply, "HIDE", "가".repeat(200)).andExpect(status().isOk)
    }

    private data class Scene(
        val owner: Long,
        val bundle: Long,
        val root: Long,
        val reply: Long,
        val reporter: Long
    )

    private fun scene(): Scene {
        val owner = member()
        val now = Instant.now()
        val bundle = bundles.saveAndFlush(
            Bundle(
                bunchId = publicBunch(owner),
                createdBy = owner,
                status = BundleStatus.PUBLISHED,
                title = "신고 대상",
                visibility = Visibility.PUBLIC,
                createdAt = now,
                publishedAt = now
            )
        ).id
        val root = write(owner, bundle, "부모 댓글")
        val reply = write(owner, bundle, "신고할 답글", root)
        val reporter = member()
        publicBunch(reporter)

        return Scene(owner, bundle, root, reply, reporter)
    }

    private fun publicBunch(member: Long): Long = create(member).id.also {
        jdbc.update("UPDATE bunches SET visibility = 'PUBLIC' WHERE id = ?", it)
    }

    private fun write(
        author: Long,
        bundle: Long,
        text: String,
        parent: Long? = null
    ): Long = comments.create(author, bundle, UUID.randomUUID(), CreateSocialCommentRequest(text, parent)).id

    private fun report(
        scene: Scene,
        comment: Long,
        reason: BunchReportReason = BunchReportReason.SPAM
    ) = contentReports.comment(scene.reporter, scene.bundle, comment, reason(reason))

    private fun reason(reason: BunchReportReason = BunchReportReason.SPAM) = SocialContentReportRequest(reason, null)

    private fun statuses(): List<String> =
        jdbc.queryForList("SELECT status FROM social_content_reports ORDER BY id", String::class.java)

    private fun number(type: String? = null): Long {
        val query = if (type == null) "" else "?type=$type"
        return read("/api/v1/admin/reports$query")["items"].single()["reportNo"].asLong()
    }

    private fun detail(number: Long): JsonNode = read("/api/v1/admin/reports/$number")

    private fun act(
        number: Long,
        action: String,
        memo: String? = null
    ): ResultActions = mvc.perform(
        post("/api/v1/admin/reports/$number/actions")
            .cookie(adminCookie())
            .contentType(MediaType.APPLICATION_JSON)
            .content(mapper.writeValueAsString(mapOf("action" to action, "memo" to memo)))
    )

    private fun unhide(number: Long): ResultActions = mvc.perform(
        post("/api/v1/admin/reports/$number/unhide").cookie(adminCookie())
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
}
