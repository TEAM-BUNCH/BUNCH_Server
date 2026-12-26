package com.bunch.member

import com.bunch.bunch.BunchIntegrationSupport
import com.bunch.bunch.api.dto.BunchMembershipExitRequest
import com.bunch.bunch.api.dto.OwnerTransferRequest
import com.bunch.bunch.application.BunchMembershipManagementService
import com.bunch.bunch.domain.MembershipRole
import com.bunch.bunch.domain.Visibility
import com.bunch.bundle.domain.Bundle
import com.bunch.bundle.domain.BundleRepository
import com.bunch.bundle.domain.BundleStatus
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.oidc.AppleTokenRevoker
import com.bunch.global.oidc.AuthProvider
import com.bunch.global.redis.RefreshTokenRepository
import com.bunch.global.security.TokenPair
import com.bunch.global.security.TokenProvider
import com.bunch.member.application.MemberSuspensionGuard
import com.bunch.member.application.SocialMemberRegistry
import com.bunch.member.domain.MemberSuspensionType
import com.bunch.social.api.dto.CreateSocialCommentRequest
import com.bunch.social.api.dto.SocialContentReportRequest
import com.bunch.social.application.SocialCommentService
import com.bunch.social.application.SocialContentReportService
import com.bunch.social.domain.BunchReportReason
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.sql.Timestamp
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class MemberSuspensionAccessIntegrationTest : BunchIntegrationSupport() {
    @Autowired
    private lateinit var mvc: MockMvc

    @Autowired
    private lateinit var mapper: ObjectMapper

    @Autowired
    private lateinit var tokens: TokenProvider

    @Autowired
    private lateinit var sessions: RefreshTokenRepository

    @MockitoSpyBean
    private lateinit var suspensionGuard: MemberSuspensionGuard

    @Autowired
    private lateinit var registry: SocialMemberRegistry

    @Autowired
    private lateinit var bundles: BundleRepository

    @Autowired
    private lateinit var socialComments: SocialCommentService

    @Autowired
    private lateinit var contentReports: SocialContentReportService

    @MockitoBean
    private lateinit var apple: AppleTokenRevoker

    @Autowired
    private lateinit var management: BunchMembershipManagementService

    private val ownSessions = mutableListOf<Pair<String, Long>>()
    private val extraMemberIds = mutableListOf<Long>()

    @AfterEach
    fun removeSessions() {
        ownSessions.forEach { (sessionId, memberId) -> sessions.delete(sessionId, memberId) }
        ownSessions.clear()
        jdbc.update("DELETE FROM external_identity WHERE provider_subject LIKE 'suspended-access-%'")
        jdbc.update("DELETE FROM push_jobs")
        jdbc.update("DELETE FROM push_devices")
        jdbc.update("DELETE FROM push_preferences")
        jdbc.update("DELETE FROM bunch_access_notices")
        jdbc.update("DELETE FROM bunch_action_requests")
        jdbc.update("DELETE FROM bunch_suspensions WHERE bunch_id IN (SELECT id FROM bunches)")
        jdbc.update("DELETE FROM member_suspensions")
        extraMemberIds.forEach { jdbc.update("DELETE FROM members WHERE id = ?", it) }
        extraMemberIds.clear()
    }

    @Test
    fun `suspended owner can hand over a suspended bunch to a permanently suspended member and withdraw`() {
        val owner = member()
        val guest = member()
        identity(owner, "KAKAO", "suspended-access-transfer-$owner")
        val bunch = create(owner)
        join(guest, issue(owner, bunch.id))
        val foreign = create(guest)
        val foreignId = management.memberships(guest, foreign.id).myMembership.membershipId
        val pair = signIn(owner)
        val guestPair = signIn(guest)
        suspend(owner, Instant.now().plus(7, ChronoUnit.DAYS))
        suspend(guest, null)
        jdbc.update(
            "INSERT INTO bunch_suspensions (bunch_id, period, started_at) VALUES (?, 'PERMANENT', now())",
            bunch.id
        )
        val path = "/api/v1/bunches/${bunch.id}"
        listOf(
            ask(guestPair, get("$path/memberships")),
            ask(guestPair, post("$path/owner-transfer")),
            ask(pair, get("/api/v1/bunches/${foreign.id}/memberships")),
            ask(pair, post("/api/v1/bunches/${foreign.id}/owner-transfer")),
            ask(pair, get("$path/home")),
            ask(pair, get("$path/members")),
            ask(pair, put("$path/last-used")),
            ask(pair, post("$path/leave")),
            ask(pair, post("$path/deletion")),
            ask(pair, post("/api/v1/auth/ws-token"))
        ).forEach { assertThat(refusal(it)["code"].asText()).isEqualTo("USER_008") }

        val response = ask(pair, get("$path/memberships"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.members.length()").value(2))
            .andReturn().response
        val data = mapper.readTree(response.contentAsByteArray)["data"]
        val actor = data["myMembership"]["membershipId"].asLong()
        val target = data["members"].single { it["memberId"].asLong() == guest }["membershipId"].asLong()
        val version = data["membershipVersion"].asLong()

        fun transfer(request: OwnerTransferRequest) = ask(
            pair,
            post("$path/owner-transfer")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(request))
        )

        transfer(OwnerTransferRequest(actor, version, foreignId)).andExpect(status().isNotFound)
        transfer(OwnerTransferRequest(target, version, actor)).andExpect(status().isForbidden)
        transfer(OwnerTransferRequest(actor, version - 1, target)).andExpect(status().isConflict)
        transfer(OwnerTransferRequest(actor, version, target)).andExpect(status().isOk)
        assertThat(refusal(ask(pair, get("$path/memberships")))["code"].asText()).isEqualTo("USER_008")
        assertError(ErrorCode.MEMBER_SUSPENDED) { management.memberships(owner, bunch.id) }
        ask(guestPair, get("$path/memberships"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.myMembership.role").value("OWNER"))
        ask(pair, post("/api/v1/members/me/withdrawal")).andExpect(status().isOk)
        assertThat(count("bunches WHERE id = ${bunch.id}")).isEqualTo(1)
    }

    @Test
    fun `only one concurrent handover to suspended candidates succeeds`() {
        val owner = member()
        val temporary = member()
        val permanent = member()
        val bunch = create(owner)
        join(temporary, issue(owner, bunch.id))
        join(permanent, issue(owner, bunch.id))
        suspend(temporary, Instant.now().plus(7, ChronoUnit.DAYS))
        suspend(permanent, null)
        val before = management.memberships(owner, bunch.id)
        val candidates = before.members.filterNot { it.isMe }
        val results = concurrently(candidates.map { candidate ->
            {
                management.transferOwner(
                    owner,
                    bunch.id,
                    UUID.randomUUID(),
                    OwnerTransferRequest(
                        before.myMembership.membershipId,
                        before.membershipVersion,
                        candidate.membershipId
                    )
                )
            }
        })
        assertThat(results.count { it.isSuccess }).isEqualTo(1)
        assertThat(results.single { it.isFailure }.exceptionOrNull()).isInstanceOf(BusinessException::class.java)
        val after = management.memberships(owner, bunch.id)
        assertThat(after.membershipVersion).isEqualTo(before.membershipVersion + 1)
        val winner = after.members.single { it.role == MembershipRole.OWNER }
        assertThat(winner.memberId).isIn(temporary, permanent)
    }

    @Test
    fun `a leaving owner can designate a temporarily or permanently suspended successor`() {
        val owner = member()
        val pair = signIn(owner)
        for (end in listOf(Instant.now().plus(7, ChronoUnit.DAYS), null)) {
            val successor = member()
            val bunch = create(owner)
            join(successor, issue(owner, bunch.id))
            suspend(successor, end)
            val state = management.memberships(owner, bunch.id)
            val request = BunchMembershipExitRequest(
                state.myMembership.membershipId,
                state.membershipVersion,
                state.members.single { !it.isMe }.membershipId
            )
            ask(
                pair,
                post("/api/v1/bunches/${bunch.id}/leave")
                    .header("Idempotency-Key", UUID.randomUUID().toString())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(mapper.writeValueAsBytes(request))
            ).andExpect(status().isOk)
            assertThat(management.memberships(successor, bunch.id).myMembership.role).isEqualTo(MembershipRole.OWNER)
        }
    }

    @Test
    fun `ordinary services refuse a suspended member with the reason and the end`() {
        val member = member()
        val other = member()
        val pair = signIn(member)
        val bunch = create(member)
        join(other, issue(member, bunch.id))
        onboarding(pair).andExpect(status().isOk)
        val end = Instant.now().plus(7, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS)
        suspend(member, end)

        val profilePart = MockMultipartFile(
            "profile",
            "",
            "application/json",
            """{"nickname":"새이름","imageAction":"KEEP"}""".toByteArray()
        )
        listOf(
            onboarding(pair),
            ask(pair, get("/api/v1/members/me")),
            ask(pair, multipart(HttpMethod.PUT, "/api/v1/members/me/profile").file(profilePart)),
            ask(pair, get("/api/v1/bunches/${bunch.id}/members")),
            ask(pair, get("/api/v1/bunches/${bunch.id}/home")),
            ask(pair, get("/api/v1/feed/advertisements/1")),
            ask(pair, post("/api/v1/auth/ws-token"))
        ).forEach {
            val error = refusal(it)
            assertThat(error["code"].asText()).isEqualTo("USER_008")
            val detail = error["detail"]
            assertThat(detail.fieldNames().asSequence().toSet()).containsExactlyInAnyOrder("reason", "endsAt")
            assertThat(detail["reason"].asText()).isEqualTo("SPAM")
            assertThat(Instant.parse(detail["endsAt"].asText())).isEqualTo(end)
            assertThat(detail.has("memo")).isFalse()
        }
    }

    @Test
    fun `a suspension for good has no end and another member is not touched`() {
        val suspended = member()
        val other = member()
        val pair = signIn(suspended)
        suspend(suspended, null)

        val detail = refusal(onboarding(pair))["detail"]

        assertThat(detail.fieldNames().asSequence().toSet()).containsExactlyInAnyOrder("reason", "endsAt")
        assertThat(detail["endsAt"].isNull).isTrue()
        onboarding(signIn(other)).andExpect(status().isOk)
    }

    @Test
    fun `activeInfo returns four fields for temporary and permanent suspensions across all reasons`() {
        val reasons = listOf("SPAM", "INAPPROPRIATE", "HARASSMENT", "PERSONAL_INFORMATION", "OTHER")
        reasons.forEachIndexed { index, reason ->
            val target = member()
            val started = Instant.now().minus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MICROS)
            val period = if (index % 2 == 0) "DAYS_7" else "DAYS_30"
            val ends = started.plus(if (period == "DAYS_7") 7L else 30L, ChronoUnit.DAYS)
            suspend(target, ends, startedAt = started, period = period, reason = reason)

            val info = suspensionGuard.activeInfo(target)
            assertThat(info).isNotNull
            assertThat(info!!.type).isEqualTo(MemberSuspensionType.TEMPORARY)
            assertThat(info.reason).isEqualTo(reason)
            assertThat(info.startedAt).isEqualTo(started)
            assertThat(info.endsAt).isEqualTo(ends)
        }

        val permanentMember = member()
        val started = Instant.now().minus(2, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MICROS)
        suspend(permanentMember, null, startedAt = started, period = "PERMANENT", reason = "OTHER")
        val permanent = suspensionGuard.activeInfo(permanentMember)
        assertThat(permanent).isNotNull
        assertThat(permanent!!.type).isEqualTo(MemberSuspensionType.PERMANENT)
        assertThat(permanent.reason).isEqualTo("OTHER")
        assertThat(permanent.startedAt).isEqualTo(started)
        assertThat(permanent.endsAt).isNull()

        val released = member()
        suspend(released, Instant.now().plus(7, ChronoUnit.DAYS))
        jdbc.update("UPDATE member_suspensions SET released_at = now() WHERE member_id = ?", released)
        assertThat(suspensionGuard.activeInfo(released)).isNull()

        val expired = member()
        val pastStart = Instant.now().minus(8, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS)
        val pastEnd = Instant.now().minus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS)
        suspend(expired, pastEnd, startedAt = pastStart, period = "DAYS_7", reason = "SPAM")
        assertThat(suspensionGuard.activeInfo(expired)).isNull()
    }

    @Test
    fun `suspended members can read four-field suspension info while normal members get null`() {
        val normal = member()
        ask(signIn(normal), get("/api/v1/members/me/suspension"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.success").value(true))
            .andExpect(jsonPath("$.data").isEmpty)
            .andExpect(jsonPath("$.error").isEmpty)

        val reasons = listOf("SPAM", "INAPPROPRIATE", "HARASSMENT", "PERSONAL_INFORMATION", "OTHER")
        reasons.forEachIndexed { index, reason ->
            val target = member()
            val started = Instant.now().minus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MICROS)
            val period = if (index % 2 == 0) "DAYS_7" else "DAYS_30"
            val ends = started.plus(if (period == "DAYS_7") 7L else 30L, ChronoUnit.DAYS)
            suspend(target, ends, startedAt = started, period = period, reason = reason)

            val response = ask(signIn(target), get("/api/v1/members/me/suspension"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.success").value(true))
                .andReturn()
                .response
                .getContentAsString(Charsets.UTF_8)
            val data = mapper.readTree(response)["data"]
            assertThat(data.fieldNames().asSequence().toSet())
                .containsExactlyInAnyOrder("type", "reason", "startedAt", "endsAt")
            assertThat(data["type"].asText()).isEqualTo("TEMPORARY")
            assertThat(data["reason"].asText()).isEqualTo(reason)
            assertThat(Instant.parse(data["startedAt"].asText())).isEqualTo(started)
            assertThat(Instant.parse(data["endsAt"].asText())).isEqualTo(ends)
            assertThat(data.has("memo")).isFalse()
        }

        val permanentMember = member()
        val started = Instant.now().minus(2, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MICROS)
        suspend(permanentMember, null, startedAt = started, period = "PERMANENT", reason = "OTHER")
        val permanentBody = ask(signIn(permanentMember), get("/api/v1/members/me/suspension"))
            .andExpect(status().isOk)
            .andReturn()
            .response
            .getContentAsString(Charsets.UTF_8)
        val permanentData = mapper.readTree(permanentBody)["data"]
        assertThat(permanentData.fieldNames().asSequence().toSet())
            .containsExactlyInAnyOrder("type", "reason", "startedAt", "endsAt")
        assertThat(permanentData["type"].asText()).isEqualTo("PERMANENT")
        assertThat(permanentData["reason"].asText()).isEqualTo("OTHER")
        assertThat(Instant.parse(permanentData["startedAt"].asText())).isEqualTo(started)
        assertThat(permanentData["endsAt"].isNull).isTrue()

        val withdrawn = member()
        val stalePair = signIn(withdrawn)
        jdbc.update("UPDATE members SET account_status = 'WITHDRAWN' WHERE id = ?", withdrawn)
        ask(stalePair, get("/api/v1/members/me/suspension"))
            .andExpect(status().isUnauthorized)
            .andExpect(jsonPath("$.error.code").value("AUTH_001"))
        assertThat(sessions.isActive(tokens.getSessionId(stalePair.accessToken), withdrawn)).isFalse()
    }

    @Test
    fun `membership list returns AUTH_018 when the non-owner suspension recheck fails`() {
        val owner = member()
        val guest = member()
        val bunch = create(owner)
        join(guest, issue(owner, bunch.id))
        val pair = signIn(guest)
        Mockito.doThrow(DataAccessResourceFailureException("private db details"))
            .`when`(suspensionGuard).requireNotSuspended(guest)

        try {
            ask(pair, get("/api/v1/bunches/${bunch.id}/memberships"))
                .andExpect(status().isServiceUnavailable)
                .andExpect(jsonPath("$.error.code").value("AUTH_018"))
                .andExpect(jsonPath("$.error.detail").isEmpty)
        } finally {
            Mockito.reset(suspensionGuard)
        }
    }

    @Test
    fun `suspension endpoint returns AUTH_018 without leaking details when lookup fails`() {
        val target = member()
        val pair = signIn(target)
        Mockito.doThrow(DataAccessResourceFailureException("private db details"))
            .`when`(suspensionGuard).activeInfo(target)

        try {
            val response = ask(pair, get("/api/v1/members/me/suspension"))
                .andExpect(status().isServiceUnavailable)
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.data").isEmpty)
                .andExpect(jsonPath("$.error.code").value("AUTH_018"))
                .andExpect(jsonPath("$.error.message").value("error.auth_session_unavailable"))
                .andExpect(jsonPath("$.error.detail").isEmpty)
                .andReturn()
                .response
                .getContentAsString(Charsets.UTF_8)
            assertThat(response).doesNotContain("private db details")
            assertThat(sessions.isActive(tokens.getSessionId(pair.accessToken), target)).isTrue()
        } finally {
            Mockito.reset(suspensionGuard)
        }
    }

    @Test
    fun `suspended members can reissue normal sessions and regain full access once the suspension is over`() {
        val released = member()
        val expired = member()
        val pairs = listOf(released, expired).map { signIn(it) }
        suspend(released, null)
        suspend(expired, Instant.now().plus(1, ChronoUnit.DAYS))

        val rotatedPairs = pairs.map { pair ->
            val body = reissue(pair)
                .andExpect(status().isOk)
                .andReturn()
                .response
                .getContentAsString(Charsets.UTF_8)
            val data = mapper.readTree(body)["data"]
            val rotated = TokenPair(data["accessToken"].asText(), data["refreshToken"].asText())
            ask(rotated, get("/api/v1/members/me/suspension")).andExpect(status().isOk)
            refusal(onboarding(rotated))
            refusal(ask(rotated, post("/api/v1/auth/ws-token")))
            rotated
        }

        jdbc.update("UPDATE member_suspensions SET released_at = now() WHERE member_id = ?", released)
        jdbc.update(
            """UPDATE member_suspensions SET started_at = now() - interval '8 days',
                ends_at = now() - interval '1 day' WHERE member_id = ?""",
            expired
        )

        rotatedPairs.forEach {
            ask(it, get("/api/v1/members/me/suspension"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.data").isEmpty)
            onboarding(it).andExpect(status().isOk)
            reissue(it).andExpect(status().isOk)
        }
    }

    @Test
    fun `a suspended member can still log out`() {
        val member = member()
        val pair = signIn(member)
        suspend(member, null)

        ask(pair, post("/api/v1/auth/logout")).andExpect(status().isOk)

        assertThat(sessions.isActive(tokens.getSessionId(pair.accessToken), member)).isFalse()
        // Once logged out the token is simply not accepted.
        onboarding(pair).andExpect(status().isUnauthorized)
    }

    @Test
    fun `temporary and permanent suspended members can withdraw keeping records and re-signup fresh`() {
        listOf("DAYS_7", "DAYS_30", "PERMANENT").forEach { period ->
            val target = member()
            val otherOwner = member()
            val reporter = member()
            val subject = "suspended-access-$period-$target"
            identity(target, "KAKAO", subject)

            val soloBunch = create(target)
            val otherBunch = create(otherOwner)
            jdbc.update("UPDATE bunches SET visibility = 'PUBLIC' WHERE id = ?", otherBunch.id)
            join(target, issue(otherOwner, otherBunch.id))
            val reporterBunch = create(reporter)
            jdbc.update("UPDATE bunches SET visibility = 'PUBLIC' WHERE id = ?", reporterBunch.id)

            val now = Instant.now()
            val bundle = bundles.saveAndFlush(
                Bundle(
                    bunchId = otherBunch.id,
                    createdBy = otherOwner,
                    status = BundleStatus.PUBLISHED,
                    title = "신고 대상 번들",
                    visibility = Visibility.PUBLIC,
                    createdAt = now,
                    publishedAt = now
                )
            )
            val comment = socialComments.create(
                target,
                bundle.id,
                UUID.randomUUID(),
                CreateSocialCommentRequest("남길 신고 댓글 원문", null)
            )
            val reportId = contentReports.comment(
                reporter,
                bundle.id,
                comment.id,
                SocialContentReportRequest(BunchReportReason.SPAM, null)
            ).reportId

            val device1 = signIn(target)
            val device2 = signIn(target)
            val started = Instant.now().minus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS)
            val endsAt = when (period) {
                "DAYS_7" -> started.plus(7, ChronoUnit.DAYS)
                "DAYS_30" -> started.plus(30, ChronoUnit.DAYS)
                else -> null
            }
            suspend(target, endsAt, startedAt = started, period = period, reason = "SPAM")

            ask(device1, get("/api/v1/members/me/withdrawal/check"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.data.ownerBunches.length()").value(0))
                .andExpect(jsonPath("$.data.provider").value("KAKAO"))

            ask(device1, post("/api/v1/members/me/withdrawal"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.success").value(true))

            assertThat(count("bunches WHERE id = ${soloBunch.id}")).isZero()
            assertThat(count("bunch_memberships WHERE member_id = $target AND status = 'ACTIVE'")).isZero()
            assertThat(count("external_identity WHERE member_id = $target")).isZero()

            val suspensionRow = jdbc.queryForMap(
                "SELECT member_id, period, ends_at, released_at FROM member_suspensions WHERE member_id = ?",
                target
            )
            assertThat(suspensionRow["member_id"]).isEqualTo(target)
            assertThat(suspensionRow["period"]).isEqualTo(period)
            assertThat((suspensionRow["ends_at"] as? Timestamp)?.toInstant()).isEqualTo(endsAt)
            assertThat(suspensionRow["released_at"]).isNull()

            val snapshotText = jdbc.queryForObject(
                "SELECT content ->> 'text' FROM report_snapshots WHERE content_report_id = ?",
                String::class.java,
                reportId
            )
            val snapshotAuthorNickname = jdbc.queryForObject(
                """SELECT m.nickname FROM report_snapshot_members m
                    JOIN report_snapshots s ON s.id = m.snapshot_id
                    WHERE s.content_report_id = ? AND m.role = 'AUTHOR' AND m.member_id = ?""",
                String::class.java,
                reportId,
                target
            )
            assertThat(snapshotText).isEqualTo("남길 신고 댓글 원문")
            assertThat(snapshotAuthorNickname).isNull()

            assertThat(sessions.isActive(tokens.getSessionId(device1.accessToken), target)).isFalse()
            assertThat(sessions.isActive(tokens.getSessionId(device2.accessToken), target)).isFalse()
            ask(device1, get("/api/v1/members/me")).andExpect(status().isUnauthorized)
                .andExpect(jsonPath("$.error.code").value("AUTH_001"))
            ask(device2, post("/api/v1/members/me/withdrawal")).andExpect(status().isUnauthorized)
                .andExpect(jsonPath("$.error.code").value("AUTH_001"))

            val rejoined = registry.findOrCreate(AuthProvider.KAKAO, subject)
            extraMemberIds.add(rejoined.id)
            assertThat(rejoined.id).isNotEqualTo(target)
            assertThat(suspensionGuard.activeInfo(rejoined.id)).isNull()
            assertThat(suspensionGuard.active(rejoined.id)).isNull()
        }
    }

    @Test
    fun `suspended owner with another member is stopped with USER_005 before Apple revoke`() {
        val target = member()
        val guest = member()
        val subject = "suspended-access-owner-$target"
        identity(target, "APPLE", subject)
        val handover = create(target)
        join(guest, issue(target, handover.id))
        val pair = signIn(target)
        suspend(target, Instant.now().plus(7, ChronoUnit.DAYS))

        ask(pair, get("/api/v1/members/me/withdrawal/check"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.ownerBunches.length()").value(1))
            .andExpect(jsonPath("$.data.ownerBunches[0].bunchId").value(handover.id))
            .andExpect(jsonPath("$.data.provider").value("APPLE"))

        ask(
            pair,
            post("/api/v1/members/me/withdrawal")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"appleAuthorizationCode":"code-1"}""")
        )
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.error.code").value("USER_005"))
            .andExpect(jsonPath("$.error.detail.bunches[0].bunchId").value(handover.id))

        Mockito.verifyNoInteractions(apple)
        assertThat(sessions.isActive(tokens.getSessionId(pair.accessToken), target)).isTrue()
        assertThat(count("external_identity WHERE member_id = $target")).isEqualTo(1)
        assertThat(suspensionGuard.activeInfo(target)).isNotNull
    }

    @Test
    fun `suspended Apple member keeps account on missing code or revoke failure and withdraws on success`() {
        val target = member()
        val subject = "suspended-access-apple-$target"
        identity(target, "APPLE", subject)
        val pair = signIn(target)
        suspend(target, null, period = "PERMANENT")

        ask(pair, post("/api/v1/members/me/withdrawal"))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.code").value("USER_006"))
        ask(
            pair,
            post("/api/v1/members/me/withdrawal")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"appleAuthorizationCode":"   "}""")
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.code").value("USER_006"))
        Mockito.verifyNoInteractions(apple)

        Mockito.doThrow(BusinessException(ErrorCode.APPLE_REVOKE_FAILED))
            .`when`(apple).revoke("bad-code", subject)
        ask(
            pair,
            post("/api/v1/members/me/withdrawal")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"appleAuthorizationCode":"bad-code"}""")
        )
            .andExpect(status().isServiceUnavailable)
            .andExpect(jsonPath("$.error.code").value("USER_007"))
        assertThat(count("external_identity WHERE member_id = $target")).isEqualTo(1)
        assertThat(suspensionGuard.activeInfo(target)).isNotNull

        Mockito.doNothing().`when`(apple).revoke("ok-code", subject)
        ask(
            pair,
            post("/api/v1/members/me/withdrawal")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"appleAuthorizationCode":"ok-code"}""")
        ).andExpect(status().isOk)

        Mockito.verify(apple).revoke("ok-code", subject)
        assertThat(count("external_identity WHERE member_id = $target")).isZero()
        assertThat(sessions.isActive(tokens.getSessionId(pair.accessToken), target)).isFalse()
        assertThat(count("member_suspensions WHERE member_id = $target AND released_at IS NULL")).isEqualTo(1)
    }

    @Test
    fun `unauthenticated and revoked sessions cannot reach suspension or withdrawal routes`() {
        val target = member()
        val pair = signIn(target)
        suspend(target, null, period = "PERMANENT")
        sessions.delete(tokens.getSessionId(pair.accessToken), target)

        listOf(
            mvc.perform(get("/api/v1/bunches/1/memberships")),
            ask(pair, post("/api/v1/bunches/1/owner-transfer")),
            mvc.perform(get("/api/v1/members/me/suspension")),
            mvc.perform(get("/api/v1/members/me/withdrawal/check")),
            mvc.perform(post("/api/v1/members/me/withdrawal")),
            ask(pair, get("/api/v1/members/me/suspension")),
            ask(pair, get("/api/v1/members/me/withdrawal/check")),
            ask(pair, post("/api/v1/members/me/withdrawal"))
        ).forEach {
            it.andExpect(status().isUnauthorized)
                .andExpect(jsonPath("$.error.code").value("AUTH_001"))
        }
    }

    private fun signIn(memberId: Long): TokenPair {
        val pair = tokens.generateToken(memberId, "ROLE_USER")
        val sessionId = tokens.getSessionId(pair.accessToken)
        sessions.save(sessionId, memberId, pair.refreshToken, tokens.getRefreshTokenValiditySeconds())
        ownSessions.add(sessionId to memberId)
        return pair
    }

    private fun identity(memberId: Long, provider: String, subject: String) {
        jdbc.update(
            "INSERT INTO external_identity (member_id, provider, provider_subject) VALUES (?, ?, ?)",
            memberId,
            provider,
            subject
        )
    }

    private fun suspend(
        memberId: Long,
        endsAt: Instant?,
        startedAt: Instant = Instant.now().truncatedTo(ChronoUnit.MICROS),
        period: String = if (endsAt == null) "PERMANENT" else "DAYS_7",
        reason: String = "SPAM"
    ) {
        jdbc.update(
            """INSERT INTO member_suspensions (member_id, period, started_at, ends_at, reason, memo)
                VALUES (?, ?, ?, ?, ?, '내부 메모')""",
            memberId,
            period,
            Timestamp.from(startedAt),
            endsAt?.let(Timestamp::from),
            reason
        )
    }

    private fun onboarding(pair: TokenPair): ResultActions = ask(pair, get("/api/v1/members/me/onboarding"))

    private fun ask(
        pair: TokenPair,
        request: MockHttpServletRequestBuilder
    ): ResultActions = mvc.perform(request.header(HttpHeaders.AUTHORIZATION, "Bearer ${pair.accessToken}"))

    private fun reissue(pair: TokenPair): ResultActions = mvc.perform(
        post("/api/v1/auth/reissue")
            .contentType(MediaType.APPLICATION_JSON)
            .content(mapper.writeValueAsString(mapOf("refreshToken" to pair.refreshToken)))
    )

    private fun refusal(result: ResultActions): JsonNode {
        val response = result.andExpect(status().isForbidden).andReturn().response
        return mapper.readTree(response.getContentAsString(Charsets.UTF_8))["error"]
    }
}
