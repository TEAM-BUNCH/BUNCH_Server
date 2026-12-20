package com.bunch.member.domain

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.temporal.ChronoUnit

class MemberSuspensionInfoTest {
    private val startedAt = Instant.parse("2026-12-20T00:00:00Z")

    @Test
    fun `temporary suspension keeps four fields and projects to legacy notice`() {
        val endsAt = startedAt.plus(7, ChronoUnit.DAYS)
        val info = MemberSuspensionInfo(
            type = MemberSuspensionType.TEMPORARY,
            reason = "SPAM",
            startedAt = startedAt,
            endsAt = endsAt
        )

        assertThat(info.type).isEqualTo(MemberSuspensionType.TEMPORARY)
        assertThat(info.reason).isEqualTo("SPAM")
        assertThat(info.startedAt).isEqualTo(startedAt)
        assertThat(info.endsAt).isEqualTo(endsAt)
        assertThat(info.toNotice()).isEqualTo(MemberSuspensionNotice("SPAM", endsAt))
    }

    @Test
    fun `permanent suspension requires null end time and projects to legacy notice`() {
        val info = MemberSuspensionInfo(
            type = MemberSuspensionType.PERMANENT,
            reason = "HARASSMENT",
            startedAt = startedAt,
            endsAt = null
        )

        assertThat(info.type).isEqualTo(MemberSuspensionType.PERMANENT)
        assertThat(info.reason).isEqualTo("HARASSMENT")
        assertThat(info.startedAt).isEqualTo(startedAt)
        assertThat(info.endsAt).isNull()
        assertThat(info.toNotice()).isEqualTo(MemberSuspensionNotice("HARASSMENT", null))
    }

    @Test
    fun `invalid type and end time combinations are rejected`() {
        assertThatThrownBy {
            MemberSuspensionInfo(
                type = MemberSuspensionType.PERMANENT,
                reason = "SPAM",
                startedAt = startedAt,
                endsAt = startedAt.plus(7, ChronoUnit.DAYS)
            )
        }.isInstanceOf(IllegalArgumentException::class.java)

        assertThatThrownBy {
            MemberSuspensionInfo(
                type = MemberSuspensionType.TEMPORARY,
                reason = "SPAM",
                startedAt = startedAt,
                endsAt = null
            )
        }.isInstanceOf(IllegalArgumentException::class.java)

        assertThatThrownBy {
            MemberSuspensionInfo(
                type = MemberSuspensionType.TEMPORARY,
                reason = "SPAM",
                startedAt = startedAt,
                endsAt = startedAt.minusSeconds(1)
            )
        }.isInstanceOf(IllegalArgumentException::class.java)
    }
}
