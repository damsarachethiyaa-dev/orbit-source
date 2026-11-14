package dev.chethiya.orbit

import dev.chethiya.orbit.SharePolicy.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Guards the rules that keep downloads at full quality and shared videos with sound. */
class SharePolicyTest {

    // ---- download format choice

    @Test fun bestKeepsFullResolutionAndAskForAacSound() {
        val sort = SharePolicy.formatSort("best", preferH264 = true)
        assertTrue("resolution must come first", sort.startsWith("res,"))
        assertTrue("AAC sound must be preferred", sort.contains("acodec:aac"))
        assertTrue(sort.contains("vcodec:h264"))
        assertTrue("H.264 must never outrank resolution", sort.indexOf("res") < sort.indexOf("vcodec"))
    }

    @Test fun pickedHeightCapsResolution() {
        assertTrue(SharePolicy.formatSort("1080", true).startsWith("res:1080,"))
        assertTrue(SharePolicy.formatSort("2160", false).startsWith("res:2160,"))
    }

    @Test fun aacSoundIsPreferredEvenWithoutH264Preference() {
        val sort = SharePolicy.formatSort("best", preferH264 = false)
        assertTrue(sort.contains("acodec:aac"))
        assertFalse(sort.contains("vcodec"))
    }

    // ---- what to do before sending

    @Test fun opusSoundIsFixedBeforeSendingToChatApps() {
        assertEquals(Action.FIX_AUDIO, SharePolicy.decide("com.whatsapp", "h264", "yuv420p", "opus", 10_000_000, false))
        assertEquals("the H.264 copy also fixes the sound", Action.CONVERT_H264, SharePolicy.decide(null, "vp9", "yuv420p", "vorbis", 10_000_000, false))
    }

    @Test fun h264WithPlainAacIsSentUntouched() {
        assertEquals(Action.ORIGINAL, SharePolicy.decide("com.whatsapp", "h264", "yuv420p", "aac", 10_000_000, false))
        assertEquals(Action.ORIGINAL, SharePolicy.decide(null, "h264", "yuv420p", "aac", 10_000_000, false, "lc", 2))
        assertEquals("a silent video has nothing to fix", Action.ORIGINAL, SharePolicy.decide(null, "h264", "yuv420p", "", 1_000, false))
    }

    @Test fun iPhoneUnfriendlyVideoIsConvertedForEveryApp() {
        // The person receiving it may be on an iPhone, which can't play VP9/AV1 and won't play every HEVC file.
        for (pkg in listOf(null, "com.whatsapp", "org.telegram.messenger", "com.tencent.mm")) {
            assertEquals(Action.CONVERT_H264, SharePolicy.decide(pkg, "av1", "yuv420p", "aac", 10_000_000, false))
            assertEquals(Action.CONVERT_H264, SharePolicy.decide(pkg, "vp9", "yuv420p", "aac", 10_000_000, false))
            assertEquals(Action.CONVERT_H264, SharePolicy.decide(pkg, "hevc", "yuv420p", "aac", 10_000_000, false))
        }
    }

    @Test fun heAacAndSurroundSoundAreFixed() {
        // TikTok's HD files: plays on the Android phone, silent for many iPhone viewers.
        assertEquals(Action.FIX_AUDIO, SharePolicy.decide("com.whatsapp", "h264", "yuv420p", "aac", 10_000_000, false, "he-aacv2", 2))
        assertEquals(Action.FIX_AUDIO, SharePolicy.decide(null, "h264", "yuv420p", "aac", 10_000_000, false, "he-aac", 2))
        assertEquals(Action.FIX_AUDIO, SharePolicy.decide(null, "h264", "yuv420p", "aac", 10_000_000, false, "lc", 6))
        assertEquals(Action.ORIGINAL, SharePolicy.decide(null, "h264", "yuv420p", "aac", 10_000_000, false, "lc", 1))
    }

    @Test fun feedAppsGetAnH264CopyOfOtherCodecs() {
        for (pkg in listOf("com.instagram.android", "com.facebook.katana", "com.zhiliaoapp.musically", "com.facebook.orca")) {
            assertEquals(pkg, Action.CONVERT_H264, SharePolicy.decide(pkg, "vp9", "yuv420p", "aac", 10_000_000, false))
            assertEquals(pkg, Action.CONVERT_H264, SharePolicy.decide(pkg, "h264", "yuv420p10le", "aac", 10_000_000, false))
            assertEquals(pkg, Action.ORIGINAL, SharePolicy.decide(pkg, "h264", "yuv420p", "aac", 10_000_000, false))
        }
    }

    @Test fun smallerCopyOnlyWhenAskedAndTooBig() {
        val big = 40_000_000L
        assertEquals(Action.FIT_SIZE, SharePolicy.decide("com.tencent.mm", "h264", "yuv420p", "aac", big, fit = true))
        assertEquals("never shrinks unless asked", Action.ORIGINAL, SharePolicy.decide("com.tencent.mm", "h264", "yuv420p", "aac", big, fit = false))
        assertEquals("already small enough", Action.ORIGINAL, SharePolicy.decide("com.tencent.mm", "h264", "yuv420p", "aac", 5_000_000, fit = true))
        assertEquals("no limit for the share sheet", Action.ORIGINAL, SharePolicy.decide(null, "h264", "yuv420p", "aac", big, fit = true))
    }

    @Test fun limits() {
        assertEquals(25_000_000L, SharePolicy.limitBytes("com.tencent.mm"))
        assertNull(SharePolicy.limitBytes(null))
        assertNull(SharePolicy.limitBytes("com.instagram.android"))
        assertTrue(SharePolicy.targets.values.containsAll(SharePolicy.limitsMb.keys))
    }

    // ---- copy bitrates

    @Test fun fittedCopyStaysUnderTheLimit() {
        val target = 25_000_000L
        val duration = 120.0
        val video = SharePolicy.videoBitrate(1920, 1080, 30.0, duration, target)
        val totalBytes = (video + 128_000) * duration / 8
        assertTrue("copy would be ${totalBytes / 1e6} MB", totalBytes < target)
    }

    @Test fun shareCopyKeepsHighQuality() {
        val b1080 = SharePolicy.videoBitrate(1920, 1080, 30.0, 60.0, null)
        val b4k = SharePolicy.videoBitrate(3840, 2160, 30.0, 60.0, null)
        assertTrue(b1080 in 6_000_000..12_000_000)
        assertTrue(b4k > b1080)
    }

    @Test fun lowBitratesUseASmallerPicture() {
        assertEquals(360, SharePolicy.fitHeight(1080, 500_000))
        assertEquals(720, SharePolicy.fitHeight(2160, 3_000_000))
        assertEquals("never upscales", 240, SharePolicy.fitHeight(240, 3_000_000))
    }

    @Test fun oddSampleRatesAreFixed() {
        assertEquals(Action.FIX_AUDIO, SharePolicy.decide(null, "h264", "yuv420p", "aac", 1_000, false, "lc", 2, 96_000))
        assertEquals(Action.FIX_AUDIO, SharePolicy.decide(null, "h264", "yuv420p", "aac", 1_000, false, "lc", 2, 8_000))
        assertEquals(Action.ORIGINAL, SharePolicy.decide(null, "h264", "yuv420p", "aac", 1_000, false, "lc", 2, 44_100))
        assertEquals(Action.ORIGINAL, SharePolicy.decide(null, "h264", "yuv420p", "aac", 1_000, false, "lc", 2, 48_000))
    }

    @Test fun fourKIsSentAs1080p() {
        assertEquals(Action.CONVERT_H264, SharePolicy.decide("com.whatsapp", "h264", "yuv420p", "aac", 1_000, false, "lc", 2, 48_000, 2160))
        assertEquals(Action.ORIGINAL, SharePolicy.decide("com.whatsapp", "h264", "yuv420p", "aac", 1_000, false, "lc", 2, 48_000, 1080))
    }

    @Test fun shortSideSizing() {
        assertEquals("1080p landscape needs nothing", 0, SharePolicy.heightForShortSide(1920, 1080, 1080))
        assertEquals("portrait 1080x1920 keeps its size", 0, SharePolicy.heightForShortSide(1080, 1920, 1080))
        assertEquals("4K landscape", 1080, SharePolicy.heightForShortSide(3840, 2160, 1080))
        assertEquals("4K portrait keeps full width", 1920, SharePolicy.heightForShortSide(2160, 3840, 1080))
        assertEquals("portrait chat copy is 720 wide, not 405", 1280, SharePolicy.heightForShortSide(1080, 1920, 720))
        assertEquals("always even", 0, SharePolicy.heightForShortSide(1001, 1001, 1080))
        assertEquals(0, SharePolicy.heightForShortSide(1080, 1920, 0))
        assertEquals(0, SharePolicy.heightForShortSide(1083, 1925, 1081) and 1)
    }
}
