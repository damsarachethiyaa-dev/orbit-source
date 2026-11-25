package dev.chethiya.orbit

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Thin wrapper around the FFmpeg binary that ships with youtubedl-android.
 *
 * Used to (1) read what codecs a downloaded file really contains and (2) convert it to
 * H.264 + AAC in an MP4, the combination chat apps such as WeChat, WhatsApp and Telegram
 * and every phone gallery play without trouble.
 */
object MediaTools {

    data class Probe(
        val vcodec: String,
        val acodec: String,
        val pixFmt: String,
        val width: Int,
        val height: Int,
        val durationSec: Double,
        val fps: Double = 0.0,
        /** "lc", "he-aac", "he-aacv2"… (lower case), empty when FFmpeg doesn't say. */
        val audioProfile: String = "",
        val channels: Int = 0,
        val sampleRate: Int = 0,
        /** Rotation stored in the file (players turn the picture by it): 0, 90, 180 or 270. */
        val rotation: Int = 0
    ) {
        val videoReady: Boolean get() = SharePolicy.videoPlaysEverywhere(vcodec, pixFmt)
        val audioReady: Boolean get() = SharePolicy.audioPlaysEverywhere(acodec, audioProfile, channels, sampleRate)

        /** Size as it appears on screen, after rotation. */
        val shownWidth: Int get() = if (rotation == 90 || rotation == 270) height else width
        val shownHeight: Int get() = if (rotation == 90 || rotation == 270) width else height

        /** H.264 8-bit 4:2:0 video with plain stereo AAC (or no) sound: plays everywhere, iPhones included. */
        val shareReady: Boolean
            get() = videoReady && audioReady

        val codecLabel: String
            get() = when (vcodec) {
                "h264" -> "H.264"
                "hevc" -> "HEVC"
                "vp9" -> "VP9"
                "av1" -> "AV1"
                "vp8" -> "VP8"
                "mpeg4" -> "MPEG-4"
                else -> vcodec.uppercase(Locale.ROOT)
            }
    }

    /** [maxShortSide] caps the short side, so portrait videos keep their full width. 0 = keep the size. */
    enum class Preset(val crf: Int, val maxShortSide: Int, val audioKbps: Int) {
        /** Same resolution, visually transparent quality. */
        SHARE(18, 0, 192),

        /** Smaller file for size-limited chats: capped at 720p. */
        CHAT(26, 720, 128)
    }

    private fun ffmpegBinary(context: Context): File? =
        File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so").takeIf { it.exists() }

    private fun prepare(context: Context, args: List<String>): ProcessBuilder? {
        val bin = ffmpegBinary(context) ?: return null
        val packages = File(context.noBackupFilesDir, "youtubedl-android/packages")
        // libc++_shared.so ships in the python package, the FFmpeg libraries in their own.
        val libDir = listOf("ffmpeg", "python").joinToString(":") { File(packages, "$it/usr/lib").absolutePath }
        return ProcessBuilder(listOf(bin.absolutePath) + args).apply {
            redirectErrorStream(true)
            environment()["LD_LIBRARY_PATH"] = libDir
            environment()["TMPDIR"] = context.cacheDir.absolutePath
        }
    }

    /** Process.waitFor(timeout) only exists from API 26, and Orbit supports Android 7. */
    private fun waitFor(proc: Process, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            try {
                proc.exitValue()
                return true
            } catch (_: IllegalThreadStateException) {
                Thread.sleep(40)
            }
        }
        return false
    }

    /** Cuts without re-encoding, so it is quick and lossless. Cut points land on the nearest keyframe. */
    fun trim(context: Context, input: File, output: File, startMs: Long, endMs: Long): Boolean {
        return try {
            val args = listOf("-hide_banner", "-y", "-ss", "%.3f".format(Locale.ROOT, startMs / 1000.0), "-to", "%.3f".format(Locale.ROOT, endMs / 1000.0),
                "-i", input.absolutePath, "-map", "0", "-c", "copy", "-avoid_negative_ts", "make_zero", "-movflags", "+faststart", output.absolutePath)
            val proc = prepare(context, args)?.start() ?: return false
            val log = proc.inputStream.bufferedReader().use { it.readText() }
            val ok = waitFor(proc, 300_000) && proc.exitValue() == 0 && output.length() > 0
            if (!ok) android.util.Log.w("OrbitTrim", log.takeLast(1200))
            ok
        } catch (e: Exception) { android.util.Log.w("OrbitTrim", e); false }
    }

    /**
     * Copies the picture untouched and re-encodes the sound to plain stereo AAC (LC, 48 kHz), the one kind every
     * iPhone and chat app plays. Takes seconds even for long videos. Only the main picture and sound tracks are kept,
     * so no app picks a second, silent track.
     */
    fun audioToAac(context: Context, input: File, output: File): Boolean {
        return try {
            val args = listOf("-hide_banner", "-nostdin", "-y", "-i", input.absolutePath, "-map", "0:v:0", "-map", "0:a:0",
                "-c:v", "copy", "-c:a", "aac", "-profile:a", "aac_low", "-ac", "2", "-ar", "48000", "-b:a", "192k",
                "-movflags", "+faststart", output.absolutePath)
            val proc = prepare(context, args)?.start() ?: return false
            val log = proc.inputStream.bufferedReader().use { it.readText() }
            val ok = waitFor(proc, 600_000) && proc.exitValue() == 0 && output.length() > 0
            if (!ok) android.util.Log.w("OrbitAudio", log.takeLast(1200))
            ok
        } catch (e: Exception) { android.util.Log.w("OrbitAudio", e); false }
    }

    /** The real picture format from a file's first bytes, or null when it isn't one Orbit knows. */
    fun imageExtension(head: ByteArray): String? {
        fun at(i: Int, s: String) = head.size >= i + s.length && String(head, i, s.length, Charsets.ISO_8859_1) == s
        return when {
            head.size >= 3 && head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() && head[2] == 0xFF.toByte() -> "jpg"
            at(0, "\u0089PNG") -> "png"
            at(0, "GIF8") -> "gif"
            at(0, "RIFF") && at(8, "WEBP") -> "webp"
            at(4, "ftypavif") || at(4, "ftypavis") -> "avif"
            at(4, "ftypheic") || at(4, "ftypheix") || at(4, "ftypmif1") || at(4, "ftypheif") -> "heic"
            at(0, "BM") -> "bmp"
            else -> null
        }
    }

    /** Photo formats that older phones, Windows and many apps can't open. */
    val PHOTO_TO_JPEG = setOf("webp", "avif", "heic", "heif", "bmp")

    /** An animated WebP (VP8X header with the animation flag): converting it would freeze it, so it is kept. */
    internal fun isAnimatedWebp(head: ByteArray): Boolean =
        head.size >= 21 && String(head, 0, 4, Charsets.US_ASCII) == "RIFF" && String(head, 8, 4, Charsets.US_ASCII) == "WEBP" &&
            String(head, 12, 4, Charsets.US_ASCII) == "VP8X" && (head[20].toInt() and 0x02) != 0

    /**
     * Re-saves a WebP / AVIF / HEIC / BMP photo as a high-quality JPEG next to it (transparent areas become white), so
     * it opens on every phone, PC and app. Returns the JPEG and deletes the original, or null to keep the original
     * (already universal, animated, or this phone can't read it).
     */
    fun photoToJpeg(input: File): File? {
        val ext = input.extension.lowercase(Locale.ROOT)
        if (ext !in PHOTO_TO_JPEG) return null
        return try {
            val head = input.inputStream().use { s -> ByteArray(32).also { s.read(it) } }
            if (isAnimatedWebp(head)) return null
            val decoded: android.graphics.Bitmap = if (android.os.Build.VERSION.SDK_INT >= 28) {
                android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(input)) { d, info, _ ->
                    d.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                    val px = info.size.width.toLong() * info.size.height
                    if (px > 40_000_000L) { // keep memory sane on huge images
                        val s = Math.sqrt(40_000_000.0 / px)
                        d.setTargetSize((info.size.width * s).toInt(), (info.size.height * s).toInt())
                    }
                }
            } else {
                android.graphics.BitmapFactory.decodeFile(input.absolutePath) ?: return null
            }
            val bmp = if (decoded.hasAlpha()) {
                android.graphics.Bitmap.createBitmap(decoded.width, decoded.height, android.graphics.Bitmap.Config.ARGB_8888).also {
                    val c = android.graphics.Canvas(it)
                    c.drawColor(android.graphics.Color.WHITE)
                    c.drawBitmap(decoded, 0f, 0f, null)
                    decoded.recycle()
                }
            } else decoded
            val out = File(input.parentFile, "${input.nameWithoutExtension}.jpg")
            val ok = out.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, it) }
            bmp.recycle()
            if (!ok || out.length() == 0L) { out.delete(); return null }
            input.delete()
            out
        } catch (t: Throwable) {
            Log.w("OrbitPhoto", "Keeping ${input.name} as it is", t)
            null
        }
    }

    fun ffmpegVersion(context: Context): String {
        return try {
            val proc = prepare(context, listOf("-hide_banner", "-version"))?.start() ?: return ""
            val first = proc.inputStream.bufferedReader().use { it.readLine().orEmpty() }
            waitFor(proc, 5_000)
            Regex("""version\s+(\S+)""").find(first)?.groupValues?.get(1).orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    fun probe(context: Context, file: File): Probe? {
        return try {
            val proc = prepare(context, listOf("-hide_banner", "-i", file.absolutePath))?.start() ?: return null
            val text = proc.inputStream.bufferedReader().use { it.readText() }
            waitFor(proc, 15_000)
            parseProbe(text)
        } catch (_: Exception) {
            null
        }
    }

    internal fun parseProbe(text: String): Probe? {
        val video = Regex("""Video:\s*([A-Za-z0-9_]+)[^\n]*?,\s*([a-z0-9]+)(?:\([^)]*\))?[^\n]*?\b(\d{2,5})x(\d{2,5})""")
            .find(text)
        val audio = Regex("""Audio:\s*([A-Za-z0-9_]+)(?:\s*\(([^)]*)\))?([^\n]*)""").find(text)
        // "aac (HE-AACv2) (mp4a / 0x6134706D), 44100 Hz, stereo" → profile he-aacv2, 2 channels
        val aProfile = audio?.groupValues?.get(2)?.takeIf { !it.contains('/') }?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val aRest = audio?.groupValues?.get(3).orEmpty()
        val sampleRate = Regex("""(\d{4,6}) Hz""").find(aRest)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val rotation = Regex("""rotation of (-?\d+(?:\.\d+)?) degrees""").find(text)?.groupValues?.get(1)?.toDoubleOrNull()
            ?.let { ((Math.round(it).toInt() % 360) + 360) % 360 } ?: 0
        val channels = when {
            audio == null -> 0
            Regex(""",\s*mono\b""").containsMatchIn(aRest) -> 1
            Regex(""",\s*stereo\b""").containsMatchIn(aRest) -> 2
            else -> Regex(""",\s*(\d)\.(\d)(?:\([^)]*\))?""").find(aRest)?.let { it.groupValues[1].toInt() + it.groupValues[2].toInt() }
                ?: Regex(""",\s*(\d+) channels""").find(aRest)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        }
        val dur = Regex("""Duration:\s*(\d+):(\d+):(\d+(?:\.\d+)?)""").find(text)
        if (video == null && audio == null) return null
        val seconds = dur?.let {
            it.groupValues[1].toDouble() * 3600 + it.groupValues[2].toDouble() * 60 + it.groupValues[3].toDouble()
        } ?: 0.0
        val fps = Regex("""Video:[^\n]*?([0-9]+(?:\.[0-9]+)?) fps""").find(text)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
        return Probe(
            vcodec = video?.groupValues?.get(1)?.lowercase(Locale.ROOT).orEmpty(),
            acodec = audio?.groupValues?.get(1)?.lowercase(Locale.ROOT).orEmpty(),
            pixFmt = video?.groupValues?.get(2)?.lowercase(Locale.ROOT).orEmpty(),
            width = video?.groupValues?.get(3)?.toIntOrNull() ?: 0,
            height = video?.groupValues?.get(4)?.toIntOrNull() ?: 0,
            durationSec = seconds,
            fps = fps,
            audioProfile = aProfile,
            channels = channels,
            sampleRate = sampleRate,
            rotation = rotation
        )
    }

    /**
     * Converts [input] into an H.264 + AAC MP4 at [output]. Streams that are already compatible are
     * copied untouched, so a file that only needs new audio is finished in seconds and loses no quality.
     * Returns true when [output] was written completely.
     */
    fun convert(
        context: Context,
        input: File,
        output: File,
        source: Probe,
        preset: Preset,
        onProgress: (Double) -> Unit,
        isCancelled: () -> Boolean,
        targetBytes: Long? = null,
        /** Extra cap on the short side (e.g. [SharePolicy.SHARE_MAX_SHORT_SIDE] for a copy to send). 0 = none. */
        maxShortSide: Int = 0
    ): Boolean {
        // A size target sets the bitrate (and a smaller size when the bitrate is low); otherwise the preset decides.
        val shortSide = minOf(source.shownWidth, source.shownHeight)
        val bitrateFull = SharePolicy.videoBitrate(source.width, source.height, source.fps, source.durationSec, targetBytes)
        val caps = listOfNotNull(
            if (targetBytes != null) SharePolicy.fitHeight(shortSide, bitrateFull) else null,
            preset.maxShortSide.takeIf { it > 0 },
            maxShortSide.takeIf { it > 0 }
        )
        val cap = caps.minOrNull() ?: 0
        val maxHeight = SharePolicy.heightForShortSide(source.shownWidth, source.shownHeight, cap)
        val needsScale = maxHeight > 0
        // The bitrate for a share copy follows the size it ends up at.
        val bitrate = if (needsScale && targetBytes == null && shortSide > 0) {
            val scale = cap.toDouble() / shortSide
            SharePolicy.videoBitrate((source.width * scale).toInt(), (source.height * scale).toInt(), source.fps, source.durationSec, null)
        } else bitrateFull
        val copyVideo = !needsScale && targetBytes == null && source.videoReady && preset == Preset.SHARE
        val copyAudio = source.acodec == "aac" && source.audioReady && preset == Preset.SHARE && targetBytes == null

        // Re-encoding the picture: the phone's hardware encoder first (many times faster than libx264, and cooler).
        if (!copyVideo) {
            val hwBitrate = if (preset == Preset.CHAT && targetBytes == null) minOf(bitrate, 2_500_000) else bitrate
            if (convertHw(context, input, output, if (needsScale) maxHeight else 0, hwBitrate, onProgress, isCancelled)) {
                // The hardware path passes AAC sound through as it is, HE-AAC included, so fix the sound afterwards.
                if (source.audioReady) return true
                val fixed = File(output.parentFile, "${output.nameWithoutExtension}.snd.mp4")
                val ok = audioToAac(context, output, fixed) && fixed.length() > 0
                if (ok) { output.delete(); if (fixed.renameTo(output)) return true }
                fixed.delete()
                if (isCancelled()) return false
                output.delete()
                Log.w("OrbitConvert", "Could not fix the sound after hardware conversion, using the software encoder")
            }
            if (isCancelled()) return false
            output.delete()
            Log.w("OrbitConvert", "Hardware conversion failed, using the software encoder")
        }

        val args = mutableListOf("-hide_banner", "-nostdin", "-y", "-i", input.absolutePath, "-map", "0:v:0", "-map", "0:a:0?")
        if (copyVideo) {
            args += listOf("-c:v", "copy")
        } else {
            args += listOf("-c:v", "libx264", "-preset", "veryfast", "-profile:v", "high", "-pix_fmt", "yuv420p")
            args += if (targetBytes != null) listOf("-b:v", bitrate.toString(), "-maxrate", (bitrate * 1.2).toInt().toString(), "-bufsize", (bitrate * 2).toString())
                else listOf("-crf", preset.crf.toString())
            if (needsScale) args += listOf("-vf", "scale=-2:$maxHeight")
        }
        if (copyAudio) {
            args += listOf("-c:a", "copy")
        } else {
            args += listOf("-c:a", "aac", "-profile:a", "aac_low", "-b:a", "${preset.audioKbps}k", "-ac", "2", "-ar", "48000")
        }
        args += listOf("-movflags", "+faststart", "-progress", "pipe:1", "-nostats", output.absolutePath)

        val proc = prepare(context, args)?.start() ?: return false
        val totalUs = (source.durationSec * 1_000_000).coerceAtLeast(1.0)
        try {
            proc.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (isCancelled()) {
                        proc.destroy()
                        return false
                    }
                    if (line.startsWith("out_time_us=")) {
                        val us = line.substringAfter('=').trim().toDoubleOrNull() ?: continue
                        onProgress((us / totalUs * 100.0).coerceIn(0.0, 99.0))
                    }
                }
            }
            val finished = waitFor(proc, 30_000)
            return finished && proc.exitValue() == 0 && output.exists() && output.length() > 0
        } finally {
            proc.destroy()
        }
    }

    /**
     * H.264 + AAC MP4 through Android's own hardware encoder (Media3 Transformer). HDR sources are tone-mapped to
     * SDR so the copy looks right on every phone. [height] 0 keeps the size. Blocks until done; false on any failure.
     */
    @androidx.annotation.OptIn(markerClass = [UnstableApi::class])
    fun convertHw(
        context: Context,
        input: File,
        output: File,
        height: Int,
        videoBitrate: Int,
        onProgress: (Double) -> Unit,
        isCancelled: () -> Boolean
    ): Boolean {
        val thread = HandlerThread("OrbitTransform").apply { start() }
        val handler = Handler(thread.looper)
        val done = CountDownLatch(1)
        var ok = false
        var transformer: Transformer? = null
        try {
            handler.post {
                try {
                    val app = context.applicationContext
                    val encoders = DefaultEncoderFactory.Builder(app)
                        .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(videoBitrate).build())
                        .setEnableFallback(true)
                        .build()
                    val t = Transformer.Builder(app)
                        .setLooper(thread.looper)
                        .setVideoMimeType(MimeTypes.VIDEO_H264)
                        .setAudioMimeType(MimeTypes.AUDIO_AAC)
                        .setEncoderFactory(encoders)
                        .addListener(object : Transformer.Listener {
                            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                ok = true
                                done.countDown()
                            }
                            override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                                Log.w("OrbitConvert", "Hardware conversion error: ${exportException.errorCodeName}", exportException)
                                done.countDown()
                            }
                        })
                        .build()
                    transformer = t
                    val effects = if (height > 0) Effects(emptyList(), listOf(Presentation.createForHeight(height))) else Effects.EMPTY
                    val item = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(input))).setEffects(effects).build()
                    val composition = Composition.Builder(EditedMediaItemSequence(item))
                        .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
                        .build()
                    t.start(composition, output.absolutePath)
                } catch (e: Exception) {
                    Log.w("OrbitConvert", "Hardware conversion could not start", e)
                    done.countDown()
                }
            }
            val holder = ProgressHolder()
            while (!done.await(400, TimeUnit.MILLISECONDS)) {
                if (isCancelled()) {
                    handler.post { transformer?.cancel() }
                    return false
                }
                handler.post {
                    val t = transformer ?: return@post
                    if (t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) onProgress(holder.progress.toDouble().coerceIn(0.0, 99.0))
                }
            }
            return ok && output.exists() && output.length() > 0
        } finally {
            thread.quitSafely()
        }
    }
}
