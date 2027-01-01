package com.bunch.bundle.application

import com.bunch.bundle.api.dto.CommentKnockMember
import com.bunch.bundle.api.dto.CommentKnockMembers
import com.bunch.bundle.api.dto.CommentKnockRequest
import com.bunch.bundle.api.dto.CommentKnockResponse
import com.bunch.bundle.api.dto.CommentKnockResult
import com.bunch.bundle.api.dto.CommentKnockStatus
import com.bunch.bundle.domain.BundleRequest
import com.bunch.bundle.domain.BundleRequestRepository
import com.bunch.global.exception.ErrorCode
import com.bunch.notification.application.NotificationWriter
import com.bunch.notification.domain.NotificationRepository
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

@Service
class CommentKnockService(
    private val access: BundleAccessService,
    private val attribution: BundleAttributionService,
    private val mutations: BundleMutationSupport,
    private val requests: BundleRequestRepository,
    private val notifications: NotificationRepository,
    private val writer: NotificationWriter,
    private val mapper: ObjectMapper,
    private val clock: Clock,
    @Value("\${bunch.comment-knock.enabled:false}") private val enabled: Boolean
) {
    @Transactional(readOnly = true)
    fun members(actor: Long, bunchId: Long, bundleId: Long): CommentKnockMembers {
        if (!enabled) mutations.fail(ErrorCode.RESOURCE_NOT_FOUND)
        val bundle = access.read(actor, bunchId, bundleId)
        access.requireParticipant(actor, bundle)
        val people = attribution.draft(bundle)
        val written = people.comments.filter { it.content.isNotBlank() }.map { it.memberId }.toSet()
        val cooldowns = cooldowns(bundleId, clock.instant())
        return CommentKnockMembers(people.participants.filter {
            it.profileAvailable && it.memberId != actor && it.memberId !in written
        }.map { CommentKnockMember(it.memberId, it.nickname, it.imageUrl, cooldowns[it.memberId]) })
    }

    @Transactional
    fun send(actor: Long, bunchId: Long, bundleId: Long, key: UUID, request: CommentKnockRequest): CommentKnockResponse {
        if (!enabled) mutations.fail(ErrorCode.RESOURCE_NOT_FOUND)
        val ids = request.memberIds.map { it ?: mutations.fail(ErrorCode.INVALID_INPUT) }
        if (ids.isEmpty() || actor in ids) mutations.fail(ErrorCode.INVALID_INPUT)
        mutations.validIds(ids)

        // Serialize with participation, comment and publication changes, including other senders.
        val bundle = access.lock(actor, bunchId, bundleId)
        access.requireParticipant(actor, bundle)
        val fingerprint = mutations.fingerprint(request)
        requests.findByBunchIdAndMemberIdAndOperationAndRequestKey(bunchId, actor, OPERATION, key)?.let {
            if (it.bundleId != bundleId || it.fingerprint != fingerprint) mutations.fail(ErrorCode.IDEMPOTENCY_CONFLICT)
            return mapper.readValue(requireNotNull(it.knockResult), CommentKnockResponse::class.java)
        }

        val people = attribution.draft(bundle)
        val active = people.participants.filter { it.profileAvailable }.associateBy { it.memberId }
        val sender = active[actor]?.nickname ?: mutations.fail(ErrorCode.FORBIDDEN)
        val written = people.comments.filter { it.content.isNotBlank() }.map { it.memberId }.toSet()
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        val cooldowns = cooldowns(bundleId, now)
        val response = CommentKnockResponse(ids.map { id ->
            when {
                id !in active -> CommentKnockResult(id, CommentKnockStatus.NOT_PARTICIPANT)
                id in written -> CommentKnockResult(id, CommentKnockStatus.ALREADY_COMMENTED)
                id in cooldowns -> CommentKnockResult(id, CommentKnockStatus.COOLDOWN, cooldowns[id])
                else -> CommentKnockResult(id, CommentKnockStatus.SENT, now.plus(COOLDOWN))
            }
        })
        val sent = response.results.filter { it.status == CommentKnockStatus.SENT }.map { it.memberId }
        if (sent.isNotEmpty()) writer.commentKnock(bundle, sender, sent, "$actor:$key", now)
        requests.save(
            BundleRequest(
                bunchId = bunchId, memberId = actor, operation = OPERATION, requestKey = key,
                fingerprint = fingerprint, bundleId = bundleId, revision = bundle.revision,
                knockResult = mapper.writeValueAsString(response), createdAt = now
            )
        )
        return response
    }

    // Inbox history survives removal and rejoining. Never use the paginated inbox here.
    private fun cooldowns(bundleId: Long, now: Instant): Map<Long, Instant> =
        notifications.latestKnocks(bundleId, now.minus(COOLDOWN))
            .associate { it.recipientMemberId to it.createdAt.plus(COOLDOWN) }

    private companion object {
        const val OPERATION = "COMMENT_KNOCK"
        val COOLDOWN: Duration = Duration.ofHours(12)
    }
}
