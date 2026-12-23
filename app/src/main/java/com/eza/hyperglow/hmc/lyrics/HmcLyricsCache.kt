package com.eza.hyperglow.hmc.lyrics

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.eza.hyperglow.AppLog

/**
 * 原始歌词载荷（未解析）。持久缓存保存这一层，命中后重新走 [LyricParse]：
 * 避免序列化逐字/对唱/翻译的复杂行模型，也让解析器升级自动作用于旧缓存。
 */
internal data class HmcRawLyrics(
    val body: String,
    val translation: String?,
    val roma: String?,
    val source: String,
    val detail: String,
)

/** 缓存管理页展示的一条记录（不含正文，列表查询不搬运大字符串）。 */
internal data class HmcLyricsCacheEntry(
    val playbackKey: String,
    val pkg: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val source: String,
    val detail: String,
    val sizeBytes: Long,
    val updatedAtEpochMs: Long,
    val lastUsedAtEpochMs: Long,
    val hitCount: Int,
)

internal object HmcLyricsCacheLimits {
    const val DEFAULT_MAX_ENTRIES = 100
    const val MIN_MAX_ENTRIES = 10
    const val MAX_MAX_ENTRIES = 1000
    /** 设置页可选的缓存条数上限。 */
    val UI_OPTIONS = listOf(20, 50, 100, 200, 500)
    /** 在线歌词会更新，缓存 7 天后重新取词。 */
    const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
    /** 单条持久缓存的正文上限，避免异常超长文档把数据库撑大。 */
    const val MAX_RAW_BYTES = 512 * 1024

    fun clamp(value: Int): Int = value.coerceIn(MIN_MAX_ENTRIES, MAX_MAX_ENTRIES)
}

internal object HmcLyricsCacheSettings {
    private const val PREFS = "hmc_lyrics_cache"
    private const val KEY_MAX_ENTRIES = "max_entries"

    fun readMaxEntries(context: Context): Int {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return HmcLyricsCacheLimits.clamp(
            prefs.getInt(KEY_MAX_ENTRIES, HmcLyricsCacheLimits.DEFAULT_MAX_ENTRIES)
        )
    }

    fun writeMaxEntries(context: Context, value: Int) {
        val normalized = HmcLyricsCacheLimits.clamp(value)
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_MAX_ENTRIES, normalized)
            .apply()
    }
}

/**
 * HMC 在线取词的持久缓存（SQLite）。
 *
 * 与 [HmcLyricsRepository] 原有的 8 条内存 LRU 互补：进程被杀/重启后仍能命中上次取到的
 * 歌词，减少整首重取；管理页可查看占用、单条删除、清空及调整条数上限。
 * 负结果不入库（曲库补词后应能立即取到）；本地文件歌词不持久化（避免文件变化后读旧稿）。
 */
internal object HmcLyricsCache {
    private const val TAG = "HmcLyricsCache"
    private const val DB_NAME = "hmc_lyrics_cache.db"
    private const val DB_VERSION = 1
    private const val TABLE = "hmc_lyrics_cache"

    private const val COL_KEY = "playback_key"
    private const val COL_PKG = "pkg"
    private const val COL_TITLE = "title"
    private const val COL_ARTIST = "artist"
    private const val COL_ALBUM = "album"
    private const val COL_DURATION = "duration_ms"
    private const val COL_SOURCE = "source"
    private const val COL_DETAIL = "detail"
    private const val COL_BODY = "body"
    private const val COL_TRANSLATION = "translation"
    private const val COL_ROMA = "roma"
    private const val COL_SIZE = "size_bytes"
    private const val COL_UPDATED = "updated_at"
    private const val COL_LAST_USED = "last_used_at"
    private const val COL_HIT_COUNT = "hit_count"

    @Volatile
    private var helper: DbHelper? = null

    private class DbHelper(context: Context) : SQLiteOpenHelper(
        context.applicationContext ?: context,
        DB_NAME,
        null,
        DB_VERSION
    ) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE $TABLE (
                    $COL_KEY TEXT NOT NULL PRIMARY KEY,
                    $COL_PKG TEXT NOT NULL,
                    $COL_TITLE TEXT NOT NULL,
                    $COL_ARTIST TEXT NOT NULL,
                    $COL_ALBUM TEXT NOT NULL,
                    $COL_DURATION INTEGER NOT NULL,
                    $COL_SOURCE TEXT NOT NULL,
                    $COL_DETAIL TEXT NOT NULL,
                    $COL_BODY TEXT NOT NULL,
                    $COL_TRANSLATION TEXT,
                    $COL_ROMA TEXT,
                    $COL_SIZE INTEGER NOT NULL,
                    $COL_UPDATED INTEGER NOT NULL,
                    $COL_LAST_USED INTEGER NOT NULL,
                    $COL_HIT_COUNT INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX idx_hmc_cache_updated ON $TABLE ($COL_UPDATED)")
            db.execSQL("CREATE INDEX idx_hmc_cache_last_used ON $TABLE ($COL_LAST_USED)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS $TABLE")
            onCreate(db)
        }
    }

    private fun helper(context: Context): DbHelper {
        helper?.let { return it }
        return synchronized(this) {
            helper ?: DbHelper(context).also { helper = it }
        }
    }

    @Synchronized
    fun lookup(
        context: Context,
        track: HmcTrack,
        nowMs: Long = System.currentTimeMillis()
    ): HmcRawLyrics? {
        val db = helper(context).writableDatabase
        val cutoff = nowMs - HmcLyricsCacheLimits.MAX_AGE_MS
        var raw: HmcRawLyrics? = null
        var expired = false
        var previousHits = 0
        db.beginTransaction()
        try {
            db.query(
                TABLE,
                arrayOf(
                    COL_BODY, COL_TRANSLATION, COL_ROMA, COL_SOURCE, COL_DETAIL,
                    COL_UPDATED, COL_HIT_COUNT
                ),
                "$COL_KEY = ?",
                arrayOf(track.playbackKey),
                null,
                null,
                null,
                "1"
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    val updatedAt = cursor.getLong(5)
                    if (updatedAt < cutoff) {
                        expired = true
                    } else {
                        previousHits = cursor.getInt(6)
                        raw = HmcRawLyrics(
                            body = cursor.getString(0),
                            translation = cursor.getStringOrNull(1),
                            roma = cursor.getStringOrNull(2),
                            source = cursor.getString(3),
                            detail = cursor.getString(4)
                        )
                    }
                }
            }
            if (expired) {
                db.delete(TABLE, "$COL_KEY = ?", arrayOf(track.playbackKey))
            } else if (raw != null) {
                val values = ContentValues().apply {
                    put(COL_LAST_USED, nowMs)
                    put(COL_HIT_COUNT, previousHits + 1)
                }
                db.update(TABLE, values, "$COL_KEY = ?", arrayOf(track.playbackKey))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return if (expired) null else raw
    }

    /**
     * 写入一条原始歌词并裁剪过期/超出上限的旧条目。
     * @return 写入成功返回 true；超过单条大小上限或写入异常返回 false。
     */
    @Synchronized
    fun store(
        context: Context,
        track: HmcTrack,
        raw: HmcRawLyrics,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val rawSize = rawSizeBytes(raw)
        if (rawSize > HmcLyricsCacheLimits.MAX_RAW_BYTES) {
            AppLog.w(TAG, "skip store: raw payload too large (${rawSize}B) '${track.title}'")
            return false
        }
        return runCatching {
            val db = helper(context).writableDatabase
            db.beginTransaction()
            try {
                db.delete(
                    TABLE,
                    "$COL_UPDATED < ?",
                    arrayOf((nowMs - HmcLyricsCacheLimits.MAX_AGE_MS).toString())
                )
                val values = ContentValues().apply {
                    put(COL_KEY, track.playbackKey)
                    put(COL_PKG, track.pkg)
                    put(COL_TITLE, track.title)
                    put(COL_ARTIST, track.artist)
                    put(COL_ALBUM, track.album)
                    put(COL_DURATION, track.durationMs)
                    put(COL_SOURCE, raw.source)
                    put(COL_DETAIL, raw.detail)
                    put(COL_BODY, raw.body)
                    put(COL_TRANSLATION, raw.translation)
                    put(COL_ROMA, raw.roma)
                    put(COL_SIZE, rawSize)
                    put(COL_UPDATED, nowMs)
                    put(COL_LAST_USED, nowMs)
                    put(COL_HIT_COUNT, 0)
                }
                db.insertWithOnConflict(TABLE, null, values, SQLiteDatabase.CONFLICT_REPLACE)
                trimToLimit(db, HmcLyricsCacheSettings.readMaxEntries(context))
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            AppLog.i(
                TAG,
                "stored ${track.pkg} '${track.title}' -> ${raw.source} (${rawSize}B)"
            )
            true
        }.onFailure { AppLog.w(TAG, "store failed for '${track.title}'", it) }.getOrDefault(false)
    }

    @Synchronized
    fun remove(context: Context, playbackKey: String): Boolean = runCatching {
        val deleted = helper(context).writableDatabase.delete(
            TABLE,
            "$COL_KEY = ?",
            arrayOf(playbackKey)
        )
        deleted > 0
    }.getOrDefault(false)

    @Synchronized
    fun clear(context: Context) {
        runCatching {
            helper(context).writableDatabase.delete(TABLE, null, null)
        }.onFailure { AppLog.w(TAG, "clear failed", it) }
    }

    /** 设置上限变化或整理时调用：清过期并删掉最久未用的多余条目。 */
    @Synchronized
    fun prune(context: Context, nowMs: Long = System.currentTimeMillis()): Int = runCatching {
        val db = helper(context).writableDatabase
        var removed = 0
        db.beginTransaction()
        try {
            removed += db.delete(
                TABLE,
                "$COL_UPDATED < ?",
                arrayOf((nowMs - HmcLyricsCacheLimits.MAX_AGE_MS).toString())
            )
            removed += trimToLimit(db, HmcLyricsCacheSettings.readMaxEntries(context))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        removed
    }.getOrDefault(0)

    @Synchronized
    fun listEntries(context: Context): List<HmcLyricsCacheEntry> = runCatching {
        val db = helper(context).readableDatabase
        val result = ArrayList<HmcLyricsCacheEntry>()
        db.query(
            TABLE,
            arrayOf(
                COL_KEY, COL_PKG, COL_TITLE, COL_ARTIST, COL_ALBUM, COL_DURATION,
                COL_SOURCE, COL_DETAIL, COL_SIZE, COL_UPDATED, COL_LAST_USED, COL_HIT_COUNT
            ),
            null,
            null,
            null,
            null,
            "$COL_UPDATED DESC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(
                    HmcLyricsCacheEntry(
                        playbackKey = cursor.getString(0),
                        pkg = cursor.getString(1),
                        title = cursor.getString(2),
                        artist = cursor.getString(3),
                        album = cursor.getString(4),
                        durationMs = cursor.getLong(5),
                        source = cursor.getString(6),
                        detail = cursor.getString(7),
                        sizeBytes = cursor.getLong(8),
                        updatedAtEpochMs = cursor.getLong(9),
                        lastUsedAtEpochMs = cursor.getLong(10),
                        hitCount = cursor.getInt(11)
                    )
                )
            }
        }
        result
    }.getOrDefault(emptyList())

    @Synchronized
    fun totalBytes(context: Context): Long = runCatching {
        val db = helper(context).readableDatabase
        db.rawQuery("SELECT COALESCE(SUM($COL_SIZE), 0) FROM $TABLE", null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        }
    }.getOrDefault(0L)

    @Synchronized
    fun count(context: Context): Int = runCatching {
        DatabaseUtils.queryNumEntries(helper(context).readableDatabase, TABLE).toInt()
    }.getOrDefault(0)

    private fun trimToLimit(db: SQLiteDatabase, limit: Int): Int {
        val safeLimit = limit.coerceAtLeast(1)
        val count = DatabaseUtils.queryNumEntries(db, TABLE)
        if (count <= safeLimit) return 0
        val excess = (count - safeLimit).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val keys = ArrayList<String>(excess)
        db.query(
            TABLE,
            arrayOf(COL_KEY),
            null,
            null,
            null,
            null,
            "$COL_LAST_USED ASC, $COL_UPDATED ASC",
            excess.toString()
        ).use { cursor ->
            while (cursor.moveToNext()) keys.add(cursor.getString(0))
        }
        if (keys.isEmpty()) return 0
        val placeholders = keys.joinToString(",") { "?" }
        return db.delete(TABLE, "$COL_KEY IN ($placeholders)", keys.toTypedArray())
    }

    private fun rawSizeBytes(raw: HmcRawLyrics): Long {
        var total = 0L
        total += raw.body.toByteArray(Charsets.UTF_8).size
        total += raw.translation?.toByteArray(Charsets.UTF_8)?.size ?: 0
        total += raw.roma?.toByteArray(Charsets.UTF_8)?.size ?: 0
        total += raw.source.toByteArray(Charsets.UTF_8).size
        total += raw.detail.toByteArray(Charsets.UTF_8).size
        return total
    }

    private fun Cursor.getStringOrNull(index: Int): String? =
        if (isNull(index)) null else getString(index)
}
