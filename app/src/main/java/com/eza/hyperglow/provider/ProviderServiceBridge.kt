package com.eza.hyperglow.provider

import android.content.Context
import com.eza.hyperglow.AppLog
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.CopyOnWriteArrayList

/**
 * App 进程到 LSPosed XposedService 的连接：Provider Pack 的存在性/开关/文件需要经 Remote
 * Preferences 与 Remote Files 共享给目标音乐 App 进程里的模块运行时。
 */
internal object ProviderServiceBridge {
    private const val TAG = "ProviderService"

    @Volatile
    var service: XposedService? = null
        private set

    private var appContext: Context? = null
    private var registered = false
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun init(context: Context) {
        appContext = context.applicationContext ?: context
        if (registered) return
        registered = true
        runCatching {
            XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
                override fun onServiceBind(service: XposedService) {
                    this@ProviderServiceBridge.service = service
                    AppLog.i(TAG, "xposed_service_bound scope=${runCatching { service.scope }.getOrNull()}")
                    val app = appContext
                    if (app != null) {
                        runCatching { ProviderPackStore.syncToRemote(app) }
                            .onFailure { AppLog.w(TAG, "provider_remote_sync_failed", it) }
                        runCatching { ProviderPackScopeManager.requestMissingScopes(app) }
                            .onFailure { AppLog.w(TAG, "provider_scope_request_failed", it) }
                    }
                    notifyListeners()
                }

                override fun onServiceDied(service: XposedService) {
                    if (this@ProviderServiceBridge.service === service) {
                        this@ProviderServiceBridge.service = null
                    }
                    AppLog.w(TAG, "xposed_service_died")
                    notifyListeners()
                }
            })
        }.onFailure { AppLog.w(TAG, "register_listener_failed", it) }
    }

    fun addListener(listener: () -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    fun isBound(): Boolean = service != null

    private fun notifyListeners() {
        listeners.toList().forEach { listener ->
            runCatching { listener() }.onFailure { AppLog.w(TAG, "listener_failed", it) }
        }
    }
}
