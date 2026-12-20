package com.bunch.feed

import com.bunch.feed.application.AdvertisementSelector

/** Exercises the production default argument in a JVM with only java.base available. */
object AdvertisementRuntimeProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        val selector = AdvertisementSelector()
        check(selector.select(emptyList(), 3, null) == listOf(null, null, null))
        val candidates = listOf(1L, 2L, 3L)
        val selected = selector.select(candidates, 3, 1).map { it?.id }
        check(selected.first() != 1L)
        check(selected.toSet() == candidates.toSet())
        println("Advertisement runtime probe passed")
    }
}
