package com.bunch.member.application

import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.security.MemberSuspensionCheck
import com.bunch.member.domain.MemberSuspensionNotice
import com.bunch.member.domain.MemberSuspensionStatusRepository
import org.springframework.stereotype.Component
import java.time.Clock

/** Tells whether a member is suspended: a suspended member may use nothing but logging out (admin 9.3.19). */
@Component
class MemberSuspensionGuard(
    private val suspensions: MemberSuspensionStatusRepository,
    private val clock: Clock
) : MemberSuspensionCheck {
    /** The suspension the member is under now, or null. */
    override fun active(memberId: Long): MemberSuspensionNotice? = suspensions.findActive(memberId, clock.instant())

    /** Refuses a suspended member; the answer carries the reason and the end. */
    fun requireNotSuspended(memberId: Long) {
        active(memberId)?.let { throw BusinessException(ErrorCode.MEMBER_SUSPENDED, it) }
    }
}
