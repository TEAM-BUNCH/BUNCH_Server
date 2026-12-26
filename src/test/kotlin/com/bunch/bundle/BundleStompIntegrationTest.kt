package com.bunch.bundle

import com.bunch.bunch.BunchIntegrationSupport
import com.bunch.bunch.api.dto.BunchHomeChangedEvent
import com.bunch.bundle.domain.BundleRepository
import com.bunch.notification.application.NotificationService
import com.bunch.notification.application.NotificationWriter
import com.bunch.bunch.api.dto.BunchMembershipExitRequest
import com.bunch.bunch.application.BunchMembershipExitService
import com.bunch.photo.application.PhotoChangedEvent
import com.bunch.photo.application.UndatedPhotoChangedEvent
import com.bunch.bunch.domain.BunchRepository
import com.bunch.bunch.domain.Visibility
import com.bunch.bundle.domain.BundleEventType
import com.bunch.bundle.domain.BundleStatus
import com.bunch.bundle.api.dto.BundleChangedEvent
import com.bunch.bundle.application.BundlePresenceService
import org.springframework.context.ApplicationEventPublisher
import com.bunch.bundle.api.dto.BundleActor
import com.bunch.bundle.api.dto.BundleVisibilityRequest
import com.bunch.bundle.api.dto.PublishBundleRequest
import com.bunch.bundle.api.dto.BundleTextRequest
import com.bunch.bundle.api.dto.CreateBundleRequest
import com.bunch.bundle.api.dto.BundleLocationInput
import com.bunch.bundle.api.dto.BundleLocationsRequest
import com.bunch.bundle.api.dto.BundleLocationIntentPlace
import com.bunch.bundle.api.dto.BundleLocationIntentRequest
import com.bunch.bundle.domain.BundleLocationIntent
import com.bunch.bundle.application.BundleLocationService
import com.bunch.bundle.application.BundleService
import com.bunch.global.exception.ErrorCode
import com.bunch.global.redis.RefreshTokenRepository
import com.bunch.global.security.TokenProvider
import com.bunch.image.domain.ImageAsset
import com.bunch.image.domain.ImageAssetRepository
import com.bunch.photo.domain.Photo
import com.bunch.photo.domain.PhotoRepository
import com.bunch.photo.domain.PhotoUploader
import com.bunch.photo.domain.PhotoUploaderRepository
import com.bunch.photo.domain.ProcessingStatus
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.jsonwebtoken.Jwts
import io.jsonwebtoken.SignatureAlgorithm
import io.jsonwebtoken.security.Keys
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.Date
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["management.server.port=0"]
)
@ActiveProfiles("test")
class BundleStompIntegrationTest : BunchIntegrationSupport() {
    @Autowired
    private lateinit var exits: BunchMembershipExitService

    @Autowired
    private lateinit var notifications: NotificationService

    @Autowired
    private lateinit var notificationWriter: NotificationWriter

    @Autowired
    private lateinit var bundleRows: BundleRepository

    @LocalServerPort
    private var port: Int = 0

    @Autowired private lateinit var presence: BundlePresenceService
    @Autowired private lateinit var events: ApplicationEventPublisher
    @Autowired private lateinit var bundles: BundleService
    @Autowired private lateinit var locations: BundleLocationService
    @Autowired private lateinit var tokenProvider: TokenProvider
    @Autowired private lateinit var sessions: RefreshTokenRepository
    @Autowired private lateinit var mapper: ObjectMapper
    @Autowired private lateinit var assets: ImageAssetRepository
    @Autowired private lateinit var photoRows: PhotoRepository
    @Autowired private lateinit var uploaderRows: PhotoUploaderRepository
    @Autowired private lateinit var bunchRows: BunchRepository
    @Autowired private lateinit var transactionManager: PlatformTransactionManager

    @Value("\${jwt.secret}")
    private lateinit var jwtSecret: String

    private val connections = mutableListOf<WireClient>()
    private val credentials = mutableListOf<Credential>()
    private val ownAssets = mutableListOf<Long>()
    private val http = HttpClient.newHttpClient()

    @AfterEach
    fun closeRealtimeFixtures() {
        connections.forEach { it.close() }
        credentials.forEach { sessions.delete(it.sid, it.memberId) }
        jdbc.update("DELETE FROM bundle_comments")
        jdbc.update("DELETE FROM bundle_participants")
        jdbc.update("DELETE FROM bundle_photos")
        jdbc.update("DELETE FROM bundle_requests")
        jdbc.update("DELETE FROM bundles")
        jdbc.update("DELETE FROM photo_uploaders")
        jdbc.update("DELETE FROM photos")
        ownAssets.forEach { jdbc.update("DELETE FROM image_assets WHERE id = ?", it) }
    }

    @Test
    fun `draft profanity saves reach both connections and reconnect restores flags until each field is cleared`() {
        val fixture = fixture()
        val owner = connect(fixture.owner)
        val guest = connect(fixture.guest)
        subscribe(owner, fixture)
        subscribe(guest, fixture)

        val title = putTitle(fixture, "씨.발", UUID.randomUUID().toString())
        listOf(owner, guest).forEach { client ->
            val event = client.json { it.path("type").asText() == "TITLE" }
            assertThat(event.path("data").path("value").asText()).isEqualTo("씨.발")
            assertThat(event.path("data").path("profanity").path("titleHasProhibitedWord").asBoolean()).isTrue()
            assertThat(event.path("data").path("publishBlockers").map { it.asText() })
                .contains("TITLE_PROHIBITED_WORD")
            assertThat(event.path("revision").asLong()).isEqualTo(title.path("revision").asLong())
        }

        val comment = bundles.comment(
            actor(fixture.guest), fixture.bunchId, fixture.bundleId,
            BundleTextRequest("F.U.C.K", 0, BundleStatus.DRAFT), UUID.randomUUID().toString()
        )
        listOf(owner, guest).forEach { client ->
            val event = client.json { it.path("type").asText() == "COMMENT" }
            assertThat(event.path("data").path("memberId").asLong()).isEqualTo(fixture.guest.memberId)
            assertThat(event.path("data").path("content").asText()).isEqualTo("F.U.C.K")
            assertThat(event.path("data").path("profanity").path("comments")
                .single { it.path("memberId").asLong() == fixture.guest.memberId }
                .path("hasProhibitedWord").asBoolean()).isTrue()
            assertThat(event.path("data").path("publishBlockers").map { it.asText() })
                .contains("TITLE_PROHIBITED_WORD", "COMMENTS_PROHIBITED_WORD")
        }

        guest.close()
        val reconnected = connect(fixture.guest)
        subscribe(reconnected, fixture)
        val recovered = getSnapshot(fixture, fixture.guest)
        assertThat(recovered.path("profanity").path("titleHasProhibitedWord").asBoolean()).isTrue()
        assertThat(recovered.path("profanity").path("comments")
            .single { it.path("memberId").asLong() == fixture.guest.memberId }
            .path("hasProhibitedWord").asBoolean()).isTrue()

        putTitle(fixture, "함께한 여행", UUID.randomUUID().toString(), title.path("titleVersion").asLong())
        listOf(owner, reconnected).forEach { client ->
            val state = client.json { it.path("type").asText() == "TITLE" }.path("data")
            assertThat(state.path("profanity").path("titleHasProhibitedWord").asBoolean()).isFalse()
            assertThat(state.path("publishBlockers").map { it.asText() })
                .doesNotContain("TITLE_PROHIBITED_WORD").contains("COMMENTS_PROHIBITED_WORD")
        }
        bundles.comment(
            actor(fixture.guest), fixture.bunchId, fixture.bundleId,
            BundleTextRequest("즐거운 여행", comment.comments.single { it.memberId == fixture.guest.memberId }.version,
                BundleStatus.DRAFT), UUID.randomUUID().toString()
        )
        listOf(owner, reconnected).forEach { client ->
            val state = client.json { it.path("type").asText() == "COMMENT" }.path("data")
            assertThat(state.path("profanity").path("comments").map { it.path("hasProhibitedWord").asBoolean() })
                .doesNotContain(true)
            assertThat(state.path("publishBlockers").map { it.asText() })
                .doesNotContain("TITLE_PROHIBITED_WORD", "COMMENTS_PROHIBITED_WORD")
        }
    }

    @Test
    fun `signed WS CONNECT and legacy access CONNECT share presence and committed REST events`() {
        val fixture = fixture()
        val owner = connect(fixture.owner)
        val guest = connectToken(issueWsToken(fixture.guest))
        subscribe(owner, fixture)
        subscribe(guest, fixture)

        guest.send(command(fixture, "presence"), mapOf("action" to "BEGIN", "target" to "PHOTOS"))
        val guestPresence = guest.presenceAck().path("data")
        assertThat(editingTargets(guestPresence)).contains(fixture.guest.memberId to "PHOTOS")
        owner.json {
            it.path("type").asText() == "PRESENCE" &&
                editingTargets(it.path("data")).contains(fixture.guest.memberId to "PHOTOS")
        }

        val requestId = UUID.randomUUID().toString()
        val saved = putTitle(fixture, "WS 연결에도 저장 결과 전파", requestId)
        val event = guest.json { it.path("type").asText() == "TITLE" }
        assertThat(event.path("requestId").asText()).isEqualTo(requestId)
        assertThat(event.path("revision").asLong()).isEqualTo(saved.path("revision").asLong())
        assertThat(event.path("data").path("value").asText()).isEqualTo("WS 연결에도 저장 결과 전파")
        assertThat(getSnapshot(fixture, fixture.guest).path("title").asText())
            .isEqualTo("WS 연결에도 저장 결과 전파")
    }

    @Test
    fun `CONNECT rejects missing invalid expired forged and wrong purpose WS credentials`() {
        val credential = credential(member())
        val now = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        val cases = linkedMapOf<String, String>()
        listOf("sub", "sid", "tokenType", "aud", "iat", "exp", "jti").forEach { claim ->
            cases["missing $claim"] = wsToken(credential, mapOf(claim to null))
        }
        cases["blank jti"] = wsToken(credential, mapOf("jti" to ""))
        cases["wrong audience"] = wsToken(credential, mapOf("aud" to "another-service"))
        cases["nonpositive subject"] = wsToken(credential, mapOf("sub" to "0"))
        cases["malformed session"] = wsToken(credential, mapOf("sid" to "not-a-uuid"))
        cases["foreign session"] = wsToken(credential, mapOf("sid" to UUID.randomUUID().toString()))
        cases["foreign member"] = wsToken(credential, mapOf("sub" to member().toString()))
        cases["future issued at"] = wsToken(credential, mapOf(
            "iat" to Date.from(now.plusSeconds(120)), "exp" to Date.from(now.plusSeconds(180))
        ))
        cases["wrong lifetime"] = wsToken(credential, mapOf("exp" to Date.from(now.plusSeconds(600))))
        cases["expired"] = wsToken(credential, mapOf(
            "iat" to Date.from(now.minusSeconds(120)), "exp" to Date.from(now.minusSeconds(60))
        ))
        cases["forged signature"] = wsToken(credential, forged = true)
        cases["refresh purpose"] = tokenProvider.createRefreshToken(credential.memberId, credential.sid)

        cases.forEach { (description, token) -> assertConnectRejected(token, description) }
        // A valid token on the same server still connects; failures above are credential-specific.
        connectToken(wsToken(credential))
    }

    @Test
    fun `expired WS reconnect is denied and a fresh WS credential reconnects without waiting sixty seconds`() {
        val credential = credential(member())
        val now = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        val expired = wsToken(credential, mapOf(
            "iat" to Date.from(now.minusSeconds(120)), "exp" to Date.from(now.minusSeconds(60))
        ))

        assertConnectRejected(expired, "expired reconnect")
        val fresh = issueWsToken(credential)
        connectToken(fresh).close()
        // No single-use token store: a still-valid WS JWT may be used again.
        connectToken(fresh)
    }

    @Test
    fun `revoked WS session loses delivery later SEND and reconnect while access connection remains active`() {
        val fixture = fixture()
        val owner = connect(fixture.owner)
        val ws = issueWsToken(fixture.guest)
        val guest = connectToken(ws)
        subscribe(owner, fixture)
        subscribe(guest, fixture)
        owner.clear()
        guest.clear()

        assertThat(sessions.delete(fixture.guest.sid, fixture.guest.memberId)).isTrue()
        putTitle(fixture, "세션 종료 뒤 변경", UUID.randomUUID().toString())
        owner.json { it.path("type").asText() == "TITLE" }
        guest.assertNoEvent("TITLE")
        guest.clear()

        guest.send(command(fixture, "presence"), mapOf("action" to "BEGIN", "target" to "DATE"))
        guest.assertNoEvent("PRESENCE")
        assertThat(editingTargets(getPresence(fixture, fixture.owner)))
            .doesNotContain(fixture.guest.memberId to "DATE")
        assertConnectRejected(ws, "revoked original WS token")
        assertConnectRejected(wsToken(fixture.guest), "new JWT cannot reactivate a revoked session")

        owner.send(command(fixture, "presence"), mapOf("action" to "BEGIN", "target" to "DATE"))
        assertThat(editingTargets(owner.presenceAck().path("data")))
            .contains(fixture.owner.memberId to "DATE")
    }

    @Test
    fun `command rejection uses activity queue only on the requesting connection and presence still works`() {
        val fixture = fixture()
        val requester = connect(fixture.owner)
        val otherConnection = connect(fixture.owner)
        for (client in listOf(requester, otherConnection)) {
            client.subscribe(topic(fixture), "topic")
            client.subscribe("/user/queue/bundle-activity", "activity")
            client.send(command(fixture, "presence"), mapOf("action" to "VIEW"))
            client.presenceAck()
        }
        requester.clear()
        otherConnection.clear()

        requester.send(command(fixture, "presence"), mapOf("action" to "UNKNOWN"))
        val rejected = requester.frame {
            it.command == "MESSAGE" && mapper.readTree(it.body).path("type").asText() == "COMMAND_REJECTED"
        }
        assertThat(rejected.headers["subscription"]).isEqualTo("activity")
        val rejection = mapper.readTree(rejected.body)
        assertThat(rejection.path("bunchId").asLong()).isEqualTo(fixture.bunchId)
        assertThat(rejection.path("bundleId").asLong()).isEqualTo(fixture.bundleId)
        assertThat(rejection.path("data").path("code").asText()).isEqualTo(ErrorCode.INVALID_INPUT.code)
        otherConnection.assertNoEvent("COMMAND_REJECTED")

        requester.send(command(fixture, "presence"), mapOf("action" to "BEGIN", "target" to "DATE"))
        assertThat(editingTargets(requester.presenceAck().path("data")))
            .containsExactly(fixture.owner.memberId to "DATE")
    }

    @Test
    fun `two connections deliver committed values and recover the latest snapshot after reconnect`() {
        val fixture = fixture()
        val owner = connect(fixture.owner)
        val guest = connect(fixture.guest)
        subscribe(owner, fixture)
        subscribe(guest, fixture)
        val requestId = UUID.randomUUID().toString()
        val saved = putTitle(fixture, "실제 저장된 제목 👨‍👩‍👧‍👦", requestId)
        val event = guest.json { it.path("type").asText() == "TITLE" }
        assertThat(event.path("data").path("value").asText()).isEqualTo("실제 저장된 제목 👨‍👩‍👧‍👦")
        assertThat(event.path("data").path("version").asLong()).isEqualTo(1)
        assertThat(event.path("requestId").asText()).isEqualTo(requestId)
        assertThat(event.path("revision").asLong()).isEqualTo(saved.path("revision").asLong())
        assertThat(event.path("revision").asLong()).isEqualTo(fixture.revision + 1)
        assertThat(event.toString()).doesNotContain("token", "sessionId", "connectionId")

        guest.close()
        // Simulate a missed event while the view is disconnected. No replay log is used.
        val later = putTitle(fixture, "연결이 끊긴 동안 저장", UUID.randomUUID().toString(), 1)
        val reconnected = connect(fixture.guest)
        subscribe(reconnected, fixture)
        reconnected.send(command(fixture, "activity"), mapOf("type" to "VIEW"))
        val recovered = reconnected.json {
            it.path("type").asText() == "ACTIVITY" && it.path("data").path("activity").asText() == "VIEW"
        }
        assertThat(recovered.path("revision").asLong()).isEqualTo(later.path("revision").asLong())
        val snapshot = getSnapshot(fixture, fixture.guest)
        assertThat(snapshot.path("title").asText()).isEqualTo("연결이 끊긴 동안 저장")
        assertThat(snapshot.path("revision").asLong()).isEqualTo(later.path("revision").asLong())

        reconnected.clear()
        bundles.delete(actor(fixture.owner), fixture.bunchId, fixture.bundleId, UUID.randomUUID().toString())
        assertThat(reconnected.json { it.path("type").asText() == "DELETED" }.path("data").isNull).isTrue()
    }

    @Test
    fun `co owner participant keeps draft rights but published comment activity is rejected`() {
        val fixture = fixture()
        jdbc.update(
            "UPDATE bunch_memberships SET role = 'CO_OWNER' WHERE bunch_id = ? AND member_id = ?",
            fixture.bunchId,
            fixture.guest.memberId
        )
        val owner = connect(fixture.owner)
        val coOwner = connect(fixture.guest)
        subscribe(owner, fixture)
        subscribe(coOwner, fixture)
        owner.clear()
        coOwner.clear()
        assertThat(getSnapshot(fixture, fixture.guest).path("permissions").path("administrator").asBoolean()).isTrue()
        assertThat(getSnapshot(fixture, fixture.guest).path("permissions").path("canEdit").asBoolean()).isTrue()

        bundles.title(
            actor(fixture.guest),
            fixture.bunchId,
            fixture.bundleId,
            BundleTextRequest("공동 관리자 제목", 0, BundleStatus.DRAFT),
            "co-owner-title"
        )
        bundles.visibility(
            actor(fixture.guest),
            fixture.bunchId,
            fixture.bundleId,
            BundleVisibilityRequest(Visibility.PRIVATE, 0, BundleStatus.DRAFT),
            "co-owner-visibility"
        )
        listOf(fixture.owner, fixture.guest).forEach { author ->
            bundles.comment(
                actor(author),
                fixture.bunchId,
                fixture.bundleId,
                BundleTextRequest("발행 코멘트", 0, BundleStatus.DRAFT),
                "co-owner-comment-${author.memberId}"
            )
        }
        val ready = bundles.get(fixture.guest.memberId, fixture.bunchId, fixture.bundleId)
        val published = bundles.publish(
            actor(fixture.guest),
            fixture.bunchId,
            fixture.bundleId,
            UUID.randomUUID(),
            PublishBundleRequest(ready.revision)
        )
        val event = coOwner.json { it.path("type").asText() == "PUBLISHED" }
        assertThat(event.path("data").path("publishedBy").asLong()).isEqualTo(fixture.guest.memberId)
        assertThat(event.path("data").path("publisherNickname").asText()).isNotBlank()
        assertThat(published.publishedBy).isEqualTo(fixture.guest.memberId)
        owner.json { it.path("type").asText() == "PUBLISHED" }
        assertThat(published.permissions.canEdit).isFalse()
        assertThat(getSnapshot(fixture, fixture.guest).path("status").asText()).isEqualTo("PUBLISHED")
        val activityBefore = jdbc.queryForObject(
            "SELECT last_activity_at FROM bunch_memberships WHERE bunch_id = ? AND member_id = ?",
            java.sql.Timestamp::class.java,
            fixture.bunchId,
            fixture.guest.memberId
        )
        coOwner.clear()
        owner.clear()

        // A real SEND must pass the inbound interceptor as well as the controller check.
        coOwner.send(command(fixture, "activity"), mapOf("type" to "COMMENT"))
        coOwner.assertNoEvent("ACTIVITY")
        owner.assertNoEvent("ACTIVITY")
        coOwner.clear()
        coOwner.send(command(fixture, "presence"), mapOf("action" to "BEGIN", "target" to "DATE"))
        coOwner.assertNoEvent("PRESENCE")
        assertThat(bundles.get(fixture.guest.memberId, fixture.bunchId, fixture.bundleId).revision)
            .isEqualTo(published.revision)
        assertThat(jdbc.queryForObject(
            "SELECT last_activity_at FROM bunch_memberships WHERE bunch_id = ? AND member_id = ?",
            java.sql.Timestamp::class.java,
            fixture.bunchId,
            fixture.guest.memberId
        )).isEqualTo(activityBefore)
    }

    @Test
    fun `existing subscriptions lose delivery after logout or membership loss and cannot publish broker messages`() {
        val fixture = fixture()
        val owner = connect(fixture.owner)
        val guest = connect(fixture.guest)
        subscribe(owner, fixture)
        subscribe(guest, fixture)
        owner.clear()
        guest.clear()

        guest.sendRaw("SEND\ndestination:${topic(fixture)}\ncontent-type:application/json\n\n" +
            "{\"bunchId\":${fixture.bunchId},\"bundleId\":${fixture.bundleId},\"type\":\"FORGED\"}\u0000")
        guest.send(command(fixture, "activity"), mapOf("type" to "VIEW"))
        guest.json { it.path("type").asText() == "ACTIVITY" && it.path("data").path("activity").asText() == "VIEW" }
        assertThat(owner.frames.toList().none { it.body.contains("FORGED") }).isTrue()
        owner.clear()
        guest.clear()

        sessions.delete(fixture.guest.sid, fixture.guest.memberId)
        bundles.comment(actor(fixture.owner), fixture.bunchId, fixture.bundleId,
            BundleTextRequest("로그아웃 뒤 변경", 0, BundleStatus.DRAFT), "logout-change")
        owner.json { it.path("type").asText() == "COMMENT" }
        guest.assertNoEvent("COMMENT")

        val thirdCredential = credential(fixture.guest.memberId)
        val third = connect(thirdCredential)
        subscribe(third, fixture)
        third.clear()
        jdbc.update("UPDATE bunch_memberships SET status = 'LEFT' WHERE bunch_id = ? AND member_id = ?",
            fixture.bunchId, fixture.guest.memberId)
        bundles.comment(actor(fixture.owner), fixture.bunchId, fixture.bundleId,
            BundleTextRequest("번치 이탈 뒤 변경", 1, BundleStatus.DRAFT), "membership-change")
        owner.json { it.path("type").asText() == "COMMENT" }
        third.assertNoEvent("COMMENT")
    }

    @Test
    fun `origin URL credentials and unauthenticated connect are rejected and foreign subscriptions receive no data`() {
        assertThatThrownBy {
            http.newWebSocketBuilder().header("Origin", "https://untrusted.example")
                .buildAsync(URI("ws://localhost:$port/ws"), WireClient()).get(3, TimeUnit.SECONDS)
        }.hasCauseInstanceOf(java.net.http.WebSocketHandshakeException::class.java)
        assertThatThrownBy {
            http.newWebSocketBuilder().header("Origin", "http://localhost:3000")
                .buildAsync(URI("ws://localhost:$port/ws?token=fake-test-value"), WireClient()).get(3, TimeUnit.SECONDS)
        }.hasCauseInstanceOf(java.net.http.WebSocketHandshakeException::class.java)
        val noCredentials = rawConnection()
        noCredentials.sendRaw("CONNECT\naccept-version:1.2\nheart-beat:0,0\n\n\u0000")
        assertThat(noCredentials.frames.poll(400, TimeUnit.MILLISECONDS)?.command).isNotEqualTo("CONNECTED")

        val fixture = fixture()
        val outsider = credential(member())
        val wire = connect(outsider)
        wire.subscribe(topic(fixture), "foreign")
        val owner = connect(fixture.owner)
        subscribe(owner, fixture)
        bundles.comment(actor(fixture.owner), fixture.bunchId, fixture.bundleId,
            BundleTextRequest("외부인에게 비노출", 0, BundleStatus.DRAFT), "foreign-change")
        owner.json { it.path("type").asText() == "COMMENT" }
        assertThat(wire.frames.poll(400, TimeUnit.MILLISECONDS)).isNull()
    }

    @Test
    fun `nonparticipant commands are silently dropped while view activity remains available`() {
        val fixture = fixture()
        val viewerCredential = credential(member())
        join(viewerCredential.memberId, issue(fixture.owner.memberId, fixture.bunchId))
        val viewer = connect(viewerCredential)
        viewer.subscribe("/user/queue/bundle-activity", "activity")
        viewer.send(command(fixture, "activity"), mapOf("type" to "VIEW"))
        viewer.json { it.path("type").asText() == "ACTIVITY" }

        val rejectedCommands = listOf(
            "presence" to mapOf("action" to "TYPE", "target" to "TITLE", "text" to "forbidden"),
            "presence" to mapOf("action" to "BEGIN", "target" to "DATE"),
            "activity" to mapOf("type" to " comment ")
        )
        rejectedCommands.forEach { (suffix, body) ->
            viewer.send(command(fixture, suffix), body)
            assertThat(viewer.frames.poll(500, TimeUnit.MILLISECONDS)).isNull()
        }

        viewer.send(command(fixture, "activity"), mapOf("type" to "VIEW"))
        val response = viewer.json { it.path("type").asText() == "ACTIVITY" }
        assertThat(response.path("data").path("activity").asText()).isEqualTo("VIEW")
        assertThat(getSnapshot(fixture, viewerCredential).path("revision").asLong()).isEqualTo(fixture.revision)
    }

    @Test
    fun `content events wait for commit and rolled back changes never reach subscribers`() {
        val fixture = fixture()
        val guest = connect(fixture.guest)
        guest.subscribe(topic(fixture), "topic")
        guest.send(command(fixture, "activity"), mapOf("type" to "VIEW"))
        guest.json { it.path("type").asText() == "ACTIVITY" }
        val transaction = TransactionTemplate(transactionManager)

        transaction.executeWithoutResult {
            bundles.visibility(
                actor(fixture.owner), fixture.bunchId, fixture.bundleId,
                BundleVisibilityRequest(Visibility.PRIVATE, 0, BundleStatus.DRAFT), "committed-visibility"
            )
            guest.assertNoEvent("VISIBILITY")
        }
        val committed = guest.json { it.path("type").asText() == "VISIBILITY" }
        assertThat(committed.path("requestId").asText()).isEqualTo("committed-visibility")
        assertThat(committed.path("data").path("value").asText()).isEqualTo("PRIVATE")

        transaction.executeWithoutResult { status ->
            bundles.visibility(
                actor(fixture.owner), fixture.bunchId, fixture.bundleId,
                BundleVisibilityRequest(Visibility.PUBLIC, 1, BundleStatus.DRAFT), "rolled-back-visibility"
            )
            status.setRollbackOnly()
        }
        guest.assertNoEvent("VISIBILITY")
        val snapshot = getSnapshot(fixture, fixture.guest)
        assertThat(snapshot.path("visibility").asText()).isEqualTo("PRIVATE")
        assertThat(snapshot.path("revision").asLong()).isEqualTo(fixture.revision + 1)
    }

    @Test
    fun `location saves deliver committed ordered locations and reconnect snapshot with stable IDs`() {
        val fixture = fixture()
        val owner = connect(fixture.owner)
        val guest = connect(fixture.guest)
        subscribe(owner, fixture)
        subscribe(guest, fixture)
        val requestId = UUID.randomUUID().toString()
        val transaction = TransactionTemplate(transactionManager)
        val saved = transaction.execute {
            val value = locations.saveDraft(actor(fixture.owner), fixture.bunchId, fixture.bundleId,
                BundleLocationsRequest(listOf(
                    BundleLocationInput("kakao", "a", "애월", "제주", 0),
                    BundleLocationInput("kakao", "b", "한담", "제주", 1)
                ), 0), requestId)
            guest.assertNoEvent("LOCATION")
            value
        }!!
        val event = guest.json { it.path("type").asText() == "LOCATION" }
        assertThat(event.path("revision").asLong()).isEqualTo(saved.revision)
        assertThat(event.path("requestId").asText()).isEqualTo(requestId)
        assertThat(event.path("data").path("version").asLong()).isEqualTo(1)
        assertThat(event.path("data").path("locations").map { it.path("externalId").asText() })
            .containsExactly("a", "b")
        transaction.executeWithoutResult { tx ->
            locations.saveDraft(actor(fixture.owner), fixture.bunchId, fixture.bundleId,
                BundleLocationsRequest(emptyList(), 1), "rollback-location")
            tx.setRollbackOnly()
        }
        guest.assertNoEvent("LOCATION")
        guest.close()
        val reconnected = connect(fixture.guest)
        subscribe(reconnected, fixture)
        val snapshot = getSnapshot(fixture, fixture.guest)
        assertThat(snapshot.path("locations").map { it.path("id").asLong() })
            .containsExactlyElementsOf(saved.locations.map { it.id })
        assertThat(snapshot.path("locationVersion").asLong()).isEqualTo(1)
        assertThat(snapshot.path("revision").asLong()).isEqualTo(saved.revision)
    }

    @Test
    fun `presence sends actual authenticated title and comment previews and restores fresh REST state`() {
        val fixture = fixture()
        val owner = connect(fixture.owner)
        val guest = connect(fixture.guest)
        subscribe(owner, fixture)
        subscribe(guest, fixture)
        val before = getSnapshot(fixture, fixture.owner)
        val activityBefore = jdbc.queryForList(
            "SELECT member_id, last_activity_at FROM bunch_memberships WHERE bunch_id = ? ORDER BY member_id",
            fixture.bunchId
        )
        owner.send(command(fixture, "presence"), mapOf("action" to "VIEW"))
        val ack = owner.presenceAck()
        assertThat(ack.path("data").path("members").size()).isEqualTo(1)
        assertThat(ack.path("revision").isNull).isTrue()
        assertThat(ack.toString()).doesNotContain("sessionId", "connectionId", "token")
        guest.json { it.path("type").asText() == "PRESENCE" }
        guest.send(command(fixture, "presence"), mapOf(
            "action" to "TYPE", "target" to "COMMENT", "text" to "실제 입력 👨‍👩‍👧‍👦",
            "memberId" to fixture.owner.memberId
        ))
        val preview = owner.json {
            it.path("type").asText() == "PRESENCE" && it.path("data").path("typing").size() == 1
        }
        assertThat(preview.path("data").path("typing").single().path("memberId").asLong())
            .isEqualTo(fixture.guest.memberId)
        assertThat(preview.path("data").path("typing").single().path("text").asText())
            .isEqualTo("실제 입력 👨‍👩‍👧‍👦")
        owner.send(command(fixture, "presence"), mapOf(
            "action" to "TYPE", "target" to "TITLE", "text" to "a".repeat(41)
        ))
        owner.json { it.path("type").asText() == "PRESENCE" && it.path("data").path("typing").size() == 2 }
        assertThat(getPresence(fixture, fixture.owner).path("typing").size()).isEqualTo(2)
        val after = getSnapshot(fixture, fixture.owner)
        assertThat(after.path("revision")).isEqualTo(before.path("revision"))
        assertThat(after.path("updatedAt")).isEqualTo(before.path("updatedAt"))
        assertThat(after.path("title")).isEqualTo(before.path("title"))
        assertThat(jdbc.queryForList(
            "SELECT member_id, last_activity_at FROM bunch_memberships WHERE bunch_id = ? ORDER BY member_id",
            fixture.bunchId
        )).isEqualTo(activityBefore)

        guest.send(command(fixture, "presence"), mapOf("action" to "BLUR"))
        owner.json {
            it.path("type").asText() == "PRESENCE" && it.path("data").path("typing").size() == 1
        }
        assertThat(getPresence(fixture, fixture.owner).path("members").size()).isEqualTo(2)
        guest.send(command(fixture, "presence"), mapOf("action" to "BACKGROUND"))
        owner.json {
            it.path("type").asText() == "PRESENCE" && it.path("data").path("members").size() == 1
        }
        val unauthorized = http.send(HttpRequest.newBuilder(URI(
            "http://localhost:$port/api/v1/bunches/${fixture.bunchId}/bundles/${fixture.bundleId}/presence"
        )).GET().build(), HttpResponse.BodyHandlers.ofString())
        assertThat(unauthorized.statusCode()).isEqualTo(401)
    }

    @Test
    fun `field editing presence is nonexclusive target scoped and leaves content and activity unchanged`() {
        val fixture = fixture()
        val owner = connect(fixture.owner)
        val guest = connect(fixture.guest)
        subscribe(owner, fixture)
        subscribe(guest, fixture)
        val before = getSnapshot(fixture, fixture.owner)
        val activityBefore = jdbc.queryForList(
            "SELECT member_id, last_activity_at FROM bunch_memberships WHERE bunch_id = ? ORDER BY member_id",
            fixture.bunchId
        )
        val startedAt = Instant.now()
        owner.send(command(fixture, "presence"), mapOf("action" to "BEGIN", "target" to "DATE"))
        assertThat(editingTargets(owner.presenceAck().path("data")))
            .containsExactly(fixture.owner.memberId to "DATE")
        guest.send(command(fixture, "presence"), mapOf("action" to "BEGIN", "target" to "LOCATION"))
        assertThat(editingTargets(guest.presenceAck().path("data"))).containsExactlyInAnyOrder(
            fixture.owner.memberId to "DATE", fixture.guest.memberId to "LOCATION"
        )
        val editing = owner.json {
            it.path("type").asText() == "PRESENCE" && it.path("data").path("editing").size() == 2
        }
        assertThat(editing.path("revision").isNull).isTrue()
        assertThat(editing.path("requestId").isNull).isTrue()
        assertThat(editingTargets(editing.path("data"))).containsExactlyInAnyOrder(
            fixture.owner.memberId to "DATE", fixture.guest.memberId to "LOCATION"
        )
        editing.path("data").path("editing").forEach { state ->
            assertThat(state.fieldNames().asSequence().toSet())
                .containsExactlyInAnyOrder("memberId", "target", "expiresAt")
            assertThat(Instant.parse(state.path("expiresAt").asText()))
                .isBetween(startedAt.plusSeconds(15), Instant.now().plusSeconds(15))
        }
        assertThat(getPresence(fixture, fixture.owner).path("editing")).isEqualTo(editing.path("data").path("editing"))
        assertThat(getPresence(fixture, fixture.guest).path("typing")).isEmpty()

        guest.clear()
        guest.send(command(fixture, "presence"), mapOf("action" to "END", "target" to "DATE"))
        assertThat(editingTargets(guest.presenceAck().path("data"))).containsExactlyInAnyOrder(
            fixture.owner.memberId to "DATE", fixture.guest.memberId to "LOCATION"
        )
        owner.clear()
        owner.send(command(fixture, "presence"), mapOf("action" to "END", "target" to "DATE"))
        assertThat(editingTargets(owner.presenceAck().path("data")))
            .containsExactly(fixture.guest.memberId to "LOCATION")

        val photoTarget = "PHOTO:${before.path("photos").single().path("id").asLong()}"
        for ((target, endAction) in listOf(
            photoTarget to "END", "LOCATION" to "END", "PHOTOS" to "END",
            "VISIBILITY" to "END", "PARTICIPANTS" to "END"
        )) {
            owner.clear()
            owner.send(command(fixture, "presence"), mapOf("action" to "BEGIN", "target" to target))
            val focused = owner.presenceAck().path("data")
            assertThat(editingTargets(focused)).containsExactlyInAnyOrder(
                fixture.owner.memberId to target, fixture.guest.memberId to "LOCATION"
            )
            assertThat(focused.path("typing")).isEmpty()
            owner.send(command(fixture, "presence"), mapOf("action" to endAction, "target" to target))
            assertThat(editingTargets(owner.presenceAck().path("data")))
                .containsExactly(fixture.guest.memberId to "LOCATION")
        }
        owner.send(command(fixture, "presence"), mapOf("action" to "BEGIN", "target" to "TITLE"))
        owner.presenceAck()
        owner.send(command(fixture, "presence"), mapOf("action" to "BEGIN", "target" to "COMMENT"))
        assertThat(editingTargets(owner.presenceAck().path("data"))).containsExactlyInAnyOrder(
            fixture.guest.memberId to "LOCATION"
        )
        owner.send(command(fixture, "presence"), mapOf("action" to "END"))
        assertThat(editingTargets(owner.presenceAck().path("data")))
            .containsExactly(fixture.guest.memberId to "LOCATION")
        owner.send(command(fixture, "presence"), mapOf("action" to "BEGIN", "target" to "TITLE"))
        owner.presenceAck()
        owner.send(command(fixture, "presence"), mapOf(
            "action" to "TYPE", "target" to "TITLE", "text" to "focus and preview are separate"
        ))
        assertThat(owner.presenceAck().path("data").path("typing").size()).isEqualTo(1)
        owner.send(command(fixture, "presence"), mapOf("action" to "STOP"))
        val stopped = owner.presenceAck().path("data")
        assertThat(stopped.path("typing")).isEmpty()
        assertThat(editingTargets(stopped)).containsExactly(fixture.guest.memberId to "LOCATION")
        guest.clear()
        guest.send(command(fixture, "presence"), mapOf("action" to "BACKGROUND"))
        assertThat(guest.presenceAck().path("data").path("editing")).isEmpty()
        assertThat(getPresence(fixture, fixture.owner).path("editing")).isEmpty()
        val after = getSnapshot(fixture, fixture.owner)
        assertThat(after.path("revision")).isEqualTo(before.path("revision"))
        assertThat(after.path("updatedAt")).isEqualTo(before.path("updatedAt"))
        assertThat(jdbc.queryForList(
            "SELECT member_id, last_activity_at FROM bunch_memberships WHERE bunch_id = ? ORDER BY member_id",
            fixture.bunchId
        )).isEqualTo(activityBefore)
    }

    @Test
    fun `location editing targets individual rows and clears deleted rows without changing content`() {
        val fixture = fixture()
        val added = locations.applyIntent(actor(fixture.owner), fixture.bunchId, fixture.bundleId,
            BundleLocationIntentRequest(BundleLocationIntent.ADD, locations = listOf(
                BundleLocationIntentPlace("lab", "first", "서울숲", "서울 성동구 뚝섬로 273"),
                BundleLocationIntentPlace("lab", "second", "성수역", "서울 성동구 아차산로 100")
            )), UUID.randomUUID().toString())
        val first = added.locations[0].id
        val second = added.locations[1].id
        val foreign = fixture()
        val foreignId = locations.applyIntent(actor(foreign.owner), foreign.bunchId, foreign.bundleId,
            BundleLocationIntentRequest(BundleLocationIntent.ADD, locations = listOf(
                BundleLocationIntentPlace("lab", "foreign", "외부 장소", "다른 번치 주소")
            )), UUID.randomUUID().toString()).locations.single().id
        val owner = connect(fixture.owner)
        val guest = connect(fixture.guest)
        subscribe(owner, fixture)
        subscribe(guest, fixture)
        val before = getSnapshot(fixture, fixture.owner)
        owner.send(command(fixture, "presence"), mapOf("action" to "BEGIN", "target" to "LOCATION:$first"))
        owner.presenceAck()
        guest.send(command(fixture, "presence"), mapOf("action" to "BEGIN", "target" to "LOCATION:$second"))
        assertThat(editingTargets(guest.presenceAck().path("data"))).containsExactlyInAnyOrder(
            fixture.owner.memberId to "LOCATION:$first", fixture.guest.memberId to "LOCATION:$second"
        )
        owner.json { it.path("data").path("editing").size() == 2 }
        assertThat(getSnapshot(fixture, fixture.owner).path("revision")).isEqualTo(before.path("revision"))
        for (target in listOf("LOCATION:$foreignId", "LOCATION:${Long.MAX_VALUE}")) {
            owner.clear()
            owner.send(command(fixture, "presence"), mapOf("action" to "BEGIN", "target" to target))
            owner.json { it.path("type").asText() == "COMMAND_REJECTED" }
            assertThat(editingTargets(getPresence(fixture, fixture.owner)))
                .contains(fixture.owner.memberId to "LOCATION:$first")
        }
        locations.applyIntent(actor(fixture.guest), fixture.bunchId, fixture.bundleId,
            BundleLocationIntentRequest(BundleLocationIntent.REMOVE, targetLocationId = first), UUID.randomUUID().toString())
        assertThat(editingTargets(getPresence(fixture, fixture.owner)))
            .containsExactly(fixture.guest.memberId to "LOCATION:$second")
        owner.clear()
        owner.send(command(fixture, "presence"), mapOf("action" to "END", "target" to "LOCATION:$first"))
        owner.presenceAck()
        guest.clear()
        guest.send(command(fixture, "presence"), mapOf("action" to "END", "target" to "LOCATION:$second"))
        assertThat(guest.presenceAck().path("data").path("editing")).isEmpty()
    }

    @Test
    fun `field editing presence rejects foreign and unknown bundle photo targets without replacing valid state`() {
        val fixture = fixture()
        val foreign = fixture()
        val foreignPhoto = getSnapshot(foreign, foreign.owner).path("photos").single().path("id").asLong()
        val owner = connect(fixture.owner)
        subscribe(owner, fixture)
        owner.send(command(fixture, "presence"), mapOf("action" to "BEGIN", "target" to "DATE"))
        owner.presenceAck()
        for (target in listOf(
            "PHOTO:$foreignPhoto", "PHOTO:${Long.MAX_VALUE}", "PICK:$foreignPhoto", "PICK:${Long.MAX_VALUE}"
        )) {
            owner.clear()
            owner.send(command(fixture, "presence"), mapOf("action" to "BEGIN", "target" to target))
            val rejection = owner.json { it.path("type").asText() == "COMMAND_REJECTED" }
            assertThat(rejection.path("data").path("code").asText()).isNotBlank()
            assertThat(editingTargets(getPresence(fixture, fixture.owner)))
                .containsExactly(fixture.owner.memberId to "DATE")
        }
        val photoId = getSnapshot(fixture, fixture.owner).path("photos").single().path("id").asLong()
        val target = "PHOTO:$photoId"
        owner.send(command(fixture, "presence"), mapOf("action" to "BEGIN", "target" to target))
        assertThat(editingTargets(owner.presenceAck().path("data")))
            .containsExactlyInAnyOrder(fixture.owner.memberId to "DATE", fixture.owner.memberId to target)
        jdbc.update("DELETE FROM bundle_photos WHERE id = ?", photoId)
        owner.send(command(fixture, "presence"), mapOf("action" to "END", "target" to target))
        assertThat(editingTargets(owner.presenceAck().path("data")))
            .containsExactly(fixture.owner.memberId to "DATE")
    }

    @Test
    fun `presence permits view but rejects nonparticipant input and revoked REST access`() {
        val fixture = fixture()
        val viewerCredential = credential(member())
        join(viewerCredential.memberId, issue(fixture.owner.memberId, fixture.bunchId))
        val viewer = connect(viewerCredential)
        val owner = connect(fixture.owner)
        subscribe(owner, fixture)
        subscribe(viewer, fixture)
        viewer.send(command(fixture, "presence"), mapOf("action" to "VIEW"))
        viewer.presenceDeliveries()
        viewer.send(command(fixture, "presence"), mapOf(
            "action" to "TYPE", "target" to "COMMENT", "text" to "not my participant field"
        ))
        viewer.assertNoEvent("PRESENCE")
        assertThat(getPresence(fixture, fixture.owner).path("typing")).isEmpty()
        viewer.clear()
        owner.clear()
        viewer.send(command(fixture, "presence"), mapOf("action" to " begin ", "target" to "DATE"))
        assertThat(viewer.frames.poll(500, TimeUnit.MILLISECONDS)).isNull()
        owner.assertNoEvent("PRESENCE")
        assertThat(getPresence(fixture, fixture.owner).path("editing")).isEmpty()
        jdbc.update(
            "UPDATE bunch_memberships SET status = 'LEFT' WHERE bunch_id = ? AND member_id = ?",
            fixture.bunchId, viewerCredential.memberId
        )
        val response = http.send(HttpRequest.newBuilder(URI(
            "http://localhost:$port/api/v1/bunches/${fixture.bunchId}/bundles/${fixture.bundleId}/presence"
        )).header("Authorization", "Bearer ${viewerCredential.access}").GET().build(),
            HttpResponse.BodyHandlers.ofString())
        assertThat(response.statusCode()).isBetween(400, 499)
    }

    @Test
    fun `presence cleanup follows commit and ignores rolled back bundle events`() {
        val fixture = fixture()
        val owner = connect(fixture.owner)
        subscribe(owner, fixture)
        owner.send(command(fixture, "presence"), mapOf("action" to "VIEW"))
        owner.json { it.path("type").asText() == "PRESENCE" }
        val transaction = TransactionTemplate(transactionManager)
        transaction.executeWithoutResult { tx ->
            events.publishEvent(BundleChangedEvent(
                fixture.bunchId, fixture.bundleId, fixture.revision, "rollback-presence", BundleEventType.DELETED, null
            ))
            assertThat(presence.get(fixture.owner.memberId, fixture.bunchId, fixture.bundleId).members).hasSize(1)
            tx.setRollbackOnly()
        }
        assertThat(getPresence(fixture, fixture.owner).path("members").size()).isEqualTo(1)
        transaction.executeWithoutResult {
            events.publishEvent(BundleChangedEvent(
                fixture.bunchId, fixture.bundleId, fixture.revision, "commit-presence", BundleEventType.PUBLISHED, null
            ))
            assertThat(presence.get(fixture.owner.memberId, fixture.bunchId, fixture.bundleId).members).hasSize(1)
        }
        assertThat(getPresence(fixture, fixture.owner).path("members")).isEmpty()
    }

    @Test
    fun `committed participation removal and deletion clear presence while rolled back removal preserves it`() {
        val fixture = fixture()
        val owner = connect(fixture.owner)
        val guest = connect(fixture.guest)
        val secondGuest = connect(fixture.guest)
        subscribe(owner, fixture)
        subscribe(guest, fixture)
        subscribe(secondGuest, fixture)
        guest.send(command(fixture, "presence"), mapOf("action" to "BEGIN", "target" to "DATE"))
        assertThat(editingTargets(guest.presenceAck().path("data")))
            .containsExactly(fixture.guest.memberId to "DATE")
        secondGuest.send(command(fixture, "presence"), mapOf(
            "action" to "TYPE", "target" to "COMMENT", "text" to "both connections leave after commit"
        ))
        secondGuest.json { it.path("type").asText() == "PRESENCE" && it.path("data").path("typing").size() == 1 }
        val transaction = TransactionTemplate(transactionManager)
        transaction.executeWithoutResult { tx ->
            bundles.removeParticipant(actor(fixture.owner), fixture.bunchId, fixture.bundleId,
                fixture.guest.memberId, "rollback-removal")
            assertThat(presence.get(fixture.owner.memberId, fixture.bunchId, fixture.bundleId).members).hasSize(1)
            tx.setRollbackOnly()
        }
        assertThat(getPresence(fixture, fixture.owner).path("members").size()).isEqualTo(1)
        assertThat(editingTargets(getPresence(fixture, fixture.owner)))
            .contains(fixture.guest.memberId to "DATE")
        bundles.removeParticipant(actor(fixture.owner), fixture.bunchId, fixture.bundleId,
            fixture.guest.memberId, "commit-removal")
        assertThat(getPresence(fixture, fixture.owner).path("members")).isEmpty()
        assertThat(getPresence(fixture, fixture.owner).path("editing")).isEmpty()
        secondGuest.clear()
        secondGuest.send(command(fixture, "presence"), mapOf(
            "action" to "TYPE", "target" to "COMMENT", "text" to "removed input"
        ))
        secondGuest.assertNoEvent("PRESENCE")
        owner.send(command(fixture, "presence"), mapOf("action" to "VIEW"))
        owner.json { it.path("type").asText() == "PRESENCE" && it.path("data").path("members").size() == 1 }
        bundles.delete(actor(fixture.owner), fixture.bunchId, fixture.bundleId, "delete-presence")
        // The bundle no longer exists, so REST correctly rejects reads. The cleared
        // in-memory state is also verified by the unit cleanup test.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM bundles WHERE id = ?", Long::class.java,
            fixture.bundleId)).isZero()
    }

    @Test
    fun `actual publish clears preview and refuses subsequent presence commands`() {
        val fixture = fixture()
        bundles.title(actor(fixture.owner), fixture.bunchId, fixture.bundleId,
            BundleTextRequest("발행할 제목", 0, BundleStatus.DRAFT), "presence-title")
        listOf(fixture.owner, fixture.guest).forEach { author ->
            bundles.comment(actor(author), fixture.bunchId, fixture.bundleId,
                BundleTextRequest("발행 코멘트", 0, BundleStatus.DRAFT), "presence-comment-${author.memberId}")
        }
        val owner = connect(fixture.owner)
        val guest = connect(fixture.guest)
        subscribe(owner, fixture)
        subscribe(guest, fixture)
        guest.send(command(fixture, "presence"), mapOf(
            "action" to "TYPE", "target" to "COMMENT", "text" to "미저장 preview"
        ))
        guest.json { it.path("type").asText() == "PRESENCE" && it.path("data").path("typing").size() == 1 }
        owner.clear()
        owner.send(command(fixture, "presence"), mapOf("action" to "BEGIN", "target" to "DATE"))
        assertThat(editingTargets(owner.presenceAck().path("data")))
            .contains(fixture.owner.memberId to "DATE")
        val home = connect(fixture.owner)
        home.subscribe("/topic/bunches/${fixture.bunchId}", "home")
        subscribe(home, fixture)
        bundles.publish(actor(fixture.owner), fixture.bunchId, fixture.bundleId, UUID.randomUUID(),
            PublishBundleRequest(visibility = Visibility.PRIVATE))
        assertThat(home.signal(fixture.bunchId)).isEqualTo("home:BUNDLE_PUBLISHED")
        assertThat(getPresence(fixture, fixture.owner).path("members")).isEmpty()
        assertThat(getPresence(fixture, fixture.owner).path("typing")).isEmpty()
        assertThat(getPresence(fixture, fixture.owner).path("editing")).isEmpty()
        owner.clear()
        owner.send(command(fixture, "presence"), mapOf("action" to "VIEW"))
        val rejection = owner.json { it.path("type").asText() == "COMMAND_REJECTED" }
        assertThat(rejection.path("data").path("code").asText())
            .isEqualTo(ErrorCode.BUNDLE_STATE_CONFLICT.code)
        assertThat(getPresence(fixture, fixture.owner).path("members")).isEmpty()
    }

    @Test
    fun `one STOMP connection keeps uploads beside date and typing while targeted end preserves other editors`() {
        val fixture = fixture()
        val owner = connect(fixture.owner)
        val guest = connect(fixture.guest)
        subscribe(owner, fixture)
        subscribe(guest, fixture)
        val before = getSnapshot(fixture, fixture.owner)
        val activityBefore = jdbc.queryForList(
            "SELECT member_id, last_activity_at FROM bunch_memberships WHERE bunch_id = ? ORDER BY member_id",
            fixture.bunchId
        )
        owner.send(command(fixture, "presence"), mapOf("action" to "BEGIN", "target" to "PHOTOS"))
        owner.presenceAck()
        owner.send(command(fixture, "presence"), mapOf("action" to "BEGIN", "target" to "DATE"))
        assertThat(editingTargets(owner.presenceAck().path("data"))).containsExactlyInAnyOrder(
            fixture.owner.memberId to "DATE", fixture.owner.memberId to "PHOTOS"
        )
        guest.send(command(fixture, "presence"), mapOf("action" to "BEGIN", "target" to "PHOTOS"))
        assertThat(editingTargets(guest.presenceAck().path("data"))).containsExactlyInAnyOrder(
            fixture.owner.memberId to "DATE", fixture.owner.memberId to "PHOTOS", fixture.guest.memberId to "PHOTOS"
        )
        owner.json { it.path("type").asText() == "PRESENCE" && it.path("data").path("editing").size() == 3 }
        owner.send(command(fixture, "presence"), mapOf("action" to "END", "target" to "DATE"))
        val photoEditors = listOf(fixture.owner.memberId to "PHOTOS", fixture.guest.memberId to "PHOTOS")
        assertThat(editingTargets(owner.presenceAck().path("data"))).containsExactlyInAnyOrderElementsOf(photoEditors)
        listOf("TITLE", "COMMENT").forEach { target ->
            owner.send(command(fixture, "presence"), mapOf("action" to "BEGIN", "target" to target))
            val focused = owner.presenceAck().path("data")
            assertThat(editingTargets(focused)).containsExactlyInAnyOrderElementsOf(photoEditors)
            assertThat(focused.path("typing")).isEmpty()
        }
        val photoId = before.path("photos").single().path("id").asLong()
        owner.send(command(fixture, "presence"), mapOf("action" to "BEGIN", "target" to "PICK:$photoId"))
        assertThat(owner.json { it.path("type").asText() == "COMMAND_REJECTED" }
            .path("data").path("code").asText()).isEqualTo(ErrorCode.INVALID_INPUT.code)
        assertThat(editingTargets(getPresence(fixture, fixture.owner)))
            .containsExactlyInAnyOrderElementsOf(photoEditors)
        owner.send(command(fixture, "presence"), mapOf(
            "action" to "TYPE", "target" to "COMMENT", "text" to "업로드 중 코멘트 입력"
        ))
        assertThat(owner.presenceAck().path("data").path("typing").single().path("text").asText())
            .isEqualTo("업로드 중 코멘트 입력")
        owner.send(command(fixture, "presence"), mapOf("action" to "BLUR", "target" to "DATE"))
        val unrelatedBlur = owner.presenceAck().path("data")
        assertThat(unrelatedBlur.path("typing")).hasSize(1)
        assertThat(editingTargets(unrelatedBlur)).containsExactlyInAnyOrderElementsOf(photoEditors)
        owner.send(command(fixture, "presence"), mapOf("action" to "STOP", "target" to "COMMENT"))
        val stopped = owner.presenceAck().path("data")
        assertThat(stopped.path("typing")).isEmpty()
        assertThat(editingTargets(stopped)).containsExactlyInAnyOrderElementsOf(photoEditors)
        owner.send(command(fixture, "presence"), mapOf("action" to "END", "target" to "PHOTOS"))
        assertThat(editingTargets(owner.presenceAck().path("data")))
            .containsExactly(fixture.guest.memberId to "PHOTOS")
        guest.send(command(fixture, "presence"), mapOf("action" to "BACKGROUND"))
        assertThat(guest.presenceAck().path("data").path("editing")).isEmpty()
        val after = getSnapshot(fixture, fixture.owner)
        listOf("revision", "titleVersion", "dateVersion", "locationVersion", "updatedAt").forEach { field ->
            assertThat(after.path(field)).isEqualTo(before.path(field))
        }
        assertThat(jdbc.queryForList(
            "SELECT member_id, last_activity_at FROM bunch_memberships WHERE bunch_id = ? ORDER BY member_id",
            fixture.bunchId
        )).isEqualTo(activityBefore)
    }

    @Test
    fun `STOMP TYPE expires in three seconds while independent upload indicator remains`() {
        val fixture = fixture()
        val owner = connect(fixture.owner)
        val guest = connect(fixture.guest)
        subscribe(owner, fixture)
        subscribe(guest, fixture)
        owner.send(command(fixture, "presence"), mapOf("action" to "BEGIN", "target" to "PHOTOS"))
        owner.presenceAck()
        val sentAt = Instant.now()
        owner.send(command(fixture, "presence"), mapOf(
            "action" to "TYPE", "target" to "TITLE", "text" to "입력 신호만 표시"
        ))
        val typed = owner.presenceAck().path("data")
        assertThat(typed.path("typing")).hasSize(1)
        assertThat(editingTargets(typed)).containsExactly(fixture.owner.memberId to "PHOTOS")
        val expiresAt = Instant.parse(typed.path("typing").single().path("expiresAt").asText())
        assertThat(expiresAt).isBetween(sentAt.plusSeconds(3), Instant.now().plusSeconds(3))
        guest.json { it.path("type").asText() == "PRESENCE" && it.path("data").path("typing").size() == 1 }
        // The test profile disables SchedulingConfig with async-job.worker.enabled=false.
        // Run the real expiry tick after its advertised deadline, then assert wire delivery.
        val remainingMillis = Duration.between(Instant.now(), expiresAt).toMillis()
        if (remainingMillis >= 0) Thread.sleep(remainingMillis + 1)
        presence.expire()
        val expired = guest.json {
            it.path("type").asText() == "PRESENCE" && it.path("data").path("typing").isEmpty
        }.path("data")
        assertThat(editingTargets(expired)).containsExactly(fixture.owner.memberId to "PHOTOS")
        assertThat(getPresence(fixture, fixture.owner).path("typing")).isEmpty()
    }

    @Test
    fun `join and personal notifications wait for commit and leaving revokes the bunch topic`() {
        val fixture = fixture()
        val id = fixture.bunchId
        val owner = connect(fixture.owner)
        val newcomer = credential(member())
        val client = connect(newcomer)
        val topic = "/topic/bunches/$id"
        owner.subscribe(topic, "home")
        owner.subscribe("/user/queue/notifications", "bell")
        client.subscribe(topic, "foreign")
        client.subscribe("/user/queue/notifications", "bell")
        subscribe(owner, fixture)
        val invitation = issue(fixture.owner.memberId, id)
        TransactionTemplate(transactionManager).executeWithoutResult {
            join(newcomer.memberId, invitation)
            it.setRollbackOnly()
        }
        owner.assertNoEvent("MEMBER_JOINED", "NOTIFICATION_CREATED")
        join(newcomer.memberId, invitation)
        val signals = List(2) { owner.signal(id) }
        assertThat(signals).containsExactlyInAnyOrder("home:MEMBER_JOINED", "bell:NOTIFICATION_CREATED")
        client.assertNoEvent("MEMBER_JOINED", "NOTIFICATION_CREATED")

        client.subscribe(topic, "home")
        subscribe(client, fixture)
        val photoId = getSnapshot(fixture, fixture.owner).path("photos")[0].path("photoId").asLong()
        val response = http.send(
            HttpRequest.newBuilder(URI("http://localhost:$port/api/v1/bunches/$id/photos/date"))
                .header("Authorization", "Bearer ${fixture.owner.access}")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("""{"photoIds":[$photoId],"capturedDate":"2024-05-01"}"""))
                .build(),
            HttpResponse.BodyHandlers.ofString()
        )
        assertThat(response.statusCode()).isEqualTo(200)
        assertThat(client.signal(id)).isEqualTo("home:PHOTO_CHANGED")
        assertThat(owner.signal(id)).isEqualTo("home:PHOTO_CHANGED")
        val membership = jdbc.queryForObject(
            "SELECT id FROM bunch_memberships WHERE member_id = ? AND bunch_id = ?",
            Long::class.java, newcomer.memberId, id
        )!!
        val version = bunchRows.findById(id).orElseThrow().membershipVersion
        exits.leave(newcomer.memberId, id, UUID.randomUUID(), BunchMembershipExitRequest(membership, version))
        assertThat(owner.signal(id)).isEqualTo("home:MEMBER_LEFT")
        photoSignal(id)
        client.assertNoEvent("MEMBER_LEFT", "PHOTO_CHANGED")
    }

    @Test
    fun `home refresh coalesces committed draft and profile changes without sending activity`() {
        val fixture = fixture()
        val id = fixture.bunchId
        val guest = connect(fixture.guest)
        guest.subscribe("/topic/bunches/$id", "home")
        subscribe(guest, fixture)
        guest.assertNoEvent("BUNCH_HOME_CHANGED")
        val transaction = TransactionTemplate(transactionManager)
        transaction.executeWithoutResult {
            events.publishEvent(BunchHomeChangedEvent(id))
            it.setRollbackOnly()
        }
        guest.assertNoEvent("BUNCH_HOME_CHANGED")
        putTitle(fixture, "새 제목", UUID.randomUUID().toString())
        assertThat(guest.signal(id)).isEqualTo("home:BUNCH_HOME_CHANGED")
        transaction.executeWithoutResult {
            events.publishEvent(BunchHomeChangedEvent(id))
            events.publishEvent(BunchHomeChangedEvent(id))
            events.publishEvent(PhotoChangedEvent(id, null, true))
            guest.assertNoEvent("BUNCH_HOME_CHANGED", "PHOTO_CHANGED")
        }
        assertThat(List(2) { guest.signal(id) })
            .containsExactlyInAnyOrder("home:BUNCH_HOME_CHANGED", "home:PHOTO_CHANGED")
        guest.assertNoEvent("BUNCH_HOME_CHANGED", "PHOTO_CHANGED")
    }

    @Test
    fun `merged activity and unread changes reach only the recipient after commit`() {
        val fixture = fixture()
        val id = fixture.bunchId
        val guestId = fixture.guest.memberId
        val guest = connect(fixture.guest)
        val owner = connect(fixture.owner)
        listOf(guest, owner).forEach {
            it.subscribe("/user/queue/notifications", "bell")
            it.subscribe("/topic/bunches/$id", "home")
            subscribe(it, fixture)
        }
        val transaction = TransactionTemplate(transactionManager)
        val bundle = bundleRows.findById(fixture.bundleId).orElseThrow()
        fun activity() = notificationWriter.draftActivity(fixture.owner.memberId, bundle, UUID.randomUUID().toString(), 1)
        transaction.executeWithoutResult { activity() }
        assertThat(guest.signal(id)).isEqualTo("bell:NOTIFICATION_CREATED")
        transaction.executeWithoutResult {
            notifications.readAll(guestId, id)
            it.setRollbackOnly()
        }
        guest.assertNoEvent("NOTIFICATION_CHANGED")
        notifications.readAll(guestId, id)
        assertThat(guest.signal(id)).isEqualTo("bell:NOTIFICATION_CHANGED")
        notifications.readAll(guestId, id)
        guest.assertNoEvent("NOTIFICATION_CHANGED")
        transaction.executeWithoutResult { activity() }
        assertThat(guest.signal(id)).isEqualTo("bell:NOTIFICATION_CHANGED")
        val inbox = notifications.list(guestId, id, 0, 50)
        assertThat(inbox.unreadCount).isEqualTo(1L)
        notifications.read(guestId, id, inbox.items.first { it.readAt == null }.id)
        assertThat(guest.signal(id)).isEqualTo("bell:NOTIFICATION_CHANGED")
        owner.assertNoEvent("NOTIFICATION_CREATED", "NOTIFICATION_CHANGED")
    }

    @Test
    fun `photo changes in one transaction send one refresh per bunch and later commits still notify`() {
        val fixture = fixture()
        val id = fixture.bunchId
        val owner = connect(fixture.owner)
        owner.subscribe("/topic/bunches/$id", "home")
        subscribe(owner, fixture)

        TransactionTemplate(transactionManager).executeWithoutResult {
            events.publishEvent(PhotoChangedEvent(id, null, true))
            events.publishEvent(UndatedPhotoChangedEvent(id))
            events.publishEvent(UndatedPhotoChangedEvent(id))
            owner.assertNoEvent("PHOTO_CHANGED")
        }
        assertThat(owner.signal(id)).isEqualTo("home:PHOTO_CHANGED")
        owner.assertNoEvent("PHOTO_CHANGED")
        photoSignal(id)
        assertThat(owner.signal(id)).isEqualTo("home:PHOTO_CHANGED")
    }

    @Test
    fun `bunch changes respect rollback suspension and unsubscribe`() {
        val fixture = fixture()
        val id = fixture.bunchId
        val owner = connect(fixture.owner)
        owner.subscribe("/topic/bunches/$id", "home")
        subscribe(owner, fixture)
        TransactionTemplate(transactionManager).executeWithoutResult {
            events.publishEvent(PhotoChangedEvent(id, null, true))
            owner.assertNoEvent("PHOTO_CHANGED")
            it.setRollbackOnly()
        }
        owner.assertNoEvent("PHOTO_CHANGED")
        jdbc.update(
            "INSERT INTO bunch_suspensions (bunch_id, period, started_at, ends_at) VALUES (?, 'PERMANENT', now(), NULL)",
            id
        )
        try {
            photoSignal(id)
            owner.assertNoEvent("PHOTO_CHANGED")
        } finally {
            jdbc.update("DELETE FROM bunch_suspensions WHERE bunch_id = ?", id)
        }
        TransactionTemplate(transactionManager).executeWithoutResult {
            events.publishEvent(UndatedPhotoChangedEvent(id))
        }
        assertThat(owner.signal(id)).isEqualTo("home:PHOTO_CHANGED")
        jdbc.update(
            "INSERT INTO member_suspensions (member_id, period, started_at, ends_at) VALUES (?, 'PERMANENT', now(), NULL)",
            fixture.owner.memberId
        )
        try {
            photoSignal(id)
            owner.assertNoEvent("PHOTO_CHANGED")
            assertConnectRejected(fixture.owner.access, "suspended member")
        } finally {
            jdbc.update("DELETE FROM member_suspensions WHERE member_id = ?", fixture.owner.memberId)
        }
        owner.sendRaw("UNSUBSCRIBE\nid:home\n\n\u0000")
        owner.send(command(fixture, "activity"), mapOf("type" to "VIEW"))
        owner.json { it.path("type").asText() == "ACTIVITY" }
        photoSignal(id)
        owner.assertNoEvent("PHOTO_CHANGED")
    }

    private fun photoSignal(id: Long) {
        TransactionTemplate(transactionManager).executeWithoutResult {
            events.publishEvent(PhotoChangedEvent(id, null, true))
        }
    }

    private fun WireClient.signal(id: Long): String {
        val frame = frame { it.command == "MESSAGE" && it.headers["subscription"] in setOf("home", "bell") }
        val body = mapper.readTree(frame.body)
        assertThat(body.fieldNames().asSequence().toSet()).containsExactlyInAnyOrder("type", "bunchId")
        assertThat(body.path("bunchId").asLong()).isEqualTo(id)
        return "${frame.headers["subscription"]}:${body.path("type").asText()}"
    }

    private fun editingTargets(data: JsonNode): List<Pair<Long, String>> {
        assertThat(data.path("editing").isArray).isTrue()
        return data.path("editing").map { it.path("memberId").asLong() to it.path("target").asText() }
    }

    private fun getPresence(fixture: Fixture, credential: Credential): JsonNode {
        val response = http.send(HttpRequest.newBuilder(URI(
            "http://localhost:$port/api/v1/bunches/${fixture.bunchId}/bundles/${fixture.bundleId}/presence"
        )).header("Authorization", "Bearer ${credential.access}").GET().build(), HttpResponse.BodyHandlers.ofString())
        assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(200)
        return mapper.readTree(response.body()).path("data")
    }

    private fun fixture(): Fixture {
        val owner = credential(member())
        val guest = credential(member())
        val bunchId = create(owner.memberId).id
        join(guest.memberId, issue(owner.memberId, bunchId))
        val asset = assets.saveAndFlush(ImageAsset(objectKey = "photos/${UUID.randomUUID()}/original.jpg"))
        ownAssets.add(asset.id)
        val photo = photoRows.saveAndFlush(Photo(
            bunch = bunchRows.findById(bunchId).orElseThrow(), imageAsset = asset,
            fileHash = UUID.randomUUID().toString().replace("-", "").repeat(2), processingStatus = ProcessingStatus.READY
        ))
        listOf(owner, guest).forEach { uploaderRows.saveAndFlush(PhotoUploader(
            photo = photo, member = members.findById(it.memberId).orElseThrow(), uploadBatchId = UUID.randomUUID()
        )) }
        val bundle = bundles.create(
            actor(owner), bunchId, UUID.randomUUID(),
            CreateBundleRequest(listOf(photo.id), participantMemberIds = listOf(guest.memberId))
        )
        return Fixture(owner, guest, bunchId, bundle.id, bundle.revision)
    }

    private fun credential(memberId: Long): Credential {
        val pair = tokenProvider.generateToken(memberId, "ROLE_USER")
        val sid = tokenProvider.getSessionId(pair.accessToken)
        sessions.save(sid, memberId, pair.refreshToken, tokenProvider.getRefreshTokenValiditySeconds())
        return Credential(memberId, sid, pair.accessToken).also(credentials::add)
    }

    private fun actor(value: Credential) = BundleActor(value.memberId, value.sid)
    private fun topic(fixture: Fixture) = "/topic/bunches/${fixture.bunchId}/bundles/${fixture.bundleId}"
    private fun command(fixture: Fixture, suffix: String) =
        "/app/bunches/${fixture.bunchId}/bundles/${fixture.bundleId}/$suffix"

    private fun rawConnection(): WireClient = WireClient().also { client ->
        client.socket = http.newWebSocketBuilder().header("Origin", "http://localhost:3000")
            .buildAsync(URI("ws://localhost:$port/ws"), client).get(5, TimeUnit.SECONDS)
        connections.add(client)
    }

    private fun connect(credential: Credential): WireClient = connectToken(credential.access)

    private fun connectToken(token: String): WireClient = rawConnection().also {
        it.sendRaw("CONNECT\naccept-version:1.2\nheart-beat:0,0\nAuthorization:Bearer $token\n\n\u0000")
        assertThat(it.frame { frame -> frame.command == "CONNECTED" }.command).isEqualTo("CONNECTED")
    }

    private fun assertConnectRejected(token: String, description: String) {
        val client = rawConnection()
        client.sendRaw("CONNECT\naccept-version:1.2\nheart-beat:0,0\nAuthorization:Bearer $token\n\n\u0000")
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500)
        while (System.nanoTime() < deadline) {
            val frame = client.frames.poll(50, TimeUnit.MILLISECONDS) ?: continue
            assertThat(frame.command).describedAs(description).isNotEqualTo("CONNECTED")
        }
        client.close()
    }

    private fun issueWsToken(credential: Credential): String {
        val response = http.send(
            HttpRequest.newBuilder(URI("http://localhost:$port/api/v1/auth/ws-token"))
                .header("Authorization", "Bearer ${credential.access}")
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(),
            HttpResponse.BodyHandlers.ofString()
        )
        // Do not include the response body in assertion messages: it contains a credential.
        assertThat(response.statusCode()).isEqualTo(200)
        assertThat(response.headers().firstValue("Cache-Control").orElse(""))
            .isEqualTo("no-store")
        val data = mapper.readTree(response.body()).path("data")
        val token = data.path("token").asText()
        assertThat(token.isNotBlank()).isTrue()
        assertThat(Instant.parse(data.path("expiresAt").asText())).isAfter(Instant.now())
        return token
    }

    private fun wsToken(
        credential: Credential,
        overrides: Map<String, Any?> = emptyMap(),
        forged: Boolean = false
    ): String {
        val issuedAt = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(1)
        val claims = mapOf<String, Any?>(
            "sub" to credential.memberId.toString(),
            "sid" to credential.sid,
            "tokenType" to "ws",
            "aud" to "bunch-ws",
            "iat" to Date.from(issuedAt),
            "exp" to Date.from(issuedAt.plusSeconds(60)),
            "jti" to UUID.randomUUID().toString()
        ) + overrides
        val keyBytes = if (forged) ByteArray(64) { 42 } else Base64.getDecoder().decode(jwtSecret)
        return Jwts.builder()
            .setClaims(claims.filterValues { it != null })
            .signWith(Keys.hmacShaKeyFor(keyBytes), SignatureAlgorithm.HS512)
            .compact()
    }

    private fun subscribe(client: WireClient, fixture: Fixture) {
        client.subscribe(topic(fixture), "topic")
        client.subscribe("/user/queue/bundle-activity", "activity")
        client.send(command(fixture, "activity"), mapOf("type" to "VIEW"))
        client.json { it.path("type").asText() == "ACTIVITY" && it.path("data").path("activity").asText() == "VIEW" }
        client.clear()
    }

    private fun putTitle(fixture: Fixture, value: String, requestId: String, version: Long = 0): JsonNode {
        val body = mapper.writeValueAsString(mapOf(
            "value" to value, "expectedVersion" to version, "mode" to "DRAFT"
        ))
        val response = http.send(HttpRequest.newBuilder(URI(
            "http://localhost:$port/api/v1/bunches/${fixture.bunchId}/bundles/${fixture.bundleId}/title"
        )).header("Authorization", "Bearer ${fixture.owner.access}")
            .header("Content-Type", "application/json")
            .header("X-Request-Id", requestId).PUT(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString())
        assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(200)
        return mapper.readTree(response.body()).path("data")
    }

    private fun getSnapshot(fixture: Fixture, credential: Credential): JsonNode {
        val response = http.send(HttpRequest.newBuilder(URI(
            "http://localhost:$port/api/v1/bunches/${fixture.bunchId}/bundles/${fixture.bundleId}"
        )).header("Authorization", "Bearer ${credential.access}").GET().build(), HttpResponse.BodyHandlers.ofString())
        assertThat(response.statusCode()).isEqualTo(200)
        return mapper.readTree(response.body()).path("data")
    }

    private data class Credential(val memberId: Long, val sid: String, val access: String)
    private data class Fixture(
        val owner: Credential, val guest: Credential, val bunchId: Long, val bundleId: Long, val revision: Long
    )
    private data class Frame(val command: String, val headers: Map<String, String>, val body: String)

    private inner class WireClient : WebSocket.Listener {
        lateinit var socket: WebSocket
        val frames = LinkedBlockingQueue<Frame>()
        private val buffer = StringBuilder()

        override fun onOpen(webSocket: WebSocket) { webSocket.request(1) }

        @Synchronized
        override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*> {
            buffer.append(data)
            var end = buffer.indexOf("\u0000")
            while (end >= 0) {
                val raw = buffer.substring(0, end).trimStart('\n', '\r')
                buffer.delete(0, end + 1)
                val parts = raw.split("\n\n", limit = 2)
                val lines = parts.first().split('\n')
                frames.add(Frame(lines.first(), lines.drop(1).associate {
                    it.substringBefore(':') to it.substringAfter(':')
                }, parts.getOrElse(1) { "" }))
                end = buffer.indexOf("\u0000")
            }
            webSocket.request(1)
            return CompletableFuture.completedFuture(null)
        }

        fun sendRaw(value: String) { socket.sendText(value, true).get(3, TimeUnit.SECONDS) }
        fun send(destination: String, value: Any) {
            sendRaw("SEND\ndestination:$destination\ncontent-type:application/json\n\n${mapper.writeValueAsString(value)}\u0000")
        }
        fun subscribe(destination: String, id: String) {
            sendRaw("SUBSCRIBE\nid:$id\ndestination:$destination\nack:auto\n\n\u0000")
        }
        fun presenceDeliveries() {
            val subscriptions = mutableSetOf<String>()
            while (subscriptions.size < 2) {
                val delivery = frame {
                    it.command == "MESSAGE" && mapper.readTree(it.body).path("type").asText() == "PRESENCE"
                }
                subscriptions.add(delivery.headers.getValue("subscription"))
            }
            assertThat(subscriptions).containsExactlyInAnyOrder("topic", "activity")
        }

        fun presenceAck(): JsonNode = mapper.readTree(frame {
            it.command == "MESSAGE" && it.headers["subscription"] == "activity" &&
                mapper.readTree(it.body).path("type").asText() == "PRESENCE"
        }.body)

        fun json(predicate: (JsonNode) -> Boolean): JsonNode = mapper.readTree(frame {
            if (it.command != "MESSAGE") false else {
                val message = mapper.readTree(it.body)
                assertThat(message.fieldNames().asSequence().toSet()).containsExactlyInAnyOrder(
                    "type", "bunchId", "bundleId", "revision", "requestId", "data"
                )
                assertThat(BundleEventType.entries.map { type -> type.name }).contains(message.path("type").asText())
                predicate(message)
            }
        }.body)
        fun frame(predicate: (Frame) -> Boolean): Frame {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline) {
                val frame = frames.poll(100, TimeUnit.MILLISECONDS) ?: continue
                if (predicate(frame)) return frame
            }
            throw AssertionError("Expected STOMP frame was not delivered within five seconds")
        }
        fun assertNoEvent(vararg types: String) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500)
            while (System.nanoTime() < deadline) {
                val frame = frames.poll(50, TimeUnit.MILLISECONDS) ?: continue
                val actual = runCatching { mapper.readTree(frame.body).path("type").asText() }.getOrDefault("")
                assertThat(actual).isNotIn(*types)
            }
        }
        fun clear() { frames.clear() }
        fun close() { if (::socket.isInitialized) socket.abort() }
    }
}
