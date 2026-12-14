package com.bunch.bunch.application

import com.bunch.bunch.domain.BunchSuspension
import com.bunch.bunch.domain.BunchSuspensionStatusRepository
import com.bunch.bunch.api.dto.BunchSuspensionNotice
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import org.springframework.stereotype.Component
import java.time.Clock

/** Tells whether a bunch is suspended, and refuses what a suspended bunch may not do (admin specification 9.3.12). */
@Component
class BunchSuspensionGuard(
    private val suspensions: BunchSuspensionStatusRepository,
    private val clock: Clock
) {
    /** The suspension the bunch is under now, or null. */
    fun active(bunchId: Long): BunchSuspension? = suspensions.findActive(bunchId, clock.instant())

    /** Refuses what a suspended bunch may not do; the answer carries the end. */
    fun requireNotSuspended(bunchId: Long) {
        active(bunchId)?.let { throw BusinessException(ErrorCode.BUNCH_SUSPENDED, BunchSuspensionNotice.from(it)) }
    }

    /** Refuses those who are not its members what a suspended bunch shows; they are not told until when. */
    fun requireProfileAvailable(bunchId: Long) {
        if (active(bunchId) != null) throw BusinessException(ErrorCode.BUNCH_PROFILE_SUSPENDED)
    }
}
