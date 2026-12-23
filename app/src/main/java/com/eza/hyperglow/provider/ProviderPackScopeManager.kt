package com.eza.hyperglow.provider

import android.content.Context
import com.eza.hyperglow.AppLog
import io.github.libxposed.service.XposedService

data class ProviderScopeSnapshot(
    val installedScopes: Set<String>,
    val neededScopes: Set<String>,
) {
    val missingScopes: Set<String> get() = neededScopes - installedScopes
}

/**
 * Provider Pack 所需的 LSPosed 作用域管理：目标音乐 App 装在设备上且其 Provider 已启用时，
 * 若模块未勾选对应作用域，经 XposedService 请求补充；也在诊断/管理页提供缺失清单。
 */
internal object ProviderPackScopeManager {
    private const val TAG = "ProviderScopeManager"

    fun neededScopes(context: Context): Set<String> =
        ProviderPackStore.listInstalled(context)
            .asSequence()
            .filter { it.enabled && it.filePresent }
            .flatMap { pack ->
                val definition = OfficialProviderCatalog.definitionForId(pack.manifest.pluginId)
                if (definition?.systemMediaRuntime == true) {
                    emptySequence()
                } else {
                    pack.manifest.targetPackages.asSequence().filter { pkg ->
                        OfficialProviderCatalog.shouldLoadIntoProcess(pkg, pkg)
                    }
                }
            }
            .toSet()

    fun missingScopes(installedScopes: Set<String>, neededScopes: Set<String>): Set<String> =
        neededScopes - installedScopes

    fun snapshot(context: Context): ProviderScopeSnapshot {
        val installed = runCatching { ProviderServiceBridge.service?.scope?.toSet() }
            .getOrNull()
            .orEmpty()
        val needed = neededScopes(context)
        return ProviderScopeSnapshot(installed, needed)
    }

    fun requestMissingScopes(context: Context) {
        val service = ProviderServiceBridge.service ?: return
        val installed = runCatching { service.scope }.getOrNull()?.toSet().orEmpty()
        val missing = missingScopes(installed, neededScopes(context))
        if (missing.isEmpty()) return
        AppLog.i(TAG, "requesting missing provider scopes: $missing")
        runCatching {
            service.requestScope(
                missing.toList(),
                object : XposedService.OnScopeEventListener {
                    override fun onScopeRequestApproved(scope: List<String>) {
                        AppLog.i(TAG, "provider scopes approved: $scope")
                    }

                    override fun onScopeRequestFailed(message: String) {
                        AppLog.w(TAG, "provider scope request failed: $message")
                    }
                }
            )
        }.onFailure { AppLog.w(TAG, "requestScope failed", it) }
    }
}
