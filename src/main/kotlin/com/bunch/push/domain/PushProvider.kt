package com.bunch.push.domain

enum class PushProvider {
    APNS,
    FCM_TOKEN,
    FCM_FID;

    companion object {
        val FCM = listOf(FCM_TOKEN, FCM_FID)
    }
}
