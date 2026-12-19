package com.zjx.usblinkmic.platform

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Bundle
import android.util.Log
import com.zjx.usblinkmic.R
import org.json.JSONObject

enum class LiveStatus(val id: Int, val label: String, val detail: String) {
    AUDIO(10, "拾音中", "手机正在向 Mac 传输音频"),
    VPN(11, "Mac 供网", "Mac 正通过 USB 给手机供网"),
    NCM(12, "手机供网", "手机正通过 USB 给 Mac 供网"),
}

object Notifications {
    private const val CHANNEL_ID = "linkmic"
    private const val ACCENT_BLUE = 0xFF0071E3.toInt()
    private const val PIC = "miui.focus.pic_linkmic"
    private const val DURATION_MINUTES = 7 * 24 * 60

    private fun focus(status: LiveStatus): String {
        val picture = JSONObject().put("type", 1).put("pic", PIC)
        val left = JSONObject().put("type", 1).put("picInfo", picture)
            .put("textInfo", JSONObject().put("title", status.label))
        val island = JSONObject().put("islandProperty", 1)
            .put("islandTimeout", DURATION_MINUTES * 60)
            .put("bigIslandArea", JSONObject().put("imageTextInfoLeft", left))
            .put("smallIslandArea", JSONObject().put("picInfo", picture))
        val params = JSONObject().put("protocol", 1).put("business", "linkmic_${status.name.lowercase()}")
            .put("updatable", true).put("reopen", "reopen").put("timeout", DURATION_MINUTES)
            .put("filterWhenNoPermission", false).put("islandFirstFloat", false).put("enableFloat", false)
            .put("ticker", status.label).put("aodTitle", status.label)
            .put("baseInfo", JSONObject().put("type", 2).put("title", status.label).put("content", status.detail))
            .put("param_island", island)
        return JSONObject().put("param_v2", params).toString()
    }

    fun show(context: Context, status: LiveStatus, stop: Intent? = null) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED && android.os.Build.VERSION.SDK_INT >= 33) return
        val notification = create(context, "USB LinkMic · ${status.label}", stop, status.detail,
            stopLabel = if (status == LiveStatus.AUDIO) "停止采音" else "停止供网")
        try {
            notification.extras.putString("miui.focus.param", focus(status))
            notification.extras.putBundle("miui.focus.pics", Bundle().apply {
                putParcelable(PIC, Icon.createWithResource(context, R.drawable.ic_launcher_full))
            })
            manager.notify(status.id, notification)
        } catch (error: RuntimeException) {
            Log.w("USBLinkMic", "焦点通知发送失败，改用普通通知", error)
            notification.extras.remove("miui.focus.param")
            notification.extras.remove("miui.focus.pics")
            try {
                manager.notify(status.id, notification)
            } catch (fallback: RuntimeException) {
                Log.w("USBLinkMic", "普通通知发送失败", fallback)
            }
        }
    }

    fun create(
        context: Context,
        title: String,
        stop: Intent?,
        subtitle: String,
        subText: String? = null,
        stopLabel: String = "停止",
    ): Notification {
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "USB LinkMic 实时传输服务",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "显示手机麦克风采音与 USB 供网前台常驻状态"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)

        val pendingStop = stop?.let { PendingIntent.getService(
            context,
            title.hashCode(),
            stop,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        ) }
        val openActivity = PendingIntent.getActivity(
            context,
            0,
            Intent(context, com.zjx.usblinkmic.MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setColor(ACCENT_BLUE)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setContentIntent(openActivity)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (pendingStop != null) builder.addAction(Notification.Action.Builder(null, stopLabel, pendingStop).build())
        builder.addAction(Notification.Action.Builder(null, "打开应用", openActivity).build())
        if (subText != null) builder.setSubText(subText)
        return builder.build()
    }
}
