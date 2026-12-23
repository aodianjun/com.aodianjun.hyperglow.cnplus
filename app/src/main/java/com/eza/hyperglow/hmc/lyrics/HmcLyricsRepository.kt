package com.eza.hyperglow.hmc.lyrics

import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import com.eza.hyperglow.AppLog

/**
 * The track a session is playing, reduced to what a lyric lookup needs.
 *
 * [playbackKey] is what the producer compares to decide a track change; [trackUri] is what
 * [com.eza.hyperglow.producer.LyricSongSnapshot] carries as its session identity.
 */
internal data class HmcTrack(
    val pkg: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val mediaId: String?,
    val trackUri: String,
    val playbackKey: String,
)

/** One resolved lyric, already parsed and filtered. */
internal data class HmcLyrics(
    val lines: List<LyricLine>,
    val source: String,
    val detail: String,
)

/**
 * The lookup chain: AMLL by id -> TTML Hub by id -> local file (file players first) -> the
 * by-name catalogues (QQ / NetEase / Kuwo / KuGou / LrcLib). Every step falls through on a miss;
 * a catalogue that says the song is instrumental ends the search, because it has answered.
 *
 * This is HyperMusicCover's `LyricSource.load` with the SystemUI state removed. The registry,
 * the caches and the parsing are the same; what is gone is `Settings`, `Main`, `Gen` and the
 * Provider-module bridges HyperGlow already has as producers of its own.
 */
internal object HmcLyricsRepository {

    private const val TAG = "HmcLyrics"
    private const val CACHE_MAX = 8

    private val cache = object : LinkedHashMap<String, HmcLyrics>(CACHE_MAX + 1, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, HmcLyrics>?
        ): Boolean = size > CACHE_MAX
    }

    fun cached(track: HmcTrack): HmcLyrics? = synchronized(cache) { cache[track.playbackKey] }

    fun trackOf(controller: MediaController): HmcTrack {
        val metadata = runCatching { controller.metadata }.getOrNull()
        val query = runCatching { NcmLyrics.queryOf(controller) }.getOrNull()
        val title = query?.title()?.takeIf { it.isNotBlank() }
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        val artist = query?.artist()?.takeIf { it.isNotBlank() }
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
        val album = query?.album()?.takeIf { it.isNotBlank() }
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty()
        val duration = query?.durationMs()?.takeIf { it > 0L }
            ?: metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        val mediaId = HmcText.mediaIdOf(controller)
        val key = listOf(controller.packageName, title, artist, album, duration, mediaId)
            .joinToString("|")
        val uri = "hmc:${controller.packageName}:${mediaId ?: "$title|$artist|$duration"}"
        return HmcTrack(
            pkg = controller.packageName,
            title = title,
            artist = artist,
            album = album,
            durationMs = duration,
            mediaId = mediaId,
            trackUri = uri,
            playbackKey = key,
        )
    }

    /** Blocking: the caller is already on a worker. Returns null when nothing timed was found. */
    fun fetch(context: Context, controller: MediaController, track: HmcTrack): HmcLyrics? {
        cached(track)?.let { return it }
        val app = context.applicationContext ?: context
        HmcLyricsCache.lookup(app, track)?.let { raw ->
            val restored = parse(raw.body, raw.translation, raw.roma, raw.source, raw.detail)
            if (restored != null) {
                AppLog.i(TAG, "cache hit ${track.pkg} '${track.title}' -> ${raw.source}")
                remember(track, restored)
                return restored
            }
            HmcLyricsCache.remove(app, track.playbackKey)
        }
        val resolved = lookupSources(context, controller, track) ?: return null
        // 本地文件歌词不持久化：文件本身就在设备上，改了文件不应读到 7 天旧稿。
        if (resolved.raw.source != "local") {
            HmcLyricsCache.store(app, track, resolved.raw)
        }
        remember(track, resolved.parsed)
        return resolved.parsed
    }

    private data class ResolvedLyrics(
        val raw: HmcRawLyrics,
        val parsed: HmcLyrics,
    )

    /**
     * 按原链路顺序逐源尝试；每个候选都先解析校验，失败才落到下一源（与有无持久缓存无关）。
     */
    private fun lookupSources(
        context: Context,
        controller: MediaController,
        track: HmcTrack,
    ): ResolvedLyrics? {
        val dir = AmllDatabase.dirForPackage(track.pkg)
        val id = track.mediaId
        val streaming = isStreaming(track.pkg)

        // A file player's own file outranks every catalogue: it is the lyric the person chose
        // to keep with the recording. A streaming player's file is read only as the last net.
        if (!streaming) {
            local(context, controller)?.let(::resolve)?.let { return it }
        }

        if (dir != null && id != null) {
            AmllDatabase.lookup(dir, id)?.let { body ->
                resolve(HmcRawLyrics(body, null, null, "amll/$dir", id))?.let { return it }
            }
            TtmlHub.lookup(context, dir, id)?.let { body ->
                resolve(HmcRawLyrics(body, null, null, "ttmlhub/$dir", id))?.let { return it }
            }
        }

        val query = runCatching { NcmLyrics.queryOf(controller) }.getOrNull()
        if (query != null) {
            val found = OnlineLyrics.first(track.pkg, query) ?: OnlineLyrics.rest(track.pkg, query)
            if (found != null) {
                val raw = HmcRawLyrics(
                    body = found.body,
                    translation = found.translation,
                    roma = found.roma,
                    source = found.who(),
                    detail = found.id ?: "",
                )
                resolve(raw)?.let { return it }
            }
        }

        if (streaming) {
            local(context, controller)?.let(::resolve)?.let { return it }
        }
        return null
    }

    private fun resolve(raw: HmcRawLyrics): ResolvedLyrics? {
        val parsed = parse(raw.body, raw.translation, raw.roma, raw.source, raw.detail) ?: return null
        return ResolvedLyrics(raw, parsed)
    }

    private fun local(context: Context, controller: MediaController): HmcRawLyrics? {
        val found = runCatching { LocalLyrics.load(context, controller) }.getOrNull() ?: return null
        return HmcRawLyrics(found.body, null, null, "local", found.how ?: found.path ?: "")
    }

    private fun parse(
        body: String?,
        translation: String?,
        roma: String?,
        source: String,
        detail: String,
    ): HmcLyrics? {
        if (body.isNullOrBlank()) return null
        val lines = runCatching { LyricParse.parse(body, translation, roma) }
            .onFailure { AppLog.w(TAG, "parse failed from $source", it) }
            .getOrNull()
            ?: return null
        if (lines.isEmpty()) return null
        val split = runCatching { LyricParse.splitInlineTranslations(lines) }.getOrDefault(lines)
        if (HmcText.placeholderLines(split)) {
            AppLog.i(TAG, "$source: placeholder only, ignored")
            return null
        }
        if (split.none { it.end() > it.start() }) {
            AppLog.i(TAG, "$source: no timing, ignored")
            return null
        }
        return HmcLyrics(split, source, detail)
    }

    private fun remember(track: HmcTrack, lyrics: HmcLyrics) {
        synchronized(cache) { cache[track.playbackKey] = lyrics }
        AppLog.i(
            TAG,
            "${track.pkg} '${track.title}' -> ${lyrics.source} " +
                "(${lyrics.lines.size} lines, ${lyrics.detail})"
        )
    }

    private val STREAMING = arrayOf(
        "com.tencent.qqmusic", "com.netease.cloudmusic", "com.kugou", "cn.kuwo",
        "com.luna.music", "cn.wenyu.bodian", "cmccwm.mobilemusic", "com.apple.android.music",
        "com.spotify.music", "com.google.android.apps.youtube.music",
        "com.google.android.youtube", "tv.danmaku.bili", "com.bilibili", "com.miui.player",
        "com.huawei.music", "com.heytap.music", "com.android.bbkmusic", "com.amazon.mp3",
        "deezer.android.app", "com.aspiro.tidal", "com.soundcloud.android",
    )

    private fun isStreaming(pkg: String?): Boolean {
        if (pkg == null) return false
        if (pkg.contains("meilox")) return true
        return STREAMING.any { pkg.startsWith(it) }
    }
}
