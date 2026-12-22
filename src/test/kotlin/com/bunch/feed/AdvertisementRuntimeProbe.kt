package com.bunch.feed

import com.bunch.feed.application.AdvertisementSelector
import com.bunch.feed.domain.PlaceKey

/** Exercises the production default argument in a JVM with only java.base available. */
object AdvertisementRuntimeProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        val selector = AdvertisementSelector()
        check(selector.select(emptyMap(), 3, null) == listOf(null, null, null))
        val candidates = listOf(1L, 2L, 3L).associateWith { PlaceKey("probe", it.toString()) }
        val selected = selector.select(candidates, 3, candidates.getValue(1L)).map { it?.id }
        check(selected.first() != 1L)
        check(selected.toSet() == candidates.keys)
        println("Advertisement runtime probe passed")
    }
}
