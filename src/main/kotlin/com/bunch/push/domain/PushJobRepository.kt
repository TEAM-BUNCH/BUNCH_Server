package com.bunch.push.domain

import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import java.time.Instant
import java.util.UUID

interface PushJobRepository : JpaRepository<PushJob, UUID> {
    @Modifying(flushAutomatically = true)
    @Query(value = """UPDATE push_jobs
        SET payload = jsonb_set(payload, '{aps,alert,body}', to_jsonb(CAST(:body AS text)))
        WHERE type = 'SOCIAL_COMMENT_CREATED'
          AND payload -> 'target' ->> 'commentId' = CAST(:commentId AS text)""", nativeQuery = true)
    fun redactCommentBody(commentId: Long, body: String): Int

    fun existsByRecipientMemberIdAndDeviceIdAndDedupeKey(
        recipientMemberId: Long,
        deviceId: Long,
        dedupeKey: String
    ): Boolean

    @Query(
        value = """
            SELECT j.* FROM push_jobs j
            LEFT JOIN push_devices d ON d.id = j.device_id
            WHERE j.status = 'PENDING' AND j.available_at <= :now
              AND (d.provider IN (:providers) OR j.device_id IS NULL)
            ORDER BY j.available_at, j.created_at, j.id
            LIMIT 1 FOR UPDATE OF j SKIP LOCKED
        """,
        nativeQuery = true
    )
    fun nextPending(providers: List<String>, now: Instant): PushJob?

    @Modifying
    @Query(
        value = """
            UPDATE push_jobs SET status = 'FAILED', last_error_code = 'Expired'
            WHERE id IN (
                SELECT j.id FROM push_jobs j JOIN push_devices d ON d.id = j.device_id
                WHERE j.status = 'PENDING' AND j.expires_at <= :now AND d.provider IN (:providers)
                ORDER BY j.expires_at, j.id LIMIT 500 FOR UPDATE OF j SKIP LOCKED
            )
        """,
        nativeQuery = true
    )
    fun expirePending(providers: List<String>, now: Instant): Int

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select j from PushJob j where j.id = :id")
    fun findLocked(id: UUID): PushJob?

    @Modifying
    @Query(
        value = """
            UPDATE push_jobs
            SET status = 'CANCELLED', last_error_code = :reason
            WHERE status = 'PENDING'
              AND recipient_member_id = :memberId
              AND type = 'COMMENT_REMINDER'
              AND payload -> 'target' ->> 'bundleId' = CAST(:bundleId AS text)
        """,
        nativeQuery = true
    )
    fun cancelPendingCommentReminderForMember(bundleId: Long, memberId: Long, reason: String): Int

    @Modifying
    @Query(
        value = """
            UPDATE push_jobs
            SET status = 'CANCELLED', last_error_code = :reason
            WHERE status = 'PENDING'
              AND type = 'COMMENT_REMINDER'
              AND payload -> 'target' ->> 'bundleId' = CAST(:bundleId AS text)
        """,
        nativeQuery = true
    )
    fun cancelPendingCommentReminders(bundleId: Long, reason: String): Int

    @Modifying
    @Query(
        value = """
            UPDATE push_jobs
            SET status = 'CANCELLED', last_error_code = :reason
            WHERE status = 'PENDING'
              AND recipient_member_id = :memberId
              AND bunch_id = :bunchId
              AND type = 'COMMENT_REMINDER'
        """,
        nativeQuery = true
    )
    fun cancelPendingCommentRemindersForBunchLeave(memberId: Long, bunchId: Long, reason: String): Int

    @Modifying
    @Query("""
        update PushJob j set j.status = com.bunch.push.domain.PushJobStatus.CANCELLED,
            j.lastErrorCode = :reason
        where j.status = com.bunch.push.domain.PushJobStatus.PENDING
          and j.recipientMemberId = :memberId
          and j.bunchId = :bunchId
          and j.type = com.bunch.notification.domain.NotificationType.MEMBER_REMOVED
    """)
    fun cancelPendingRemovalNoticeForRejoin(memberId: Long, bunchId: Long, reason: String): Int

    @Modifying
    @Query("""
        update PushJob j set j.status = com.bunch.push.domain.PushJobStatus.CANCELLED,
            j.lastErrorCode = :reason
        where j.status = com.bunch.push.domain.PushJobStatus.PENDING
          and j.recipientMemberId = :memberId
          and j.sessionId = :sessionId
    """)
    fun cancelPendingForSession(memberId: Long, sessionId: UUID, reason: String): Int

    @Modifying
    @Query("""
        update PushJob j set j.status = com.bunch.push.domain.PushJobStatus.CANCELLED,
            j.lastErrorCode = :reason
        where j.status = com.bunch.push.domain.PushJobStatus.PENDING
          and j.recipientMemberId = :memberId
          and j.deviceId = :deviceId
    """)
    fun cancelPendingForDevice(memberId: Long, deviceId: Long, reason: String): Int

    // A job being sent right now finds its row gone and simply stops (see PushWorker.finish).
    @Modifying(flushAutomatically = true)
    @Query("delete from PushJob j where j.recipientMemberId = :memberId")
    fun deleteByRecipientMemberId(memberId: Long): Int

    fun findAllByNotificationIdAndStatus(
        notificationId: Long,
        status: PushJobStatus
    ): List<PushJob>

    @Modifying
    @Query("""
        update PushJob j set j.payload = :payload
        where j.id = :id and j.status = com.bunch.push.domain.PushJobStatus.PENDING
    """)
    fun updatePendingPayload(id: UUID, payload: PushPayload): Int

    @Modifying
    @Query("""
        delete from PushJob j
        where j.status in (
            com.bunch.push.domain.PushJobStatus.SENT,
            com.bunch.push.domain.PushJobStatus.FAILED,
            com.bunch.push.domain.PushJobStatus.CANCELLED
        ) and j.createdAt <= :cutoff
    """)
    fun deleteFinishedBefore(cutoff: Instant): Int
}
