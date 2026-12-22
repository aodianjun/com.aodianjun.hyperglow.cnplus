/*
 * Copyright 2026 juren233 (HyperLyrics Enhanced)
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Adapted for HyperGlow CN+ provider/ProviderPack.kt. This project is distributed under GPL-3.0; this file
 * retains the original Apache-2.0 notice.
 */
package com.eza.hyperglow.provider

import com.eza.hyperglow.BuildConfig
import com.eza.hyperglow.root.HookLogger
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.spec.InvalidKeySpecException
import java.util.Base64
import java.util.zip.ZipInputStream

object ProviderPackPolicy {
    const val PLUGIN_API_VERSION = 1
    const val PLUGIN_API_MIN_SUPPORTED = 1
    val PLUGIN_API_SUPPORTED_RANGE: IntRange
        get() = PLUGIN_API_MIN_SUPPORTED..PLUGIN_API_VERSION

    const val ENTRY_CLASS_PREFIX = "com.eza.hyperglow.providers."
    const val OFFICIAL_PROVIDER_PACKAGE_PREFIX = "com.eza.hyperglow.provider."
    const val PREF_GROUP = "provider_packs"

    /**
     * 开发/占位公钥（X.509 SubjectPublicKeyInfo DER 的 Base64）。
     * 正式发布前替换为 HyperGlow CN+ 自己的 Provider Pack 签名公钥；未替换时只接受用它
     * 对应私钥签名的包。私钥不入库（见 docs/PROVIDER_PACKS.md）。
     */
    const val PUBLIC_KEY_DER_BASE64 =
        "MCowBQYDK2VwAyEA3QzLIwvv9FZ3Kc9140uNzciZ+Q7mA4Hi/dpybWxMYRY="

    // ---- HyperLyrics Enhanced official Provider Pack compatibility ----
    // 官方 HLE-Providers 发布的 .hlp 包沿用同一容器格式，但使用 HLE 的包名/入口命名空间、
    // API v3 宿主接口与 HLE-Providers 的签名公钥（keys/provider-signing-public.pem）。
    const val HLE_PLUGIN_API_VERSION = 3
    const val HLE_ENTRY_CLASS_PREFIX = "com.juren233.hle.providers."
    const val HLE_PROVIDER_PACKAGE_PREFIX = "com.juren233.hyperlyricsenhanced.provider."
    const val HLE_PUBLIC_KEY_DER_BASE64 =
        "MCowBQYDK2VwAyEAUQ05FgAS98xeNOtYppCBq1BUjEhwdxrChjwpK5sRgQU="
    /** 兼容层实现了 HLE 8.5.0 的 Provider API v3 宿主接口。 */
    const val HLE_CORE_COMPAT_VERSION_CODE = 250280

    /** HLE-Providers 官方目录/分发的 R2 公开基址。 */
    const val HLE_PROVIDERS_PUBLIC_BASE = "https://hleplugins.juren233.top/"
}

enum class ProviderPackFlavor { CNPLUS, HLE }

internal object ProviderPackFiles {
    fun remoteFileName(pluginId: String, versionCode: Int): String =
        "provider-$pluginId-$versionCode.pack"

    fun flavorOf(manifest: ProviderPackManifest): ProviderPackFlavor = when {
        manifest.entryClass.startsWith(ProviderPackPolicy.HLE_ENTRY_CLASS_PREFIX) ||
            manifest.providerPackageName.startsWith(ProviderPackPolicy.HLE_PROVIDER_PACKAGE_PREFIX) ->
            ProviderPackFlavor.HLE
        else -> ProviderPackFlavor.CNPLUS
    }
}

@Serializable
data class ProviderPackManifest(
    val schemaVersion: Int,
    val pluginApiVersion: Int,
    val pluginId: String,
    val displayName: String,
    val versionName: String,
    val versionCode: Int,
    val minCoreVersionCode: Int,
    val entryClass: String,
    val providerPackageName: String,
    val targetPackages: List<String>,
    val classesSha256: String,
    /** 每个 DEX 条目的摘要，键为 classes.dex / classes2.dex…；旧包只有 classes.dex。 */
    val dexSha256: Map<String, String> = emptyMap(),
)

data class VerifiedProviderPack(
    val manifest: ProviderPackManifest,
    val dexFiles: List<ByteArray>,
    val packSha256: String,
    val flavor: ProviderPackFlavor = ProviderPackFlavor.CNPLUS,
)

object ProviderPackVerifier {
    private const val TAG = "ProviderPack/Verify"
    private const val MANIFEST_ENTRY = "manifest.json"
    private const val DEX_ENTRY = "classes.dex"
    private const val SIGNATURE_ENTRY = "signature.ed25519"
    private const val MAX_PACK_BYTES = 16 * 1024 * 1024
    private const val MAX_MANIFEST_BYTES = 64 * 1024
    private const val MAX_DEX_BYTES = 12 * 1024 * 1024
    private const val MAX_SIGNATURE_BYTES = 256
    private const val MAX_DEX_FILES = 10
    private const val MAX_TOTAL_DEX_BYTES = 48 * 1024 * 1024
    private const val SIGNATURE_SEPARATOR: Byte = 0
    private val nonDexEntries = setOf(MANIFEST_ENTRY, SIGNATURE_ENTRY)
    private val extraDexEntry = Regex("^classes([2-9][0-9]*)\\.dex$")
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = false
    }

    fun verify(
        packBytes: ByteArray,
        expectedTargetPackage: String? = null,
        coreVersionCode: Int = BuildConfig.VERSION_CODE,
        publicKeyDerBase64: String? = null,
    ): VerifiedProviderPack {
        require(packBytes.size <= MAX_PACK_BYTES) { "Provider Pack 超过大小限制" }
        val packSha256 = sha256(packBytes)
        val entries = readEntries(packBytes)
        val manifestBytes = requireNotNull(entries[MANIFEST_ENTRY]) { "Provider Pack 缺少 manifest.json" }
        val signatureBytes = requireNotNull(entries[SIGNATURE_ENTRY]) { "Provider Pack 缺少签名" }
        val dexEntries = orderedDexEntries(entries)
        require(dexEntries.isNotEmpty()) { "Provider Pack 缺少 classes.dex" }
        require(dexEntries.size <= MAX_DEX_FILES) { "Provider Pack DEX 文件过多" }
        require(dexEntries.map { it.index } == (1..dexEntries.size).toList()) {
            "Provider Pack DEX 文件编号不连续"
        }
        val dexFiles = dexEntries.map { it.bytes }
        val manifest = decodeManifest(manifestBytes)
        val flavor = ProviderPackFiles.flavorOf(manifest)
        validateManifest(manifest, expectedTargetPackage, coreVersionCode, flavor)
        verifyDexDigests(manifest, dexEntries)
        val verificationKey = publicKeyDerBase64 ?: when (flavor) {
            ProviderPackFlavor.HLE -> ProviderPackPolicy.HLE_PUBLIC_KEY_DER_BASE64
            ProviderPackFlavor.CNPLUS -> ProviderPackPolicy.PUBLIC_KEY_DER_BASE64
        }
        require(verifyDetachedSignature(signaturePayload(manifestBytes, dexFiles), signatureBytes, verificationKey)) {
            "Provider Pack 签名无效"
        }
        return VerifiedProviderPack(manifest, dexFiles, packSha256, flavor)
    }

    /** 仅解析 manifest（不验签、不读 DEX），供列表/安装前预检；真正加载必须走 [verify]。 */
    fun decodeManifest(manifestBytes: ByteArray): ProviderPackManifest =
        json.decodeFromString(ProviderPackManifest.serializer(), manifestBytes.toString(Charsets.UTF_8))

    internal fun signaturePayload(manifestBytes: ByteArray, dexFiles: List<ByteArray>): ByteArray {
        val output = ByteArrayOutputStream(manifestBytes.size + dexFiles.sumOf { it.size } + dexFiles.size)
        output.write(manifestBytes)
        dexFiles.forEach { dex ->
            output.write(SIGNATURE_SEPARATOR.toInt())
            output.write(dex)
        }
        return output.toByteArray()
    }

    private fun validateManifest(
        manifest: ProviderPackManifest,
        expectedTargetPackage: String?,
        coreVersionCode: Int,
        flavor: ProviderPackFlavor,
    ) {
        require(manifest.schemaVersion == 1) { "不支持的 Provider Pack 格式" }
        require(manifest.pluginId.matches(Regex("[a-z0-9][a-z0-9-]{1,47}"))) {
            "Provider 插件 ID 无效"
        }
        when (flavor) {
            ProviderPackFlavor.HLE -> {
                require(manifest.pluginApiVersion == ProviderPackPolicy.HLE_PLUGIN_API_VERSION) {
                    "Provider 插件 API 不兼容"
                }
                require(manifest.minCoreVersionCode <= ProviderPackPolicy.HLE_CORE_COMPAT_VERSION_CODE) {
                    "Provider 需要更新版本的 HLE 兼容宿主"
                }
                require(manifest.entryClass.startsWith(ProviderPackPolicy.HLE_ENTRY_CLASS_PREFIX)) {
                    "Provider 入口类不在允许命名空间"
                }
                require(
                    manifest.providerPackageName ==
                        ProviderPackPolicy.HLE_PROVIDER_PACKAGE_PREFIX + manifest.pluginId
                ) { "Provider 来源标识无效" }
            }
            ProviderPackFlavor.CNPLUS -> {
                require(manifest.pluginApiVersion in ProviderPackPolicy.PLUGIN_API_SUPPORTED_RANGE) {
                    "Provider 插件 API 不兼容"
                }
                require(manifest.minCoreVersionCode <= coreVersionCode) {
                    "Provider 需要更新版本的 HyperGlow CN+"
                }
                require(manifest.entryClass.startsWith(ProviderPackPolicy.ENTRY_CLASS_PREFIX)) {
                    "Provider 入口类不在允许命名空间"
                }
                require(
                    manifest.providerPackageName ==
                        ProviderPackPolicy.OFFICIAL_PROVIDER_PACKAGE_PREFIX + manifest.pluginId
                ) { "Provider 来源标识无效" }
            }
        }
        requireNotNull(OfficialProviderCatalog.definitionForId(manifest.pluginId)) {
            "Provider 不在内置允许列表"
        }
        require(
            manifest.targetPackages.isNotEmpty() && manifest.targetPackages.all {
                OfficialProviderCatalog.isTargetPackageCompatible(manifest.pluginId, it)
            }
        ) { "Provider 目标软件与内置允许列表不一致" }
        expectedTargetPackage?.let { expected ->
            require(expected in manifest.targetPackages) { "Provider 不支持当前音乐软件" }
            require(OfficialProviderCatalog.definitionForPackage(expected)?.id == manifest.pluginId) {
                "Provider 与当前音乐软件不匹配"
            }
        }
    }

    private fun verifyDexDigests(manifest: ProviderPackManifest, dexEntries: List<DexEntry>) {
        if (manifest.dexSha256.isEmpty()) {
            require(dexEntries.size == 1) { "Provider Pack 缺少多 DEX 摘要" }
            require(sha256(dexEntries.single().bytes).equals(manifest.classesSha256, ignoreCase = true)) {
                "Provider DEX 摘要不匹配"
            }
            return
        }
        require(manifest.dexSha256.keys == dexEntries.map { it.name }.toSet()) {
            "Provider Pack DEX 摘要与文件集合不一致"
        }
        require(
            manifest.dexSha256[DEX_ENTRY].orEmpty().equals(manifest.classesSha256, ignoreCase = true)
        ) { "Provider Pack 主 DEX 摘要不一致" }
        dexEntries.forEach { entry ->
            require(sha256(entry.bytes).equals(manifest.dexSha256[entry.name].orEmpty(), ignoreCase = true)) {
                "Provider DEX 摘要不匹配: ${entry.name}"
            }
        }
    }

    private fun readEntries(packBytes: ByteArray): Map<String, ByteArray> {
        val result = linkedMapOf<String, ByteArray>()
        var totalDexBytes = 0
        ZipInputStream(ByteArrayInputStream(packBytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                require(!entry.isDirectory && isAllowedEntry(entry.name)) {
                    "Provider Pack 包含不允许的文件: ${entry.name}"
                }
                require(result[entry.name] == null) { "Provider Pack 包含重复文件" }
                val limit = when (entry.name) {
                    MANIFEST_ENTRY -> MAX_MANIFEST_BYTES
                    SIGNATURE_ENTRY -> MAX_SIGNATURE_BYTES
                    else -> MAX_DEX_BYTES
                }
                val bytes = zip.readEntryBytes(limit)
                if (dexIndex(entry.name) != null) {
                    totalDexBytes += bytes.size
                    require(totalDexBytes <= MAX_TOTAL_DEX_BYTES) { "Provider Pack DEX 总大小超过限制" }
                }
                result[entry.name] = bytes
                zip.closeEntry()
            }
        }
        return result
    }

    private fun isAllowedEntry(name: String): Boolean =
        name in nonDexEntries || dexIndex(name) != null

    private fun orderedDexEntries(entries: Map<String, ByteArray>): List<DexEntry> =
        entries.mapNotNull { (name, bytes) ->
            dexIndex(name)?.let { index -> DexEntry(index, name, bytes) }
        }.sortedBy { it.index }

    private fun dexIndex(name: String): Int? {
        if (name == DEX_ENTRY) return 1
        val match = extraDexEntry.matchEntire(name) ?: return null
        return match.groupValues[1].toIntOrNull()
    }

    private data class DexEntry(val index: Int, val name: String, val bytes: ByteArray)

    private fun ZipInputStream.readEntryBytes(limit: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0
        while (true) {
            val read = read(buffer)
            if (read < 0) break
            total += read
            require(total <= limit) { "Provider Pack 文件超过大小限制" }
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    internal fun verifyDetachedSignature(
        payload: ByteArray,
        signatureBytes: ByteArray,
        publicKeyDerBase64: String = ProviderPackPolicy.PUBLIC_KEY_DER_BASE64,
    ): Boolean {
        val result = runCatching {
            val publicKey = decodeEd25519PublicKey(publicKeyDerBase64)
            val verifier = Ed25519Signer()
            verifier.init(false, Ed25519PublicKeyParameters(publicKey, 0))
            verifier.update(payload, 0, payload.size)
            verifier.verifySignature(signatureBytes)
        }
        if (BuildConfig.DEBUG && result.isFailure) {
            runCatching {
                HookLogger.w(
                    TAG,
                    "Ed25519 verification failed payloadSha256=${sha256(payload)} " +
                        "signatureBytes=${signatureBytes.size}",
                    result.exceptionOrNull(),
                )
            }
        }
        return result.getOrDefault(false)
    }

    private fun decodeEd25519PublicKey(derBase64: String): ByteArray {
        val der = Base64.getDecoder().decode(derBase64)
        require(der.size == 44) { "Ed25519 公钥 DER 长度无效" }
        val prefix = byteArrayOf(
            0x30, 0x2a, 0x30, 0x05, 0x06, 0x03,
            0x2b, 0x65, 0x70, 0x03, 0x21, 0x00,
        )
        require(der.copyOfRange(0, prefix.size).contentEquals(prefix)) {
            InvalidKeySpecException("Ed25519 公钥不是预期的 X.509 SubjectPublicKeyInfo")
        }
        return der.copyOfRange(prefix.size, der.size)
    }

    internal fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
}
