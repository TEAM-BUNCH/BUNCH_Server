package com.bunch.bundle

import com.bunch.bunch.BunchIntegrationSupport
import com.bunch.bunch.domain.BunchRepository
import com.bunch.bunch.domain.Visibility
import com.bunch.bundle.api.dto.BundleChangedEvent
import com.bunch.bundle.api.dto.BundleDateRequest
import com.bunch.bundle.api.dto.BundleParticipantRequest
import com.bunch.bundle.api.dto.BundleTextRequest
import com.bunch.bundle.api.dto.PublishBundleRequest
import com.bunch.bundle.domain.BundleEventType
import com.bunch.bundle.domain.BundleStatus
import com.bunch.global.exception.ErrorCode
import com.bunch.global.redis.RefreshTokenRepository
import com.bunch.global.security.TokenProvider
import com.bunch.image.domain.ImageAsset
import com.bunch.image.domain.ImageAssetRepository
import com.bunch.photo.domain.DateSource
import com.bunch.photo.domain.Photo
import com.bunch.photo.domain.PhotoRepository
import com.bunch.photo.domain.PhotoUploader
import com.bunch.photo.domain.PhotoUploaderRepository
import com.bunch.photo.domain.ProcessingStatus
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.event.ApplicationEvents
import org.springframework.test.context.event.RecordApplicationEvents
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@RecordApplicationEvents
class BundleHttpIntegrationTest : BunchIntegrationSupport() {
    @Autowired
    private lateinit var mvc: MockMvc

    @Autowired
    private lateinit var events: ApplicationEvents

    @Autowired
    private lateinit var mapper: ObjectMapper

    @Autowired
    private lateinit var tokens: TokenProvider

    @Autowired
    private lateinit var sessions: RefreshTokenRepository

    @Autowired
    private lateinit var bunchRepository: BunchRepository

    @Autowired
    private lateinit var imageAssets: ImageAssetRepository

    @Autowired
    private lateinit var photos: PhotoRepository

    @Autowired
    private lateinit var photoUploaders: PhotoUploaderRepository

    private val sessionIds = mutableListOf<Pair<String, Long>>()
    private val ownedAssetIds = mutableListOf<Long>()

    @AfterEach
    fun cleanBundleReferencesBeforeBunchSupport() {
        // BunchIntegrationSupport removes bunches and members in its superclass hook.
        // Clear bundle rows and Photo fixtures first so RESTRICT FKs remain removable.
        jdbc.execute("DROP TRIGGER IF EXISTS bundle_test_reject_participant ON bundle_participants")
        jdbc.execute("DROP TRIGGER IF EXISTS bundle_test_reject_photo ON bundle_photos")
        jdbc.execute("DROP FUNCTION IF EXISTS bunch_test_reject_write()")
        jdbc.update("DELETE FROM bundle_comments")
        jdbc.update("DELETE FROM bundle_participants")
        jdbc.update("DELETE FROM bundle_photos")
        jdbc.update("DELETE FROM bundle_requests")
        jdbc.update("DELETE FROM bundles")
        jdbc.update("DELETE FROM photo_uploaders")
        jdbc.update("DELETE FROM photos")
        ownedAssetIds.forEach { jdbc.update("DELETE FROM image_assets WHERE id = ?", it) }
        ownedAssetIds.clear()

        sessionIds.forEach { (sessionId, memberId) -> sessions.delete(sessionId, memberId) }
        sessionIds.clear()
    }

    @Test
    fun `bundle snapshots omit legacy edit leases`() {
        val fixture = fixture(photoCount = 1)
        val created = createDraft(fixture.owner, fixture.bunchId, fixture.photoIds.single())
        val saved = detail(fixture.owner, fixture.bunchId, created.path("id").asLong())

        assertThat(created.has("leases")).isFalse()
        assertThat(saved.has("leases")).isFalse()
    }

    @Test
    fun `title CRDT accepts authenticated base64 state and rejects malformed binary`() {
        val f = fixture(photoCount = 1)
        val draft = createDraft(f.owner, f.bunchId, f.photoIds.single())
        val id = draft.path("id").asLong()
        val state = java.util.Base64.getDecoder().decode(draft.path("titleCrdtState").asText())
        val document = org.automerge.Document.load(state)
        val changed = try {
            val text = (document.get(org.automerge.ObjectId.ROOT, "title").get() as org.automerge.AmValue.Text).id
            document.startTransaction().use {
                it.spliceText(text, 0, 0, "공동 제목")
                it.commit()
            }
            document.save()
        } finally {
            document.free()
        }
        val path = "/api/v1/bunches/${f.bunchId}/bundles/$id/title/crdt"
        mvc.perform(patch(path)
            .header(HttpHeaders.AUTHORIZATION, bearer(f.owner))
            .contentType(MediaType.APPLICATION_JSON)
            .content(mapper.writeValueAsBytes(mapOf("state" to changed))))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.title").value("공동 제목"))
            .andExpect(jsonPath("$.data.titleTooLong").value(false))
            .andExpect(jsonPath("$.data.titleCrdtState").isString)
        mvc.perform(patch(path)
            .header(HttpHeaders.AUTHORIZATION, bearer(f.owner))
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"state\":\"AA==\"}"))
            .expectError(ErrorCode.INVALID_INPUT)
    }

    @Test
    fun `create validates headers malformed JSON and idempotency fingerprints`() {
        val fixture = fixture(photoCount = 2)
        val body = createBody(listOf(fixture.photoIds.first()), listOf(fixture.participant.memberId))

        createRequest(fixture.owner, fixture.bunchId, body, idempotencyKey = null)
            .expectError(ErrorCode.INVALID_INPUT)
        createRequest(fixture.owner, fixture.bunchId, body, idempotencyKey = "not-a-uuid")
            .expectError(ErrorCode.INVALID_INPUT)
        createRequest(fixture.owner, fixture.bunchId, "{", idempotencyKey = UUID.randomUUID().toString())
            .expectError(ErrorCode.INVALID_JSON)

        val key = UUID.randomUUID().toString()
        val first = createDraft(fixture.owner, fixture.bunchId, fixture.photoIds.first(), key)
        val replay = createDraft(fixture.owner, fixture.bunchId, fixture.photoIds.first(), key)

        assertThat(replay.path("id").asLong()).isEqualTo(first.path("id").asLong())
        assertThat(replay.path("status").asText()).isEqualTo(BundleStatus.DRAFT.name)

        createRequest(
            fixture.owner,
            fixture.bunchId,
            createBody(listOf(fixture.photoIds[1]), listOf(fixture.participant.memberId)),
            idempotencyKey = key
        ).expectError(ErrorCode.IDEMPOTENCY_CONFLICT)

        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM bundles WHERE bunch_id = ?",
                Long::class.java,
                fixture.bunchId
            )
        ).isEqualTo(1L)
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM bundle_requests WHERE bunch_id = ?",
                Long::class.java,
                fixture.bunchId
            )
        ).isEqualTo(1L)
    }

    @Test
    fun `photo picker accepts explicit reselection order and preserves existing row IDs over HTTP`() {
        val f = fixture(photoCount = 3)
        val created = createRequest(
            f.owner, f.bunchId, createBody(f.photoIds, listOf(f.participant.memberId)), UUID.randomUUID().toString()
        ).andExpect(status().isOk).andReturn().data()
        val id = created.path("id").asLong()
        val originalRow = created.path("photos")[0].path("id").asLong()

        mvc.perform(put("${bundlePath(f.bunchId, id)}/photos/$originalRow/pick")
            .header(HttpHeaders.AUTHORIZATION, bearer(f.owner))
            .contentType(MediaType.APPLICATION_JSON)
            .content("""{"picked":true,"expectedVersion":0}"""))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.count").value(1))

        mvc.perform(post("${bundlePath(f.bunchId, id)}/photos/changes")
            .header(HttpHeaders.AUTHORIZATION, bearer(f.owner))
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .contentType(MediaType.APPLICATION_JSON)
            .content(mapper.writeValueAsBytes(mapOf(
                "addPhotoIds" to listOf(f.photoIds[0]),
                "reselectedPhotoIds" to listOf(f.photoIds[0]),
                "mode" to "DRAFT"
            ))))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.photos[0].photoId").value(f.photoIds[1]))
            .andExpect(jsonPath("$.data.photos[1].photoId").value(f.photoIds[2]))
            .andExpect(jsonPath("$.data.photos[2].photoId").value(f.photoIds[0]))
            .andExpect(jsonPath("$.data.photos[2].id").value(originalRow))
            .andExpect(jsonPath("$.data.photos[2].picks.count").value(1))
            .andExpect(jsonPath("$.data.photos[2].picks.pickedByMe").value(true))
    }

    @Test
    fun `creation selects a non uploader and validates explicit participant input`() {
        val fixture = fixture(photoCount = 1)
        val selected = account()
        join(selected.memberId, issue(fixture.owner.memberId, fixture.bunchId))
        val photoIds = fixture.photoIds
        val key = UUID.randomUUID().toString()
        val body = createBody(photoIds, listOf(selected.memberId))
        createRequest(fixture.owner, fixture.bunchId, body, key)
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.participants.length()").value(2))
            .andExpect(jsonPath("$.data.participants[0].memberId").value(fixture.owner.memberId))
            .andExpect(jsonPath("$.data.participants[1].memberId").value(selected.memberId))
        createRequest(fixture.owner, fixture.bunchId, createBody(photoIds, listOf(fixture.participant.memberId)), key)
            .expectError(ErrorCode.IDEMPOTENCY_CONFLICT)

        val omitted = mapper.writeValueAsString(mapOf("photoIds" to photoIds))
        createRequest(fixture.owner, fixture.bunchId, omitted, UUID.randomUUID().toString())
            .expectError(ErrorCode.INVALID_INPUT)
        val invalidSelections = listOf(
            emptyList(), listOf(fixture.owner.memberId), listOf(selected.memberId, selected.memberId)
        )
        for (selection in invalidSelections) {
            createRequest(fixture.owner, fixture.bunchId, createBody(photoIds, selection), UUID.randomUUID().toString())
                .expectError(ErrorCode.INVALID_INPUT)
        }
        val foreign = account()
        createRequest(fixture.owner, fixture.bunchId, createBody(photoIds, listOf(foreign.memberId)),
            UUID.randomUUID().toString()).expectError(ErrorCode.FORBIDDEN)
        for (malformed in listOf(
            mapOf("photoIds" to photoIds, "participantMemberIds" to listOf<Long?>(null)),
            mapOf("photoIds" to listOf<Long?>(null), "participantMemberIds" to listOf(selected.memberId)),
            mapOf("photoIds" to photoIds, "participantMemberIds" to null)
        )) {
            createRequest(fixture.owner, fixture.bunchId, mapper.writeValueAsString(malformed),
                UUID.randomUUID().toString()).expectError(ErrorCode.INVALID_JSON)
        }
    }

    @Test
    fun `creation reports deleted photo ids atomically for frontend reselection`() {
        val fixture = fixture(photoCount = 2)
        val missingId = fixture.photoIds.last()
        jdbc.update("DELETE FROM photo_uploaders WHERE photo_id = ?", missingId)
        jdbc.update("DELETE FROM photos WHERE id = ?", missingId)
        val key = UUID.randomUUID().toString()
        createRequest(fixture.owner, fixture.bunchId,
            createBody(fixture.photoIds, listOf(fixture.participant.memberId)), key)
            .expectError(ErrorCode.PHOTO_SELECTION_CHANGED)
            .andExpect(jsonPath("$.error.detail.missingPhotoIds[0]").value(missingId))
        assertThat(jdbc.queryForObject(
            "SELECT count(*) FROM bundles WHERE bunch_id = ?", Long::class.java, fixture.bunchId
        )).isZero()
        createRequest(fixture.owner, fixture.bunchId,
            createBody(listOf(fixture.photoIds.first()), listOf(fixture.participant.memberId)), key)
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.photos.length()").value(1))
    }

    @Test
    fun `authenticated reads return paged list detail and summary contracts`() {
        val fixture = fixture(photoCount = 2)
        val first = createDraft(fixture.owner, fixture.bunchId, fixture.photoIds.first())
        createDraft(fixture.owner, fixture.bunchId, fixture.photoIds[1])

        mvc.perform(
            get(bundlesPath(fixture.bunchId))
                .header(HttpHeaders.AUTHORIZATION, bearer(fixture.owner))
                .param("status", BundleStatus.DRAFT.name)
                .param("page", "0")
                .param("size", "1")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.success").value(true))
            .andExpect(jsonPath("$.data.items.length()").value(1))
            .andExpect(jsonPath("$.data.items[0].status").value(BundleStatus.DRAFT.name))
            .andExpect(jsonPath("$.data.page").value(0))
            .andExpect(jsonPath("$.data.size").value(1))
            .andExpect(jsonPath("$.data.total").value(2))

        mvc.perform(
            get(bundlePath(fixture.bunchId, first.path("id").asLong()))
                .header(HttpHeaders.AUTHORIZATION, bearer(fixture.owner))
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.id").value(first.path("id").asLong()))
            .andExpect(jsonPath("$.data.status").value(BundleStatus.DRAFT.name))
            .andExpect(jsonPath("$.data.photos.length()").value(1))
            .andExpect(jsonPath("$.data.participants.length()").value(2))

        mvc.perform(
            get(summaryPath(fixture.bunchId))
                .header(HttpHeaders.AUTHORIZATION, bearer(fixture.owner))
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.draftCount").value(2))
            .andExpect(jsonPath("$.data.publishedCount").value(0))
            .andExpect(jsonPath("$.data.stage").value(1))
    }

    @Test
    fun `title saves across authenticated sessions keep optimistic field version`() {
        val fixture = fixture(photoCount = 1)
        val bundle = createDraft(fixture.owner, fixture.bunchId, fixture.photoIds.single())
        val bundleId = bundle.path("id").asLong()

        val wrongSession = sessionFor(fixture.owner.memberId)
        titleRequest(
            wrongSession,
            fixture.bunchId,
            bundleId,
            value = "",
            expectedVersion = 0,
        ).andExpect(status().isOk)

        titleRequest(
            fixture.owner,
            fixture.bunchId,
            bundleId,
            value = "",
            expectedVersion = 0,
        ).andExpect(status().isOk)

        titleRequest(
            fixture.owner,
            fixture.bunchId,
            bundleId,
            value = "첫 번째 제목",
            expectedVersion = 0,
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.title").value("첫 번째 제목"))
            .andExpect(jsonPath("$.data.titleVersion").value(1))

        titleRequest(
            fixture.owner,
            fixture.bunchId,
            bundleId,
            value = "오래된 제목",
            expectedVersion = 0,
        )
            .expectError(ErrorCode.BUNDLE_VERSION_CONFLICT)
            // BundleService exposes the latest field version directly in error.detail.
            .andExpect(jsonPath("$.error.detail.version").value(1))
            .andExpect(jsonPath("$.error.detail.value").value("첫 번째 제목"))

        titleRequest(
            fixture.owner,
            fixture.bunchId,
            bundleId,
            value = "잘못된\n제목",
            expectedVersion = 1,
        ).expectError(ErrorCode.INVALID_INPUT)
    }

    @Test
    fun `draft title and date save without the REST screen header`() {
        val fixture = fixture(photoCount = 1)
        val bundle = createDraft(fixture.owner, fixture.bunchId, fixture.photoIds.single())
        val bundleId = bundle.path("id").asLong()

        titleRequest(
            fixture.owner,
            fixture.bunchId,
            bundleId,
            value = "헤더 없는 제목",
            expectedVersion = 0,
        ).andExpect(status().isOk)
        dateRequest(
            fixture.owner,
            fixture.bunchId,
            bundleId,
            value = LocalDate.of(2024, 1, 2),
            expectedVersion = 0,
        ).andExpect(status().isOk)

        val saved = detail(fixture.owner, fixture.bunchId, bundleId)
        assertThat(saved.path("title").asText()).isEqualTo("헤더 없는 제목")
        assertThat(saved.path("date").asText()).isEqualTo("2024-01-02")
    }

    @Test
    fun `member and participant mutations cannot cross bunch boundaries`() {
        val fixture = fixture(photoCount = 1)
        val bundle = createDraft(fixture.owner, fixture.bunchId, fixture.photoIds.single())
        val foreign = account()
        create(foreign.memberId)

        mvc.perform(
            post("${bundlePath(fixture.bunchId, bundle.path("id").asLong())}/participants")
                .header(HttpHeaders.AUTHORIZATION, bearer(fixture.owner))
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(mapOf("memberId" to foreign.memberId)))
        ).expectError(ErrorCode.FORBIDDEN)

        mvc.perform(
            get(bundlePath(fixture.bunchId, bundle.path("id").asLong()))
                .header(HttpHeaders.AUTHORIZATION, bearer(foreign))
        ).expectError(ErrorCode.FORBIDDEN)
    }

    @Test
    fun `publish validation checks authority suspension and required fields`() {
        val f = fixture(photoCount = 1)
        val id = createDraft(f.owner, f.bunchId, f.photoIds.single()).path("id").asLong()

        validatePublish(account(), f.bunchId, id).expectError(ErrorCode.FORBIDDEN)
        validatePublish(f.participant, f.bunchId, id).expectError(ErrorCode.FORBIDDEN)

        val admin = account()
        join(admin.memberId, issue(f.owner.memberId, f.bunchId))
        jdbc.update(
            "UPDATE bunch_memberships SET role = 'CO_OWNER' WHERE bunch_id = ? AND member_id = ?",
            f.bunchId,
            admin.memberId
        )
        validatePublish(admin, f.bunchId, id).expectError(ErrorCode.FORBIDDEN)

        validatePublish(f.owner, f.bunchId, id)
            .expectError(ErrorCode.BUNDLE_PUBLISH_BLOCKED)
            .andExpect(jsonPath("$.error.detail.reasons.length()").value(3))
            .andExpect(jsonPath("$.error.detail.reasons[0]").value("TITLE_REQUIRED"))
            .andExpect(jsonPath("$.error.detail.reasons[1]").value("COMMENTS_REQUIRED"))
            .andExpect(jsonPath("$.error.detail.reasons[2]").value("VISIBILITY_REQUIRED"))

        jdbc.update(
            "INSERT INTO bunch_suspensions (bunch_id, period, started_at) VALUES (?, 'PERMANENT', now())",
            f.bunchId
        )
        try {
            validatePublish(f.owner, f.bunchId, id)
                .expectError(ErrorCode.BUNCH_SUSPENDED)
                .andExpect(jsonPath("$.error.detail.permanent").value(true))
        } finally {
            jdbc.update("DELETE FROM bunch_suspensions WHERE bunch_id = ?", f.bunchId)
        }
    }

    @Test
    fun `publish validation checks latest profanity and ready original photos`() {
        val f = fixture(photoCount = 1)
        val id = readyDraft(f)
        val request = PublishBundleRequest(visibility = Visibility.PUBLIC)

        val title = titleRequest(f.owner, f.bunchId, id, "테스트 시발 제목", 1)
            .andExpect(status().isOk).andReturn().data()
        val comment = commentRequest(f.participant, f.bunchId, id, "테스트 시발 코멘트", 1)
            .andExpect(status().isOk).andReturn().data()
        validatePublish(f.owner, f.bunchId, id, request)
            .expectError(ErrorCode.PROHIBITED_WORD)
            .andExpect(jsonPath("$.error.detail.fields.length()").value(2))
            .andExpect(jsonPath("$.error.detail.fields[0]").value("title"))
            .andExpect(jsonPath("$.error.detail.fields[1]").value("comments"))
            .andExpect(jsonPath("$.error.detail.commentMemberIds[0]").value(f.participant.memberId.toInt()))

        titleRequest(f.owner, f.bunchId, id, "정상 제목", title.path("titleVersion").asLong())
            .andExpect(status().isOk)
        val commentVersion = comment.path("comments").first { it.path("memberId").asLong() == f.participant.memberId }
            .path("version").asLong()
        commentRequest(f.participant, f.bunchId, id, "정상 코멘트", commentVersion).andExpect(status().isOk)
        visibilityRequest(f.owner, f.bunchId, id, Visibility.PRIVATE, 0, BundleStatus.DRAFT)
            .andExpect(status().isOk)
        validatePublish(f.owner, f.bunchId, id).andExpect(status().isNoContent)

        jdbc.update("UPDATE photos SET processing_status = 'PENDING' WHERE id = ?", f.photoIds.single())
        validatePublish(f.owner, f.bunchId, id, request).expectError(ErrorCode.INVALID_INPUT)
    }

    @Test
    fun `publish validation is side effect free and final publish rechecks the draft before honoring retries`() {
        val f = fixture(photoCount = 1)
        val id = readyDraft(f)
        val state = detail(f.owner, f.bunchId, id)
        val rowSql = "SELECT row_to_json(bundles)::text FROM bundles WHERE id = ?"
        val before = jdbc.queryForObject(rowSql, String::class.java, id)
        val request = PublishBundleRequest(expectedRevision = 0, visibility = Visibility.PUBLIC)
        val requests = count("bundle_requests")
        val notifications = count("notifications")
        val pushJobs = count("push_jobs")
        events.clear()

        validatePublish(f.owner, f.bunchId, id, request)
            .andExpect(status().isNoContent)
            .andExpect(content().string(""))
        assertThat(jdbc.queryForObject(rowSql, String::class.java, id)).isEqualTo(before)
        assertThat(count("bundle_requests")).isEqualTo(requests)
        assertThat(count("notifications")).isEqualTo(notifications)
        assertThat(count("push_jobs")).isEqualTo(pushJobs)
        assertThat(events.stream(BundleChangedEvent::class.java).count()).isZero()

        val memberCommentVersion = state.path("comments")
            .first { it.path("memberId").asLong() == f.participant.memberId }
            .path("version").asLong()
        val cleared = commentRequest(f.participant, f.bunchId, id, "", memberCommentVersion)
            .andExpect(status().isOk).andReturn().data()
        val key = UUID.randomUUID()
        publishRequest(f.owner, f.bunchId, id, key, request)
            .expectError(ErrorCode.BUNDLE_PUBLISH_BLOCKED)
            .andExpect(jsonPath("$.error.detail.reasons.length()").value(1))
            .andExpect(jsonPath("$.error.detail.reasons[0]").value("COMMENTS_REQUIRED"))

        val clearedVersion = cleared.path("comments")
            .first { it.path("memberId").asLong() == f.participant.memberId }
            .path("version").asLong()
        commentRequest(f.participant, f.bunchId, id, "다시 저장한 코멘트", clearedVersion).andExpect(status().isOk)
        events.clear()
        val published = publishRequest(f.owner, f.bunchId, id, key, request)
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.status").value(BundleStatus.PUBLISHED.name))
            .andReturn().data()
        val retry = publishRequest(f.owner, f.bunchId, id, key, request)
            .andExpect(status().isOk).andReturn().data()
        assertThat(retry.path("revision")).isEqualTo(published.path("revision"))

        validatePublish(f.participant, f.bunchId, id, request).expectError(ErrorCode.FORBIDDEN)
        publishRequest(f.participant, f.bunchId, id, key, request).expectError(ErrorCode.FORBIDDEN)
        validatePublish(f.owner, f.bunchId, id, request)
            .expectError(ErrorCode.BUNDLE_STATE_CONFLICT)
            .andExpect(jsonPath("$.error.detail").doesNotExist())
        assertThat(events.stream(BundleChangedEvent::class.java)
            .filter { it.bundleId == id && it.type == BundleEventType.PUBLISHED }
            .count()).isEqualTo(1)
    }

    @Test
    fun `published bundles reject late drafts and legacy individual or self comment updates`() {
        val fixture = fixture(photoCount = 1, participantUploads = false)
        val bundle = createDraft(fixture.owner, fixture.bunchId, fixture.photoIds.single())
        val bundleId = bundle.path("id").asLong()
        val added = mvc.perform(
            post("${bundlePath(fixture.bunchId, bundleId)}/participants")
                .header(HttpHeaders.AUTHORIZATION, bearer(fixture.owner))
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(BundleParticipantRequest(fixture.participant.memberId)))
        )
            .andExpect(status().isOk)
            .andReturn()
            .data()
        val participantCommentVersion = added.path("comments")
            .firstOrNull { it.path("memberId").asLong() == fixture.participant.memberId }
            ?.path("version")?.asLong() ?: 0L

        titleRequest(
            fixture.owner,
            fixture.bunchId,
            bundleId,
            value = "초안 제목",
            expectedVersion = 0,
        ).andExpect(status().isOk)

        visibilityRequest(
            fixture.owner,
            fixture.bunchId,
            bundleId,
            value = Visibility.PRIVATE,
            expectedVersion = 0,
            mode = BundleStatus.DRAFT
        ).andExpect(status().isOk)

        commentRequest(
            fixture.owner,
            fixture.bunchId,
            bundleId,
            value = "생성자 코멘트",
            expectedVersion = 0,
            mode = BundleStatus.DRAFT
        ).andExpect(status().isOk)
        val draftParticipantComment = commentRequest(
            fixture.participant,
            fixture.bunchId,
            bundleId,
            value = "참여자 코멘트",
            expectedVersion = participantCommentVersion,
            mode = BundleStatus.DRAFT
        )
            .andExpect(status().isOk)
            .andReturn()
            .data()
        val publishedParticipantCommentVersion = draftParticipantComment.path("comments")
            .first { it.path("memberId").asLong() == fixture.participant.memberId }
            .path("version")
            .asLong()

        val revision = detail(fixture.owner, fixture.bunchId, bundleId).path("revision").asLong()
        val published = publishRequest(
            fixture.owner,
            fixture.bunchId,
            bundleId,
            UUID.randomUUID(),
            PublishBundleRequest(revision)
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.status").value(BundleStatus.PUBLISHED.name))
            .andReturn()
            .data()

        titleRequest(
            fixture.owner,
            fixture.bunchId,
            bundleId,
            value = "늦은 초안 저장",
            expectedVersion = published.path("titleVersion").asLong(),
            mode = BundleStatus.DRAFT
        ).expectError(ErrorCode.BUNDLE_STATE_CONFLICT)

        titleRequest(
            fixture.owner,
            fixture.bunchId,
            bundleId,
            value = "발행본 제목 수정",
            expectedVersion = published.path("titleVersion").asLong(),
            mode = BundleStatus.PUBLISHED
        ).expectError(ErrorCode.BUNDLE_STATE_CONFLICT)

        titleRequest(
            fixture.participant,
            fixture.bunchId,
            bundleId,
            value = "참여자 제목 수정",
            expectedVersion = published.path("titleVersion").asLong(),
            mode = BundleStatus.PUBLISHED
        ).expectError(ErrorCode.FORBIDDEN)

        commentRequest(
            fixture.participant,
            fixture.bunchId,
            bundleId,
            value = "수정된 참여자 코멘트",
            expectedVersion = publishedParticipantCommentVersion,
            mode = BundleStatus.PUBLISHED
        ).expectError(ErrorCode.BUNDLE_STATE_CONFLICT)

        val unchanged = mvc.perform(
            get(bundlePath(fixture.bunchId, bundleId)).header(HttpHeaders.AUTHORIZATION, bearer(fixture.owner))
        ).andExpect(status().isOk).andReturn().data()
        assertThat(unchanged.path("comments").size()).isEqualTo(2)
        assertThat(commentContent(unchanged, fixture.owner.memberId)).isEqualTo("생성자 코멘트")
        assertThat(unchanged.path("revision").asLong()).isEqualTo(published.path("revision").asLong())
    }

    private fun readyDraft(f: Fixture): Long {
        val id = createDraft(f.owner, f.bunchId, f.photoIds.single()).path("id").asLong()
        titleRequest(f.owner, f.bunchId, id, "초안 제목", 0).andExpect(status().isOk)
        commentRequest(f.owner, f.bunchId, id, "생성자 코멘트", 0).andExpect(status().isOk)
        commentRequest(f.participant, f.bunchId, id, "참여자 코멘트", 0).andExpect(status().isOk)
        return id
    }

    private fun validatePublish(
        auth: Auth,
        bunchId: Long,
        bundleId: Long,
        request: PublishBundleRequest = PublishBundleRequest()
    ): ResultActions = mvc.perform(
        post("${bundlePath(bunchId, bundleId)}/publish/validate")
            .header(HttpHeaders.AUTHORIZATION, bearer(auth))
            .contentType(MediaType.APPLICATION_JSON)
            .content(mapper.writeValueAsBytes(request))
    )

    private fun publishRequest(
        auth: Auth,
        bunchId: Long,
        bundleId: Long,
        key: UUID,
        request: PublishBundleRequest
    ): ResultActions = mvc.perform(
        post("${bundlePath(bunchId, bundleId)}/publish")
            .header(HttpHeaders.AUTHORIZATION, bearer(auth))
            .header("Idempotency-Key", key.toString())
            .contentType(MediaType.APPLICATION_JSON)
            .content(mapper.writeValueAsBytes(request))
    )

    private fun fixture(photoCount: Int, participantUploads: Boolean = true): Fixture {
        val owner = account()
        val participant = account()
        val bunch = create(owner.memberId)
        join(participant.memberId, issue(owner.memberId, bunch.id))
        val photoIds = (1..photoCount).map { ordinal ->
            readyPhoto(
                bunch.id,
                if (participantUploads) listOf(owner.memberId, participant.memberId) else listOf(owner.memberId),
                ordinal
            )
        }
        return Fixture(owner, participant, bunch.id, photoIds)
    }

    private fun readyPhoto(bunchId: Long, uploaderIds: List<Long>, ordinal: Int): Long {
        val bunch = bunchRepository.findById(bunchId).orElseThrow()
        val asset = imageAssets.saveAndFlush(
            ImageAsset(objectKey = "photos/${UUID.randomUUID()}/original.jpg")
        )
        ownedAssetIds += asset.id
        val photo = photos.saveAndFlush(
            Photo(
                bunch = bunch,
                imageAsset = asset,
                fileHash = ordinal.toString(16).padStart(64, '0'),
                processingStatus = ProcessingStatus.READY,
                capturedDate = LocalDate.of(2024, 1, ordinal),
                capturedTime = LocalTime.NOON,
                dateSource = DateSource.USER
            )
        )
        uploaderIds.forEach { memberId ->
            photoUploaders.saveAndFlush(
                PhotoUploader(
                    photo = photo,
                    member = members.findById(memberId).orElseThrow(),
                    uploadBatchId = UUID.randomUUID()
                )
            )
        }
        return photo.id
    }

    private fun account(): Auth = sessionFor(member())

    private fun sessionFor(memberId: Long): Auth {
        val pair = tokens.generateToken(memberId, "ROLE_USER")
        val sessionId = tokens.getSessionId(pair.accessToken)
        sessions.save(
            sessionId,
            memberId,
            pair.refreshToken,
            tokens.getRefreshTokenValiditySeconds()
        )
        sessionIds += sessionId to memberId
        return Auth(memberId, pair.accessToken, sessionId)
    }

    private fun createDraft(
        auth: Auth,
        bunchId: Long,
        photoId: Long,
        idempotencyKey: String = UUID.randomUUID().toString()
    ): JsonNode = createRequest(
        auth,
        bunchId,
        createBody(listOf(photoId), jdbc.queryForList(
            "SELECT member_id FROM bunch_memberships WHERE bunch_id = ? AND status = 'ACTIVE' ORDER BY id",
            Long::class.java, bunchId
        ).filter { it != auth.memberId }),
        idempotencyKey
    ).andExpect(status().isOk).andReturn().data()

    private fun createRequest(
        auth: Auth,
        bunchId: Long,
        body: String,
        idempotencyKey: String?
    ): ResultActions {
        val request = post(bundlesPath(bunchId))
            .header(HttpHeaders.AUTHORIZATION, bearer(auth))
            .contentType(MediaType.APPLICATION_JSON)
            .content(body)
        if (idempotencyKey != null) request.header("Idempotency-Key", idempotencyKey)
        return mvc.perform(request)
    }

    private fun titleRequest(
        auth: Auth,
        bunchId: Long,
        bundleId: Long,
        value: String,
        expectedVersion: Long,
        mode: BundleStatus = BundleStatus.DRAFT
    ): ResultActions {
        val request = put("${bundlePath(bunchId, bundleId)}/title")
            .header(HttpHeaders.AUTHORIZATION, bearer(auth))
            .contentType(MediaType.APPLICATION_JSON)
            .content(mapper.writeValueAsBytes(BundleTextRequest(value, expectedVersion, mode)))
        return mvc.perform(request)
    }

    private fun dateRequest(
        auth: Auth,
        bunchId: Long,
        bundleId: Long,
        value: LocalDate?,
        expectedVersion: Long,
        mode: BundleStatus = BundleStatus.DRAFT
    ): ResultActions {
        val request = put("${bundlePath(bunchId, bundleId)}/date")
            .header(HttpHeaders.AUTHORIZATION, bearer(auth))
            .contentType(MediaType.APPLICATION_JSON)
            .content(mapper.writeValueAsBytes(BundleDateRequest(value, expectedVersion, mode)))
        return mvc.perform(request)
    }

    private fun visibilityRequest(
        auth: Auth,
        bunchId: Long,
        bundleId: Long,
        value: Visibility,
        expectedVersion: Long,
        mode: BundleStatus
    ): ResultActions = mvc.perform(
        put("${bundlePath(bunchId, bundleId)}/visibility")
            .header(HttpHeaders.AUTHORIZATION, bearer(auth))
            .contentType(MediaType.APPLICATION_JSON)
            .content(
                mapper.writeValueAsBytes(
                    mapOf(
                        "value" to value.name,
                        "expectedVersion" to expectedVersion,
                        "mode" to mode.name
                    )
                )
            )
    )

    private fun commentRequest(
        auth: Auth,
        bunchId: Long,
        bundleId: Long,
        value: String,
        expectedVersion: Long,
        mode: BundleStatus = BundleStatus.DRAFT
    ): ResultActions = mvc.perform(
        put("${bundlePath(bunchId, bundleId)}/comments/me")
            .header(HttpHeaders.AUTHORIZATION, bearer(auth))
            .contentType(MediaType.APPLICATION_JSON)
            .content(mapper.writeValueAsBytes(BundleTextRequest(value, expectedVersion, mode)))
    )

    private fun detail(auth: Auth, bunchId: Long, bundleId: Long): JsonNode = mvc.perform(
        get(bundlePath(bunchId, bundleId))
            .header(HttpHeaders.AUTHORIZATION, bearer(auth))
    ).andExpect(status().isOk).andReturn().data()

    private fun commentContent(data: JsonNode, memberId: Long): String =
        data.path("comments").first { it.path("memberId").asLong() == memberId }
            .path("content").asText()

    private fun createBody(photoIds: List<Long>, participantMemberIds: List<Long>): String =
        mapper.writeValueAsString(mapOf("photoIds" to photoIds, "participantMemberIds" to participantMemberIds))

    private fun bearer(auth: Auth): String = "Bearer ${auth.accessToken}"

    private fun bundlesPath(bunchId: Long): String = "/api/v1/bunches/$bunchId/bundles"

    private fun bundlePath(bunchId: Long, bundleId: Long): String =
        "${bundlesPath(bunchId)}/$bundleId"

    private fun summaryPath(bunchId: Long): String = "${bundlesPath(bunchId)}/summary"

    private fun ResultActions.expectError(error: ErrorCode): ResultActions =
        andExpect(status().`is`(error.status))
            .andExpect(jsonPath("$.success").value(false))
            .andExpect(jsonPath("$.error.code").value(error.code))
            .andExpect(jsonPath("$.error.message").value(error.messageKey))

    private fun MvcResult.data(): JsonNode = mapper.readTree(response.contentAsString).path("data")

    private data class Auth(
        val memberId: Long,
        val accessToken: String,
        val sessionId: String
    )

    private data class Fixture(
        val owner: Auth,
        val participant: Auth,
        val bunchId: Long,
        val photoIds: List<Long>
    )
}
