/*
 * Copyright 2026 juren233 (HyperLyrics Enhanced)
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Adapted for HyperGlow CN+ provider/OfficialProviderCatalog.kt. This project is distributed under GPL-3.0; this file
 * retains the original Apache-2.0 notice.
 */
package com.eza.hyperglow.provider

object OfficialProviderCatalog {
    const val PLUGIN_API_VERSION = ProviderPackPolicy.PLUGIN_API_VERSION

    /**
     * 主程序按范围校验插件 API 版本：Host 接口只加带默认实现的新方法时不升版本，
     * 因此旧 API 的插件在新版主程序上仍可用，精确等值校验会误判为不兼容。
     */
    const val PLUGIN_API_MIN_SUPPORTED = ProviderPackPolicy.PLUGIN_API_MIN_SUPPORTED
    val PLUGIN_API_SUPPORTED_RANGE: IntRange get() = ProviderPackPolicy.PLUGIN_API_SUPPORTED_RANGE

    const val APPLE_MUSIC_PACKAGE_NAME = "com.apple.android.music"
    const val APPLE_MUSIC_PLUGIN_ID = "applemusic"
    const val SALT_PLAYER_PACKAGE_NAME = "com.salt.music"
    const val OFFICIAL_PROVIDER_PACKAGE_PREFIX =
        ProviderPackPolicy.OFFICIAL_PROVIDER_PACKAGE_PREFIX

    data class Definition(
        val id: String,
        val displayName: String,
        val targetPackages: Set<String>,
        val secondaryProcesses: Set<String> = emptySet(),
        val description: String? = null,
        val targetDisplayNames: Map<String, String> = emptyMap(),
        val systemMediaRuntime: Boolean = false,
        val supportsNextTrackPreview: Boolean = true,
        val showInDownloadList: Boolean = true,
    ) {
        fun displayNameForPackage(packageName: String): String =
            targetDisplayNames[packageName] ?: displayName
    }

    // 插件列表按此顺序展示，Apple Music 置顶。
    val definitions = listOf(
        Definition(
            id = "applemusic",
            displayName = "Apple Music",
            targetPackages = setOf(APPLE_MUSIC_PACKAGE_NAME),
        ),
        Definition("netease", "网易云音乐", setOf("com.netease.cloudmusic", "com.hihonor.cloudmusic")),
        Definition(
            id = "qqmusic",
            displayName = "QQ音乐 & 小米音乐",
            targetPackages = setOf(
                "com.tencent.qqmusic",
                "com.tencent.qqmusicpad",
                "com.miui.player",
                "com.tencent.freemusic",
            ),
            secondaryProcesses = setOf(
                "com.tencent.qqmusic:QQPlayerService",
                "com.miui.player:remote",
            ),
            targetDisplayNames = mapOf(
                "com.tencent.qqmusic" to "QQ音乐",
                "com.tencent.qqmusicpad" to "QQ音乐HD",
                "com.miui.player" to "小米音乐",
                "com.tencent.freemusic" to "QQ音乐简洁版",
            ),
        ),
        Definition(
            id = "kugou",
            displayName = "酷狗音乐",
            targetPackages = setOf("com.kugou.android", "com.kugou.android.lite"),
            secondaryProcesses = setOf(
                "com.kugou.android.support",
                "com.kugou.android.lite.support",
            ),
            targetDisplayNames = mapOf("com.kugou.android.lite" to "酷狗概念版"),
        ),
        Definition(
            id = "kuwo",
            displayName = "酷我音乐 & 波点音乐",
            targetPackages = setOf("cn.kuwo.player", "cn.wenyu.bodian"),
            secondaryProcesses = setOf("cn.wenyu.bodian:service"),
            targetDisplayNames = mapOf(
                "cn.kuwo.player" to "酷我音乐",
                "cn.wenyu.bodian" to "波点音乐",
            ),
        ),
        Definition("spotify", "Spotify", setOf("com.spotify.music")),
        Definition(
            "lxmusic",
            "LX音乐",
            setOf(
                "cn.toside.music.mobile",
                "com.ikunshare.music.mobile",
                "com.lxnetease.music.mobile",
            ),
            showInDownloadList = false,
        ),
        Definition(
            "poweramp",
            "Poweramp",
            setOf("com.maxmpz.audioplayer"),
            showInDownloadList = false,
        ),
        Definition(
            id = "salt-player",
            displayName = "椒盐音乐",
            targetPackages = setOf(SALT_PLAYER_PACKAGE_NAME),
        ),
        Definition(
            id = "qishui",
            displayName = "汽水音乐",
            targetPackages = setOf("com.luna.music"),
            systemMediaRuntime = true,
            supportsNextTrackPreview = false,
        ),
        Definition(
            "musicfree",
            "MusicFree",
            setOf("fun.upup.musicfree"),
            showInDownloadList = false,
        ),
        Definition(
            "gramophone",
            "Gramophone",
            setOf("org.akanework.gramophone"),
            showInDownloadList = false,
        ),
        Definition(
            "symfonium",
            "Symfonium",
            setOf("app.symfonik.music.player"),
            showInDownloadList = false,
        ),
    )

    private val definitionsByPackage = buildMap {
        definitions.forEach { definition ->
            definition.targetPackages.forEach { put(it, definition) }
        }
    }

    fun definitionForPackage(packageName: String): Definition? =
        definitionsByPackage[packageName]

    fun definitionForId(id: String): Definition? =
        definitions.firstOrNull { it.id == id }

    fun shouldShowInDownloadList(pluginId: String): Boolean =
        definitionForId(pluginId)?.showInDownloadList == true

    fun isOfficialProviderPair(
        providerPackageName: String,
        playerPackageName: String,
    ): Boolean {
        val pluginId = providerPackageName.removePrefix(OFFICIAL_PROVIDER_PACKAGE_PREFIX)
        if (pluginId == providerPackageName) return false
        return definitionForId(pluginId)?.targetPackages?.contains(playerPackageName) == true
    }

    /**
     * 目标包名与插件的兼容判定（前向兼容）：包名属于该插件，或属于当前 App 版本
     * 尚不认识的任意新包。新版 Pack 给既有插件新增目标包名时旧版 App 放行并忽略；
     * 把其他插件的包名声明进来仍然无效。
     */
    fun isTargetPackageCompatible(pluginId: String, targetPackage: String): Boolean {
        if (definitionForId(pluginId) == null) return false
        val owner = definitionForPackage(targetPackage) ?: return true
        return owner.id == pluginId
    }

    fun shouldLoadIntoProcess(packageName: String, processName: String): Boolean {
        val definition = definitionForPackage(packageName) ?: return false
        if (definition.systemMediaRuntime) return false
        if (processName == packageName) return true
        return processName in definition.secondaryProcesses
    }

    fun supportsNextTrackPreview(packageName: String): Boolean =
        definitionForPackage(packageName)?.supportsNextTrackPreview ?: true

    // ---- Remote preferences keys (shared with the module target processes) ----

    fun enabledKey(pluginId: String) = "key_official_provider_enabled_$pluginId"

    fun activeFileKey(packageName: String) = "key_official_provider_active_file_$packageName"

    fun installedVersionKey(pluginId: String) = "key_official_provider_installed_version_$pluginId"

    fun installedVersionNameKey(pluginId: String) =
        "key_official_provider_installed_version_name_$pluginId"

    fun manifestJsonKey(pluginId: String) = "key_official_provider_manifest_$pluginId"
}
