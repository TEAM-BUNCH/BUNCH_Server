package com.bunch.feed

import com.bunch.feed.application.AdvertisementSelector
import com.bunch.feed.domain.AdvertisementPick
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File
import java.util.Random
import java.util.concurrent.TimeUnit

class AdvertisementSelectorTest {
    private val selector = AdvertisementSelector()

    private fun ids(picks: List<AdvertisementPick?>) = picks.map { it?.id }

    @Test
    fun `no candidate means no place and the only one is used even when it was shown just before`() {
        val random = ScriptedRandom()
        assertThat(ids(selector.select(emptyList(), 3, null, random = random))).containsExactly(null, null, null)
        assertThat(ids(selector.select(listOf(7), 3, 7, random = random))).containsExactly(7, null, null)
        assertThat(random.bounds).containsExactly(1)
    }

    @Test
    fun `each remaining eligible index maps to exactly one candidate`() {
        (0..2).forEach { index ->
            val random = ScriptedRandom(index)
            assertThat(ids(selector.select(listOf(10, 20, 30, 40), 1, 20, random = random)))
                .containsExactly(listOf(10L, 30L, 40L)[index])
            assertThat(random.bounds).containsExactly(3)
        }
    }

    @Test
    fun `no place is put in one feed twice and later slots stay empty`() {
        assertThat(ids(selector.select(listOf(1, 2, 3), 5, null, random = ScriptedRandom())))
            .containsExactly(1, 2, 3, null, null)
        assertThat(ids(selector.select(listOf(1, 2, 3), 3, null, setOf(1L, 2L), random = ScriptedRandom())))
            .containsExactly(3, null, null)
    }

    @Test
    fun `places not yet shown come first and a new round starts after all were shown`() {
        val unseen = selector.select(listOf(1, 2, 3), 1, 1, seenInCycle = setOf(1L, 2L), random = ScriptedRandom())
        assertThat(unseen).containsExactly(AdvertisementPick(3))
        val restarted = selector.select(
            listOf(1, 2, 3),
            2,
            1,
            seenInCycle = setOf(1L, 2L, 3L),
            random = ScriptedRandom()
        )
        assertThat(restarted).containsExactly(AdvertisementPick(2, startsCycle = true), AdvertisementPick(1))
    }

    @Test
    fun `a round continues within one response when its last place is used up`() {
        val picks = selector.select(listOf(1, 2, 3), 2, 1, seenInCycle = setOf(1L, 2L), random = ScriptedRandom())
        assertThat(picks).containsExactly(AdvertisementPick(3), AdvertisementPick(1, startsCycle = true))
    }

    @Test
    fun `advertisements of one place count as one place`() {
        val placeOf = { id: Long -> if (id == 2L) "a" else if (id == 1L) "a" else "b" }
        val picks = selector.select(listOf(1, 2, 3), 3, null, random = ScriptedRandom(), placeOf = placeOf)
        assertThat(ids(picks)).containsExactly(1, 3, null)
        val next = selector.select(
            listOf(1, 2, 3),
            1,
            null,
            seenInCycle = setOf(2L),
            random = ScriptedRandom(),
            placeOf = placeOf
        )
        assertThat(ids(next)).containsExactly(3)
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
