package com.bunch.notification.application

import com.bunch.bunch.domain.BunchMembershipRepository
import com.bunch.social.application.BunchSocialAccessService
import com.bunch.member.domain.MemberRepository
import com.bunch.bundle.domain.Bundle
import com.bunch.bundle.domain.BundleRepository
import com.bunch.bundle.domain.BundleStatus
import com.bunch.bundle.application.BundleAccessService
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.notification.domain.Notification
import com.bunch.notification.domain.NotificationRepository
import com.bunch.notification.domain.NotificationTargetKind
import com.bunch.notification.domain.NotificationType
import com.bunch.notification.api.dto.NotificationItem
import com.bunch.notification.api.dto.NotificationOpen
import com.bunch.notification.api.dto.NotificationPage
import com.bunch.notification.api.dto.NotificationRead
import com.bunch.notification.api.dto.PublishedDraft
import com.bunch.notification.domain.NotificationTarget
import com.bunch.notification.api.dto.NotificationUnread
import com.bunch.social.domain.SocialComment
import com.bunch.social.domain.SocialCommentRepository
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

@Service
class NotificationService(
    private val notifications: NotificationRepository,
    private val events: ApplicationEventPublisher,
    private val access: BundleAccessService,
    private val bundles: BundleRepository,
    private val memberships: BunchMembershipRepository,
    private val members: MemberRepository,
    private val clock: Clock,
    private val socialAccess: BunchSocialAccessService,
    private val publishedAccess: PublishedNotificationAccess,
    private val socialComments: SocialCommentRepository
) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun list(memberId: Long, bunchId: Long, page: Int, size: Int): NotificationPage {
        access.requireMember(memberId, bunchId)
        if (page < 0 || size !in 1..50) throw BusinessException(ErrorCode.INVALID_INPUT)
        val cutoff = cutoff()
        val latest = notifications.latest(memberId, bunchId, cutoff)
        val offset = page.toLong() * size
        val items = if (offset >= latest.size) emptyList() else latest.drop(offset.toInt()).take(size)
        return NotificationPage(
            items = items(items),
            page = page,
            size = size,
            totalElements = latest.size.toLong(),
            hasNext = offset + items.size < latest.size,
            unreadCount = unread(memberId, bunchId, cutoff)
        )
    }

    @Transactional
    fun read(memberId: Long, bunchId: Long, id: Long): NotificationRead {
        access.requireMember(memberId, bunchId)
        val notification = owned(memberId, bunchId, id)
        return NotificationRead(notification.id, markRead(notification))
    }

    @Transactional
    fun readAll(memberId: Long, bunchId: Long): NotificationUnread {
        access.requireMember(memberId, bunchId)
        val now = clock.instant()
        val cutoff = now.minus(RETENTION)
        if (notifications.readAll(memberId, bunchId, cutoff, now) > 0) {
            events.publishEvent(NotificationChangedEvent(bunchId, memberId))
        }
        return NotificationUnread(unread(memberId, bunchId, cutoff))
    }

    @Transactional
    fun open(memberId: Long, bunchId: Long, id: Long): NotificationOpen {
        // The notification still belongs to the recipient if membership/target disappeared.
        // Do not reject current membership before committing the read state.
        members.findById(memberId).orElseThrow { BusinessException(ErrorCode.USER_NOT_FOUND) }.requireCompleted()
        val notification = owned(memberId, bunchId, id)
        val readAt = markRead(notification)
        val target = notification.target
        val draftBundle = draftBundle(memberId, target)
        val publishedDraft = publishedDraft(memberId, target, draftBundle)
        val available = publishedDraft != null || available(memberId, target, draftBundle)
        return NotificationOpen(id, readAt, available, target.takeIf { available }, publishedDraft)
    }

    // The bundle of a draft target is read once for both answers: still a draft, or published since.
    private fun draftBundle(memberId: Long, target: NotificationTarget): Bundle? {
        if (target.kind != NotificationTargetKind.DRAFT || !hasMembership(memberId, target.bunchId)) return null
        return target.bundleId?.let { bundles.findById(it).orElse(null) }
    }

    // A published draft cannot be edited any more, so the app is told where it went instead (5.12.2).
    // Anyone of the bunch who may see the published bundle may follow it, taking part in the draft or not.
    private fun publishedDraft(memberId: Long, target: NotificationTarget, bundle: Bundle?): PublishedDraft? {
        if (bundle == null) return null
        if (bundle.status != BundleStatus.PUBLISHED || !publishedAccess.canOpen(memberId, target)) return null
        val nickname = bundle.publishedBy?.let { members.findById(it).orElse(null)?.nickname }
        return PublishedDraft(bundle.id, nickname)
    }

    private fun available(memberId: Long, target: NotificationTarget, draftBundle: Bundle?): Boolean {
        return when (target.kind) {
            NotificationTargetKind.BUNCH_HOME -> targetAvailable(memberId, target.bunchId)
            NotificationTargetKind.MEMBERS -> targetAvailable(memberId, target.bunchId, requireContent = true)
            NotificationTargetKind.ROLE_PERMISSIONS,
            NotificationTargetKind.DRAFT_LIST -> hasMembership(memberId, target.bunchId)
            NotificationTargetKind.DRAFT -> {
                draftBundle != null && draftBundle.bunchId == target.bunchId &&
                    draftBundle.status == BundleStatus.DRAFT && access.isParticipant(memberId, draftBundle.id)
            }
            NotificationTargetKind.BUNDLE,
            NotificationTargetKind.BUNDLE_COMMENTS -> {
                publishedAccess.canOpen(memberId, target)
            }
            NotificationTargetKind.OTHER_BUNCH_PROFILE -> {
                val targetId = target.targetBunchId ?: return false
                targetAvailable(memberId, targetId)
            }
            // These destinations still have no real producer/access implementation.
            NotificationTargetKind.CANDIDATES,
            NotificationTargetKind.ACCESS_NOTICE -> false
        }
    }

    private fun targetAvailable(memberId: Long, targetId: Long, requireContent: Boolean = false): Boolean {
        try {
            socialAccess.target(memberId, targetId, requireContent)
            return true
        } catch (ex: BusinessException) {
            if (ex.errorCode !in setOf(
                    ErrorCode.BUNCH_PROFILE_UNAVAILABLE,
                    ErrorCode.BUNCH_DELETED,
                    ErrorCode.BUNCH_ACCESS_UNAVAILABLE,
                    ErrorCode.FORBIDDEN
                )
            ) throw ex
            return false
        }
    }

    private fun hasMembership(memberId: Long, bunchId: Long): Boolean =
        memberships.findByMemberIdAndBunchIdAndStatus(memberId, bunchId) != null

    private fun owned(memberId: Long, bunchId: Long, id: Long): Notification =
        notifications.findOwnedLocked(id, memberId, bunchId, cutoff())
            ?: throw BusinessException(ErrorCode.RESOURCE_NOT_FOUND)

    private fun markRead(notification: Notification): Instant {
        if (notification.readAt == null) {
            notification.readAt = clock.instant().truncatedTo(ChronoUnit.MICROS)
            events.publishEvent(NotificationChangedEvent(notification.bunchId, notification.recipientMemberId))
        }
        return notification.readAt!!
    }

    // Called when the account is withdrawn: the inbox belongs to the person and goes with them (7.6.4).
    @Transactional(propagation = Propagation.MANDATORY)
    fun removeAllOf(memberId: Long) {
        notifications.deleteByRecipientMemberId(memberId)
    }

    private fun unread(memberId: Long, bunchId: Long, cutoff: Instant): Long =
        notifications.countByRecipientMemberIdAndBunchIdAndCreatedAtAfterAndReadAtIsNull(memberId, bunchId, cutoff)

    private fun cutoff(): Instant = clock.instant().minus(RETENTION)

    // The text of a comment an administrator hid is not shown, also in a notification made before (9.3.9). It is
    // covered when it is read, so it comes back when the comment is shown again. Deleting a hidden comment, by its
    // writer or by a withdrawal, does not uncover it.
    private fun items(rows: List<Notification>): List<NotificationItem> {
        val commentIds = rows.filter { it.type == NotificationType.SOCIAL_COMMENT_CREATED }
            .mapNotNull { it.target.commentId }
        val hidden = if (commentIds.isEmpty()) emptyMap() else socialComments.findAllById(commentIds)
            .filter { it.hiddenAt != null }
            .associate { it.id to SocialComment.hiddenNotice(it.parentId) }

        return rows.map { n ->
            val body = hidden[n.target.commentId] ?: n.body
            NotificationItem(n.id, n.type, n.title, body, n.createdAt, n.readAt, n.target)
        }
    }

    companion object {
        val RETENTION: Duration = Duration.ofDays(30)
    }
}
