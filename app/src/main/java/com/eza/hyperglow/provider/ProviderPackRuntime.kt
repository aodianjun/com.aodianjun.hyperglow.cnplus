package com.eza.hyperglow.provider

import android.app.Application
import android.os.ParcelFileDescriptor
import com.eza.hyperglow.BuildConfig
import com.eza.hyperglow.root.HookLogger
import com.eza.hyperglow.root.utils.TargetCrashRecorder
import dalvik.system.InMemoryDexClassLoader
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Executable
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 模块侧 Provider Pack 运行时：在已授权作用域的目标音乐 App 进程里，由 `onPackageLoaded`
 * 读取 App 下发的已签名 Provider Pack，验签后用 [InMemoryDexClassLoader] 载入并调用入口类的
 * [ProviderPackPlugin.install]。Pack 代码不接触 libxposed 类型，所有 Hook 经 [ProviderPackHost] 代理。
 */
internal object ProviderPackRuntime {
    private const val TAG = "HyperGlowProvider"

    private val loadedPackages = ConcurrentHashMap.newKeySet<String>()
    private val allHooks = CopyOnWriteArrayList<XposedInterface.HookHandle>()
    private val hleFilterHooks = CopyOnWriteArrayList<XposedInterface.HookHandle>()
    private val hleControlFilterInstalled = AtomicBoolean(false)

    /** HookEntry 用：当前包名是否属于 Provider 目录（避免为无关包读偏好）。 */
    fun isProviderTarget(packageName: String): Boolean =
        OfficialProviderCatalog.definitionForPackage(packageName) != null

    fun installIfAvailable(
        module: XposedModule,
        targetClassLoader: ClassLoader,
        packageName: String,
        processName: String,
    ): Boolean {
        if (!OfficialProviderCatalog.shouldLoadIntoProcess(packageName, processName)) return false
        if (packageName in loadedPackages) return true
        val definition = OfficialProviderCatalog.definitionForPackage(packageName) ?: return false
        val pluginId = definition.id
        val prefs = runCatching { module.getRemotePreferences(ProviderPackPolicy.PREF_GROUP) }.getOrNull()
        if (prefs == null) {
            HookLogger.bootstrap(TAG, "remote_prefs_unavailable package=$packageName")
            return false
        }
        if (!prefs.getBoolean(OfficialProviderCatalog.enabledKey(pluginId), false)) return false
        val expectedVersion = prefs.getInt(OfficialProviderCatalog.installedVersionKey(pluginId), 0)
        if (expectedVersion <= 0) return false
        val remoteName = prefs.getString(OfficialProviderCatalog.activeFileKey(packageName), null)
            ?.takeIf { it.isNotBlank() } ?: return false

        return try {
            val packBytes = ParcelFileDescriptor.AutoCloseInputStream(module.openRemoteFile(remoteName))
                .use { it.readBytes() }
            val verified = ProviderPackVerifier.verify(
                packBytes = packBytes,
                expectedTargetPackage = packageName,
                coreVersionCode = BuildConfig.VERSION_CODE,
            )
            val manifest = verified.manifest
            require(manifest.pluginId == pluginId) {
                "Provider Pack ID 与目录不一致: expected=$pluginId actual=${manifest.pluginId}"
            }
            require(manifest.versionCode == expectedVersion) {
                "Provider Pack 版本与已安装记录不一致: expected=$expectedVersion actual=${manifest.versionCode}"
            }
            if (verified.flavor == ProviderPackFlavor.HLE) {
                installHleControlFrameFilter(module)
            }

            val parent = ProviderPackRuntime::class.java.classLoader ?: targetClassLoader
            val loader = InMemoryDexClassLoader(
                verified.dexFiles.map { ByteBuffer.wrap(it) }.toTypedArray(),
                parent,
            )
            val entryClass = loader.loadClass(manifest.entryClass)
            val plugin = runCatching { entryClass.getField("INSTANCE").get(null) }
                .getOrElse { entryClass.getDeclaredConstructor().newInstance() }
            when (plugin) {
                is com.juren233.hyperlyricsenhanced.provider.OfficialProviderPlugin -> {
                    // Official HLE-Providers .hlp packs: API v3 host implemented by the ported
                    // HLE compatibility layer (same interface FQCNs and hook/dex behaviour).
                    plugin.install(
                        com.juren233.hyperlyricsenhanced.provider.OfficialProviderHookHost(
                            module = module,
                            targetClassLoader = targetClassLoader,
                            packageName = packageName,
                            processName = processName,
                            pluginVersionCode = expectedVersion,
                        )
                    )
                }
                is ProviderPackPlugin -> {
                    val host = ProviderPackHostImpl(
                        module = module,
                        targetClassLoader = targetClassLoader,
                        packageName = packageName,
                        processName = processName,
                        pluginVersionCode = expectedVersion,
                    )
                    plugin.install(host)
                }
                else -> error("Provider 入口未实现受支持的 Provider 插件 API")
            }
            loadedPackages.add(packageName)
            TargetCrashRecorder.install(packageName, processName)
            log(module, "loaded $pluginId ${manifest.versionName} ($expectedVersion) flavor=${verified.flavor} for $packageName/$processName")
            true
        } catch (error: Throwable) {
            HookLogger.e(TAG, "provider pack load failed: id=$pluginId package=$packageName file=$remoteName", error)
            false
        }
    }

    /**
     * HLE 官方包用 Lyricon Provider SDK 的 sendText 传输下一首/动态封面控制帧（以
     * `HLE_OFFICIAL_*` 开头的保留文本）。HLE 自家 Central 的 PlayerBinder 会吞掉这些帧，
     * 但 CN+ 内嵌 Central 与独立 Lyricon Central（0.1.x）没有这段逻辑，帧会被当成歌词文本
     * 显示成乱码。这里在 Provider SDK 的 sendText 出口（ReplayingPlayer 与 AidlRemotePlayer）
     * 拦截保留帧，返回 true 让 Pack 认为已发送，不把控制帧发往任何 Central（CN+ 暂不使用下一首预览）。
     */
    private fun installHleControlFrameFilter(module: XposedModule) {
        if (!hleControlFilterInstalled.compareAndSet(false, true)) return
        val targets = listOf(
            "io.github.proify.lyricon.provider.internal.player.ReplayingPlayer",
            "io.github.proify.lyricon.provider.internal.player.AidlRemotePlayer",
        )
        var installed = 0
        targets.forEach { className ->
            val simpleName = className.substringAfterLast('.')
            runCatching {
                val clazz = Class.forName(
                    className,
                    false,
                    ProviderPackRuntime::class.java.classLoader,
                )
                val method = clazz.getDeclaredMethod("sendText", String::class.java)
                runCatching { module.deoptimize(method) }
                val handle = module.hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(object : XposedInterface.Hooker {
                        override fun intercept(chain: XposedInterface.Chain): Any? {
                            val text = chain.args.firstOrNull() as? String
                            if (
                                text != null &&
                                com.juren233.hyperlyricsenhanced.provider.OfficialProviderControlProtocol
                                    .isReservedFrame(text)
                            ) {
                                HookLogger.w(TAG, "suppressed HLE control frame via $simpleName len=${text.length}")
                                return true
                            }
                            return chain.proceed()
                        }
                    })
                hleFilterHooks.add(handle)
                installed++
                HookLogger.bootstrap(TAG, "hle_control_frame_hook_installed class=$simpleName")
            }.onFailure { error ->
                HookLogger.w(TAG, "hle_control_frame_hook_failed class=$simpleName", error)
            }
        }
        if (installed == 0) {
            hleControlFilterInstalled.set(false)
            HookLogger.w(TAG, "hle_control_frame_filter_failed all_targets")
        }
    }

    /** 热重载前释放本进程里由 Pack 安装的全部 Hook。 */
    fun releaseAll() {
        val hooks = (allHooks.toList() + hleFilterHooks.toList())
        allHooks.clear()
        hleFilterHooks.clear()
        hleControlFilterInstalled.set(false)
        var unhooked = 0
        hooks.forEach { handle ->
            runCatching { handle.unhook() }.onSuccess { unhooked++ }
        }
        loadedPackages.clear()
        if (hooks.isNotEmpty()) {
            HookLogger.bootstrap(TAG, "released_provider_hooks unhooked=$unhooked total=${hooks.size}")
        }
    }

    private fun log(module: XposedModule, message: String) {
        HookLogger.i(TAG, message)
        runCatching { module.log(android.util.Log.INFO, TAG, message) }
    }

    private class ProviderPackHostImpl(
        private val module: XposedModule,
        override val targetClassLoader: ClassLoader,
        override val packageName: String,
        override val processName: String,
        override val pluginVersionCode: Int,
    ) : ProviderPackHost {

        override fun hook(executable: Executable, hooker: ProviderPackHooker): ProviderPackHookHandle {
            runCatching { module.deoptimize(executable) }
            val handle = module.hook(executable)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? =
                        hooker.intercept(CallImpl(chain))
                })
            allHooks.add(handle)
            return ProviderPackHookHandle {
                runCatching { handle.unhook() }
                allHooks.remove(handle)
            }
        }

        override fun hookAll(
            executables: Collection<Executable>,
            hooker: ProviderPackHooker,
        ): List<ProviderPackHookHandle> = executables.map { hook(it, hooker) }

        override fun currentApplicationOrNull(): Application? = runCatching {
            val threadClass = Class.forName("android.app.ActivityThread")
            threadClass.getDeclaredMethod("currentApplication").invoke(null) as? Application
        }.getOrNull()

        override fun log(message: String) {
            this@ProviderPackRuntime.log(module, "[$packageName/$processName] $message")
        }
    }

    private class CallImpl(private val chain: XposedInterface.Chain) : ProviderPackCall {
        override val executable: Executable get() = chain.executable
        override val thisObject: Any? get() = chain.thisObject
        override val args: List<Any?> get() = chain.args

        override fun proceed(): Any? = chain.proceed()

        @Suppress("UNCHECKED_CAST")
        override fun proceed(newArgs: Array<out Any?>): Any? =
            chain.proceed(newArgs as Array<Any?>)

        override fun proceedWith(thisObject: Any): Any? = chain.proceedWith(thisObject)

        @Suppress("UNCHECKED_CAST")
        override fun proceedWith(thisObject: Any, newArgs: Array<out Any?>): Any? =
            chain.proceedWith(thisObject, newArgs as Array<Any?>)
    }
}
