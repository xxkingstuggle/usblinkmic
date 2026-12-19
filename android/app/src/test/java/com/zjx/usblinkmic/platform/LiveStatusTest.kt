package com.zjx.usblinkmic.platform

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.os.Looper
import com.zjx.usblinkmic.contracts.ModuleStatus
import com.zjx.usblinkmic.contracts.TaskPhase
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveStatusTest {
    private val app = RuntimeEnvironment.getApplication()
    private val manager = app.getSystemService(NotificationManager::class.java)

    @Test fun activeSessionsKeepIndependentNativeNotificationsAndFocusData() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        LiveStatus.entries.forEach { status ->
            val stop = when (status) {
                LiveStatus.AUDIO -> Intent(app, MicrophoneService::class.java)
                LiveStatus.VPN -> Intent(app, LinkVpnService::class.java)
                LiveStatus.NCM -> null
            }
            Notifications.show(app, status, stop)
        }
        assertEquals(3, manager.activeNotifications.size)
        for (status in LiveStatus.entries) {
            val notice = manager.activeNotifications.single { it.id == status.id }.notification
            assertTrue(notice.flags and Notification.FLAG_ONGOING_EVENT != 0)
            assertEquals(status.detail, notice.extras.getString(Notification.EXTRA_TEXT))
            assertEquals(if (status == LiveStatus.NCM) 1 else 2, notice.actions.size)
            val params = JSONObject(notice.extras.getString("miui.focus.param")!!).getJSONObject("param_v2")
            assertTrue(params.getBoolean("updatable"))
            assertFalse(params.getBoolean("filterWhenNoPermission"))
            val island = params.getJSONObject("param_island")
            assertEquals(params.getInt("timeout") * 60, island.getInt("islandTimeout"))
            val left = island.getJSONObject("bigIslandArea").getJSONObject("imageTextInfoLeft")
            assertEquals(status.label, left.getJSONObject("textInfo").getString("title"))
            val key = island.getJSONObject("smallIslandArea").getJSONObject("picInfo").getString("pic")
            assertTrue(notice.extras.getBundle("miui.focus.pics")!!.containsKey(key))
        }
    }

    @Test fun sharingStopsOnDisconnectAndCanRestartAndStopNormally() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val notice = PhoneSharingNotice(app)
        notice.setRunning(true)
        notice.setRunning(true)
        assertEquals(1, manager.activeNotifications.size)
        app.sendBroadcast(Intent("android.hardware.usb.action.USB_STATE").putExtra("connected", false))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(manager.activeNotifications.isEmpty())
        notice.setRunning(true)
        assertEquals(1, manager.activeNotifications.size)
        notice.setRunning(false)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun deniedPermissionDoesNotPostSharingNotification() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        Notifications.show(app, LiveStatus.NCM)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun phoneSharingOnlyAppearsAfterConnectionAndClearsOnMacStop() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        Runtime.attach(app)
        val request = Request("test", "", "ncm", Runtime.state.value.settings, accepted = true)
        val main = shadowOf(Looper.getMainLooper())
        Runtime.update { it.copy(phoneInternet = ModuleStatus(TaskPhase.CONNECTING, "连接中")) }
        main.idle()
        assertTrue(manager.activeNotifications.isEmpty())
        Runtime.update { it.copy(phoneInternet = ModuleStatus(TaskPhase.RUNNING, "已连接")) }
        main.idle()
        assertEquals(LiveStatus.NCM.id, manager.activeNotifications.single().id)
        Runtime.stop(app, request, source = "macControl")
        main.idle()
        assertTrue(manager.activeNotifications.isEmpty())
    }
}
