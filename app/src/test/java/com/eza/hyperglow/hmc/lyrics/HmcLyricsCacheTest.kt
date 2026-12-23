package com.eza.hyperglow.hmc.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class HmcLyricsCacheTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun reset() {
        HmcLyricsCache.clear(context)
        HmcLyricsCacheSettings.writeMaxEntries(context, HmcLyricsCacheLimits.DEFAULT_MAX_ENTRIES)
    }

    private fun track(n: Int) = HmcTrack(
        pkg = "com.tencent.qqmusic",
        title = "Song $n",
        artist = "Artist $n",
        album = "Album $n",
        durationMs = 200_000L + n,
        mediaId = "id-$n",
        trackUri = "hmc:com.tencent.qqmusic:id-$n",
        playbackKey = "com.tencent.qqmusic|Song $n|Artist $n|Album $n|${200_000L + n}|id-$n",
    )

    private fun raw(source: String = "QQ Music", body: String = "[00:01.00]line") =
        HmcRawLyrics(
            body = body,
            translation = "[00:01.00]翻译",
            roma = null,
            source = source,
            detail = "song-1",
        )

    @Test
    fun storeLookupRemoveRoundTrip() {
        val t = track(1)
        val payload = raw()
        assertTrue(HmcLyricsCache.store(context, t, payload, nowMs = 10_000L))
        assertEquals(1, HmcLyricsCache.count(context))
        assertTrue(HmcLyricsCache.totalBytes(context) > 0L)

        val restored = HmcLyricsCache.lookup(context, t, nowMs = 11_000L)
        assertNotNull(restored)
        assertEquals(payload, restored)

        val doubled = HmcLyricsCache.lookup(context, t, nowMs = 12_000L)
        assertNotNull(doubled)
        val entry = HmcLyricsCache.listEntries(context).single()
        assertEquals(2, entry.hitCount)
        assertEquals(12_000L, entry.lastUsedAtEpochMs)
        assertEquals("QQ Music", entry.source)
        assertEquals(t.title, entry.title)

        assertTrue(HmcLyricsCache.remove(context, t.playbackKey))
        assertNull(HmcLyricsCache.lookup(context, t, nowMs = 13_000L))
        assertEquals(0, HmcLyricsCache.count(context))
    }

    @Test
    fun expiredEntryIsDropped() {
        val t = track(1)
        assertTrue(HmcLyricsCache.store(context, t, raw(), nowMs = 1_000L))
        val expiredAt = 1_000L + HmcLyricsCacheLimits.MAX_AGE_MS + 1L
        assertNull(HmcLyricsCache.lookup(context, t, nowMs = expiredAt))
        assertEquals(0, HmcLyricsCache.count(context))
    }

    @Test
    fun exceedingLimitEvictsLeastRecentlyUsed() {
        HmcLyricsCacheSettings.writeMaxEntries(context, 10)
        for (n in 0 until 10) {
            assertTrue(HmcLyricsCache.store(context, track(n), raw(), nowMs = 1_000L + n))
        }
        // Touch track 0 so track 1 becomes the oldest unused entry.
        assertNotNull(HmcLyricsCache.lookup(context, track(0), nowMs = 2_000L))
        assertTrue(HmcLyricsCache.store(context, track(10), raw(), nowMs = 2_001L))

        assertEquals(10, HmcLyricsCache.count(context))
        val keys = HmcLyricsCache.listEntries(context).map { it.title }.toSet()
        assertTrue("Song 1" !in keys)
        assertTrue("Song 0" in keys)
        assertTrue("Song 10" in keys)
    }

    @Test
    fun loweringLimitPrunesOldestEntries() {
        HmcLyricsCacheSettings.writeMaxEntries(context, 20)
        for (n in 0 until 12) {
            assertTrue(HmcLyricsCache.store(context, track(n), raw(), nowMs = 1_000L + n))
        }
        assertEquals(12, HmcLyricsCache.count(context))
        HmcLyricsCacheSettings.writeMaxEntries(context, 10)
        assertEquals(2, HmcLyricsCache.prune(context, nowMs = 5_000L))
        assertEquals(10, HmcLyricsCache.count(context))
        val titles = HmcLyricsCache.listEntries(context).map { it.title }.toSet()
        assertFalse("Song 0" in titles)
        assertFalse("Song 1" in titles)
        assertTrue("Song 11" in titles)
    }

    @Test
    fun oversizePayloadIsNotStored() {
        val huge = "x".repeat(HmcLyricsCacheLimits.MAX_RAW_BYTES + 1)
        assertFalse(HmcLyricsCache.store(context, track(1), raw(body = huge), nowMs = 1_000L))
        assertEquals(0, HmcLyricsCache.count(context))
    }
}
