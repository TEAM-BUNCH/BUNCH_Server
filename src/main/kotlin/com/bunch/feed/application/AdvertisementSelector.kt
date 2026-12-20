package com.bunch.feed.application

import com.bunch.feed.domain.AdvertisementPick
import org.springframework.stereotype.Component
import java.util.Random
import java.util.random.RandomGenerator

@Component
class AdvertisementSelector {
    /**
     * Picks advertisement ids by the place they introduce ([placeOf]), so two advertisements of one place count
     * as one. Never a place already in this feed ([shownInFeed]). Among the rest, those not yet shown in this
     * round ([seenInCycle]) come first, and a new round starts only when all places have been shown. The place
     * shown just before is avoided unless it is the only one left.
     */
    fun select(
        candidates: List<Long>,
        slots: Int,
        lastAdId: Long?,
        shownInFeed: Set<Long> = emptySet(),
        seenInCycle: Set<Long> = emptySet(),
        random: RandomGenerator = Random(),
        placeOf: (Long) -> Any = { it }
    ): List<AdvertisementPick?> {
        require(slots >= 0)
        require(candidates.distinct().size == candidates.size)
        val used = shownInFeed.map(placeOf).toMutableSet()
        val seen = seenInCycle.map(placeOf).toMutableSet()
        var previous = lastAdId?.let(placeOf)
        return List(slots) {
            val pool = candidates.filter { placeOf(it) !in used }
            if (pool.isEmpty()) return@List null
            var unseen = pool.filter { placeOf(it) !in seen }
            var startsCycle = false
            if (unseen.isEmpty()) {
                if (candidates.all { placeOf(it) in seen }) {
                    seen.clear()
                    startsCycle = true
                }
                unseen = pool
            }
            val eligible = unseen.filter { placeOf(it) != previous }.ifEmpty { unseen }
            // The place is drawn first, so a place with two advertisements gets no extra turns.
            val places = eligible.map(placeOf).distinct()
            val place = places[random.nextInt(places.size)]
            val ofPlace = eligible.filter { placeOf(it) == place }
            val id = if (ofPlace.size == 1) ofPlace.single() else ofPlace[random.nextInt(ofPlace.size)]
            used += place
            seen += place
            previous = place
            AdvertisementPick(id, startsCycle)
        }
    }
}
