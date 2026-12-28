package com.bunch.social.application

import com.bunch.bunch.application.BunchSuspensionGuard
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.image.ImageUrls
import com.bunch.social.api.dto.BunchSearchItem
import com.bunch.social.api.dto.BunchSocialCard
import com.bunch.social.api.dto.BunchSocialPage
import com.bunch.social.api.dto.FollowResult
import com.bunch.social.domain.BunchFollowRepository
import com.bunch.social.domain.BunchSearchRepository
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.text.Normalizer

@Service
class BunchSearchService(
    private val access: BunchSocialAccessService,
    private val search: BunchSearchRepository,
    private val follows: BunchFollowRepository,
    private val imageUrls: ImageUrls,
    private val suspensions: BunchSuspensionGuard
) {
    @Transactional(readOnly = true)
    fun search(
        userId: Long,
        query: String,
        page: Int,
        size: Int
    ): BunchSocialPage<BunchSearchItem> {
        // 번치 이름을 저장할 때와 같은 방식으로 다듬어야 같은 글자를 찾을 수 있습니다.
        val name = Normalizer.normalize(query.trim(), Normalizer.Form.NFC)
        if (name.codePointCount(0, name.length) !in 1..MAX_QUERY_LENGTH) fail()
        if (page < 0 || size !in 1..MAX_PAGE_SIZE || page.toLong() * size > Int.MAX_VALUE) fail()
        val currentId = access.current(userId)?.bunch?.id
        // 이용 제한된 번치를 보고 있으면 검색 화면의 요청을 거부합니다(피드 6.4.1 예외 처리). 번치가 없으면 검색할 수 있습니다.
        currentId?.let(suspensions::requireNotSuspended)
        // %와 _는 글자 그대로 찾습니다.
        val literal = name.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        val result = search.search(currentId, name, "$literal%", "%$literal%", PageRequest.of(page, size))
        val ids = result.content.map { it.id }
        val relations = if (currentId != null && ids.isNotEmpty()) {
            follows.findAllByFollowerBunchIdAndFollowedBunchIdIn(currentId, ids).associateBy { it.followedBunchId }
        } else {
            emptyMap()
        }
        val items = result.content.map { bunch ->
            val state = FollowResult.from(relations[bunch.id])
            BunchSearchItem(
                BunchSocialCard.from(bunch, imageUrls.profile(bunch.imageKey)),
                bunch.introduction,
                state.followState,
                state.followId,
                bunch.id == currentId
            )
        }
        return BunchSocialPage(items, page, size, result.totalElements, result.hasNext())
    }

    private fun fail(): Nothing = throw BusinessException(ErrorCode.INVALID_INPUT)

    private companion object {
        const val MAX_QUERY_LENGTH = 12
        const val MAX_PAGE_SIZE = 50
    }
}
