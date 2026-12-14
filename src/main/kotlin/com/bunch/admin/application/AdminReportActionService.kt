package com.bunch.admin.application

import com.bunch.bunch.domain.Bunch
import com.bunch.social.domain.BunchReportPolicy
import com.bunch.social.domain.BunchReportReason
import com.bunch.bunch.domain.BunchRepository
import com.bunch.bundle.domain.Bundle
import com.bunch.bundle.domain.BundleRepository
import com.bunch.bundle.application.BundleService
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.report.domain.BunchSuspensionRepository
import com.bunch.report.domain.MemberSuspensionRepository
import com.bunch.report.domain.ModerationActionType
import com.bunch.report.domain.ModerationRepository
import com.bunch.report.domain.ReportQueryRepository
import com.bunch.report.domain.ReportStatus
import com.bunch.report.domain.SuspensionPeriod
import com.bunch.report.domain.ReportTargetKey
import com.bunch.report.application.SuspensionPushWriter
import com.bunch.social.domain.SocialCommentRepository
import com.bunch.social.application.SocialCommentService
import jakarta.persistence.EntityManager
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Handles a reported bundle, comment, reply or bunch (admin specification 9.3.5, 9.3.9, 9.3.12). Every action locks
 * the target the way a report of it does, so it is handled once also when two administrators act at the same time.
 */
@Service
class AdminReportActionService(
    private val reports: ReportQueryRepository,
    private val moderation: ModerationRepository,
    private val suspensions: BunchSuspensionRepository,
    private val memberSuspensions: MemberSuspensionRepository,
    private val accumulation: AdminAccumulationReader,
    private val comments: SocialCommentRepository,
    private val commentService: SocialCommentService,
    private val bundles: BundleRepository,
    private val bundleService: BundleService,
    private val bunches: BunchRepository,
    private val suspensionPushes: SuspensionPushWriter,
    private val entityManager: EntityManager,
    private val clock: Clock
) {
    /**
     * Hides, deletes, dismisses or suspends for the reported target, and gives all its reports that are not handled
     * yet the result (logic 1). A bundle, comment or reply can be hidden, deleted or dismissed, a bundle or bunch
     * suspends its bunch for [period], a comment or reply suspends its writer (9.3.19), and a bunch can only be
     * dismissed or suspended.
     */
    @Transactional
    fun act(
        adminId: Long,
        reportNo: Long,
        action: ModerationActionType,
        memo: String?,
        period: SuspensionPeriod? = null
    ) {
        val note = BunchReportPolicy.note(memo)
        val key = reports.findTargetKey(reportNo) ?: fail(ErrorCode.RESOURCE_NOT_FOUND)
        requireAllowed(key.kind, action, period)
        val target = lockedTarget(key)

        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        val status = if (action == ModerationActionType.DISMISS) ReportStatus.DISMISSED else ReportStatus.ACTIONED
        if (action == ModerationActionType.SUSPEND) requireSuspendable(target, now)
        val latest = target.close(status, now) ?: fail(ErrorCode.REPORT_STATE_CONFLICT)
        // What hides, deletes or suspends is noted with the reason reported most (9.3.14 logic 5); a dismissal is not
        // told of.
        val reason = if (action == ModerationActionType.DISMISS) latest else target.mostReported()
        moderation.record(action, target.kind, target.id, target.memberId, reason, note, adminId, now, period)

        when (action) {
            ModerationActionType.HIDE -> target.setHidden(true)
            ModerationActionType.DELETE -> target.delete()
            ModerationActionType.SUSPEND -> suspend(target, requireNotNull(period), reason, note, adminId, now)
            else -> Unit
        }
    }

    /**
     * How many reports a suspension would close besides those of the reported target, for the dialog that asks to be
     * sure (9.3.18 logic 3, 9.3.19 logic 2).
     */
    @Transactional(readOnly = true)
    fun suspensionPreview(reportNo: Long): Int {
        val key = reports.findTargetKey(reportNo) ?: fail(ErrorCode.RESOURCE_NOT_FOUND)
        if (key.kind == COMMENT) {
            val writer = comments.findById(key.targetId).orElse(null)?.authorMemberId
                ?: fail(ErrorCode.REPORT_STATE_CONFLICT)
            return moderation.countMemberScopeReports(writer, key.targetId)
        }
        val bunchId = when (key.kind) {
            BUNDLE -> bundles.findBunchId(key.targetId) ?: fail(ErrorCode.REPORT_STATE_CONFLICT)
            BUNCH -> key.targetId
            else -> fail(ErrorCode.INVALID_INPUT)
        }

        return moderation.countBunchScopeReports(bunchId, key.kind, key.targetId)
    }

    /** Shows a hidden target again (9.3.5 logic 3). Its reports stay handled. */
    @Transactional
    fun unhide(
        adminId: Long,
        reportNo: Long
    ) {
        val key = reports.findTargetKey(reportNo) ?: fail(ErrorCode.RESOURCE_NOT_FOUND)
        if (key.kind == BUNCH) fail(ErrorCode.INVALID_INPUT)
        val target = lockedTarget(key)
        if (!target.hidden) fail(ErrorCode.REPORT_STATE_CONFLICT)

        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        target.setHidden(false)
        moderation.record(
            ModerationActionType.UNHIDE,
            target.kind,
            target.id,
            target.memberId,
            reason = null,
            memo = null,
            adminId = adminId,
            createdAt = now
        )
    }

    // A bunch is suspended, and the reports that are left of it and of its bundles are closed with it (9.3.18
    // logic 3). A reported bundle is deleted last, as the reports of its comments are closed first. A comment or reply
    // is hidden and its writer is suspended, with the reports of the other comments they wrote closed (9.3.19).
    private fun suspend(
        target: Target,
        period: SuspensionPeriod,
        reason: BunchReportReason?,
        memo: String?,
        adminId: Long,
        now: Instant
    ) {
        if (target.kind == COMMENT) {
            val writer = requireNotNull(target.memberId)
            val suspensionId = memberSuspensions.suspend(writer, period, now, reason, memo, adminId)
            moderation.closeMemberScopeReports(writer, now)
            target.setHidden(true)
            suspensionPushes.enqueueMemberSuspended(suspensionId, writer, period.endsAt(now), now)
            return
        }
        val bunchId = requireNotNull(target.bunchId)
        val counted = accumulation.countedBundles(bunchId, now)
        val suspensionId = suspensions.suspend(bunchId, period, now, reason, memo, adminId, counted)
        moderation.closeBunchScopeReports(bunchId, now)
        if (target.kind == BUNDLE) target.delete()
        suspensionPushes.enqueueBunchSuspended(
            suspensionId,
            bunchId,
            requireNotNull(target.bunchName),
            period.endsAt(now),
            now
        )
    }

    // A bunch or member that is suspended already, for good too, is not suspended again: to change the period the
    // suspension is released first (9.3.20 logic 2). One whose time is up is not suspended any more.
    private fun requireSuspendable(
        target: Target,
        now: Instant
    ) {
        val suspended = if (target.kind == COMMENT) {
            requireActiveWriter(target)
            memberSuspensions.findActive(requireNotNull(target.memberId), now)
        } else {
            suspensions.findActive(requireNotNull(target.bunchId), now)
        }
        if (suspended != null) fail(ErrorCode.REPORT_STATE_CONFLICT)
    }

    // The writer is not locked: a withdrawal locks the member before the bunches, and a report is locked the other way.
    private fun requireActiveWriter(target: Target) {
        if (!memberSuspensions.isActiveAccount(requireNotNull(target.memberId))) fail(ErrorCode.REPORT_STATE_CONFLICT)
    }

    private fun requireAllowed(
        kind: String,
        action: ModerationActionType,
        period: SuspensionPeriod?
    ) {
        val allowed = when (kind) {
            BUNCH -> setOf(ModerationActionType.DISMISS, ModerationActionType.SUSPEND)
            BUNDLE -> setOf(
                ModerationActionType.HIDE,
                ModerationActionType.DELETE,
                ModerationActionType.DISMISS,
                ModerationActionType.SUSPEND
            )
            else -> setOf(
                ModerationActionType.HIDE,
                ModerationActionType.DELETE,
                ModerationActionType.DISMISS,
                ModerationActionType.SUSPEND
            )
        }
        // A suspension needs its period, and nothing else has one (9.3.12 logic 2).
        if (action !in allowed || (action == ModerationActionType.SUSPEND) != (period != null)) {
            fail(ErrorCode.INVALID_INPUT)
        }
    }

    private fun lockedTarget(key: ReportTargetKey): Target = when (key.kind) {
        COMMENT -> lockedComment(key.targetId)
        BUNDLE -> lockedBundle(key.targetId)
        BUNCH -> lockedBunch(key.targetId)
        else -> fail(ErrorCode.INVALID_INPUT)
    }

    // The order of the locks of a report: the bunch of the bundle, the bundle, the comment.
    private fun lockedComment(commentId: Long): Target {
        // A comment that is gone with its bundle cannot be handled any more, and neither can a deleted one.
        val found = comments.findById(commentId).orElse(null) ?: fail(ErrorCode.REPORT_STATE_CONFLICT)
        lockBundle(found.bundleId)
        val locked = comments.findLocked(found.bundleId, found.id) ?: fail(ErrorCode.REPORT_STATE_CONFLICT)
        // It may have changed while the locks were waited for.
        entityManager.refresh(locked)
        if (locked.deletedAt != null) fail(ErrorCode.REPORT_STATE_CONFLICT)

        return Target(
            kind = COMMENT,
            id = locked.id,
            memberId = locked.authorMemberId,
            bunchId = null,
            bunchName = null,
            hidden = locked.hiddenAt != null,
            close = { status, now -> moderation.closeContentReports(COMMENT, locked.id, status, now) },
            mostReported = { moderation.findMostReportedReason(COMMENT, locked.id) },
            setHidden = { commentService.setHiddenForModeration(locked.id, it) },
            delete = { commentService.deleteForModeration(locked.id) }
        )
    }

    private fun lockedBundle(bundleId: Long): Target {
        val (bunch, bundle) = lockBundle(bundleId)

        return Target(
            kind = BUNDLE,
            id = bundle.id,
            // A bundle is of its bunch, not of one member (9.3.14).
            memberId = null,
            bunchId = bundle.bunchId,
            bunchName = bunch.name,
            hidden = bundle.hiddenAt != null,
            close = { status, now -> moderation.closeContentReports(BUNDLE, bundle.id, status, now) },
            mostReported = { moderation.findMostReportedReason(BUNDLE, bundle.id) },
            setHidden = { bundleService.setHiddenForModeration(bundle.id, it) },
            delete = { bundleService.deleteForModeration(bundle.id, UUID.randomUUID().toString()) }
        )
    }

    // A bunch that is deleted cannot be suspended (9.3.20).
    private fun lockedBunch(bunchId: Long): Target {
        val bunch = bunches.findLocked(bunchId) ?: fail(ErrorCode.REPORT_STATE_CONFLICT)

        return Target(
            kind = BUNCH,
            id = bunchId,
            memberId = null,
            bunchId = bunchId,
            bunchName = bunch.name,
            hidden = false,
            close = { status, now -> moderation.closeProfileReports(bunchId, status, now) },
            mostReported = { moderation.findMostReportedProfileReason(bunchId) },
            setHidden = { fail(ErrorCode.INVALID_INPUT) },
            delete = { fail(ErrorCode.INVALID_INPUT) }
        )
    }

    private fun lockBundle(bundleId: Long): Pair<Bunch, Bundle> {
        val bunchId = bundles.findBunchId(bundleId) ?: fail(ErrorCode.REPORT_STATE_CONFLICT)
        val bunch = bunches.findLocked(bunchId) ?: fail(ErrorCode.REPORT_STATE_CONFLICT)
        val bundle = bundles.findLocked(bundleId) ?: fail(ErrorCode.REPORT_STATE_CONFLICT)
        entityManager.refresh(bundle)
        return bunch to bundle
    }

    private fun fail(code: ErrorCode): Nothing = throw BusinessException(code)

    private class Target(
        val kind: String,
        val id: Long,
        val memberId: Long?,
        // The bunch a suspension is of: the bunch of a bundle, or the bunch itself.
        val bunchId: Long?,
        val bunchName: String?,
        val hidden: Boolean,
        val close: (ReportStatus, Instant) -> BunchReportReason?,
        val mostReported: () -> BunchReportReason?,
        val setHidden: (Boolean) -> Unit,
        val delete: () -> Unit
    )

    private companion object {
        const val COMMENT = "COMMENT"
        const val BUNDLE = "BUNDLE"
        const val BUNCH = "BUNCH"
    }
}
