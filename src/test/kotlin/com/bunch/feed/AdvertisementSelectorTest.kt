package com.bunch.feed

import com.bunch.feed.application.AdvertisementSelector
import com.bunch.feed.domain.AdvertisementPick
import com.bunch.feed.domain.PlaceKey
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File
import java.util.Random
import java.util.concurrent.TimeUnit

class AdvertisementSelectorTest {
    private val selector = AdvertisementSelector()

    private fun ids(picks: List<AdvertisementPick?>) = picks.map { it?.id }

    private fun place(id: Long) = PlaceKey("test", id.toString())

    /** Every advertisement stands for a place of its own. */
    private fun places(vararg ids: Long): Map<Long, PlaceKey> = ids.associateWith(::place)

    private val a = PlaceKey("test", "a")
    private val b = PlaceKey("test", "b")

    @Test
    fun `no candidate means no place and the only one is used even when it was shown just before`() {
        val random = ScriptedRandom()
        assertThat(ids(selector.select(emptyMap(), 3, null, random = random))).containsExactly(null, null, null)
        assertThat(ids(selector.select(places(7), 3, place(7), random = random))).containsExactly(7, null, null)
        assertThat(random.bounds).containsExactly(1)
    }

    @Test
    fun `each remaining eligible index maps to exactly one candidate`() {
        (0..2).forEach { index ->
            val random = ScriptedRandom(index)
            assertThat(ids(selector.select(places(10, 20, 30, 40), 1, place(20), random = random)))
                .containsExactly(listOf(10L, 30L, 40L)[index])
            assertThat(random.bounds).containsExactly(3)
        }
    }

    @Test
    fun `no place is put in one feed twice and later slots stay empty`() {
        assertThat(ids(selector.select(places(1, 2, 3), 5, null, random = ScriptedRandom())))
            .containsExactly(1, 2, 3, null, null)
        val used = setOf(place(1), place(2))
        assertThat(ids(selector.select(places(1, 2, 3), 3, null, used, random = ScriptedRandom())))
            .containsExactly(3, null, null)
    }

    @Test
    fun `places not yet shown come first and a new round starts after all were shown`() {
        val unseen = selector.select(
            places(1, 2, 3),
            1,
            place(1),
            seenInCycle = setOf(place(1), place(2)),
            random = ScriptedRandom()
        )
        assertThat(unseen).containsExactly(AdvertisementPick(3, place(3)))
        val restarted = selector.select(
            places(1, 2, 3),
            2,
            place(1),
            seenInCycle = setOf(place(1), place(2), place(3)),
            random = ScriptedRandom()
        )
        assertThat(restarted)
            .containsExactly(AdvertisementPick(2, place(2), startsCycle = true), AdvertisementPick(1, place(1)))
    }

    @Test
    fun `a round continues within one response when its last place is used up`() {
        val picks = selector.select(
            places(1, 2, 3),
            2,
            place(1),
            seenInCycle = setOf(place(1), place(2)),
            random = ScriptedRandom()
        )
        assertThat(picks)
            .containsExactly(AdvertisementPick(3, place(3)), AdvertisementPick(1, place(1), startsCycle = true))
    }

    @Test
    fun `advertisements of one place count as one place`() {
        val candidates = mapOf(1L to a, 2L to a, 3L to b)
        val picks = selector.select(candidates, 3, null, random = ScriptedRandom())
        assertThat(ids(picks)).containsExactly(1, 3, null)
        val next = selector.select(candidates, 1, null, seenInCycle = setOf(a), random = ScriptedRandom())
        assertThat(ids(next)).containsExactly(3)
    }

    @Test
    fun `a pick carries the place it was chosen for`() {
        val picks = selector.select(mapOf(1L to a, 2L to b), 2, null, random = ScriptedRandom())
        assertThat(picks.map { it?.place }).containsExactly(a, b)
    }

    @Test
    fun `default random works without optional JDK random module`() {
        val classpath = listOf(
            AdvertisementRuntimeProbe::class.java,
            AdvertisementSelector::class.java,
            kotlin.Unit::class.java
        ).map { File(it.protectionDomain.codeSource.location.toURI()).path }
            .distinct().joinToString(File.pathSeparator)
        val process = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/java").path,
            "--limit-modules", "java.base",
            "-cp", classpath,
            AdvertisementRuntimeProbe::class.java.name
        ).redirectErrorStream(true).start()
        try {
            assertThat(process.waitFor(20, TimeUnit.SECONDS)).isTrue()
            val output = process.inputStream.bufferedReader().readText()
            assertThat(process.exitValue()).withFailMessage(output).isZero()
            assertThat(output).contains("Advertisement runtime probe passed")
        } finally {
            process.destroyForcibly()
        }
    }

    private class ScriptedRandom(vararg indices: Int) : Random(0) {
        private val values = indices.iterator()
        val bounds = mutableListOf<Int>()

        override fun nextInt(bound: Int): Int {
            bounds.add(bound)
            val value = if (values.hasNext()) values.nextInt() else 0
            check(value in 0 until bound)
            return value
        }
    }
}
