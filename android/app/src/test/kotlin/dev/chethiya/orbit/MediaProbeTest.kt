package dev.chethiya.orbit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Reading FFmpeg's description of a file: this is how Orbit spots Opus sound that would go silent in WhatsApp. */
class MediaProbeTest {

    private fun ffmpegOutput(video: String?, audio: String?) = buildString {
        appendLine("Input #0, mov,mp4,m4a,3gp,3g2,mj2, from 'clip.mp4':")
        appendLine("  Duration: 00:01:05.50, start: 0.000000, bitrate: 2400 kb/s")
        if (video != null) appendLine("  Stream #0:0[0x1](und): Video: $video")
        if (audio != null) appendLine("  Stream #0:1[0x2](und): Audio: $audio")
    }

    @Test fun h264WithAacIsShareReady() {
        val p = MediaTools.parseProbe(ffmpegOutput(
            "h264 (High) (avc1 / 0x31637661), yuv420p(tv, bt709, progressive), 1920x1080 [SAR 1:1 DAR 16:9], 2200 kb/s, 29.97 fps, 29.97 tbr",
            "aac (LC) (mp4a / 0x6134706D), 44100 Hz, stereo, fltp, 128 kb/s"))
        assertNotNull(p)
        p!!
        assertEquals("h264", p.vcodec)
        assertEquals("aac", p.acodec)
        assertEquals("yuv420p", p.pixFmt)
        assertEquals(1920, p.width)
        assertEquals(1080, p.height)
        assertEquals(65.5, p.durationSec, 0.01)
        assertEquals(29.97, p.fps, 0.01)
        assertTrue(p.shareReady)
        assertEquals("H.264", p.codecLabel)
    }

    @Test fun opusSoundIsNotShareReady() {
        val p = MediaTools.parseProbe(ffmpegOutput(
            "h264 (High) (avc1 / 0x31637661), yuv420p(progressive), 1280x720, 1500 kb/s, 30 fps, 30 tbr",
            "opus (Opus / 0x7375704F), 48000 Hz, stereo, fltp, 128 kb/s"))!!
        assertEquals("opus", p.acodec)
        assertFalse("Opus inside MP4 goes silent in WhatsApp", p.shareReady)
    }

    @Test fun vp9AndAv1AreDetected() {
        val vp9 = MediaTools.parseProbe(ffmpegOutput("vp9 (Profile 0) (vp09 / 0x39307076), yuv420p(tv, bt709), 3840x2160, 60 fps", "aac (LC), 48000 Hz, stereo"))!!
        assertEquals("vp9", vp9.vcodec)
        assertEquals(2160, vp9.height)
        assertFalse(vp9.shareReady)
        val av1 = MediaTools.parseProbe(ffmpegOutput("av1 (libdav1d) (Main) (av01 / 0x31307661), yuv420p(tv, bt709), 7680x4320, 59.94 fps", "aac (LC), 48000 Hz"))!!
        assertEquals("AV1", av1.codecLabel)
        assertEquals(7680, av1.width)
    }

    @Test fun tenBitH264IsNotShareReady() {
        val p = MediaTools.parseProbe(ffmpegOutput("h264 (High 10), yuv420p10le(tv), 1920x1080, 30 fps", "aac (LC), 48000 Hz"))!!
        assertEquals("yuv420p10le", p.pixFmt)
        assertFalse(p.shareReady)
    }

    @Test fun videoWithoutSound() {
        val p = MediaTools.parseProbe(ffmpegOutput("h264 (Main), yuv420p, 640x360, 25 fps", null))!!
        assertEquals("", p.acodec)
        assertTrue("no sound track means nothing can go silent", p.shareReady)
    }

    @Test fun notAMediaFile() {
        assertNull(MediaTools.parseProbe("clip.mp4: Invalid data found when processing input"))
    }
}
