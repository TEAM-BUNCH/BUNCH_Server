package com.bunch.notification.application

data class NotificationChangedEvent(val bunchId: Long, val recipientMemberId: Long)
