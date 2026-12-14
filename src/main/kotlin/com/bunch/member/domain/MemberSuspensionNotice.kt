package com.bunch.member.domain

import java.time.Instant

/** What a suspended member is told (admin specification 9.3.19 logic 4). The memo of the administrator is not. */
data class MemberSuspensionNotice(
    // The reason recorded when the member was suspended.
    val reason: String?,
    // The end of the suspension; null for one for good.
    val endsAt: Instant?
)
