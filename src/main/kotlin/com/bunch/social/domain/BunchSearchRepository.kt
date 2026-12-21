package com.bunch.social.domain

import com.bunch.bunch.domain.Bunch
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.Repository

interface BunchSearchRepository : Repository<Bunch, Long> {
    /** 이름이 같은 번치, 검색어로 시작하는 번치, 중간에 포함하는 번치 순이며 같은 단계는 팔로워가 많은 순입니다. */
    @Query(
        value = "select bunch from Bunch bunch left join fetch bunch.profileImageAsset where " + MATCHED + """
            order by case
                    when lower(bunch.name) = lower(:name) then 0
                    when lower(bunch.name) like lower(:prefix) escape '\' then 1
                    else 2
                end,
                (select count(follow.id) from BunchFollow follow where follow.followedBunchId = bunch.id
                    and follow.status = com.bunch.social.domain.BunchFollowStatus.APPROVED) desc,
                bunch.id
        """,
        countQuery = "select count(bunch) from Bunch bunch where " + MATCHED
    )
    fun search(
        currentBunchId: Long?,
        name: String,
        prefix: String,
        contains: String,
        pageable: Pageable
    ): Page<Bunch>

    companion object {
        private const val MATCHED = """
            lower(bunch.name) like lower(:contains) escape '\'
            and """ + FeedAccessRepository.VISIBLE_BUNCH + """
            and not exists (select suspension.id from BunchSuspension suspension where
                suspension.bunchId = bunch.id and suspension.releasedAt is null
                and (suspension.endsAt is null or suspension.endsAt > current_timestamp))
        """
    }
}
