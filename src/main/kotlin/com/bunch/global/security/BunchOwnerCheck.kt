package com.bunch.global.security

fun interface BunchOwnerCheck {
    fun isActiveOwner(memberId: Long, bunchId: Long): Boolean
}
