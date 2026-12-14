package com.bunch.report.domain

data class ExpiredBunchSuspension(
    val id: Long,
    val bunchId: Long
)

data class ExpiredMemberSuspension(
    val id: Long,
    val memberId: Long
)
