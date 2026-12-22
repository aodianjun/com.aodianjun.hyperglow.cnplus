package com.eza.hyperglow.provider

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProviderPackTest {

    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    private fun context() = RuntimeEnvironment.getApplication()

    private fun newKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    private fun sha256(bytes: ByteArray): String =
        ProviderPackVerifier.sha256(bytes)

    private fun manifest(
        pluginId: String = "qqmusic",
        versionCode: Int = 3,
        targetPackages: List<String> = listOf("com.tencent.qqmusic"),
        dexFiles: List<ByteArray>,
        classesSha256: String,
        dexSha256: Map<String, String>,
        hle: Boolean = false,
    ) = ProviderPackManifest(
        schemaVersion = 1,
        pluginApiVersion = if (hle) ProviderPackPolicy.HLE_PLUGIN_API_VERSION else ProviderPackPolicy.PLUGIN_API_VERSION,
        pluginId = pluginId,
        displayName = if (hle) "QQ 音乐" else "QQ Music Provider",
        versionName = "1.0.$versionCode",
        versionCode = versionCode,
        minCoreVersionCode = if (hle) 240050 else 1,
        entryClass = if (hle) {
            "${ProviderPackPolicy.HLE_ENTRY_CLASS_PREFIX}$pluginId.QQMusicPluginEntry"
        } else {
            "com.eza.hyperglow.providers.$pluginId.ProviderEntry"
        },
        providerPackageName = if (hle) {
            ProviderPackPolicy.HLE_PROVIDER_PACKAGE_PREFIX + pluginId
        } else {
            ProviderPackPolicy.OFFICIAL_PROVIDER_PACKAGE_PREFIX + pluginId
        },
        targetPackages = targetPackages,
        classesSha256 = classesSha256,
        dexSha256 = dexSha256,
    )

    private fun buildPack(
        privateKey: PrivateKey,
        pluginId: String = "qqmusic",
        versionCode: Int = 3,
        targetPackages: List<String> = listOf("com.tencent.qqmusic"),
        dexFiles: List<ByteArray> = listOf("dex-one".toByteArray()),
        signWith: PrivateKey = privateKey,
        hle: Boolean = false,
    ): ByteArray {
        val names = dexFiles.indices.map { index ->
            if (index == 0) "classes.dex" else "classes${index + 1}.dex"
        }
        val dexSha: Map<String, String> = names.zip(dexFiles).associate { (name, bytes) ->
            name to sha256(bytes)
        }
        val m = manifest(
            pluginId = pluginId,
            versionCode = versionCode,
            targetPackages = targetPackages,
            dexFiles = dexFiles,
            classesSha256 = dexSha.getValue("classes.dex"),
            dexSha256 = dexSha,
            hle = hle,
        )
        val manifestBytes = json.encodeToString(ProviderPackManifest.serializer(), m).toByteArray()
        val payload = ProviderPackVerifier.signaturePayload(manifestBytes, dexFiles)
        val signature = Signature.getInstance("Ed25519").run {
            initSign(signWith)
            update(payload)
            sign()
        }
        return ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(manifestBytes)
                zip.closeEntry()
                names.zip(dexFiles).forEach { (name, bytes) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(bytes)
                    zip.closeEntry()
                }
                zip.putNextEntry(ZipEntry("signature.ed25519"))
                zip.write(signature)
                zip.closeEntry()
            }
        }.toByteArray()
    }

    @Before
    fun resetStore() {
        val context = context()
        ProviderPackStore.prefs(context).edit().clear().apply()
        File(context.filesDir, "provider_packs").deleteRecursively()
    }

    @Test
    fun validPackVerifiesAndInstalls() {
        val pair = newKeyPair()
        val publicKey = Base64.getEncoder().encodeToString(pair.public.encoded)
        val pack = buildPack(pair.private)

        val verified = ProviderPackVerifier.verify(
            packBytes = pack,
            expectedTargetPackage = "com.tencent.qqmusic",
            coreVersionCode = 302,
            publicKeyDerBase64 = publicKey,
        )
        assertEquals("qqmusic", verified.manifest.pluginId)
        assertEquals(3, verified.manifest.versionCode)
        assertEquals(1, verified.dexFiles.size)

        val manifest = ProviderPackStore.install(context(), pack, publicKey)
        assertEquals("qqmusic", manifest.pluginId)
        val installed = ProviderPackStore.listInstalled(context())
        assertEquals(1, installed.size)
        assertTrue(installed.single().enabled)
        assertTrue(installed.single().filePresent)
        assertEquals("provider-qqmusic-3.pack", installed.single().remoteName)
        assertEquals("provider-qqmusic-3.pack", ProviderPackStore.activeRemoteName(context(), "com.tencent.qqmusic"))

        ProviderPackStore.setEnabled(context(), "qqmusic", false)
        assertFalse(ProviderPackStore.listInstalled(context()).single().enabled)

        ProviderPackStore.delete(context(), "qqmusic")
        assertTrue(ProviderPackStore.listInstalled(context()).isEmpty())
        assertTrue(File(context().filesDir, "provider_packs/provider-qqmusic-3.pack").exists().not())
    }

    @Test
    fun hleCompatiblePackVerifiesAndInstalls() {
        val pair = newKeyPair()
        val publicKey = Base64.getEncoder().encodeToString(pair.public.encoded)
        val pack = buildPack(pair.private, hle = true)
        val verified = ProviderPackVerifier.verify(
            packBytes = pack,
            expectedTargetPackage = "com.tencent.qqmusic",
            coreVersionCode = 302,
            publicKeyDerBase64 = publicKey,
        )
        assertEquals(ProviderPackFlavor.HLE, verified.flavor)
        assertEquals(ProviderPackPolicy.HLE_PLUGIN_API_VERSION, verified.manifest.pluginApiVersion)
        val manifest = ProviderPackStore.install(context(), pack, publicKey)
        assertEquals("qqmusic", manifest.pluginId)
        assertEquals(ProviderPackFlavor.HLE, ProviderPackFiles.flavorOf(manifest))
        assertEquals(1, ProviderPackStore.listInstalled(context()).size)
    }

    @Test
    fun wrongTargetPackageIsRejected() {
        val pair = newKeyPair()
        val publicKey = Base64.getEncoder().encodeToString(pair.public.encoded)
        val pack = buildPack(pair.private)
        assertThrows(IllegalArgumentException::class.java) {
            ProviderPackVerifier.verify(
                packBytes = pack,
                expectedTargetPackage = "com.netease.cloudmusic",
                coreVersionCode = 302,
                publicKeyDerBase64 = publicKey,
            )
        }
    }

    @Test
    fun tamperedDexAndWrongKeyAreRejected() {
        val pair = newKeyPair()
        val publicKey = Base64.getEncoder().encodeToString(pair.public.encoded)
        val valid = buildPack(pair.private)

        // 保持 manifest 与签名不变，替换包内 classes.dex 字节:摘要校验必须失败。
        val entries = LinkedHashMap<String, ByteArray>()
        java.util.zip.ZipInputStream(valid.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes()
                zip.closeEntry()
            }
        }
        entries["classes.dex"] = "tampered".toByteArray()
        val tampered = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zip ->
                entries.forEach { (name, bytes) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
        }.toByteArray()
        assertThrows(IllegalArgumentException::class.java) {
            ProviderPackVerifier.verify(
                packBytes = tampered,
                expectedTargetPackage = "com.tencent.qqmusic",
                coreVersionCode = 302,
                publicKeyDerBase64 = publicKey,
            )
        }

        // 用另一把私钥签出的包不能用固定公钥通过验签。
        val attacker = newKeyPair()
        val forged = buildPack(attacker.private)
        assertThrows(IllegalArgumentException::class.java) {
            ProviderPackVerifier.verify(
                packBytes = forged,
                expectedTargetPackage = "com.tencent.qqmusic",
                coreVersionCode = 302,
                publicKeyDerBase64 = publicKey,
            )
        }
    }

    @Test
    fun unknownPluginOrWrongApiIsRejected() {
        val pair = newKeyPair()
        val publicKey = Base64.getEncoder().encodeToString(pair.public.encoded)
        val unknown = buildPack(pair.private, pluginId = "unknownplayer")
        assertThrows(IllegalArgumentException::class.java) {
            ProviderPackVerifier.verify(
                packBytes = unknown,
                coreVersionCode = 302,
                publicKeyDerBase64 = publicKey,
            )
        }
        val unsupportedTarget = buildPack(
            pair.private,
            targetPackages = listOf("com.kugou.android"),
        )
        assertThrows(IllegalArgumentException::class.java) {
            ProviderPackVerifier.verify(
                packBytes = unsupportedTarget,
                coreVersionCode = 302,
                publicKeyDerBase64 = publicKey,
            )
        }
    }

    @Test
    fun multiDexDigestIsVerified() {
        val pair = newKeyPair()
        val publicKey = Base64.getEncoder().encodeToString(pair.public.encoded)
        val pack = buildPack(pair.private, dexFiles = listOf("one".toByteArray(), "two".toByteArray()))
        val verified = ProviderPackVerifier.verify(
            packBytes = pack,
            coreVersionCode = 302,
            publicKeyDerBase64 = publicKey,
        )
        assertEquals(2, verified.dexFiles.size)
        assertNotNull(verified.packSha256)
    }
}
