package com.bunch.bunch.api.dto

import com.bunch.bunch.domain.BunchSuspension
import java.time.Instant

/** What the app tells the members of a suspended bunch (admin specification 9.3.12 logic 3). */
data class BunchSuspensionNotice(
    // The end of the suspension; null for one for good.
    val endsAt: Instant?,
    val permanent: Boolean
) {
    companion object {
        fun from(suspension: BunchSuspension) = BunchSuspensionNotice(suspension.endsAt, suspension.endsAt == null)
    }
}
