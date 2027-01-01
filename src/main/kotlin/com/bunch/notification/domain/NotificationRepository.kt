package com.bunch.notification.domain

import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import java.time.Instant

interface NotificationRepository : JpaRepository<Notification, Long> {
    @Modifying(flushAutomatically = true)
    @Query(value = """UPDATE notifications SET body = :body
        WHERE type = 'SOCIAL_COMMENT_CREATED' AND target ->> 'commentId' = CAST(:commentId AS text)""",
        nativeQuery = true)
    fun redactCommentBody(commentId: Long, body: String): Int

    @Query(value = """SELECT DISTINCT ON (recipient_member_id) * FROM notifications
        WHERE type = 'COMMENT_KNOCK' AND created_at > :since
          AND target ->> 'bundleId' = CAST(:bundleId AS text)
        ORDER BY recipient_member_id, created_at DESC, id DESC""", nativeQuery = true)
    fun latestKnocks(bundleId: Long, since: Instant): List<Notification>

    // Bound the SQL result before applying page offsets, even for an arbitrarily large page value.
    @Query(value = """SELECT * FROM notifications
        WHERE recipient_member_id = :memberId AND bunch_id = :bunchId AND created_at > :cutoff
        ORDER BY created_at DESC, id DESC LIMIT 100""", nativeQuery = true)
    fun latest(memberId: Long, bunchId: Long, cutoff: Instant): List<Notification>

    fun countByRecipientMemberIdAndBunchIdAndCreatedAtAfterAndReadAtIsNull(
        memberId: Long,
        bunchId: Long,
        cutoff: Instant
    ): Long

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""select n from Notification n where n.id = :id and n.recipientMemberId = :memberId
        and n.bunchId = :bunchId and n.createdAt > :cutoff""")
    fun findOwnedLocked(id: Long, memberId: Long, bunchId: Long, cutoff: Instant): Notification?

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""update Notification n set n.readAt = :now where n.recipientMemberId = :memberId
        and n.bunchId = :bunchId and n.createdAt > :cutoff and n.readAt is null""")
    fun readAll(memberId: Long, bunchId: Long, cutoff: Instant, now: Instant): Int

    @Query(value = """SELECT * FROM notifications
        WHERE recipient_member_id = :memberId AND bunch_id = :bunchId AND type = 'DRAFT_ACTIVITY'
        AND target ->> 'bundleId' = CAST(:bundleId AS text) AND group_until > :now
        ORDER BY id DESC LIMIT 1 FOR UPDATE""", nativeQuery = true)
    fun openActivity(memberId: Long, bunchId: Long, bundleId: Long, now: Instant): Notification?

    @Modifying
    @Query("delete from Notification n where n.createdAt <= :cutoff")
    fun deleteExpired(cutoff: Instant): Int

    @Modifying(flushAutomatically = true)
    @Query("delete from Notification n where n.recipientMemberId = :memberId")
    fun deleteByRecipientMemberId(memberId: Long): Int
}
