package com.zentacode.sonialink

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Notification "Pause/Resume" action: toggles the agent pause state. */
class PauseReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val prefs = context.getSharedPreferences("sonialink", Context.MODE_PRIVATE)
        val now = !prefs.getBoolean("paused", false)
        prefs.edit().putBoolean("paused", now).apply()
        BridgeAccessibilityService.instance?.updateConnectionNotification()
    }
}
