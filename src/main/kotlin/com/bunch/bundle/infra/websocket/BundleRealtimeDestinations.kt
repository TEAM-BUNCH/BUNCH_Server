package com.bunch.bundle.infra.websocket

object BundleRealtimeDestinations {
    const val TOPIC_PREFIX = "/topic"
    const val USER_PREFIX = "/user"
    const val NOTIFICATIONS = "/queue/notifications"
    const val NOTIFICATION_QUEUE = "$USER_PREFIX$NOTIFICATIONS"
    const val ACTIVITY_QUEUE = "/user/queue/bundle-activity"

    private val bunchPattern = Regex("^/topic/bunches/([1-9][0-9]*)$")
    private val topicPattern = Regex("^/topic/bunches/([1-9][0-9]*)/bundles/([1-9][0-9]*)$")
    private val commandPattern = Regex(
        "^/app/bunches/([1-9][0-9]*)/bundles/([1-9][0-9]*)/" +
            "(activity|presence)$"
    )

    fun bunchTopic(bunchId: Long) = "$TOPIC_PREFIX/bunches/$bunchId"

    fun parseBunchTopic(destination: String): Long? =
        bunchPattern.matchEntire(destination)?.groupValues?.get(1)?.toLongOrNull()

    fun topic(bunchId: Long, bundleId: Long): String =
        "$TOPIC_PREFIX/bunches/$bunchId/bundles/$bundleId"

    fun parseTopic(destination: String?): BundleRealtimeTopicDestination? {
        if (destination == null) return null
        topicPattern.matchEntire(destination)?.let { match ->
            return BundleRealtimeTopicDestination(
                bunchId = match.groupValues[1].toLong(),
                bundleId = match.groupValues[2].toLong()
            )
        }
        return null
    }

    fun parseCommand(destination: String?): BundleRealtimeCommandDestination? {
        if (destination == null) return null
        val match = commandPattern.matchEntire(destination) ?: return null
        val command = when (match.groupValues[3]) {
            "activity" -> BundleRealtimeCommand.ACTIVITY
            "presence" -> BundleRealtimeCommand.PRESENCE
            else -> return null
        }
        return BundleRealtimeCommandDestination(
            bunchId = match.groupValues[1].toLong(),
            bundleId = match.groupValues[2].toLong(),
            command = command
        )
    }

    fun isPrivateSubscription(destination: String?): Boolean =
        destination == ACTIVITY_QUEUE || destination == NOTIFICATION_QUEUE

    fun isPrivateDelivery(destination: String?, rawDestination: String): Boolean {
        if (destination == null) return false
        if (destination == rawDestination) return true
        val brokerDestination = rawDestination.removePrefix(USER_PREFIX)
        return destination.startsWith("$brokerDestination-user")
    }
}
