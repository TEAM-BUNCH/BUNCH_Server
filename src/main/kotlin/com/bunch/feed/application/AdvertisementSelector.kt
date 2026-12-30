package com.bunch.feed.application

import com.bunch.feed.domain.AdvertisementPick
import com.bunch.feed.domain.PlaceKey
import org.springframework.stereotype.Component
import java.util.Random
import java.util.random.RandomGenerator

@Component
class AdvertisementSelector {
    /**
     * Picks advertisements by the place each one introduces, so two advertisements of one place count as one.
     * [candidates] maps every advertisement that may be shown to its place. Never a place already in this feed
     * ([shownInFeed]). Among the rest, those not yet shown in this round ([seenInCycle]) come first, and a new
     * round starts only when all places have been shown. The place shown just before ([previous]) is avoided
     * unless it is the only one left.
     */
    fun select(
        candidates: Map<Long, PlaceKey>,
        slots: Int,
        previous: PlaceKey?,
        shownInFeed: Set<PlaceKey> = emptySet(),
        seenInCycle: Set<PlaceKey> = emptySet(),
        random: RandomGenerator = Random()
    ): List<AdvertisementPick?> {
        require(slots >= 0)
        val used = shownInFeed.toMutableSet()
        val seen = seenInCycle.toMutableSet()
        var last = previous
        return List(slots) {
            val pool = candidates.filterValues { it !in used }
            if (pool.isEmpty()) return@List null
            var unseen = pool.filterValues { it !in seen }
            var startsCycle = false
            if (unseen.isEmpty()) {
                if (candidates.values.all { it in seen }) {
                    seen.clear()
                    startsCycle = true
                }
                unseen = pool
            }
            val eligible = unseen.filterValues { it != last }.ifEmpty { unseen }
            // The place is drawn first, so a place with two advertisements gets no extra turns.
            val places = eligible.values.distinct()
            val place = places[random.nextInt(places.size)]
            val ofPlace = eligible.filterValues { it == place }.keys.toList()
            val id = if (ofPlace.size == 1) ofPlace.single() else ofPlace[random.nextInt(ofPlace.size)]
            used += place
            seen += place
            last = place
            AdvertisementPick(id, place, startsCycle)
        }
    }
}
