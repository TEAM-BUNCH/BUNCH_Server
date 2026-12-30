package com.bunch.member.domain

import java.time.Instant

/** Internal four-field representation of an active member suspension. Never includes the admin memo. */
data class MemberSuspensionInfo(
    val type: MemberSuspensionType,
    val reason: String?,
    val startedAt: Instant,
    val endsAt: Instant?
) {
    init {
        when (type) {
            MemberSuspensionType.PERMANENT -> require(endsAt == null) {
                "A permanent suspension must not have an end time."
            }
            MemberSuspensionType.TEMPORARY -> require(endsAt != null && !endsAt.isBefore(startedAt)) {
                "A temporary suspension must have an end time on or after its start time."
            }
        }
    }

    /** Projects to the legacy two-field public notice kept for existing 403 USER_008 compatibility. */
    fun toNotice(): MemberSuspensionNotice = MemberSuspensionNotice(
        reason = reason,
        endsAt = endsAt
    )
}
