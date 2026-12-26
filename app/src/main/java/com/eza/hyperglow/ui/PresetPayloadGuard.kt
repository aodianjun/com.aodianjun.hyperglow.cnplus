package com.eza.hyperglow.ui

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 预设 JSON 的值级安全门禁。
 *
 * 不维护「允许哪些键」的表：新增设置项/新版本字段自动放行，预设才能跨版本继续可用。
 * 这里只递归检查字符串值里是否出现越界执行特征（root/shell、进程执行、动态加载、
 * 下载后执行、JavaScript URL 等）。JSON 本身不能执行，真正危险的是这些值被下游当成
 * 命令、类名或代码使用；在解析/应用/上传的入口统一拦住，避免云端预设把执行能力带进来。
 */
internal object PresetPayloadGuard {
    private val dangerousPatterns = listOf(
        // `su -c` / `su 0` / `su root`；不匹配拼音里的 suàn 等。
        Regex("""(?i)(?:^|[;&|`\s])su\s+(?:--?[A-Za-z][A-Za-z-]*|0|root)\b"""),
        Regex("""(?i)(?:^|[;&|`\s])(?:sudo|nsenter|ksu|doas)\s+"""),
        Regex("""/data/adb/|/system/(?:x)?bin/su\b|/sbin/su\b|/debug_ramdisk/su\b"""),
        Regex("""(?i)Runtime\s*\.\s*getRuntime\s*\(\s*\)\s*\.\s*exec"""),
        Regex("""(?i)\bProcessBuilder\s*\("""),
        Regex("""(?i)\b(?:DexClassLoader|PathClassLoader|InMemoryDexClassLoader|BaseDexClassLoader)\b"""),
        Regex("""(?i)System\s*\.\s*load(?:Library)?\s*\("""),
        Regex(
            """(?i)\b(?:curl|wget)\b[^\n|]{0,200}\|\s*""" +
                """(?:sudo\s+)?(?:sh|bash|zsh|python[0-9.]*|perl|ruby|node|php)\b"""
        ),
        Regex(
            """(?i)\bbase64\s+(?:-d|--decode)\b[^\n|]{0,120}\|\s*""" +
                """(?:sudo\s+)?(?:sh|bash|zsh|python[0-9.]*|perl|ruby|node|php)\b"""
        ),
        Regex(
            """(?i)\b(?:Invoke-Expression|iex)\b[^\r\n]{0,240}""" +
                """(?:DownloadString|DownloadFile|Invoke-WebRequest|Net\.WebClient|\biwr\b|\bcurl\b|\bwget\b)"""
        ),
        Regex("""(?i)\bjavascript\s*:""")
    )

    /** 返回第一个危险值所在的路径；安全载荷返回 null。 */
    fun violation(payload: JsonObject): String? = scan(payload, "$")

    private fun scan(element: JsonElement, path: String): String? = when (element) {
        is JsonObject -> element.entries.firstNotNullOfOrNull { (key, value) ->
            scan(value, "$path.$key")
        }
        is JsonArray -> element.indices.firstNotNullOfOrNull { index ->
            scan(element[index], "$path[$index]")
        }
        is JsonPrimitive -> if (!element.isString) {
            null
        } else {
            dangerousPatterns.firstOrNull { it.containsMatchIn(element.content) }
                ?.let { "$path contains executable payload pattern" }
        }
    }
}
