package com.bunch.member.domain

/** Whether a member suspension is time-limited or permanent (spec 1.6.1, 1.6.2). */
enum class MemberSuspensionType {
    TEMPORARY,
    PERMANENT
}
