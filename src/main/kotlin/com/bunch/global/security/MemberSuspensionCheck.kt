package com.bunch.global.security

/**
 * Tells whether a member is currently suspended. The member feature answers it, so the security code does not depend
 * on that feature.
 */
fun interface MemberSuspensionCheck {
    fun active(memberId: Long): Any?
}
