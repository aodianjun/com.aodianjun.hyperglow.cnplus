package com.eza.hyperglow.bridge

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.eza.hyperglow.AppLog
import java.util.concurrent.Executors

class SpicyLyricBridgeService : Service() {
    private val documentExecutor = Executors.newSingleThreadExecutor()
    private var lastStateLogKey = ""
    private var lastDocumentRejection = ""

    private val binder = object : ISpicyLyricBridge.Stub() {
        override fun publishState(state: Bundle?) {
            if (!CallerValidator.isSpotify(this@SpicyLyricBridgeService) || state == null) return
            val accepted = try {
                SpicyBridgeStore.accept(state)
            } catch (error: Exception) {
                AppLog.w(TAG, "Rejected malformed state", error)
                false
            }
            if (!accepted) AppLog.w(TAG, "Rejected stale or invalid state") else logTransition()
        }

        override fun publishDocument(metadata: Bundle?, document: ParcelFileDescriptor?) {
            if (!CallerValidator.isSpotify(this@SpicyLyricBridgeService) ||
                metadata == null || document == null) {
                runCatching { document?.close() }
                return
            }
            val ownedMetadata = try {
                SpicyBridgeDocumentMetadata.from(metadata)
            } catch (error: Exception) {
                runCatching { document.close() }
                AppLog.w(TAG, "Rejected malformed document metadata", error)
                return
            } ?: run {
                runCatching { document.close() }
                AppLog.w(TAG, "Rejected malformed document metadata")
                return
            }
            val arrivalRevision = nextDocumentArrivalRevision()
            try {
                documentExecutor.execute {
                    try {
                        val rejection = try {
                            SpicyBridgeDocumentStore.accept(
                                metadata = ownedMetadata,
                                descriptor = document,
                                arrivalRevision = arrivalRevision
                            )
                        } catch (error: Exception) {
                            AppLog.w(TAG, "Rejected malformed document", error)
                            // 带上 message:requiredXxx 的 "missing $key" 一类信息
                            // 只有在这里才能进拒绝原因,供诊断报告定位缺的是哪个键。
                            "exception ${error.javaClass.simpleName}: ${error.message.orEmpty()}"
                        }
                        if (rejection == null) {
                            AppLog.i(TAG, "Accepted document generation=${ownedMetadata.generation}")
                        } else {
                            logDocumentRejection(rejection)
                        }
                    } finally {
                        runCatching { document.close() }
                    }
                }
            } catch (error: Exception) {
                runCatching { document.close() }
                AppLog.w(TAG, "Document queue rejected", error)
            }
        }

        override fun clearState(producerId: String?, generation: Long) {
            if (!CallerValidator.isSpotify(this@SpicyLyricBridgeService)) return
            SpicyBridgeStore.clear(producerId.orEmpty(), generation)
            SpicyBridgeDocumentStore.clear(producerId.orEmpty(), generation)
        }
    }

    override fun onCreate() {
        super.onCreate()
        // service 会被重建(桥关开、进程内重连),每次重建都补一次授权。
        SpotifyBridgeAccess.grant(this, reason = "bridge_service_create")
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        documentExecutor.shutdownNow()
        super.onDestroy()
    }

    /**
     * 文档到达序号走 [SpicyBridgeDocumentStore] 的进程级计数:service 重建后从 1 重开,
     * 而同一会话已提交的 revision 可能是 7,重放的文档会被当成过期丢弃,整首歌失去计时。
     */
    private fun nextDocumentArrivalRevision(): Long =
        SpicyBridgeDocumentStore.nextArrivalRevision()

    @Synchronized
    private fun logTransition() {
        val state = SpicyBridgeStore.state.value ?: return
        val key = "${state.producerId}:${state.generation}:${state.status}:${state.playing}"
        if (key == lastStateLogKey) return
        lastStateLogKey = key
        AppLog.i(TAG, "Accepted generation=${state.generation} status=${state.status} playing=${state.playing}")
    }

    /**
     * 被拒的文档整首歌不会被重新请求:没有这条日志,"这首歌没歌词"在报告里就是空白。
     * 原因不变时不重复记录,生产者每次 keepalive 重发同一坏文档不会刷屏。
     */
    @Synchronized
    private fun logDocumentRejection(reason: String) {
        if (reason == lastDocumentRejection) return
        lastDocumentRejection = reason
        AppLog.w(TAG, "Rejected document $reason")
    }

    companion object {
        private const val TAG = "SpicyBridgeService"
    }
}
