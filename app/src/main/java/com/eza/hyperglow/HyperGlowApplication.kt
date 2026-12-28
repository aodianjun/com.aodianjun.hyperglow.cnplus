package com.eza.hyperglow

import android.app.Application
import android.content.Intent
import com.eza.hyperglow.aod.AodLyricBridgeService
import com.eza.hyperglow.aod.AodProjectionEngine
import com.eza.hyperglow.bridge.SpotifyBridgeAccess
import com.eza.hyperglow.diagnostics.DiagnosticCaptureManager
import com.eza.hyperglow.diagnostics.DiagnosticDraftStore
import com.eza.hyperglow.producer.LyricProducers
import com.eza.hyperglow.provider.ProviderServiceBridge

class HyperGlowApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        android.util.Log.i("HmcFeatures", "app build hmc-switch-fix-3")
        DiagnosticCaptureManager.expireIfNeeded(this)
        DiagnosticDraftStore.load(this)
        // 总闸开关、写入等级与详细档的 SystemUI 侧镜像一并接线。
        syncDiagnosticLoggingRuntime(this)
        // 保留期限在进程启动即修剪:日志关闭时也清理上次会话遗留的镜像。
        DiagnosticTraceFile.setRetentionDays(DiagnosticLoggingPreferences.readRetentionDays(this))
        DiagnosticTraceFile.prune(filesDir)
        // 空镜像和从未打开的镜像无法区分;空闲进程在播放开始前一行都不会写。
        AppLog.i(
            "Diagnostics",
            "trace ready versionCode=${BuildConfig.VERSION_CODE} pid=${android.os.Process.myPid()}"
        )
        LyricProducers.start(this)
        // Provider Pack：连接 LSPosed 服务，绑定后把已安装包同步到 Remote Preferences/Files，
        // 并按需请求目标音乐 App 的模块作用域。
        ProviderServiceBridge.init(this)
        AodProjectionEngine.start(this)
        // Spotify 的包可见性授权会随它自身更新失效(forceQueryable 只对系统应用生效),
        // 进程启动时补一次,并挂包变更监听在 Spotify 更新后自动重授。
        SpotifyBridgeAccess.registerPackageReceiver(this)
        SpotifyBridgeAccess.grant(this, reason = "application_create")
        // 插件运行时随 App 启动恢复已安装插件并接入投影链(总开关默认关闭)。
        com.eza.hyperglow.plugin.PluginPipeline.start(this)
        // 开启"常驻通知"时把 AodLyricBridgeService 提升为前台服务,避免 MIUI GreezeManager
        // 在息屏时反复冻结进程导致 AOD/锁屏歌词不更新;关闭时常驻通知不走前台启动,
        // 否则系统会在 5 秒后因缺少前台通知而崩溃(服务由 SystemUI bindService 维持)。
        // 从后台调用 startForegroundService 会被 MIUI 拒绝并抛
        // ForegroundServiceStartNotAllowedException 导致崩溃。这里 best-effort 尝试,
        // 失败则等 MainActivity 在前台时再启动。
        val bridgeIntent = Intent(this, AodLyricBridgeService::class.java)
        val persistentNotification = com.eza.hyperglow.aod.AodRenderPreferences.read(this)
            .persistentNotification
        runCatching {
            if (persistentNotification) startForegroundService(bridgeIntent)
            else startService(bridgeIntent)
        }.onFailure { error ->
            AppLog.w("HyperGlowApplication", "bridge service start from background denied: ${error.message}")
        }
    }
}

