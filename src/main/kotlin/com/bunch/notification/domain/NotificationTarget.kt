package com.bunch.notification.domain

data class NotificationTarget(
    val kind: NotificationTargetKind,
    val bunchId: Long,
    val bundleId: Long? = null,
    val noticeId: Long? = null,
    val targetBunchId: Long? = null,
    val sourceBunchId: Long? = null,
    val commentId: Long? = null,
    val parentCommentId: Long? = null
)
