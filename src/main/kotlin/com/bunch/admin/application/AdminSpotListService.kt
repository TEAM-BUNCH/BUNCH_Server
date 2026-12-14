package com.bunch.admin.application

import com.bunch.admin.api.dto.AdminSpotListItem
import com.bunch.admin.api.dto.AdminSpotListResponse
import com.bunch.admin.api.dto.AdminSpotTabCounts
import com.bunch.feed.domain.SpotListRepository
import com.bunch.feed.domain.SpotSearchField
import com.bunch.feed.domain.SpotSort
import com.bunch.feed.domain.SpotStatus
import com.bunch.feed.domain.SpotStatusFilter
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.image.ImageUrls
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock

/** The list of BUNCH SPOTs with its tabs, search and order (admin specification 9.4.1~9.4.4). */
@Service
class AdminSpotListService(
    private val spots: SpotListRepository,
    private val imageUrls: ImageUrls,
    private val clock: Clock
) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun list(
        status: SpotStatusFilter,
        searchField: SpotSearchField,
        query: String?,
        sort: SpotSort,
        page: Int,
        size: Int
    ): AdminSpotListResponse {
        val searched = query?.trim()?.takeIf { it.isNotEmpty() }
        if (page < 1 || size !in 1..MAX_SIZE || !searchable(searched)) {
            throw BusinessException(ErrorCode.INVALID_INPUT)
        }
        // One time for the rows and the counts, so that a spot is in the same state in both.
        val now = clock.instant()
        val items = spots.find(status, searchField, searched, sort, now, size, (page - 1L) * size).map {
            val shown = it.status == SpotStatus.LIVE || it.status == SpotStatus.ENDED
            AdminSpotListItem(
                id = it.id,
                status = it.status,
                name = it.name,
                introduction = it.introduction,
                photoUrl = it.photoKey?.let(imageUrls::full) ?: it.photoUrl,
                locationGuide = it.locationGuide,
                startDate = it.startDate,
                endDate = it.endDate,
                createdAt = it.createdAt,
                kokBunches = it.kokBunches.takeIf { shown },
                hiddenBunches = it.hiddenBunches.takeIf { shown }
            )
        }
        val counts = spots.countByStatus(now)
        return AdminSpotListResponse(
            items = items,
            totalCount = spots.count(status, searchField, searched, now),
            tabCounts = AdminSpotTabCounts(
                all = counts.values.sum(),
                live = counts[SpotStatus.LIVE] ?: 0,
                scheduled = counts[SpotStatus.SCHEDULED] ?: 0,
                draft = counts[SpotStatus.DRAFT] ?: 0,
                ended = counts[SpotStatus.ENDED] ?: 0
            ),
            page = page,
            size = size
        )
    }

    private fun searchable(query: String?): Boolean =
        query == null || (query.length <= MAX_QUERY_LENGTH && '\u0000' !in query)

    private companion object {
        const val MAX_SIZE = 100
        const val MAX_QUERY_LENGTH = 50
    }
}
