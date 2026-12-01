package com.eza.hyperglow.hmc.lyrics;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The AMLL community TTML database, looked up by the playing platform's own song id.
 *
 * Ported from HyperMusicCover's {@code LyricSource} mirror race. The database is four GitHub
 * mirrors of the same file; this asks all four at once and keeps the first body that arrives,
 * because a chain of four mirrors on this network is a minute-long worst case for a song that
 * one of them had all along.
 */
public final class AmllDatabase {

    private AmllDatabase() {
    }

    private static final String[][] MIRRORS = {
            {"raw", "https://raw.githubusercontent.com/amll-dev/amll-ttml-db/main/%s/%s.ttml"},
            {"jsdelivr", "https://cdn.jsdelivr.net/gh/amll-dev/amll-ttml-db@main/%s/%s.ttml"},
            {"ghfast", "https://ghfast.top/https://raw.githubusercontent.com/amll-dev/amll-ttml-db/main/%s/%s.ttml"},
            {"gitmirror", "https://raw.gitmirror.com/amll-dev/amll-ttml-db/main/%s/%s.ttml"},
    };

    private static final long BUDGET_MS = 12_000L;
    private static final int CACHE_MAX = 8;

    private static final ExecutorService POOL = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "HmcAmll");
        t.setDaemon(true);
        return t;
    });

    private static final Map<String, String> HITS =
            new LinkedHashMap<String, String>(CACHE_MAX + 1, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                    return size() > CACHE_MAX;
                }
            };

    private static final Map<String, Boolean> MISSES =
            new LinkedHashMap<String, Boolean>(CACHE_MAX + 1, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > CACHE_MAX;
                }
            };

    /**
     * The one directory this player's ids belong in, or null. An id is only meaningful inside
     * its own platform's namespace; asking another directory can return a real, unrelated lyric.
     */
    public static String dirForPackage(String pkg) {
        if (pkg == null) return null;
        if (pkg.startsWith("com.apple.android.music")) return "am-lyrics";
        if (pkg.startsWith("com.spotify.music")) return "spotify-lyrics";
        if (pkg.startsWith("com.tencent.qqmusic")) return "qq-lyrics";
        if (pkg.startsWith("com.netease.cloudmusic") || pkg.contains("meilox")) return "ncm-lyrics";
        return null;
    }

    /** The TTML body, or null when the database is known not to have it. Blocking. */
    public static String lookup(String dir, String id) {
        if (dir == null || id == null || id.isEmpty()) return null;
        String key = dir + '/' + id;
        synchronized (HITS) {
            String hit = HITS.get(key);
            if (hit != null) return hit;
        }
        synchronized (MISSES) {
            if (MISSES.containsKey(key)) return null;
        }
        String body = race(dir, id);
        synchronized (HITS) {
            if (body != null) HITS.put(key, body);
            else MISSES.put(key, Boolean.TRUE);
        }
        return body;
    }

    private static String race(String dir, String id) {
        BlockingQueue<String> done = new LinkedBlockingQueue<>();
        AtomicInteger left = new AtomicInteger(MIRRORS.length);
        for (String[] mirror : MIRRORS) {
            final String url = String.format(mirror[1], dir, id);
            final String tag = "HmcAmll/" + mirror[0];
            POOL.execute(() -> {
                try {
                    String body = Http.get(url, tag).body;
                    if (body != null && !body.isEmpty()) done.offer(body);
                } catch (Throwable ignored) {
                    // A mirror that fails is simply not the answer; the other three still are.
                } finally {
                    left.decrementAndGet();
                }
            });
        }
        long deadline = android.os.SystemClock.uptimeMillis() + BUDGET_MS;
        while (true) {
            long leftMs = deadline - android.os.SystemClock.uptimeMillis();
            if (leftMs <= 0) return null;
            try {
                String body = done.poll(Math.min(leftMs, 250L), TimeUnit.MILLISECONDS);
                if (body != null) return body;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
            if (left.get() == 0) {
                // All four have finished; one last non-blocking drain catches a body offered
                // between the poll timeout and the counter check.
                return done.poll();
            }
        }
    }
}
