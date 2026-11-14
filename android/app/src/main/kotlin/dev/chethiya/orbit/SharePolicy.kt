package dev.chethiya.orbit

/**
 * Pure rules for downloading and sharing (no Android calls), so they are covered by unit tests.
 */
object SharePolicy {

    /**
     * yt-dlp format sort. Resolution always comes first, so "best" keeps the full resolution and a picked height
     * gets the largest version up to it. With [preferH264], H.264 wins only at the same resolution.
     * AAC sound always comes first: Opus or Vorbis inside an MP4 turns silent in WhatsApp and most other apps.
     */
    fun formatSort(quality: String, preferH264: Boolean): String {
        val h = quality.toIntOrNull()
        val res = if (h != null) "res:$h" else "res"
        return if (preferH264) "$res,fps,vcodec:h264,acodec:aac" else "$res,fps,acodec:aac"
    }

    /**
     * Best video + best audio, skipping DRM-locked formats (Vimeo and others list some next to the free ones and
     * yt-dlp stops with "This format is DRM protected" instead of moving on). Falls back to anything if all are locked.
     */
    const val FORMAT_NO_DRM = "bv*[has_drm!=?true]+ba[has_drm!=?true]/b[has_drm!=?true]/bv*+ba/b"

    /** Apps Orbit can send to directly, by the name the page uses. */
    val targets: Map<String, String> = linkedMapOf(
        "whatsapp" to "com.whatsapp",
        "telegram" to "org.telegram.messenger",
        "wechat" to "com.tencent.mm",
        "instagram" to "com.instagram.android",
        "facebook" to "com.facebook.katana",
        "messenger" to "com.facebook.orca",
        "tiktok" to "com.zhiliaoapp.musically"
    )

    /**
     * Usual largest video each app takes, in MB. These are the commonly reported limits, not guarantees,
     * so Orbit only offers a smaller copy above them and always lets the user send the original anyway.
     */
    val limitsMb: Map<String, Int> = mapOf(
        "com.whatsapp" to 2000,
        "org.telegram.messenger" to 2000,
        "com.tencent.mm" to 25,
        "com.facebook.orca" to 25
    )

    fun limitBytes(pkg: String?): Long? = pkg?.let { limitsMb[it] }?.let { it * 1_000_000L }

    enum class Action { ORIGINAL, FIX_AUDIO, CONVERT_H264, FIT_SIZE }

    /** H.264, 8-bit 4:2:0: the one picture format every iPhone, Android, PC and chat app plays. */
    fun videoPlaysEverywhere(vcodec: String, pixFmt: String): Boolean =
        vcodec == "h264" && (pixFmt.isEmpty() || pixFmt == "yuv420p" || pixFmt == "yuvj420p")

    /**
     * Plain AAC (LC), mono or stereo. HE-AAC (TikTok's HD files use HE-AACv2) and Opus play on the phone that saved
     * them, but iPhones and chat apps often play them silent; surround sound is also dropped by some.
     */
    fun audioPlaysEverywhere(acodec: String, audioProfile: String, channels: Int, sampleRate: Int = 0): Boolean =
        acodec.isEmpty() || (acodec == "aac" && (audioProfile.isEmpty() || audioProfile == "lc") && channels in 0..2 &&
            (sampleRate == 0 || sampleRate in 16_000..48_000))

    /** Largest short side for a copy that every phone plays smoothly (4K stalls or won't open on older phones). */
    const val SHARE_MAX_SHORT_SIDE = 1080

    /**
     * Output height (as shown, after rotation) that brings the short side down to [maxShortSide], keeping the shape;
     * 0 = no scaling needed. Using the short side means a portrait 1080x1920 video stays 1080x1920, not 608x1080.
     */
    fun heightForShortSide(shownWidth: Int, shownHeight: Int, maxShortSide: Int): Int {
        if (maxShortSide <= 0 || shownWidth <= 0 || shownHeight <= 0) return 0
        val short = minOf(shownWidth, shownHeight)
        if (short <= maxShortSide) return 0
        val h = if (shownHeight <= shownWidth) maxShortSide else Math.round(shownHeight.toDouble() * maxShortSide / shownWidth).toInt()
        return h + (h and 1) // even, as encoders need
    }

    /**
     * What to do before sending a video to [pkg] (null = the system share sheet). The person receiving it may be on
     * an iPhone, so anything that isn't H.264 + plain AAC is converted for every app, not only the strict ones.
     * [fit] is true when the user chose "Send smaller copy".
     */
    fun decide(
        pkg: String?, vcodec: String, pixFmt: String, acodec: String, sizeBytes: Long, fit: Boolean,
        audioProfile: String = "", channels: Int = 2, sampleRate: Int = 0, shortSide: Int = 0
    ): Action {
        val limit = limitBytes(pkg)
        if (fit && limit != null && sizeBytes > limit) return Action.FIT_SIZE
        if (vcodec.isNotEmpty() && !videoPlaysEverywhere(vcodec, pixFmt)) return Action.CONVERT_H264
        // 4K and above stalls or won't open on older phones, and chat apps shrink it anyway: send a 1080p copy.
        if (vcodec.isNotEmpty() && shortSide > SHARE_MAX_SHORT_SIDE) return Action.CONVERT_H264
        if (!audioPlaysEverywhere(acodec, audioProfile, channels, sampleRate)) return Action.FIX_AUDIO
        return Action.ORIGINAL
    }

    /**
     * Video bitrate for a copy. A share copy keeps the resolution at a high bitrate; a fitted copy spends
     * about 92% of the size limit on the whole file and leaves the rest for sound and the container.
     */
    fun videoBitrate(width: Int, height: Int, fps: Double, durationSec: Double, targetBytes: Long?): Int {
        val audioBps = 128_000.0
        if (targetBytes != null && durationSec > 0) {
            val total = targetBytes * 8 * 0.92 / durationSec
            return (total - audioBps).toInt().coerceIn(250_000, 20_000_000)
        }
        val pixels = (width.coerceAtLeast(1) * height.coerceAtLeast(1)).toDouble()
        val rate = if (fps > 0) fps else 30.0
        return (pixels * rate * 0.14).toInt().coerceIn(1_500_000, 50_000_000)
    }

    /** Short side for a fitted copy: low bitrates look better at a smaller size. */
    fun fitHeight(sourceHeight: Int, bitrate: Int): Int {
        val cap = when {
            bitrate < 700_000 -> 360
            bitrate < 1_500_000 -> 480
            bitrate < 3_500_000 -> 720
            else -> 1080
        }
        return if (sourceHeight in 1..cap) sourceHeight else cap
    }
}
