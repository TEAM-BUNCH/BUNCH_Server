package com.bunch.feed.application

import com.bunch.bundle.domain.Bundle
import com.bunch.feed.domain.FeedFreshBundleRepository
import com.bunch.member.application.WithdrawalCleanup
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * The bundles a bunch's members are shown first, once, right after the bunch published them (feed 6.1.1 logic 7).
 * Finding them reads; putting them in a response records them in a transaction of its own, so a refresh that
 * comes later does not show them again.
 */
@Service
class FeedFreshBundleService(
    private val repository: FeedFreshBundleRepository,
    private val clock: Clock
) : WithdrawalCleanup {
    /** Newest first; empty when the member has no current bunch. Nothing is recorded yet. */
    @Transactional(readOnly = true)
    fun candidates(memberId: Long, currentBunchId: Long?, now: Instant): List<Bundle> {
        if (currentBunchId == null) return emptyList()
        return repository.candidates(memberId, currentBunchId, now.minus(WINDOW), PageRequest.of(0, MAX_SHOWN))
    }

    @Transactional
    override fun removeAllOf(memberId: Long) {
        repository.deleteByMemberId(memberId)
    }

    /**
     * Records the candidates for the member and returns the ones this call recorded, in the given order.
     * A bundle another request of the same member recorded first is left to that request, so each is shown once.
     */
    @Transactional
    fun claim(memberId: Long, candidates: List<Bundle>): List<Bundle> {
        val at = clock.instant()
        return candidates.filter { repository.record(memberId, it.id, at) == 1 }
    }

    companion object {
        /** 7 days from the publish time (feed 6.1.1 logic 7). */
        private val WINDOW: Duration = Duration.ofDays(7)

        /** All of them are shown; this only bounds one response (see FeedCursor.MAX_BUNDLES_PER_RESPONSE). */
        private const val MAX_SHOWN = 50
    }
}
