package com.bunch.bunch.application

import com.bunch.bunch.domain.Bunch
import com.bunch.bunch.domain.BunchActionOperation
import com.bunch.bunch.domain.BunchActionRequest
import com.bunch.bunch.domain.BunchActionRequestRepository
import com.bunch.bunch.domain.BunchMembership
import com.bunch.bunch.domain.BunchMembershipRepository
import com.bunch.bunch.domain.MembershipStatus
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Shared active-actor verification and idempotent action-request replay/recording for bunch mutations. */
@Component
class BunchActionSupport(
    private val memberships: BunchMembershipRepository,
    private val actionRequests: BunchActionRequestRepository
) {
    fun requireActiveActor(
        bunch: Bunch,
        userId: Long,
        actorMembershipId: Long
    ): BunchMembership {
        val actor = memberships.findByIdAndBunchId(actorMembershipId, bunch.id)
        if (
            actor == null ||
            actor.member.id != userId ||
            actor.status != MembershipStatus.ACTIVE
        ) {
            throw BusinessException(ErrorCode.FORBIDDEN)
        }
        return actor
    }

    fun purgeExpiredForBunch(bunchId: Long, now: Instant) {
        actionRequests.deleteExpiredByBunchId(bunchId, now)
        actionRequests.flush()
    }

    fun findActive(
        memberId: Long,
        bunchId: Long,
        operation: BunchActionOperation,
        requestKey: UUID,
        fingerprint: String,
        now: Instant
    ): BunchActionRequest? {
        val previous = actionRequests.findActiveByMemberIdAndBunchIdAndOperationAndRequestKey(
            memberId = memberId,
            bunchId = bunchId,
            operation = operation,
            requestKey = requestKey,
            now = now
        ) ?: return null
        if (previous.fingerprint != fingerprint) throw BusinessException(ErrorCode.IDEMPOTENCY_CONFLICT)
        return previous
    }

    fun findOrPurgeExpiredEntry(
        memberId: Long,
        bunchId: Long,
        operation: BunchActionOperation,
        requestKey: UUID,
        fingerprint: String,
        now: Instant
    ): BunchActionRequest? {
        val previous = actionRequests.findByMemberIdAndBunchIdAndOperationAndRequestKey(
            memberId = memberId,
            bunchId = bunchId,
            operation = operation,
            requestKey = requestKey
        ) ?: return null
        if (!now.isBefore(previous.expiresAt)) {
            actionRequests.delete(previous)
            actionRequests.flush()
            return null
        }
        if (previous.fingerprint != fingerprint) throw BusinessException(ErrorCode.IDEMPOTENCY_CONFLICT)
        return previous
    }

    fun record(
        memberId: Long,
        bunchId: Long,
        actorMembershipId: Long,
        operation: BunchActionOperation,
        requestKey: UUID,
        fingerprint: String,
        result: Map<String, Any?>,
        now: Instant,
        retention: Duration = DEFAULT_RETENTION
    ): BunchActionRequest = actionRequests.saveAndFlush(
        BunchActionRequest(
            memberId = memberId,
            bunchId = bunchId,
            actorMembershipId = actorMembershipId,
            operation = operation,
            requestKey = requestKey,
            fingerprint = fingerprint,
            result = result,
            createdAt = now,
            expiresAt = now.plus(retention)
        )
    )

    companion object {
        val DEFAULT_RETENTION: Duration = Duration.ofDays(30)
    }
}
