package com.bunch.push.domain

enum class PushProvider {
    APNS,
    FCM_ANDROID,
    FCM_IOS;

    companion object {
        val FCM = listOf(FCM_ANDROID, FCM_IOS)
    }
}
