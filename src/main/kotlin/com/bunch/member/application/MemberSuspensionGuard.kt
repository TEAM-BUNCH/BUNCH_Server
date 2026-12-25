package com.bunch.member.application

import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.security.MemberSuspensionCheck
import com.bunch.member.domain.MemberSuspensionInfo
import com.bunch.member.domain.MemberSuspensionNotice
import com.bunch.member.domain.MemberSuspensionStatusRepository
import org.springframework.stereotype.Component
import java.time.Clock

/**
 * Tells whether a member is suspended: a suspended member may use only logout and withdrawal routes while other
 * service actions remain refused.
 */
@Component
class MemberSuspensionGuard(
    private val suspensions: MemberSuspensionStatusRepository,
    private val clock: Clock
) : MemberSuspensionCheck {
    /** The four-field suspension info the member is under now, or null. */
    fun activeInfo(memberId: Long): MemberSuspensionInfo? = suspensions.findActiveInfo(memberId, clock.instant())

    /** The legacy two-field suspension notice the member is under now, or null. */
    override fun active(memberId: Long): MemberSuspensionNotice? = activeInfo(memberId)?.toNotice()

    /** Refuses a suspended member; the answer carries the legacy reason and end detail. */
    fun requireNotSuspended(memberId: Long) {
        active(memberId)?.let { throw BusinessException(ErrorCode.MEMBER_SUSPENDED, it) }
    }
}
