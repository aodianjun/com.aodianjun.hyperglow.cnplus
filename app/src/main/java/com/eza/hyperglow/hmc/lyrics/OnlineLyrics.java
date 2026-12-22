package com.eza.hyperglow.hmc.lyrics;

import com.eza.hyperglow.AppLog;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * The by-name catalogues, in the order HyperLyrics Enhanced asks them, and the one answer taken.
 *
 * Its order is by player: a NetEase player's song is looked for on NetEase first and a QQ
 * Music player's on QQ first, because a player's own catalogue is the one whose entry is that
 * recording; everything else starts with QQ, the bigger catalogue, then NetEase. HyperLyrics
 * Enhanced stops there. This goes on to Kuwo, KuGou and LrcLib, one after another, for a song
 * neither of the two had - with KuGou and Kuwo moved to the front for their own players.
 *
 * The first two are asked together. Both completions feed [LyricSourceRace]: a word-timed answer
 * beats a line-timed one, and within the same kind the earlier catalogue in the order wins -
 * its rank is the score. The earlier catalogue returning word-timed settles immediately; every
 * other case waits for the second catalogue up to the budget, so "逐字优先" does not turn the
 * pick into whichever server answered first. The rest are asked one at a time: this is the path
 * for a song the first two could not place, and it should not spend five requests on every one
 * that could.
 */
public final class OnlineLyrics {

    private OnlineLyrics() {
    }

    enum Src { QQ, NETEASE, KUWO, KUGOU, LRCLIB }

    /** One catalogue's answer, in the shape LyricSource parses. */
    public static final class Found {
        public final Src src;
        public final String id;
        public final String body;
        public final String translation;
        public final String roma;
        public final boolean words;

        Found(Src src, String id, String body, String translation, String roma, boolean words) {
            this.src = src;
            this.id = id;
            this.body = body;
            this.translation = translation;
            this.roma = roma;
            this.words = words;
        }

        int source() {
            switch (src) {
                case QQ:
                    return HmcText.SRC_QQ;
                case NETEASE:
                    return HmcText.SRC_NETEASE;
                case KUWO:
                    return HmcText.SRC_KUWO;
                case KUGOU:
                    return HmcText.SRC_KUGOU;
                default:
                    return HmcText.SRC_LRCLIB;
            }
        }

        public String who() {
            switch (src) {
                case QQ:
                    return "QQ Music";
                case NETEASE:
                    return "NetEase";
                case KUWO:
                    return "Kuwo";
                case KUGOU:
                    return "KuGou";
                default:
                    return "LrcLib";
            }
        }
    }

    /** The order for a player - HyperLyrics Enhanced's first two, then ours. */
    static List<Src> order(String pkg) {
        if ("com.netease.cloudmusic".equals(pkg)) {
            return Arrays.asList(Src.NETEASE, Src.QQ, Src.KUWO, Src.KUGOU, Src.LRCLIB);
        }
        if ("com.kugou.android".equals(pkg) || "com.kugou.android.lite".equals(pkg)) {
            return Arrays.asList(Src.KUGOU, Src.QQ, Src.NETEASE, Src.KUWO, Src.LRCLIB);
        }
        if ("cn.kuwo.player".equals(pkg)) {
            return Arrays.asList(Src.KUWO, Src.QQ, Src.NETEASE, Src.KUGOU, Src.LRCLIB);
        }
        // QQ Music's own and everyone else's: QQ, then NetEase.
        return Arrays.asList(Src.QQ, Src.NETEASE, Src.KUWO, Src.KUGOU, Src.LRCLIB);
    }

    /** The whole lookup's budget, the same as the race it runs in. */
    private static final long BUDGET_MS = 8000L;

    /** The first two in the order, together. Null when neither placed the song. */
    public static Found first(final String pkg, final NcmLyrics.Query q) {
        final List<Src> order = order(pkg);
        final Found[] got = new Found[2];
        final BlockingQueue<Integer> done = new LinkedBlockingQueue<>();
        for (int i = 0; i < 2; i++) {
            final int slot = i;
            HmcText.thread("HmcLyric" + order.get(i), new Runnable() {
                @Override
                public void run() {
                    try {
                        got[slot] = ask(order.get(slot), q);
                    } finally {
                        done.offer(slot);
                    }
                }
            }, () -> done.offer(slot));
        }
        long deadline = android.os.SystemClock.uptimeMillis() + BUDGET_MS;
        boolean[] finished = new boolean[2];
        int finishedCount = 0;
        // 来源顺序即同型分数的排名:靠前 2 分、靠后 1 分。
        final LyricSourceRace<RankedFound> race = new LyricSourceRace<>(
                candidate -> candidate.found.words,
                candidate -> candidate.rank);
        while (finishedCount < 2) {
            long left = deadline - android.os.SystemClock.uptimeMillis();
            if (left <= 0) break;
            Integer slot;
            try {
                slot = done.poll(left, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            if (slot == null) break;
            if (finished[slot]) continue;
            finished[slot] = true;
            finishedCount++;
            if (got[slot] != null) {
                race.offer(new RankedFound(got[slot], 2 - slot));
                RankedFound chosen = race.selected();
                // 最高顺位的逐字结果不会被任何后继替换:提前结束等待。
                if (chosen != null && chosen.found.words && chosen.rank == 2) break;
            }
        }
        RankedFound chosen = race.selected();
        if (chosen != null) return chosen.found;
        // 超时且没有任何答案(两个都失败/尚未返回):沿用旧兜底。
        return got[0] != null ? got[0] : got[1];
    }

    private static final class RankedFound {
        final Found found;
        final int rank;

        RankedFound(Found found, int rank) {
            this.found = found;
            this.rank = rank;
        }
    }

    /** The rest of the order, one at a time. Null when none of them had it. */
    public static Found rest(String pkg, NcmLyrics.Query q) {
        List<Src> order = order(pkg);
        for (int i = 2; i < order.size(); i++) {
            Found f = ask(order.get(i), q);
            if (f != null) return f;
        }
        return null;
    }

    /** Where a catalogue's answer is said to be from, as LyricSource numbers its sources. */
    static int sourceOf(Src src) {
        return new Found(src, null, null, null, null, false).source();
    }

    /** One catalogue's answer for the song, or null. */
    static Found ask(Src src, NcmLyrics.Query q) {
        try {
            switch (src) {
                case QQ: {
                    QqLyrics.Found f = QqLyrics.load(q);
                    return f == null ? null
                            : new Found(src, f.id, f.body, f.translation, f.roma, f.words);
                }
                case NETEASE: {
                    NcmLyrics.Found f = NcmLyrics.load(q);
                    return f == null ? null
                            : new Found(src, f.id, f.body, f.translation, f.roma, f.words);
                }
                case KUWO: {
                    KuwoLyrics.Found f = KuwoLyrics.load(q);
                    return f == null ? null
                            : new Found(src, f.id, f.body, f.translation, f.roma, f.words);
                }
                case KUGOU:
                case LRCLIB: {
                    // A KRC carries its translation and romanisation inside the body.
                    WebLyrics.Found f = WebLyrics.load(q, src == Src.KUGOU, src == Src.LRCLIB);
                    return f == null ? null : new Found(src, f.id, f.body, null, null, f.words);
                }
                default:
                    return null;
            }
        } catch (Throwable t) {
            AppLog.w("HmcLyrics", "[MCLyric] " + src + " failed: " + t);
            return null;
        }
    }

    /** For op ncm: the order, and what QQ Music and Kuwo make of the song. */
    public static String probe(String pkg, NcmLyrics.Query q) {
        StringBuilder sb = new StringBuilder("\n  order: ").append(describe(pkg));
        if (q == null) return sb.toString();
        for (Src s : new Src[]{Src.QQ, Src.KUWO}) {
            Found f = ask(s, q);
            sb.append("\n  ").append(s == Src.QQ ? "QQ Music" : "Kuwo").append(": ");
            if (f == null) {
                sb.append("no match");
                continue;
            }
            List<LyricLine> lines = LyricParse.parse(f.body, f.translation, f.roma);
            int tr = 0;
            for (LyricLine l : lines) if (l.translation != null) tr++;
            sb.append(f.id).append(' ').append(f.words ? "word-timed" : "line-timed").append(' ')
                    .append(lines.size()).append(" lines, ").append(tr).append(" with a translation")
                    .append(f.roma != null ? " (romanised)" : "");
        }
        return sb.toString();
    }

    /** For probes: the order a player's songs are looked for in. */
    static String describe(String pkg) {
        List<String> names = new ArrayList<>();
        for (Src s : order(pkg)) names.add(s.name().toLowerCase(java.util.Locale.ROOT));
        return String.join(">", names);
    }
}
