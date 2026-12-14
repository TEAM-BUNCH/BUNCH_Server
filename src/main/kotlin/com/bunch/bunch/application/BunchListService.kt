package com.bunch.bunch.application

import com.bunch.global.image.ImageUrls
import com.bunch.bunch.domain.BunchListRepository
import com.bunch.bunch.api.dto.BunchCardResponse
import com.bunch.bunch.api.dto.BunchSuspensionNotice
import com.bunch.bunch.api.dto.MyBunchItem
import com.bunch.bunch.api.dto.MyBunchesResponse
import com.bunch.bunch.api.dto.toHomeMembershipResponse
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.member.domain.MemberRepository
import com.bunch.notification.domain.NotificationRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Duration

@Service
class BunchListService(
    private val imageUrls: ImageUrls,
    private val members: MemberRepository,
    private val memberships: BunchListRepository,
    private val notices: BunchAccessNoticeService,
    private val notifications: NotificationRepository,
    private val suspensions: BunchSuspensionGuard,
    private val clock: Clock
) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun list(memberId: Long): MyBunchesResponse {
        members.findById(memberId).orElseThrow { BusinessException(ErrorCode.USER_NOT_FOUND) }
            .requireCompleted()

        val active = memberships.findActiveByMemberId(memberId)
        val cutoff = clock.instant().minus(RETENTION)
        val activeIds = active.map { it.bunch.id }.toSet()
        val unavailable = notices.active(memberId)
            .filterNot { it.bunchId in activeIds }

        return MyBunchesResponse(
            activeCount = active.size.toLong(),
            maxActiveCount = MAX_ACTIVE_BUNCHES,
            defaultBunchId = active.firstOrNull()?.bunch?.id,
            activeBunches = active.map { membership ->
                MyBunchItem(
                    bunch = BunchCardResponse.from(membership.bunch, imageUrls.profile(membership.bunch.imageKey)),
                    myMembership = membership.toHomeMembershipResponse(),
                    unreadCount = notifications.countByRecipientMemberIdAndBunchIdAndCreatedAtAfterAndReadAtIsNull(
                        memberId,
                        membership.bunch.id,
                        cutoff
                    ),
                    lastUsedAt = membership.lastUsedAt,
                    suspension = suspensions.active(membership.bunch.id)?.let(BunchSuspensionNotice::from)
                )
            },
            unavailableBunches = unavailable
        )
    }

    companion object {
        const val MAX_ACTIVE_BUNCHES = 10
        private val RETENTION: Duration = Duration.ofDays(30)
    }
}
