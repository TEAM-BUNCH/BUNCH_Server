package com.bunch.member.application

/**
 * Member-owned data of a domain the member domain must not depend on. [MemberWithdrawalService] calls every one
 * inside the withdrawal's transaction (7.6.4).
 */
interface WithdrawalCleanup {
    fun removeAllOf(memberId: Long)
}
