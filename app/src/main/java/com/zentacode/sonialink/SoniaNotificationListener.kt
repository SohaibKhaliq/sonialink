package com.zentacode.sonialink

import android.service.notification.NotificationListenerService
import android.util.Log

/**
 * Gives the bridge the phone's live notifications: list, dismiss, fire actions
 * and reply inline. Enabled by Sohaib in Settings -> Notification access.
 */
class SoniaNotificationListener : NotificationListenerService() {
    companion object { @Volatile var instance: SoniaNotificationListener? = null }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        Log.i(BridgeAccessibilityService.TAG, "notification listener connected")
    }

    override fun onListenerDisconnected() {
        instance = null
        super.onListenerDisconnected()
    }
}
