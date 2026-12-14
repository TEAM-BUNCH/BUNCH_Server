package com.bunch.admin.application

import com.bunch.admin.api.dto.AdminAccountState
import com.bunch.admin.api.dto.AdminSuspendedBunch
import com.bunch.admin.api.dto.AdminSuspendedBunchListResponse
import com.bunch.admin.api.dto.AdminSuspendedMember
import com.bunch.admin.api.dto.AdminSuspendedMemberListResponse
import com.bunch.admin.api.dto.AdminSuspensionTabCounts
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.report.domain.SuspensionListRepository
import com.bunch.report.domain.SuspensionSort
import com.bunch.report.domain.SuspensionStatusFilter
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant

/** The lists of the members and bunches that were ever suspended (admin specification 9.2.1 to 9.2.3, 9.2.7). */
@Service
class AdminSuspendedListService(
    private val suspended: SuspensionListRepository,
    private val clock: Clock
) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun members(
        status: SuspensionStatusFilter,
        query: String?,
        sort: SuspensionSort,
        page: Int,
        size: Int
    ): AdminSuspendedMemberListResponse {
        val searched = checked(status, query, sort, page, size)
        val now = clock.instant()
        val items = suspended.findMembers(status, searched, sort, now, size, (page - 1L) * size).map {
            AdminSuspendedMember(
                memberId = it.memberId,
                nickname = it.nickname,
                bunchName = it.bunchName,
                otherBunchCount = maxOf(it.bunchCount - 1, 0),
                accountStatus = state(it.releasedAt == null, it.withdrawn),
                startedAt = it.startedAt,
                reason = it.reason,
                period = it.period,
                endsAt = it.endsAt,
                releasedAt = it.releasedAt
            )
        }

        return AdminSuspendedMemberListResponse(
            items = items,
            totalCount = suspended.countMembers(status, searched, now),
            tabCounts = tabCounts(status, now),
            page = page,
            size = size
        )
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun bunches(
        status: SuspensionStatusFilter,
        query: String?,
        sort: SuspensionSort,
        page: Int,
        size: Int
    ): AdminSuspendedBunchListResponse {
        val searched = checked(status, query, sort, page, size)
        val now = clock.instant()
        val items = suspended.findBunches(status, searched, sort, now, size, (page - 1L) * size).map {
            AdminSuspendedBunch(
                bunchId = it.bunchId,
                name = it.name,
                adminNickname = it.adminNickname,
                status = state(it.releasedAt == null, withdrawn = false),
                deleted = it.deleted,
                startedAt = it.startedAt,
                reason = it.reason,
                period = it.period,
                endsAt = it.endsAt,
                releasedAt = it.releasedAt
            )
        }

        return AdminSuspendedBunchListResponse(
            items = items,
            totalCount = suspended.countBunches(status, searched, now),
            tabCounts = tabCounts(status, now),
            page = page,
            size = size
        )
    }

    // Returns what is searched for. The nearest end is an order of those suspended now only (9.2.3 logic 4).
    private fun checked(
        status: SuspensionStatusFilter,
        query: String?,
        sort: SuspensionSort,
        page: Int,
        size: Int
    ): String? {
        val searched = query?.trim()?.takeIf { it.isNotEmpty() }
        val wrongSort = sort == SuspensionSort.RELEASE_SOON && status != SuspensionStatusFilter.SUSPENDED
        if (wrongSort || page < 1 || size !in 1..MAX_SIZE || (searched?.length ?: 0) > MAX_QUERY_LENGTH) {
            throw BusinessException(ErrorCode.INVALID_INPUT)
        }
        return searched
    }

    private fun tabCounts(
        status: SuspensionStatusFilter,
        now: Instant
    ) = AdminSuspensionTabCounts(
        members = suspended.countMembers(status, null, now),
        bunches = suspended.countBunches(status, null, now)
    )

    private fun state(
        suspendedNow: Boolean,
        withdrawn: Boolean
    ): AdminAccountState = when {
        withdrawn -> AdminAccountState.WITHDRAWN
        suspendedNow -> AdminAccountState.SUSPENDED
        else -> AdminAccountState.NORMAL
    }

    private companion object {
        const val MAX_SIZE = 100
        const val MAX_QUERY_LENGTH = 50
    }
}
