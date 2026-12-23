package com.eza.hyperglow.provider

import android.content.Context
import android.content.SharedPreferences
import android.os.ParcelFileDescriptor
import com.eza.hyperglow.AppLog
import kotlinx.serialization.json.Json
import java.io.File

/** One installed Provider Pack as seen by the app UI. */
data class InstalledProviderPack(
    val manifest: ProviderPackManifest,
    val enabled: Boolean,
    val filePresent: Boolean,
) {
    val remoteName: String
        get() = ProviderPackFiles.remoteFileName(manifest.pluginId, manifest.versionCode)
}

/**
 * App 侧 Provider Pack 仓库：导入/验签/版本落盘，写本地 SharedPreferences 并同步到
 * LSPosed Remote Preferences；包体同步到 Remote Files 供目标音乐 App 进程的模块运行时读取。
 */
object ProviderPackStore {
    private const val TAG = "ProviderPackStore"
    private const val DIR_NAME = "provider_packs"
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(ProviderPackPolicy.PREF_GROUP, Context.MODE_PRIVATE)

    private fun packDir(context: Context): File =
        File(context.applicationContext.filesDir, DIR_NAME).apply { mkdirs() }

    private fun packFile(context: Context, remoteName: String): File =
        File(packDir(context), remoteName)

    @Synchronized
    fun install(
        context: Context,
        packBytes: ByteArray,
        publicKeyDerBase64: String = ProviderPackPolicy.PUBLIC_KEY_DER_BASE64,
    ): ProviderPackManifest {
        val verified = ProviderPackVerifier.verify(
            packBytes = packBytes,
            publicKeyDerBase64 = publicKeyDerBase64,
        )
        val manifest = verified.manifest
        val app = context.applicationContext ?: context
        val remoteName = ProviderPackFiles.remoteFileName(manifest.pluginId, manifest.versionCode)
        val target = packFile(app, remoteName)
        val temporary = File(target.parentFile, "$remoteName.tmp")
        temporary.outputStream().use { it.write(packBytes) }
        require(temporary.readBytes().contentEquals(packBytes)) { "Provider Pack 写入校验失败" }
        if (target.exists()) target.delete()
        check(temporary.renameTo(target)) { "Provider Pack 原子替换失败" }

        val prefs = prefs(app)
        val previous = readManifestFromPrefs(prefs, manifest.pluginId)
        val edit = prefs.edit()
            .putBoolean(OfficialProviderCatalog.enabledKey(manifest.pluginId), true)
            .putInt(OfficialProviderCatalog.installedVersionKey(manifest.pluginId), manifest.versionCode)
            .putString(OfficialProviderCatalog.installedVersionNameKey(manifest.pluginId), manifest.versionName)
            .putString(OfficialProviderCatalog.manifestJsonKey(manifest.pluginId), json.encodeToString(ProviderPackManifest.serializer(), manifest))
        manifest.targetPackages.forEach { pkg ->
            edit.putString(OfficialProviderCatalog.activeFileKey(pkg), remoteName)
        }
        // 新版不再覆盖的旧目标包名:清掉 active_file,避免旧包继续被加载。
        previous?.targetPackages
            ?.filterNot { it in manifest.targetPackages }
            ?.forEach { pkg -> edit.remove(OfficialProviderCatalog.activeFileKey(pkg)) }
        edit.apply()

        if (previous != null && previous.versionCode != manifest.versionCode) {
            val oldName = ProviderPackFiles.remoteFileName(previous.pluginId, previous.versionCode)
            val oldFile = packFile(app, oldName)
            if (oldFile.exists()) oldFile.delete()
            ProviderServiceBridge.service?.let { service ->
                runCatching { service.deleteRemoteFile(oldName) }
                    .onFailure { AppLog.w(TAG, "delete old remote pack failed: $oldName", it) }
            }
        }
        runCatching { syncToRemote(app) }
            .onFailure { AppLog.w(TAG, "syncToRemote after install failed", it) }
        AppLog.i(TAG, "installed ${manifest.pluginId} ${manifest.versionName} (${manifest.versionCode})")
        return manifest
    }

    @Synchronized
    fun setEnabled(context: Context, pluginId: String, enabled: Boolean) {
        val app = context.applicationContext ?: context
        prefs(app).edit()
            .putBoolean(OfficialProviderCatalog.enabledKey(pluginId), enabled)
            .apply()
        runCatching { syncPrefsToRemote(app) }
            .onFailure { AppLog.w(TAG, "sync prefs after toggle failed", it) }
        if (enabled) {
            runCatching { ProviderPackScopeManager.requestMissingScopes(app) }
                .onFailure { AppLog.w(TAG, "scope request after enable failed", it) }
        }
    }

    @Synchronized
    fun delete(context: Context, pluginId: String) {
        val app = context.applicationContext ?: context
        val prefs = prefs(app)
        val manifest = readManifestFromPrefs(prefs, pluginId)
        val edit = prefs.edit()
            .remove(OfficialProviderCatalog.enabledKey(pluginId))
            .remove(OfficialProviderCatalog.installedVersionKey(pluginId))
            .remove(OfficialProviderCatalog.installedVersionNameKey(pluginId))
            .remove(OfficialProviderCatalog.manifestJsonKey(pluginId))
        (manifest?.targetPackages ?: OfficialProviderCatalog.definitionForId(pluginId)?.targetPackages.orEmpty())
            .forEach { pkg -> edit.remove(OfficialProviderCatalog.activeFileKey(pkg)) }
        edit.apply()

        if (manifest != null) {
            val remoteName = ProviderPackFiles.remoteFileName(manifest.pluginId, manifest.versionCode)
            ProviderServiceBridge.service?.let { service ->
                runCatching { service.deleteRemoteFile(remoteName) }
                    .onFailure { AppLog.w(TAG, "delete remote pack failed: $remoteName", it) }
            }
            val file = packFile(app, remoteName)
            if (file.exists()) file.delete()
        }
        // 清理该插件遗留的任何版本文件。
        packDir(app).listFiles { file -> file.name.startsWith("provider-$pluginId-") }
            ?.forEach { runCatching { it.delete() } }
        runCatching { syncPrefsToRemote(app) }
            .onFailure { AppLog.w(TAG, "sync prefs after delete failed", it) }
    }

    @Synchronized
    fun listInstalled(context: Context): List<InstalledProviderPack> {
        val app = context.applicationContext ?: context
        val prefs = prefs(app)
        return OfficialProviderCatalog.definitions.mapNotNull { definition ->
            if (prefs.getInt(OfficialProviderCatalog.installedVersionKey(definition.id), 0) <= 0) {
                return@mapNotNull null
            }
            val manifest = readManifestFromPrefs(prefs, definition.id) ?: return@mapNotNull null
            val remoteName = ProviderPackFiles.remoteFileName(manifest.pluginId, manifest.versionCode)
            InstalledProviderPack(
                manifest = manifest,
                enabled = prefs.getBoolean(OfficialProviderCatalog.enabledKey(definition.id), false),
                filePresent = packFile(app, remoteName).isFile,
            )
        }
    }

    fun activeRemoteName(context: Context, packageName: String): String? =
        prefs(context).getString(OfficialProviderCatalog.activeFileKey(packageName), null)

    internal fun readManifest(context: Context, pluginId: String): ProviderPackManifest? =
        readManifestFromPrefs(prefs(context), pluginId)

    private fun readManifestFromPrefs(
        prefs: SharedPreferences,
        pluginId: String,
    ): ProviderPackManifest? {
        val raw = prefs.getString(OfficialProviderCatalog.manifestJsonKey(pluginId), null) ?: return null
        return runCatching {
            json.decodeFromString(ProviderPackManifest.serializer(), raw)
        }.onFailure { AppLog.w(TAG, "bad manifest json for $pluginId", it) }.getOrNull()
    }

    /** 把本地 Provider 偏好镜像到目标进程可读的 Remote Preferences（只写偏好）。 */
    @Synchronized
    fun syncPrefsToRemote(context: Context) {
        val service = ProviderServiceBridge.service ?: return
        val local = prefs(context.applicationContext ?: context)
        val remote = service.getRemotePreferences(ProviderPackPolicy.PREF_GROUP)
        val editor = remote.edit()
        editor.clear()
        local.all.forEach { (key, value) ->
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is String -> editor.putString(key, value)
                is Set<*> -> {
                    @Suppress("UNCHECKED_CAST")
                    editor.putStringSet(key, value as Set<String>)
                }
            }
        }
        editor.apply()
    }

    /** 全量同步：偏好 + 所有已安装包对应的 Remote Files 包体。 */
    @Synchronized
    fun syncToRemote(context: Context) {
        val app = context.applicationContext ?: context
        val service = ProviderServiceBridge.service ?: return
        syncPrefsToRemote(app)
        listInstalled(app).forEach { pack ->
            if (!pack.filePresent) return@forEach
            val file = packFile(app, pack.remoteName)
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: return@forEach
            runCatching { writeRemoteFile(service, pack.remoteName, bytes) }
                .onFailure { AppLog.w(TAG, "write remote pack failed: ${pack.remoteName}", it) }
        }
    }

    private fun writeRemoteFile(service: io.github.libxposed.service.XposedService, name: String, bytes: ByteArray) {
        val existing = runCatching { service.listRemoteFiles() }.getOrDefault(emptyArray()).contains(name)
        if (existing) {
            val current = runCatching {
                service.openRemoteFile(name)?.use { pfd ->
                    ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
                }
            }.getOrNull()
            if (current != null && current.contentEquals(bytes)) return
            runCatching { service.deleteRemoteFile(name) }
        }
        val pfd = requireNotNull(service.openRemoteFile(name)) { "openRemoteFile returned null: $name" }
        pfd.use { descriptor ->
            ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { output ->
                output.write(bytes)
                output.flush()
            }
        }
        val written = service.openRemoteFile(name)?.use { readPfd ->
            ParcelFileDescriptor.AutoCloseInputStream(readPfd).use { it.readBytes() }
        }
        require(written != null && written.contentEquals(bytes)) { "Provider Pack Remote Files 写入校验失败: $name" }
    }
}
