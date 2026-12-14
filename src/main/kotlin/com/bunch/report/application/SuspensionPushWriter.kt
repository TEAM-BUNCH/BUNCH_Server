package com.bunch.report.application

import com.bunch.bunch.domain.BunchMembershipRepository
import com.bunch.member.domain.AccountStatus
import com.bunch.member.domain.MemberRepository
import com.bunch.member.domain.SignupStatus
import com.bunch.notification.domain.NotificationType
import com.bunch.push.application.PushJobWriter
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Enqueues detached push notifications when a bunch or member is suspended or released (admin spec 9.3.20 UI 5). */
@Service
class SuspensionPushWriter(
    private val pushJobs: PushJobWriter,
    private val memberships: BunchMembershipRepository,
    private val members: MemberRepository
) {
    @Transactional(propagation = Propagation.MANDATORY)
    fun enqueueBunchSuspended(
        suspensionId: Long,
        bunchId: Long,
        bunchName: String,
        endsAt: Instant?,
        now: Instant
    ) {
        val recipientMemberIds = memberships.findActiveMembers(bunchId).map { it.member.id }
        if (recipientMemberIds.isEmpty()) return
        val body = if (endsAt == null) {
            "${bunchName} 번치가 운영 정책 위반으로 영구 이용 정지됐어요."
        } else {
            "${bunchName} 번치가 운영 정책 위반으로 ${formatDate(endsAt)}까지 이용 정지됐어요."
        }
        pushJobs.enqueueDetached(
            recipientMemberIds = recipientMemberIds,
            bunchId = bunchId,
            type = NotificationType.BUNCH_SUSPENDED,
            dedupeKey = "BUNCH_SUSPENDED:$suspensionId",
            title = "번치 이용 정지 안내",
            body = body,
            target = mapOf("kind" to "BUNCH_SUSPENSION", "bunchId" to bunchId),
            now = now
        )
    }

    @Transactional(propagation = Propagation.MANDATORY)
    fun enqueueBunchReleased(
        suspensionId: Long,
        bunchId: Long,
        bunchName: String,
        now: Instant
    ) {
        val recipientMemberIds = memberships.findActiveMembers(bunchId).map { it.member.id }
        if (recipientMemberIds.isEmpty()) return
        pushJobs.enqueueDetached(
            recipientMemberIds = recipientMemberIds,
            bunchId = bunchId,
            type = NotificationType.BUNCH_SUSPENSION_RELEASED,
            dedupeKey = "BUNCH_SUSPENSION_RELEASED:$suspensionId",
            title = "번치 이용 정지 해제 안내",
            body = "${bunchName} 번치의 이용 정지가 풀렸어요. 지금부터 다시 이용할 수 있어요.",
            target = mapOf("kind" to "BUNCH_HOME", "bunchId" to bunchId),
            now = now
        )
    }

    @Transactional(propagation = Propagation.MANDATORY)
    fun enqueueMemberSuspended(
        suspensionId: Long,
        memberId: Long,
        endsAt: Instant?,
        now: Instant
    ) {
        if (!isDeliverableMember(memberId)) return
        val body = if (endsAt == null) {
            "운영 정책 위반으로 BUNCH 이용이 영구 정지됐어요."
        } else {
            "운영 정책 위반으로 ${formatDate(endsAt)}까지 BUNCH 이용이 정지됐어요."
        }
        pushJobs.enqueueDetached(
            recipientMemberIds = listOf(memberId),
            bunchId = null,
            type = NotificationType.MEMBER_SUSPENDED,
            dedupeKey = "MEMBER_SUSPENDED:$suspensionId",
            title = "이용 정지 안내",
            body = body,
            target = mapOf("kind" to "MEMBER_SUSPENSION"),
            now = now
        )
    }

    @Transactional(propagation = Propagation.MANDATORY)
    fun enqueueMemberReleased(
        suspensionId: Long,
        memberId: Long,
        now: Instant
    ) {
        if (!isDeliverableMember(memberId)) return
        pushJobs.enqueueDetached(
            recipientMemberIds = listOf(memberId),
            bunchId = null,
            type = NotificationType.MEMBER_SUSPENSION_RELEASED,
            dedupeKey = "MEMBER_SUSPENSION_RELEASED:$suspensionId",
            title = "이용 정지 해제 안내",
            body = "이용 정지가 풀렸어요. 지금부터 다시 BUNCH를 이용할 수 있어요.",
            target = mapOf("kind" to "APP_HOME"),
            now = now
        )
    }

    private fun isDeliverableMember(memberId: Long): Boolean {
        val member = members.findById(memberId).orElse(null) ?: return false
        return member.accountStatus == AccountStatus.ACTIVE && member.signupStatus == SignupStatus.COMPLETED
    }

    private fun formatDate(endsAt: Instant): String =
        DATE_FORMATTER.format(endsAt.atZone(SEOUL))

    private companion object {
        val SEOUL: ZoneId = ZoneId.of("Asia/Seoul")
        val DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy.MM.dd")
    }
}
