package com.eza.hyperglow.provider

import android.content.Context
import com.eza.hyperglow.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Base64

@Serializable
data class HleProviderCatalogRelease(
    val versionCode: Int,
    val versionName: String = "",
    val pluginApiVersion: Int = 0,
    val minCoreVersionCode: Int = 0,
    val assetUrl: String = "",
    val sha256: String = "",
)

@Serializable
private data class HleProviderCatalogEntry(
    val id: String,
    val displayName: String = "",
    val targetPackages: List<String> = emptyList(),
    val available: Boolean = false,
    val versionName: String? = null,
    val versionCode: Int? = null,
    val assetUrl: String? = null,
    val sha256: String? = null,
    val releases: List<HleProviderCatalogRelease> = emptyList(),
    val revokedVersionCodes: List<Int> = emptyList(),
)

@Serializable
private data class HleProviderCatalogDocument(
    val schemaVersion: Int,
    val providers: List<HleProviderCatalogEntry>,
)

/** One provider offered by the official HLE-Providers catalog for download/update. */
data class OfficialProviderDownloadItem(
    val pluginId: String,
    val displayName: String,
    val versionName: String,
    val versionCode: Int,
    val assetUrl: String,
    val sha256: String,
    val installedVersionCode: Int,
    val installedVersionName: String?,
    val installedEnabled: Boolean,
    val installedFilePresent: Boolean,
    val targetPackages: List<String>,
) {
    val installed: Boolean get() = installedVersionCode > 0
    val updateAvailable: Boolean get() = installed && versionCode > installedVersionCode
}

/**
 * Official HLE-Providers catalog client (Apache-2.0 packs compatible through the ported
 * [com.juren233.hyperlyricsenhanced.provider.OfficialProviderHookHost] API v3 host).
 *
 * Catalog JSON and its detached Ed25519 signature must come from the same base URL; packs are
 * verified by SHA-256 before [ProviderPackStore] runs Ed25519 verification and installation.
 */
internal object OfficialProviderDownloader {
    private const val TAG = "OfficialProviderDL"
    private const val MAX_CATALOG_BYTES = 512 * 1024
    private const val MAX_PACK_BYTES = 16 * 1024 * 1024
    private const val GITHUB_REPO_URL = "https://github.com/juren233/HLE-Providers/"

    private val CATALOG_BASE_URLS = listOf(
        ProviderPackPolicy.HLE_PROVIDERS_PUBLIC_BASE + "catalog/",
        "https://raw.githubusercontent.com/juren233/HLE-Providers/main/catalog/",
        "https://cdn.jsdelivr.net/gh/juren233/HLE-Providers@main/catalog/",
        "https://fastly.jsdelivr.net/gh/juren233/HLE-Providers@main/catalog/",
    )
    private val PACK_MIRROR_PREFIXES = listOf(
        "https://ghproxy.net/",
        "https://ghfast.top/",
    )
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = false
    }

    private fun catalogFile(context: Context): File =
        File(context.cacheDir, "hle_provider_catalog_v1.bin")

    private fun signatureFile(context: Context): File =
        File(context.cacheDir, "hle_provider_catalog_v1.sig")

    private fun fetch(url: String, maxBytes: Int, readTimeoutMs: Int = 15_000): ByteArray {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = readTimeoutMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "HyperGlow-CNPlus")
            setRequestProperty("Accept", "*/*")
        }
        try {
            val code = conn.responseCode
            require(code in 200..299) { "HTTP $code" }
            val out = java.io.ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val buffer = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    require(total <= maxBytes) { "下载内容超过大小限制" }
                    out.write(buffer, 0, read)
                }
            }
            return out.toByteArray()
        } finally {
            conn.disconnect()
        }
    }

    private fun verifyCatalog(catalogBytes: ByteArray, signatureText: String) {
        val sig = Base64.getDecoder().decode(signatureText.trim())
        require(
            ProviderPackVerifier.verifyDetachedSignature(
                catalogBytes,
                sig,
                ProviderPackPolicy.HLE_PUBLIC_KEY_DER_BASE64,
            )
        ) { "官方 Provider 目录签名无效" }
    }

    private fun fetchVerifiedCatalog(context: Context): ByteArray {
        var lastError: Throwable? = null
        for (base in CATALOG_BASE_URLS) {
            try {
                val bytes = fetch(base + "catalog.json", MAX_CATALOG_BYTES)
                val sigText = fetch(base + "catalog.sig", 4096).toString(Charsets.UTF_8)
                verifyCatalog(bytes, sigText)
                runCatching {
                    catalogFile(context).writeBytes(bytes)
                    signatureFile(context).writeText(sigText)
                }
                AppLog.i(TAG, "catalog loaded from ${base} bytes=${bytes.size}")
                return bytes
            } catch (error: Throwable) {
                lastError = error
                AppLog.w(TAG, "catalog source failed: $base", error)
            }
        }
        val cachedBytes = runCatching { catalogFile(context).readBytes() }.getOrNull()
        val cachedSig = runCatching { signatureFile(context).readText() }.getOrNull()
        if (cachedBytes != null && cachedSig != null) {
            runCatching {
                verifyCatalog(cachedBytes, cachedSig)
                AppLog.i(TAG, "catalog loaded from cache bytes=${cachedBytes.size}")
                return cachedBytes
            }.onFailure { lastError = it }
        }
        throw IllegalStateException("无法获取官方 Provider 目录", lastError)
    }

    private fun selectRelease(entry: HleProviderCatalogEntry): HleProviderCatalogRelease? {
        val fromList = entry.releases
            .filter {
                it.pluginApiVersion == ProviderPackPolicy.HLE_PLUGIN_API_VERSION &&
                    it.minCoreVersionCode <= ProviderPackPolicy.HLE_CORE_COMPAT_VERSION_CODE &&
                    it.versionCode !in entry.revokedVersionCodes &&
                    it.assetUrl.isNotBlank() &&
                    it.sha256.isNotBlank()
            }
            .maxByOrNull { it.versionCode }
        if (fromList != null) return fromList
        val topVersion = entry.versionCode ?: return null
        val topUrl = entry.assetUrl?.takeIf { it.isNotBlank() } ?: return null
        val topSha = entry.sha256?.takeIf { it.isNotBlank() } ?: return null
        if (!entry.available || topVersion in entry.revokedVersionCodes) return null
        return HleProviderCatalogRelease(
            versionCode = topVersion,
            versionName = entry.versionName.orEmpty(),
            pluginApiVersion = ProviderPackPolicy.HLE_PLUGIN_API_VERSION,
            minCoreVersionCode = 0,
            assetUrl = topUrl,
            sha256 = topSha,
        )
    }

    suspend fun load(context: Context): List<OfficialProviderDownloadItem> =
        withContext(Dispatchers.IO) {
            val app = context.applicationContext ?: context
            val bytes = fetchVerifiedCatalog(app)
            val document = json.decodeFromString(
                HleProviderCatalogDocument.serializer(),
                bytes.toString(Charsets.UTF_8),
            )
            require(document.schemaVersion == 1) { "官方 Provider 目录格式不兼容" }
            val entries = document.providers.associateBy { it.id }
            val installed = ProviderPackStore.listInstalled(app).associateBy { it.manifest.pluginId }
            OfficialProviderCatalog.definitions.mapNotNull { definition ->
                // CN+ does not run the HLE SystemMedia (SystemUI-side) runtime yet.
                if (definition.systemMediaRuntime) return@mapNotNull null
                val entry = entries[definition.id] ?: return@mapNotNull null
                val release = selectRelease(entry) ?: return@mapNotNull null
                val local = installed[definition.id]
                OfficialProviderDownloadItem(
                    pluginId = definition.id,
                    displayName = entry.displayName.ifBlank { definition.displayName },
                    versionName = release.versionName.ifBlank {
                        "v${release.versionCode}"
                    },
                    versionCode = release.versionCode,
                    assetUrl = release.assetUrl,
                    sha256 = release.sha256,
                    installedVersionCode = local?.manifest?.versionCode ?: 0,
                    installedVersionName = local?.manifest?.versionName,
                    installedEnabled = local?.enabled == true,
                    installedFilePresent = local?.filePresent == true,
                    targetPackages = definition.targetPackages.toList(),
                )
            }
        }

    private fun packUrlCandidates(assetUrl: String): List<String> = buildList {
        add(ProviderPackPolicy.HLE_PROVIDERS_PUBLIC_BASE + assetUrl.removePrefix(GITHUB_REPO_URL))
        add(assetUrl)
        PACK_MIRROR_PREFIXES.forEach { add(it + assetUrl) }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    suspend fun downloadAndInstall(
        context: Context,
        item: OfficialProviderDownloadItem,
    ): ProviderPackManifest = withContext(Dispatchers.IO) {
        val app = context.applicationContext ?: context
        var lastError: Throwable? = null
        for (url in packUrlCandidates(item.assetUrl)) {
            try {
                val bytes = fetch(url, MAX_PACK_BYTES, readTimeoutMs = 30_000)
                require(sha256Hex(bytes).equals(item.sha256, ignoreCase = true)) {
                    "Provider Pack SHA-256 不匹配"
                }
                AppLog.i(TAG, "downloaded ${item.pluginId} ${item.versionName} from $url bytes=${bytes.size}")
                return@withContext ProviderPackStore.install(app, bytes)
            } catch (error: Throwable) {
                lastError = error
                AppLog.w(TAG, "pack download failed: $url", error)
            }
        }
        throw IllegalStateException("Provider Pack 下载失败", lastError)
    }
}
