package dev.chethiya.orbit

/** Download speed over the last few seconds, so the number and the time left follow the real connection. */
class SpeedMeter {
    private var lastBytes = -1L
    private var lastAt = 0L
    var bytesPerSec = 0.0
        private set

    @Synchronized
    fun sample(bytes: Long, now: Long): Double {
        if (lastBytes < 0 || bytes < lastBytes) { lastBytes = bytes; lastAt = now; return bytesPerSec }
        val ms = now - lastAt
        if (ms < 200) return bytesPerSec
        val current = (bytes - lastBytes) * 1000.0 / ms
        bytesPerSec = if (bytesPerSec == 0.0) current else bytesPerSec * 0.7 + current * 0.3
        lastBytes = bytes
        lastAt = now
        return bytesPerSec
    }
}

/**
 * yt-dlp downloads picture and sound one after the other and counts 0–100% for each. This joins them into one
 * progress that only goes forward: the picture is the first 92%, the sound the rest.
 */
class YtProgress {
    private val pct = Regex("""^\[download]\s+([0-9.]+)%""")
    private val pieces = Regex("""\(frag (\d+)/(\d+)\)""")
    private var twoStreams = false
    private var stream = 0
    private var sideFile = false
    var percent = 0.0
        private set

    /** Feeds one output line; true when it was a progress line of the media itself. */
    fun line(line: String): Boolean {
        val l = line.trim()
        if (l.contains("Downloading 1 format(s):")) twoStreams = l.substringAfter("format(s):").contains('+')
        if (l.startsWith("[download] Destination:") || l.endsWith("has already been downloaded")) {
            sideFile = Regex("""\.(vtt|srt|ass|ttml|srv\d|json3|jpg|jpeg|png|webp)(\s+has already been downloaded)?$""").containsMatchIn(l)
            if (!sideFile) stream++
            return false
        }
        var p = pct.find(l)?.groupValues?.get(1)?.toDoubleOrNull() ?: return false
        // Streams sent in pieces: yt-dlp only guesses their size ("100% of ~2KiB" at the start). The pieces are exact.
        val piece = pieces.find(l)?.groupValues
        if (piece != null) p = piece[1].toDouble() * 100 / piece[2].toDouble().coerceAtLeast(1.0)
        else if (l.contains("of ~") || l.contains("of  ~")) p = minOf(p, 1.0)
        if (sideFile) return false
        val whole = when {
            !twoStreams -> p
            stream <= 1 -> p * 0.92
            else -> 92 + p * 0.08
        }
        percent = maxOf(percent, whole.coerceIn(0.0, 100.0))
        return true
    }
}
