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
import com.bunch.member.application.MemberWithdrawalService
import com.bunch.report.infra.RemovedTargetReportSweeper
import com.bunch.global.redis.AdminSessionRedisRepository
import com.bunch.global.security.AdminSessionCookie
import com.bunch.global.security.AdminTokens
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
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.Instant
import java.util.UUID

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdminReportQueryIntegrationTest : BunchIntegrationSupport() {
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
    private lateinit var withdrawal: MemberWithdrawalService

    @Autowired
    private lateinit var sweeper: RemovedTargetReportSweeper

    @Autowired
    private lateinit var bundles: BundleRepository

    private var admin: AdminAccount? = null
    private var token: String? = null

    @AfterEach
    fun removeAdmin() {
        jdbc.update("DELETE FROM moderation_actions")
        token?.let { sessions.delete(AdminTokens.hash(it)) }
        admin?.let(accounts::delete)
    }

    @Test
    fun `reports of one target are one row and the badge counts the reports`() {
        val scene = scene()
        contentReports.comment(scene.reporter, scene.bundle.id, scene.reply, reason(BunchReportReason.SPAM))
        contentReports.comment(scene.reporter, scene.bundle.id, scene.reply, reason(BunchReportReason.HARASSMENT))
        contentReports.bundle(scene.reporter, scene.bundle.id, reason(BunchReportReason.SPAM))

        val list = read("/api/v1/admin/reports")

        assertThat(list["totalCount"].asInt()).isEqualTo(2)
        assertThat(list["statusCounts"]["RECEIVED"].asInt()).isEqualTo(2)
        assertThat(list["statusCounts"]["ACTIONED"].asInt()).isZero()
        val latest = list["items"][0]
        assertThat(latest["type"].asText()).isEqualTo("BUNDLE")
        assertThat(latest["preview"]["bundleTitle"].asText()).isEqualTo("신고 대상")
        assertThat(latest["authorNickname"].isNull).isTrue()
        val reply = list["items"][1]
        assertThat(reply["type"].asText()).isEqualTo("REPLY")
        assertThat(reply["reportCount"].asInt()).isEqualTo(2)
        assertThat(reply["reason"].asText()).isEqualTo("HARASSMENT")
        assertThat(reply["preview"]["text"].asText()).isEqualTo("신고할 답글")
        assertThat(reply["authorNickname"].asText()).isEqualTo(nickname(scene.owner))
        // Three reports, two targets.
        assertThat(read("/api/v1/admin/reports/pending-count")["count"].asInt()).isEqualTo(3)
    }

    @Test
    fun `the state of a row follows its reports and a new report brings it back`() {
        val scene = scene()
        val first = contentReports.bundle(scene.reporter, scene.bundle.id, reason()).reportId
        jdbc.update("UPDATE social_content_reports SET status = 'DISMISSED', reviewed_at = now() WHERE id = ?", first)

        assertThat(read("/api/v1/admin/reports")["totalCount"].asInt()).isZero()
        assertThat(read("/api/v1/admin/reports?status=DISMISSED")["totalCount"].asInt()).isEqualTo(1)

        contentReports.bundle(scene.reporter, scene.bundle.id, reason())

        assertThat(read("/api/v1/admin/reports?status=DISMISSED")["totalCount"].asInt()).isZero()
        val row = read("/api/v1/admin/reports")["items"].single()
        assertThat(row["reportCount"].asInt()).isEqualTo(2)
        assertThat(read("/api/v1/admin/reports/pending-count")["count"].asInt()).isEqualTo(1)
    }

    @Test
    fun `the list is narrowed by type, reason and search and ordered and paged`() {
        val scene = scene()
        contentReports.comment(scene.reporter, scene.bundle.id, scene.root, reason(BunchReportReason.SPAM))
        contentReports.comment(scene.reporter, scene.bundle.id, scene.reply, reason(BunchReportReason.HARASSMENT))
        profileReports.report(
            scene.reporter,
            scene.reporterBunch,
            BunchReportRequest(scene.targetBunch, BunchReportReason.SPAM)
        )

        assertThat(types("type=COMMENT")).containsExactly("COMMENT")
        assertThat(types("type=REPLY")).containsExactly("REPLY")
        assertThat(types("reason=SPAM")).containsExactly("BUNCH", "COMMENT")
        assertThat(types("reason=SPAM&type=BUNCH")).containsExactly("BUNCH")
        assertThat(types("sort=OLDEST")).containsExactly("COMMENT", "REPLY", "BUNCH")
        assertThat(types("page=2&size=2")).containsExactly("COMMENT")
        // A bunch has no author, so the name of the member finds the comments only.
        assertThat(types("query=${nickname(scene.owner)}")).containsExactly("REPLY", "COMMENT")
        assertThat(types("query=${bunchName(scene.targetBunch)}")).hasSize(3)
        assertThat(types("query=nothing-like-this")).isEmpty()
        assertThat(types("query=%25")).isEmpty()
    }

    @Test
    fun `the detail shows the thread, the bundle and the bunch`() {
        val scene = scene()
        write(scene.owner, scene.bundle.id, "다른 답글", scene.root)
        contentReports.comment(scene.reporter, scene.bundle.id, scene.reply, reason())
        contentReports.bundle(scene.reporter, scene.bundle.id, reason())
        profileReports.report(
            scene.reporter,
            scene.reporterBunch,
            BunchReportRequest(scene.targetBunch, BunchReportReason.SPAM)
        )

        val reply = detail("REPLY")
        val thread = reply["comment"]
        assertThat(thread["comments"].map { it["content"].asText() }).containsExactly("부모 댓글", "신고할 답글")
        assertThat(thread["comments"].map { it["reported"].asBoolean() }).containsExactly(false, true)
        assertThat(thread["otherReplyCount"].asInt()).isEqualTo(1)
        assertThat(thread["bundle"]["title"].asText()).isEqualTo("신고 대상")
        assertThat(reply["latestReport"]["reporterNickname"].asText()).isEqualTo(nickname(scene.reporter))

        val bundle = detail("BUNDLE")["bundle"]
        assertThat(bundle["title"].asText()).isEqualTo("신고 대상")
        assertThat(bundle["photoCount"].asInt()).isZero()

        val bunch = detail("BUNCH")["bunch"]
        assertThat(bunch["memberCount"].asInt()).isEqualTo(1)
        assertThat(bunch["bundleCount"].asInt()).isEqualTo(1)
        assertThat(bunch["mainAdminNickname"].asText()).isEqualTo(nickname(scene.owner))
    }

    @Test
    fun `a deleted target is shown from what was stored`() {
        val scene = scene()
        contentReports.comment(scene.reporter, scene.bundle.id, scene.reply, reason())
        contentReports.bundle(scene.reporter, scene.bundle.id, reason())
        jdbc.update("DELETE FROM bundles WHERE id = ?", scene.bundle.id)

        val rows = read("/api/v1/admin/reports")["items"]

        assertThat(rows.map { it["deleted"].asBoolean() }).containsExactly(true, true)
        assertThat(rows.map { it["type"].asText() }).containsExactly("BUNDLE", "REPLY")
        assertThat(rows[0]["preview"]["bundleTitle"].asText()).isEqualTo("신고 대상")
        assertThat(rows[1]["preview"]["text"].asText()).isEqualTo("신고할 답글")
        val thread = detail("REPLY")["comment"]
        assertThat(thread["comments"].map { it["content"].asText() }).containsExactly("부모 댓글", "신고할 답글")
        assertThat(thread["comments"][1]["authorNickname"].asText()).isEqualTo(nickname(scene.owner))
        assertThat(thread["comments"][1]["authorMemberId"].asLong()).isEqualTo(scene.owner)
        assertThat(detail("BUNDLE")["bundle"]["title"].asText()).isEqualTo("신고 대상")
    }

    @Test
    fun `the history of a target is the latest first and narrowed by reason`() {
        val scene = scene()
        contentReports.bundle(scene.reporter, scene.bundle.id, reason(BunchReportReason.SPAM))
        contentReports.bundle(scene.reporter, scene.bundle.id, reason(BunchReportReason.HARASSMENT))
        val number = read("/api/v1/admin/reports")["items"].single()["reportNo"].asLong()

        val history = read("/api/v1/admin/reports/$number/history")["reports"]
        assertThat(history.map { it["reason"].asText() }).containsExactly("HARASSMENT", "SPAM")
        // Any report number of the target opens it.
        val older = history[1]["reportNo"].asLong()
        assertThat(read("/api/v1/admin/reports/$older")["reportNo"].asLong()).isEqualTo(number)
        assertThat(read("/api/v1/admin/reports/$older/history?reason=SPAM")["reports"]).hasSize(1)
    }

    @Test
    fun `a comment its writer deleted and a changed bunch keep what was reported`() {
        val scene = scene()
        contentReports.comment(scene.reporter, scene.bundle.id, scene.reply, reason())
        profileReports.report(
            scene.reporter,
            scene.reporterBunch,
            BunchReportRequest(scene.targetBunch, BunchReportReason.SPAM)
        )
        comments.delete(scene.owner, scene.bundle.id, scene.reply)
        jdbc.update("UPDATE bunches SET introduction = ? WHERE id = ?", "바뀐 소개", scene.targetBunch)

        val thread = detail("REPLY")
        assertThat(thread["deleted"].asBoolean()).isTrue()
        assertThat(thread["comment"]["comments"][1]["content"].asText()).isEqualTo("신고할 답글")
        val row = read("/api/v1/admin/reports?type=BUNCH")["items"].single()
        assertThat(row["preview"]["introduction"].asText()).isEqualTo("함께 기록해요 📷")
        assertThat(detail("BUNCH")["bunch"]["introduction"].asText()).isEqualTo("바뀐 소개")
    }

    @Test
    fun `wrong values, unknown numbers and callers who are not administrators are refused`() {
        listOf("page=0", "size=101", "status=WRONG", "type=WRONG", "query=${"a".repeat(51)}").forEach {
            mvc.perform(get("/api/v1/admin/reports?$it").cookie(adminCookie()))
                .andExpect(status().isBadRequest)
        }
        mvc.perform(get("/api/v1/admin/reports/999999999").cookie(adminCookie()))
            .andExpect(status().isNotFound)
            .andExpect(jsonPath("$.error.code").value("RESOURCE_001"))
        mvc.perform(get("/api/v1/admin/reports")).andExpect(status().isUnauthorized)
        mvc.perform(get("/api/v1/admin/reports/pending-count")).andExpect(status().isUnauthorized)
    }

    private data class Scene(
        val owner: Long,
        val targetBunch: Long,
        val bundle: Bundle,
        val root: Long,
        val reply: Long,
        val reporter: Long,
        val reporterBunch: Long
    )

    @Test
    fun `a deleted comment keeps who wrote it as it was when reported`() {
        val scene = scene()
        val writer = nickname(scene.owner)
        contentReports.comment(scene.reporter, scene.bundle.id, scene.reply, reason())
        comments.delete(scene.owner, scene.bundle.id, scene.reply)
        comments.delete(scene.owner, scene.bundle.id, scene.root)
        jdbc.update("UPDATE members SET nickname = ? WHERE id = ?", "바뀐이름", scene.owner)
        jdbc.update("UPDATE bunches SET name = ? WHERE id = ?", "바뀐번치", scene.targetBunch)

        val row = read("/api/v1/admin/reports")["items"].single()
        val thread = detail("REPLY")["comment"]["comments"]

        assertThat(row["authorNickname"].asText()).isEqualTo(writer)
        assertThat(row["bunchName"].asText()).isNotEqualTo("바뀐번치")
        assertThat(thread.map { it["authorNickname"].asText() }).containsExactly(writer, writer)
        assertThat(thread.map { it["bunchName"].asText() }).doesNotContain("바뀐번치")
    }

    @Test
    fun `opening the detail turns the received reports of the target into reviewed ones`() {
        val scene = scene()
        contentReports.bundle(scene.reporter, scene.bundle.id, reason())
        contentReports.bundle(scene.reporter, scene.bundle.id, reason())
        profileReports.report(
            scene.reporter,
            scene.reporterBunch,
            BunchReportRequest(scene.targetBunch, BunchReportReason.SPAM)
        )
        val number = read("/api/v1/admin/reports?type=BUNDLE")["items"].single()["reportNo"].asLong()
        read("/api/v1/admin/reports/$number/history")
        assertThat(read("/api/v1/admin/reports/pending-count")["count"].asInt()).isEqualTo(3)

        val opened = read("/api/v1/admin/reports/$number")

        assertThat(opened["status"].asText()).isEqualTo("REVIEWING")
        assertThat(opened["receivedCount"].asInt()).isZero()
        assertThat(opened["unhandledCount"].asInt()).isEqualTo(2)
        assertThat(opened["latestReport"]["reviewedAt"].isNull).isTrue()
        // The reports of the other target stay as they are.
        assertThat(read("/api/v1/admin/reports/pending-count")["count"].asInt()).isEqualTo(1)
        assertThat(detail("BUNCH")["status"].asText()).isEqualTo("REVIEWING")
        assertThat(read("/api/v1/admin/reports/pending-count")["count"].asInt()).isZero()

        // A new report brings the target back to the received ones (9.3.3 logic 4).
        val other = member()
        publicBunch(other)
        contentReports.bundle(other, scene.bundle.id, reason())
        val row = read("/api/v1/admin/reports?type=BUNDLE")["items"].single()
        assertThat(row["status"].asText()).isEqualTo("RECEIVED")
    }

    @Test
    fun `the reports of a comment whose writer withdrew are closed as such and tell the writer by number`() {
        val scene = scene()
        val writer = member()
        publicBunch(writer)
        val comment = write(writer, scene.bundle.id, "탈퇴할 사람의 댓글")
        contentReports.comment(scene.reporter, scene.bundle.id, comment, reason())

        withdrawal.withdraw(writer)
        sweeper.sweep()

        val row = read("/api/v1/admin/reports?status=ACTIONED")["items"].single()
        assertThat(row["authorMemberId"].asLong()).isEqualTo(writer)
        assertThat(row["authorWithdrawn"].asBoolean()).isTrue()
        assertThat(row["authorNickname"].isNull).isTrue()
        val opened = read("/api/v1/admin/reports/${row["reportNo"].asLong()}")
        assertThat(opened["status"].asText()).isEqualTo("ACTIONED")
        assertThat(opened["actions"].map { it["action"].asText() }).containsExactly("AUTHOR_WITHDRAWN")
        val shown = opened["comment"]["comments"].single()
        assertThat(shown["authorWithdrawn"].asBoolean()).isTrue()
        assertThat(shown["authorImageUrl"].isNull).isTrue()
        assertThat(shown["content"].asText()).isEqualTo("탈퇴할 사람의 댓글")

        // The same when the comment is gone with its bundle.
        jdbc.update("DELETE FROM bundles WHERE id = ?", scene.bundle.id)
        val gone = read("/api/v1/admin/reports/${row["reportNo"].asLong()}")["comment"]["comments"].single()
        assertThat(gone["authorMemberId"].asLong()).isEqualTo(writer)
        assertThat(gone["authorWithdrawn"].asBoolean()).isTrue()
    }

    @Test
    fun `the handled ones are narrowed by what was done to them`() {
        val scene = scene()
        val now = Instant.now()
        val bundleIds = listOf("숨김", "숨김 해제", "삭제", "정지", "정지 일괄", "자동").map { title ->
            val id = bundles.saveAndFlush(
                Bundle(
                    bunchId = scene.targetBunch,
                    createdBy = scene.owner,
                    status = BundleStatus.PUBLISHED,
                    title = title,
                    visibility = Visibility.PUBLIC,
                    createdAt = now,
                    publishedAt = now
                )
            ).id
            contentReports.bundle(scene.reporter, id, reason())
            id
        }
        jdbc.update(
            "UPDATE social_content_reports SET status = 'ACTIONED', reviewed_at = now() WHERE target_id IN " +
                bundleIds.joinToString(prefix = "(", postfix = ")")
        )
        // Hidden and still hidden, hidden and shown again, deleted, suspended, closed with a suspension, closed by
        // itself.
        done(bundleIds[0], "HIDE", 1)
        jdbc.update("UPDATE bundles SET hidden_at = now() WHERE id = ?", bundleIds[0])
        done(bundleIds[1], "HIDE", 1)
        done(bundleIds[1], "UNHIDE", 2)
        done(bundleIds[2], "DELETE", 1)
        done(bundleIds[3], "SUSPEND", 1)
        done(bundleIds[4], "SUSPEND_BULK", 1)
        done(bundleIds[5], "AUTHOR_DELETED", 1)

        fun titles(result: String?): List<String> {
            val query = if (result == null) "" else "&result=$result"
            return read("/api/v1/admin/reports?status=ACTIONED$query&size=50")["items"]
                .map { it["preview"]["bundleTitle"].asText() }
        }

        assertThat(titles(null)).containsExactlyInAnyOrder("숨김", "숨김 해제", "삭제", "정지", "정지 일괄", "자동")
        // A suspension shown again after being hidden is left out, and is seen in all of them only.
        assertThat(titles("HIDDEN")).containsExactly("숨김")
        assertThat(titles("DELETED")).containsExactly("삭제")
        assertThat(titles("SUSPENDED")).containsExactlyInAnyOrder("정지", "정지 일괄")
        assertThat(titles("AUTO")).containsExactly("자동")
        // The result is told of in the tab of the handled ones only.
        listOf("status=RECEIVED&result=HIDDEN", "result=AUTO", "status=ACTIONED&result=WRONG").forEach {
            mvc.perform(get("/api/v1/admin/reports?$it").cookie(adminCookie()))
                .andExpect(status().isBadRequest)
        }
    }

    @Test
    fun `a reporter who withdrew is told as one`() {
        val scene = scene()
        contentReports.bundle(scene.reporter, scene.bundle.id, reason())
        val number = read("/api/v1/admin/reports?type=BUNDLE")["items"].single()["reportNo"].asLong()
        assertThat(read("/api/v1/admin/reports/$number")["latestReport"]["reporterWithdrawn"].asBoolean()).isFalse()

        withdrawal.withdraw(scene.reporter)

        val latest = read("/api/v1/admin/reports/$number")["latestReport"]
        assertThat(latest["reporterWithdrawn"].asBoolean()).isTrue()
        assertThat(latest["reporterNickname"].isNull).isTrue()
        assertThat(read("/api/v1/admin/reports/$number/history")["reports"].single()["reporterWithdrawn"].asBoolean())
            .isTrue()
    }

    // What was done to a target, in the order of [second].
    private fun done(
        bundleId: Long,
        action: String,
        second: Long
    ) {
        jdbc.update(
            "INSERT INTO moderation_actions (action, target_kind, target_id, created_at) " +
                "VALUES (?, 'BUNDLE', ?, now() + (? * interval '1 second'))",
            action,
            bundleId,
            second
        )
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
        val root = write(owner, bundle.id, "부모 댓글")
        val reply = write(owner, bundle.id, "신고할 답글", root)
        val reporter = member()

        return Scene(owner, target, bundle, root, reply, reporter, publicBunch(reporter))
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

    private fun reason(reason: BunchReportReason = BunchReportReason.SPAM) = SocialContentReportRequest(reason, null)

    private fun nickname(member: Long): String =
        jdbc.queryForObject("SELECT nickname FROM members WHERE id = ?", String::class.java, member)!!

    private fun bunchName(bunch: Long): String =
        jdbc.queryForObject("SELECT name FROM bunches WHERE id = ?", String::class.java, bunch)!!

    private fun types(query: String): List<String> =
        read("/api/v1/admin/reports?$query")["items"].map { it["type"].asText() }

    private fun detail(type: String): JsonNode {
        val number = read("/api/v1/admin/reports?type=$type")["items"].single()["reportNo"].asLong()
        return read("/api/v1/admin/reports/$number")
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
