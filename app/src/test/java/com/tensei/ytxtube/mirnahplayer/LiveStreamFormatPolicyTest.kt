package com.tensei.ytxtube.mirnahplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveStreamFormatPolicyTest {
    @Test fun detectsHlsUrlsIgnoringQueryParams() {
        assertTrue(LiveUrlPolicy.isHlsUrl("http://pro.prince4k.com:7355/live/u/p/1234.m3u8"))
        assertTrue(LiveUrlPolicy.isHlsUrl("http://mac-tv.live:8880/live/u/p/1234.M3U8?token=abc"))
        assertFalse(LiveUrlPolicy.isHlsUrl("http://mac-tv.live:8880/live/u/p/1234.ts"))
        assertFalse(LiveUrlPolicy.isHlsUrl("http://cdn.example.com/stream?format=m3u8.ts"))
    }

    @Test fun rewritesXtreamUrlsBetweenTsAndHlsPreservingQuery() {
        val ts = "http://mac-tv.live:8880/live/user/pass/9876.ts?token=xyz"
        val hls = LiveUrlPolicy.rewriteLiveUrl(ts, LiveFormatKind.HLS)
        assertEquals("http://mac-tv.live:8880/live/user/pass/9876.m3u8?token=xyz", hls)
        assertEquals(ts, LiveUrlPolicy.rewriteLiveUrl(hls, LiveFormatKind.TS))

        val extensionless = "http://cdn.example.com/channel/123"
        assertEquals(extensionless, LiveUrlPolicy.rewriteLiveUrl(extensionless, LiveFormatKind.HLS))
    }

    @Test fun stutterDetectorTriggersAfterThresholdRespectingMinGapAndCooldown() {
        val d = LiveStutterDetector(threshold = 3, windowMs = 45_000L, minGapMs = 3_000L, cooldownMs = 60_000L)
        assertFalse(d.recordStutter(10_000L))
        // Within minGapMs (3s): ignored as duplicate of the same stutter.
        assertFalse(d.recordStutter(11_000L))
        assertFalse(d.recordStutter(15_000L))
        assertTrue(d.recordStutter(25_000L))

        d.noteSwitched(25_000L)
        // Inside cooldown (60s): never triggers a rapid ping-pong switch.
        assertFalse(d.recordStutter(40_000L))
        assertFalse(d.recordStutter(50_000L))
        assertFalse(d.recordStutter(60_000L))
    }
}
