package dev.chethiya.orbit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShortTextTest {
    @Test fun tagsAreDropped() {
        assertEquals("Night drive", ShortText.title("Night drive #fyp #cars @someone https://t.co/abc"))
        assertEquals("Night drive 🔥", ShortText.title("Night drive 🔥 #fyp"))
    }
    @Test fun onlyTagsKeepsTheFirstTwo() =
        assertEquals("blackclover Asta", ShortText.title("#blackclover #Asta #Yuno #Rating #fypppppppppppp"))
    @Test fun realNumbersAndNamesStay() {
        assertEquals("The #1 trick in C# & F#", ShortText.title("The #1 trick in C# & F#"))
        assertEquals("Sunset", ShortText.title("Sunset #beach (3 Photos)"))
    }
    @Test fun longTitlesAreCutAtAWord() {
        val s = ShortText.title("Big Buck Bunny 60fps 4K - Official Blender Foundation Short Film")
        assertEquals("Big Buck Bunny 60fps 4K - Official…", s)
    }
    @Test fun emojiAreNeverSplit() {
        val s = ShortText.title("🔥".repeat(60))
        assertTrue(s.endsWith("🔥…"))
        assertFalse(Character.isHighSurrogate(s[s.length - 2]))
    }
    @Test fun emptyFallsBack() = assertEquals("TikTok video", ShortText.title("", fallback = "TikTok video"))
    @Test fun errorsAreOneShortLine() {
        listOf("HTTP Error 403: Forbidden", "[Instagram] login", "timed out", "wechat channels", "Sign in to confirm you're not a bot",
            "Unsupported URL", "HTTP Error 429", "drm protected", "requested format is not available", "").forEach {
            val s = ShortText.error(ErrorText.friendly(it))
            assertTrue(s, s.length in 8..48)
        }
        assertEquals("Sign in to Instagram first", ShortText.error(ErrorText.friendly("[Instagram] login required")))
    }
}

class ProgressTest {
    @Test fun pictureAndSoundAreOneProgress() {
        val y = YtProgress()
        y.line("[info] abc: Downloading 1 format(s): 137+140")
        y.line("[download] Destination: a [x].f137.mp4")
        assertTrue(y.line("[download]  50.0% of 10.00MiB at 1.00MiB/s ETA 00:05"))
        assertEquals(46.0, y.percent, 0.01)
        y.line("[download] 100% of 10.00MiB in 00:10")
        y.line("[download] Destination: a [x].f140.m4a")
        y.line("[download]   0.0% of 1.00MiB at 1.00MiB/s ETA 00:01")
        assertEquals(92.0, y.percent, 0.01)
        y.line("[download] 100% of 1.00MiB in 00:01")
        assertEquals(100.0, y.percent, 0.01)
    }
    @Test fun piecesAreCountedNotGuessed() {
        val y = YtProgress()
        y.line("[download] Destination: a [x].mp4")
        y.line("[download] 100.0% of ~   2.00KiB at  2.38MiB/s ETA Unknown (frag 0/200)")
        assertEquals(0.0, y.percent, 0.01)
        y.line("[download]  99.0% of ~ 260.00MiB at  2.38MiB/s ETA 00:05 (frag 50/200)")
        assertEquals(25.0, y.percent, 0.01)
    }
    @Test fun subtitlesDoNotCount() {
        val y = YtProgress()
        y.line("[download] Destination: a [x].en.vtt")
        assertFalse(y.line("[download] 100% of 10.00KiB in 00:00"))
        y.line("[download] Destination: a [x].mp4")
        y.line("[download]  10.0% of 10.00MiB at 1.00MiB/s ETA 00:05")
        assertEquals(10.0, y.percent, 0.01)
    }
    @Test fun speedFollowsTheConnection() {
        val m = SpeedMeter()
        m.sample(0, 0); m.sample(1_000_000, 1000)
        assertEquals(1_000_000.0, m.bytesPerSec, 1.0)
        for (i in 2..20) m.sample(1_000_000L + (i - 1) * 100_000L, i * 1000L)
        assertTrue(m.bytesPerSec < 150_000)
    }
}
