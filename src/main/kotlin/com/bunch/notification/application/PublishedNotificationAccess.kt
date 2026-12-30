package com.bunch.notification.application

import com.bunch.bunch.application.BunchAccessNoticeService
import com.bunch.social.domain.FeedAccessRepository
import com.bunch.social.application.FeedAccessService
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.notification.domain.NotificationTarget
import com.bunch.social.domain.SocialCommentRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

@Service
@Transactional(readOnly = true)
class PublishedNotificationAccess(
    private val feedAccess: FeedAccessService,
    private val repository: FeedAccessRepository,
    private val comments: SocialCommentRepository,
    private val accessNotices: BunchAccessNoticeService
) {
    fun canOpen(memberId: Long, target: NotificationTarget): Boolean {
        val currentBunchId = feedAccess.viewer(memberId).currentBunchId
        try {
            accessNotices.requireNoticeIfPresent(memberId, target.targetBunchId ?: target.bunchId)
        } catch (ex: BusinessException) {
            if (ex.errorCode != ErrorCode.BUNCH_ACCESS_UNAVAILABLE) throw ex
            return false
        }
        return visible(currentBunchId, target)
    }

    fun canDeliver(inboxBunchId: Long, target: NotificationTarget): Boolean =
        visible(inboxBunchId, target)

    private fun visible(viewerBunchId: Long?, target: NotificationTarget): Boolean {
        val bundleId = target.bundleId ?: return false
        val bundle = repository.findVisibleBundle(viewerBunchId, bundleId) ?: return false
        // The feed rule lets a bunch keep reading its own bundle after an administrator hid it.
        // A notification is not that read: a hidden bundle is closed to its own bunch as well.
        if (bundle.hiddenAt != null) return false
        val ownerBunchId = target.targetBunchId ?: target.bunchId
        if (bundle.bunchId != ownerBunchId) return false
        if (target.commentId != null) {
            val comment = comments.visible(bundleId, target.commentId, viewerBunchId) ?: return false
            if (comment.deletedAt != null || comment.hiddenAt != null) return false
        }
        val sourceBunchId = target.sourceBunchId ?: return true
        return sourceBunchId in repository.visibleBunchIds(viewerBunchId, listOf(sourceBunchId))
    }
}
