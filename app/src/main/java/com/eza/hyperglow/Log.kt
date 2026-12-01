package com.eza.hyperglow

import android.util.Log

object AppLog {
    private const val TAG = "HyperGlow"
    val traceEnabled: Boolean
        get() = DiagnosticLoggingRuntime.enabled

    @JvmStatic
    fun i(area: String, message: String) {
        if (!traceEnabled) return
        Log.i(TAG, "[$area] $message")
        DiagnosticTraceFile.append("I", area, message)
    }
    @JvmStatic
    fun bootstrap(area: String, stage: String) {
        if (!BuildConfig.TRACE_LOGGING_AVAILABLE) return
        runCatching { Log.i(TAG, "[$area] bootstrap=$stage") }
    }
    // w/e 不受 traceEnabled 门控(故障必须留痕),镜像侧由 directory==null 时静默跳过把关。
    @JvmStatic
    @JvmOverloads
    fun w(area: String, message: String, error: Throwable? = null) {
        runCatching { Log.w(TAG, "[$area] $message", error) }
        DiagnosticTraceFile.append("W", area, withError(message, error))
    }
    @JvmStatic
    @JvmOverloads
    fun e(area: String, message: String, error: Throwable? = null) {
        Log.e(TAG, "[$area] $message", error)
        DiagnosticTraceFile.append("E", area, withError(message, error))
    }

    private fun withError(message: String, error: Throwable?): String =
        if (error == null) message else "$message: ${error.javaClass.simpleName}: ${error.message}"
}
