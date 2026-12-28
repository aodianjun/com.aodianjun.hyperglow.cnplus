package com.eza.hyperglow.aod

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.eza.hyperglow.AppLog
import com.eza.hyperglow.R

/** 未能解析出 SystemUI 的 uid。绝不会匹配任何真实调用者。 */
internal const val UNRESOLVED_SYSTEM_UI_UID = -1

/**
 * SystemUI 并不总是 uid 1000。HyperOS 3 的 Xiaomi 17 系列把 com.android.systemui
 * 跑在普通应用 uid 下,硬编码 system-uid 检查会拒绝一切正常工作的 Hook 调用:模块明明
 * 绑定、注册并上报了 capability,而 app 什么都没存,显示 no_systemui_report。改用包名
 * 解析出的 uid 匹配,在 SystemUI 共享 android.uid.system 的设备上仍得到 1000,语义一致;
 * 在新设备上则正确放行。
 */
internal fun isSystemUiBridgeCaller(callingUid: Int, systemUiUid: Int): Boolean =
    systemUiUid != UNRESOLVED_SYSTEM_UI_UID && callingUid == systemUiUid

class AodLyricBridgeService : Service() {
    private val binder = object : IAodLyricBridge.Stub() {
        override fun registerCallback(callback: IAodLyricCallback?) {
            if (callback != null && isSystemUiCaller()) {
                AodStateBridge.register(callback)
                AppLog.bootstrap(TAG, "systemui_callback_accepted")
            }
        }

        override fun unregisterCallback(callback: IAodLyricCallback?) {
            if (callback != null && isSystemUiCaller()) AodStateBridge.unregister(callback)
        }

        override fun registerSpectrumCallback(callback: IAodSpectrumCallback?) {
            if (callback != null && isSystemUiCaller()) {
                AodStateBridge.registerSpectrum(callback)
                AppLog.bootstrap(TAG, "systemui_spectrum_callback_accepted")
            }
        }

        override fun unregisterSpectrumCallback(callback: IAodSpectrumCallback?) {
            if (callback != null && isSystemUiCaller()) {
                AodStateBridge.unregisterSpectrum(callback)
            }
        }

        override fun reportCapabilities(report: Bundle?) {
            if (report != null && isSystemUiCaller()) {
                XiaomiCapabilityStore.save(this@AodLyricBridgeService, report)
                AppLog.bootstrap(TAG, "systemui_capability_report_accepted")
            }
        }
    }

    private var startCommandReceived = false
    private var foregroundActive = false

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startCommandReceived = true
        val persistent = AodRenderPreferences.read(this).persistentNotification
        if (persistent) {
            // 提升为前台服务,避免 MIUI GreezeManager 在息屏时反复冻结 HyperGlow 进程,
            // 导致 AOD/锁屏歌词无法更新。bindService 不会触发 onStartCommand,所以
            // 调用方在开启常驻通知时用 startForegroundService 激活前台状态。
            val foreground = runCatching {
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            }.isSuccess
            foregroundActive = foreground
            if (!foreground) {
                // 极少数情况下(系统后台拉起后转前台被拒)至少把常驻通知直挂出来。
                postBridgeNotificationDirect()
            } else {
                // 已在前台/从关闭切回开启时显式再挂一次确保通知可见。
                runCatching {
                    getSystemService(NotificationManager::class.java)
                        ?.notify(NOTIFICATION_ID, buildNotification())
                }
            }
        } else {
            // "常驻通知"关闭:退出前台并移除通知。Android 14+ 不允许应用用
            // NotificationManager.cancel 取消前台服务通知,必须 stopForeground(REMOVE)
            // 才能真正隐藏;服务保留为普通启动/绑定服务,状态栏不再有常驻通知,
            // 相应的后台保活能力也随之减弱。
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            runCatching { getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) }
            foregroundActive = false
        }
        AppLog.bootstrap(
            TAG,
            "foreground_service_started foreground=$foregroundActive persistent=$persistent"
        )
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder {
        ensureBridgeNotification()
        return binder
    }

    /**
     * 进程被系统在后台拉起(安装更新/SystemUI 重启后重新 bindService)时,
     * Application.onCreate 里的 startForegroundService 会被 Android 12+ 后台前台服务限制
     * 拒绝(BFGS denied, startForegroundCount=0):服务只有绑定、onStartCommand 不来,
     * 常驻通知就丢了(用户反馈「常驻通知呢」)。绑定建立时补一次:
     * 先尝试正常升前台;仍被拒则用通知管理器把同一 ID/内容的常驻通知直接挂上。
     */
    private fun ensureBridgeNotification() {
        if (startCommandReceived) return
        if (!AodRenderPreferences.read(this).persistentNotification) return
        val promoted = runCatching {
            startForegroundService(Intent(this, AodLyricBridgeService::class.java))
        }.isSuccess
        if (promoted) return
        postBridgeNotificationDirect()
    }

    private fun postBridgeNotificationDirect() {
        runCatching {
            ensureNotificationChannel()
            getSystemService(NotificationManager::class.java)
                ?.notify(NOTIFICATION_ID, buildNotification())
            AppLog.bootstrap(TAG, "bridge_notification_posted_direct")
        }.onFailure { error ->
            AppLog.w(TAG, "bridge notification fallback failed", error)
        }
    }

    private fun isSystemUiCaller(): Boolean {
        val uid = Binder.getCallingUid()
        val systemUiUid = resolveSystemUiUid()
        val allowed = isSystemUiBridgeCaller(uid, systemUiUid)
        if (!allowed) {
            // 打印两个 uid,单独一个 "rejected" 无法区分伪造调用者与本门禁与平台不匹配。
            AppLog.bootstrap(TAG, "systemui_caller_rejected uid=$uid systemui_uid=$systemUiUid")
            AppLog.w(TAG, "Rejected caller uid=$uid systemui_uid=$systemUiUid")
        }
        return allowed
    }

    private fun resolveSystemUiUid(): Int = try {
        packageManager.getPackageUid(SYSTEM_UI_PACKAGE, 0)
    } catch (error: PackageManager.NameNotFoundException) {
        AppLog.w(TAG, "SystemUI package not installed", error)
        UNRESOLVED_SYSTEM_UI_UID
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_lyric_bridge),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_lyric_bridge_text)
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        // 用显式组件启动 MainActivity:桌面图标被隐藏时(LAUNCHER alias 被禁用),
        // getLaunchIntentForPackage 会返回 null,导致点击通知无法打开应用。
        // MainActivity 始终启用,因此显式 Intent 在隐藏图标后依然有效。
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, com.eza.hyperglow.ui.MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_lyric_notification)
            .setContentTitle(getString(R.string.notification_lyric_bridge_title))
            .setContentText(getString(R.string.notification_lyric_bridge_text))
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setShowWhen(false)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(pendingIntent)
            .build()
    }

    companion object {
        private const val TAG = "AodLyricBridgeService"
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        private const val CHANNEL_ID = "lyric_bridge"
        private const val NOTIFICATION_ID = 1
    }
}
