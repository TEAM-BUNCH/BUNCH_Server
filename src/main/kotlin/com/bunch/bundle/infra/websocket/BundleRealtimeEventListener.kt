package com.bunch.bundle.infra.websocket

import com.bunch.bunch.api.dto.BunchHomeChangedEvent
import com.bunch.bunch.api.dto.MemberJoinedEvent
import com.bunch.bunch.api.dto.MemberLeftEvent
import com.bunch.notification.application.NotificationChangedEvent
import com.bunch.notification.application.NotificationCreatedEvent
import com.bunch.photo.application.PhotoChangedEvent
import com.bunch.photo.application.UndatedPhotoChangedEvent
import com.bunch.bundle.domain.BundleEventType
import com.bunch.bundle.api.dto.BundleChangedEvent
import com.bunch.bundle.api.dto.BundleActivityEvent
import org.slf4j.LoggerFactory
import org.springframework.context.event.EventListener
import org.springframework.messaging.simp.SimpMessagingTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager

@Component
class BundleRealtimeEventListener(
    private val registry: BundleRealtimeSessionRegistry,
    private val messaging: SimpMessagingTemplate
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun changed(event: BundleChangedEvent) {
        send(event.bunchId, event.bundleId, event.type.name) {
            messaging.convertAndSend(BundleRealtimeDestinations.topic(event.bunchId, event.bundleId), event.toMessage())
        }
        if (event.type == BundleEventType.PUBLISHED) signal(event.bunchId, "BUNDLE_PUBLISHED")
    }

    @EventListener
    fun bundleListChanged(event: BundleChangedEvent) {
        when (event.type) {
            BundleEventType.CREATED,
            BundleEventType.TITLE,
            BundleEventType.VISIBILITY,
            BundleEventType.DATE,
            BundleEventType.LOCATION,
            BundleEventType.COMMENT,
            BundleEventType.PARTICIPANTS,
            BundleEventType.PHOTOS,
            BundleEventType.EDITED,
            BundleEventType.DELETED -> scheduleSignal(event.bunchId, "BUNCH_HOME_CHANGED")
            else -> Unit
        }
    }

    @EventListener
    fun homeChanged(event: BunchHomeChangedEvent) = scheduleSignal(event.bunchId, "BUNCH_HOME_CHANGED")

    @TransactionalEventListener
    fun joined(event: MemberJoinedEvent) = signal(event.bunchId, "MEMBER_JOINED")

    @TransactionalEventListener
    fun left(event: MemberLeftEvent) {
        registry.revokeBunch(event.memberId, event.bunchId)
        signal(event.bunchId, "MEMBER_LEFT")
    }

    @EventListener
    fun photoChanged(event: PhotoChangedEvent) = scheduleSignal(event.bunchId, "PHOTO_CHANGED")

    @EventListener
    fun undatedPhotoChanged(event: UndatedPhotoChangedEvent) = scheduleSignal(event.bunchId, "PHOTO_CHANGED")

    // Collapse repeated refreshes, keeping independent home and photo signals in the same transaction.
    private fun scheduleSignal(bunchId: Long, type: String) {
        if (!TransactionSynchronizationManager.isSynchronizationActive() ||
            !TransactionSynchronizationManager.isActualTransactionActive()
        ) return
        val pending = TransactionSynchronizationManager.getSynchronizations()
        if (pending.none { it is PendingSignal && it.bunchId == bunchId && it.type == type }) {
            TransactionSynchronizationManager.registerSynchronization(PendingSignal(bunchId, type))
        }
    }

    private inner class PendingSignal(val bunchId: Long, val type: String) : TransactionSynchronization {
        override fun afterCommit() = signal(bunchId, type)
    }

    @TransactionalEventListener
    fun notificationCreated(event: NotificationCreatedEvent) {
        signal(event.bunchId, "NOTIFICATION_CREATED", event.recipientMemberId)
    }

    @TransactionalEventListener
    fun notificationChanged(event: NotificationChangedEvent) {
        signal(event.bunchId, "NOTIFICATION_CHANGED", event.recipientMemberId)
    }

    private fun signal(bunchId: Long, type: String, recipient: Long? = null) {
        send(bunchId, null, type) {
            val payload = mapOf("type" to type, "bunchId" to bunchId)
            if (recipient == null) {
                messaging.convertAndSend(BundleRealtimeDestinations.bunchTopic(bunchId), payload)
            } else {
                messaging.convertAndSendToUser(
                    recipient.toString(),
                    BundleRealtimeDestinations.NOTIFICATIONS,
                    payload
                )
            }
        }
    }

    @EventListener
    fun activity(event: BundleActivityEvent) {
        send(event.bunchId, event.bundleId, BundleEventType.ACTIVITY.name) {
            messaging.convertAndSend(BundleRealtimeDestinations.topic(event.bunchId, event.bundleId), event.toMessage())
        }
    }

    private fun send(bunchId: Long, bundleId: Long?, type: String, block: () -> Unit) {
        try {
            block()
        } catch (ex: RuntimeException) {
            // The transaction has already committed. Keep broker outages from turning a
            // successful REST write into a failed request, and never log credentials/payloads.
            logger.warn(
                "Bundle realtime delivery failed bunchId={} bundleId={} eventType={} cause={}",
                bunchId,
                bundleId,
                type,
                ex.javaClass.simpleName
            )
        }
    }
}
