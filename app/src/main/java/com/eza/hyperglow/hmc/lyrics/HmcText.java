package com.eza.hyperglow.hmc.lyrics;

import android.media.MediaMetadata;
import android.media.session.MediaController;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Small helpers the ported HyperMusicCover lyric sources used to borrow from
 * {@code com.os4.musiccover.LyricSource}. Kept together so the port does not drag that
 * class (and its SystemUI state) into HyperGlow.
 */
public final class HmcText {

    private HmcText() {
    }

    // The SRC_* numbering is HyperMusicCover's; only the values the ported sources use are
    // kept. They are diagnostic labels, not protocol values.
    static final int SRC_NONE = 0;
    static final int SRC_DATABASE = 2;
    static final int SRC_NETEASE = 3;
    static final int SRC_KUGOU = 4;
    static final int SRC_LRCLIB = 5;
    static final int SRC_QQ = 8;
    static final int SRC_KUWO = 9;
    static final int SRC_HUB = 10;

    /**
     * The song id, if the session is publishing one. Only an all-digit MEDIA_ID is taken:
     * players also put internal uris there, which no catalogue can use.
     */
    static String mediaIdOf(MediaController c) {
        if (c == null) return null;
        try {
            MediaMetadata md = c.getMetadata();
            if (md == null) return null;
            String id = md.getString(MediaMetadata.METADATA_KEY_MEDIA_ID);
            if (id == null || id.isEmpty()) return null;
            for (int i = 0; i < id.length(); i++) {
                if (!Character.isDigit(id.charAt(i))) return null;
            }
            return id;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Starts a daemon worker; onReject runs only if the thread could not be created. */
    static void thread(String name, Runnable body, Runnable onReject) {
        try {
            Thread t = new Thread(body, name);
            t.setDaemon(true);
            t.start();
        } catch (Throwable t) {
            onReject.run();
        }
    }

    /** Timing and metadata tags alike: what is left of a line is what would be sung. */
    private static final Pattern TAGS = Pattern.compile("\\[[^\\]]*\\]|<[^>]*>");

    /** "作词: ...", "Composer：...": a short name for a role, then a colon. */
    private static final Pattern CREDIT = Pattern.compile("^[^:：]{1,16}[:：]");

    private static final String[] PLACEHOLDERS = {
            "暂无歌词", "没有歌词", "未找到歌词", "歌词加载中", "正在加载歌词", "纯音乐",
            "no lyrics", "no lyric", "lyrics not found", "instrumental",
    };

    static boolean placeholder(String text) {
        if (text == null) return false;
        boolean any = false;
        int from = 0;
        while (from <= text.length()) {
            int nl = text.indexOf('\n', from);
            String line = nl < 0 ? text.substring(from) : text.substring(from, nl);
            from = (nl < 0 ? text.length() : nl) + 1;
            String s = TAGS.matcher(line).replaceAll("").trim();
            if (s.isEmpty()) continue;
            any = true;
            if (!isPlaceholder(s)) return false;
        }
        return any;
    }

    /** Every line a placeholder or a credit, and at least one a placeholder. */
    public static boolean placeholderLines(List<LyricLine> lines) {
        boolean any = false;
        for (LyricLine l : lines) {
            String s = l.text == null ? "" : l.text.trim();
            if (s.isEmpty() || CREDIT.matcher(s).find()) continue;
            if (!isPlaceholder(s)) return false;
            any = true;
        }
        return any;
    }

    private static boolean isPlaceholder(String line) {
        String s = line.toLowerCase();
        for (String p : PLACEHOLDERS) {
            if (s.contains(p)) return true;
        }
        return false;
    }
}
