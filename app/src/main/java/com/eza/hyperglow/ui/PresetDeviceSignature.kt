package com.eza.hyperglow.ui

import android.content.Context
import com.eza.hyperglow.diagnostics.DiagnosticRootProcessRunner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.util.Locale

/**
 * 匿名上传的设备签名来源。
 *
 * 通过 root 读取一组稳定的硬件/系统标识，在**本机**归一化后做 SHA-256；只把哈希发给 Hub，
 * 原始序列号、Android ID 等不会离开设备。Hub 再用服务端密钥对哈希做 HMAC，得到最终的
 * 设备签名并写入云端清单。设备码不变时签名不变；清除应用数据不会影响已缓存的哈希，
 * 但 root 不可用时无法生成签名，匿名上传会被拒绝。
 *
 * 这里有意不把 Build.VERSION / build fingerprint 等随 OTA 变化的字段纳入，避免系统升级后
 * 签名漂移。
 */
internal object PresetDeviceSignature {
    private const val TIMEOUT_MS = 5_000L

    /**
     * 只读取稳定性较高的字段；任意一项为空/unknown 时跳过。Android ID 作为没有硬件序列号
     * 时的兜底（恢复出厂会变，但应用升级/覆盖安装不变）。
     */
    private val COLLECT_COMMAND = """
        /system/bin/getprop ro.serialno
        /system/bin/getprop ro.boot.serialno
        /system/bin/getprop ro.product.model
        /system/bin/getprop ro.product.device
        /system/bin/getprop ro.product.board
        /system/bin/getprop ro.soc.model
        /system/bin/getprop ro.hardware
        /system/bin/cat /sys/devices/soc0/serial_number 2>/dev/null
        /system/bin/cat /sys/devices/system/cpu/cpu0/regs/identification 2>/dev/null
        /system/bin/settings get secure android_id
    """.trimIndent()

    suspend fun deviceCodeHash(context: Context): String? = withContext(Dispatchers.IO) {
        PresetHubPreferences.cachedDeviceCodeHash(context)?.let { return@withContext it }
        val result = DiagnosticRootProcessRunner.run(COLLECT_COMMAND, TIMEOUT_MS)
        if (result.timedOut || result.exitCode != 0) return@withContext null
        val normalized = normalizeDeviceCode(result.output)
        if (normalized.isBlank()) return@withContext null
        val hash = sha256Hex(normalized)
        PresetHubPreferences.updateDeviceCodeHash(context, hash)
        hash
    }

    /** 纯函数：过滤 root 命令输出里的空值/错误行，保留稳定字段。 */
    internal fun normalizeDeviceCode(output: String): String = output.lines()
        .map { it.trim() }
        .filter { line ->
            if (line.isEmpty()) return@filter false
            val lower = line.lowercase()
            lower !in IGNORED_VALUES &&
                !lower.startsWith("cat:") &&
                !lower.contains("no such file") &&
                !lower.contains("permission denied") &&
                !lower.contains("not found")
        }
        .joinToString("\n")

    internal fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { String.format(Locale.ROOT, "%02x", it) }

    private val IGNORED_VALUES = setOf(
        "unknown",
        "null",
        "error",
        "denied",
        "permission denied",
        "not found",
        "no such file or directory"
    )
}
