package com.zjx.usblinkmic.platform

import android.app.Application
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat

internal class PhoneSharingNotice(private val context: Application) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private var running = false
    private val disconnect = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!intent.getBooleanExtra("connected", true)) setRunning(false)
        }
    }

    init {
        manager.cancel(LiveStatus.NCM.id)
    }

    fun setRunning(active: Boolean) {
        if (running == active) return
        running = active
        if (active) {
            ContextCompat.registerReceiver(context, disconnect,
                IntentFilter("android.hardware.usb.action.USB_STATE"), ContextCompat.RECEIVER_NOT_EXPORTED)
            Notifications.show(context, LiveStatus.NCM)
        } else {
            manager.cancel(LiveStatus.NCM.id)
            context.unregisterReceiver(disconnect)
        }
    }
}
