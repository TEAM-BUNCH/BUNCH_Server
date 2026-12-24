package com.bunch.notification.application

data class NotificationCreatedEvent(val bunchId: Long, val recipientMemberId: Long)
