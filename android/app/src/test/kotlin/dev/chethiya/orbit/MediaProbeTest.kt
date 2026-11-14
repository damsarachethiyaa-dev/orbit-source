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

    @Test fun tikTokHdFileIsNotShareReady() {
        val p = MediaTools.parseProbe(ffmpegOutput(
            "hevc (Main) (hvc1 / 0x31637668), yuv420p(tv, bt709), 1080x1920, 1600 kb/s, 30 fps, 30 tbr",
            "aac (HE-AACv2) (mp4a / 0x6134706D), 44100 Hz, stereo, fltp, 64 kb/s"))!!
        assertEquals("he-aacv2", p.audioProfile)
        assertEquals(2, p.channels)
        assertFalse(p.videoReady)
        assertFalse(p.audioReady)
        assertFalse(p.shareReady)
    }

    @Test fun readsAudioProfileAndChannels() {
        val lc = MediaTools.parseProbe(ffmpegOutput("h264 (High), yuv420p, 1280x720, 30 fps", "aac (LC) (mp4a / 0x6134706D), 48000 Hz, stereo, fltp, 128 kb/s"))!!
        assertEquals("lc", lc.audioProfile); assertEquals(2, lc.channels); assertTrue(lc.shareReady)
        val surround = MediaTools.parseProbe(ffmpegOutput("h264 (High), yuv420p, 1920x1080, 24 fps", "aac (LC) (mp4a / 0x6134706D), 48000 Hz, 5.1, fltp, 384 kb/s"))!!
        assertEquals(6, surround.channels); assertFalse(surround.audioReady)
        val mono = MediaTools.parseProbe(ffmpegOutput("h264 (High), yuv420p, 640x360, 30 fps", "aac (LC), 44100 Hz, mono, fltp"))!!
        assertEquals(1, mono.channels); assertTrue(mono.audioReady)
        val unknown = MediaTools.parseProbe(ffmpegOutput("h264 (High), yuv420p, 640x360, 30 fps", "aac (mp4a / 0x6134706D), 44100 Hz, stereo, fltp"))!!
        assertEquals("", unknown.audioProfile); assertTrue(unknown.audioReady)
    }

    @Test fun notAMediaFile() {
        assertNull(MediaTools.parseProbe("clip.mp4: Invalid data found when processing input"))
    }

    @Test fun readsSampleRateAndRotation() {
        val text = ffmpegOutput("h264 (High), yuv420p, 1280x720, 30 fps", "aac (LC), 96000 Hz, stereo, fltp") +
            "      Side data:\n        displaymatrix: rotation of -90.00 degrees\n"
        val p = MediaTools.parseProbe(text)!!
        assertEquals(96000, p.sampleRate)
        assertFalse("96 kHz sound doesn't play everywhere", p.audioReady)
        assertEquals(270, p.rotation)
        assertEquals(720, p.shownWidth)
        assertEquals(1280, p.shownHeight)
    }

    @Test fun animatedWebpIsKept() {
        fun webp(flags: Int) = "RIFF0000WEBPVP8X".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(10, 0, 0, 0, flags.toByte()) + ByteArray(11)
        assertTrue(MediaTools.isAnimatedWebp(webp(0x02)))
        assertFalse(MediaTools.isAnimatedWebp(webp(0x10)))
        assertFalse(MediaTools.isAnimatedWebp("RIFF0000WEBPVP8 ".toByteArray(Charsets.ISO_8859_1) + ByteArray(17)))
    }
}
