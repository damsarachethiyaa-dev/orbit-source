package dev.chethiya.orbit

import android.content.Context
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.Manifest
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.AtomicFile
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import androidx.core.content.ContextCompat
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object OrbitEngine {

    val executor = Executors.newCachedThreadPool()
    val initLatch = CountDownLatch(1)

    @Volatile
    var engineReady = false
        private set

    @Volatile
    var ytDlpVersion = "Bundled"
        private set

    @Volatile
    var ffmpegReady = false
        private set

    @Volatile
    var ffmpegVersion = ""
        private set

    private var initialized = false

    /**
     * Version of the "plays everywhere" check stored with each library entry, so entries checked under older rules
     * are checked again when shared. 2 = H.264 8-bit + plain stereo AAC (no HE-AAC or surround);
     * 3 = also sound at 16–48 kHz and share copies at most 1080p on the short side.
     */
    const val SHARE_RULES = 3

    /** The app context, for helpers (like the Douyin reader) that need one but are called from plain code. */
    @Volatile
    var appContext: Context? = null
        private set

    @Synchronized
    fun init(context: Context) {
        if (appContext == null) appContext = context.applicationContext
        if (initialized) return
        initialized = true

        executor.execute {
            val appCtx = context.applicationContext
            try { splitPhotoPosts(appCtx) } catch (_: Exception) {}
            try {
                YoutubeDL.getInstance().init(appCtx)
                engineReady = true
                ytDlpVersion = YoutubeDL.getInstance().version(appCtx) ?: "Bundled"
            } catch (e: Exception) {
                ytDlpVersion = "Bundled"
            }
            try {
                FFmpeg.getInstance().init(appCtx)
                ffmpegReady = true
                ffmpegVersion = MediaTools.ffmpegVersion(appCtx)
            } catch (e: Exception) {
                ffmpegReady = false
            }
            initLatch.countDown()

            refreshYtDlp(appCtx)
        }
    }

    // ---- yt-dlp: use and update ---------------------------------------------------------------
    // Updating replaces the program's files. Doing that while a download runs from them breaks the download,
    // so every use holds the read side of this lock and an update needs it all to itself.
    private val ytDlpLock = java.util.concurrent.locks.ReentrantReadWriteLock()
    private const val YTDLP_CHECKED = "ytdlp_checked_at"
    private const val YTDLP_NIGHTLY = "ytdlp_nightly"

    fun <T> withYtDlp(block: () -> T): T {
        val lock = ytDlpLock.readLock()
        lock.lock()
        try { return block() } finally { lock.unlock() }
    }

    // YouTube's "not a bot" check depends on which of its apps is asking: another one often gets through.
    val ytClients = listOf("tv,web_embedded", "ios,mweb", "android_vr")
    /** The one that got through last time; used from the start until Orbit is closed. */
    @Volatile var ytClient: String? = null
    private val ytHost = Regex("""^https?://([^/]+\.)?(youtube\.com|youtu\.be)/""", RegexOption.IGNORE_CASE)
    fun useClient(req: com.yausername.youtubedl_android.YoutubeDLRequest, clients: String) { req.addOption("--extractor-args", "youtube:player_client=$clients") }
    fun isBotCheck(e: Exception): Boolean {
        val m = (e.message ?: "").lowercase()
        return m.contains("sign in to confirm you") && !m.contains("confirm your age")
    }

    /** Reads a link's details, trying YouTube's other apps when it asks for proof of being human. */
    fun readInfo(url: String, req: com.yausername.youtubedl_android.YoutubeDLRequest): com.yausername.youtubedl_android.mapper.VideoInfo {
        val known = ytClient?.takeIf { ytHost.containsMatchIn(url) }
        if (known != null) useClient(req, known)
        try {
            return withYtDlp { YoutubeDL.getInstance().getInfo(req) }
        } catch (e: Exception) {
            if (!isBotCheck(e)) throw e
            for (c in ytClients) {
                if (c == known) continue
                useClient(req, c)
                try { return withYtDlp { YoutubeDL.getInstance().getInfo(req) }.also { ytClient = c } } catch (_: Exception) {}
            }
            throw e
        }
    }
    fun isYouTube(url: String) = ytHost.containsMatchIn(url)

    /** The regular check: twice a day at most, and only in a quiet moment, so a link shared just now never waits for it. */
    private fun refreshYtDlp(context: Context) {
        val p = prefs(context)
        if (System.currentTimeMillis() - p.getLong(YTDLP_CHECKED, 0L) < 12 * 3600_000L) return
        repeat(20) {
            try { Thread.sleep(20_000) } catch (_: InterruptedException) { return }
            val idle = activeJobs.none { it.state == "queued" || it.state == "downloading" || it.state == "processing" }
            if (idle && ytDlpLock.writeLock().tryLock()) {
                try { updateYtDlp(context) } finally { ytDlpLock.writeLock().unlock() }
                return
            }
        }
    }

    /**
     * Sites change and an older yt-dlp stops understanding them. After such a failure the newest build is fetched
     * (at most every three hours). True when there is a newer one now, so trying again makes sense.
     */
    fun updateYtDlpAfterFailure(context: Context): Boolean {
        val p = prefs(context)
        val recent = System.currentTimeMillis() - p.getLong(YTDLP_CHECKED, 0L) < 3 * 3600_000L
        if (recent && p.getBoolean(YTDLP_NIGHTLY, false)) return false
        if (!ytDlpLock.writeLock().tryLock(20, java.util.concurrent.TimeUnit.SECONDS)) return false
        return try {
            p.edit().putBoolean(YTDLP_NIGHTLY, true).apply()
            updateYtDlp(context)
        } finally { ytDlpLock.writeLock().unlock() }
    }

    private fun updateYtDlp(context: Context): Boolean {
        val p = prefs(context)
        val channel = if (p.getBoolean(YTDLP_NIGHTLY, false)) YoutubeDL.UpdateChannel.NIGHTLY else YoutubeDL.UpdateChannel.STABLE
        return try {
            val status = YoutubeDL.getInstance().updateYoutubeDL(context, channel)
            ytDlpVersion = YoutubeDL.getInstance().version(context) ?: ytDlpVersion
            p.edit().putLong(YTDLP_CHECKED, System.currentTimeMillis()).apply()
            status == YoutubeDL.UpdateStatus.DONE
        } catch (e: Exception) {
            android.util.Log.w("OrbitEngine", "yt-dlp update failed", e)
            false
        }
    }

    fun prefs(context: Context) = context.getSharedPreferences("orbit_prefs", Context.MODE_PRIVATE)

    /** Set just before Orbit opens a share sheet or chat app, so the player doesn't pop up a small window over it. */
    @Volatile var sharingUntil = 0L
    fun markSharing() { sharingUntil = System.currentTimeMillis() + 4000 }

    fun defaultSaveDir(context: Context): File {
        val fallback = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir, "Orbit")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            fallback.mkdirs()
            return fallback
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            fallback.mkdirs()
            return fallback
        }
        val pubDownloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val orbitDir = File(pubDownloads, "Orbit")
        if (orbitDir.exists() || orbitDir.mkdirs()) {
            return orbitDir
        }
        fallback.mkdirs()
        return fallback
    }

    fun currentSaveDir(context: Context): File {
        val saved = prefs(context).getString("save_dir", null)
        if (!saved.isNullOrBlank() && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val f = File(saved)
            if ((f.exists() || f.mkdirs()) && f.canWrite()) return f
        }
        return defaultSaveDir(context)
    }

    fun mediaUri(context: Context, path: String): Uri =
        if (path.startsWith("content://")) Uri.parse(path)
        else FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", File(path))

    fun mediaExists(context: Context, path: String): Boolean {
        if (path.isBlank()) return false
        if (!path.startsWith("content://")) return File(path).exists()
        return try {
            context.contentResolver.query(Uri.parse(path), arrayOf(MediaStore.MediaColumns._ID), null, null, null)
                ?.use { it.count > 0 } ?: false
        } catch (_: Exception) {
            try {
                context.contentResolver.openFileDescriptor(Uri.parse(path), "r")?.use { true } ?: false
            } catch (_: Exception) { false }
        }
    }

    /** A file name that every chat app and file manager accepts: no emoji, brackets or reserved characters. */
    fun safeName(raw: String?, fallback: String): String {
        val cleaned = (raw ?: "")
            .replace(Regex("""[\\/:*?"<>|\[\]\u0000-\u001F]"""), " ")
            .replace(Regex("[\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u206F\\uFE0E\\uFE0F\\uFEFF]"), "")
            .replace(Regex("""[\uD800-\uDBFF][\uDC00-\uDFFF]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim(' ', '.')
            .take(80)
            .trim(' ', '.')
        return cleaned.ifBlank { fallback }
    }

    private fun displayName(context: Context, uri: Uri): String? = try {
        context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (_: Exception) { null }

    private fun vaultDir(context: Context): File = File(context.filesDir, "vault").apply { mkdirs() }

    /** Moves a library file into app-private storage so the phone gallery cannot see it. Returns the new path. */
    fun moveToVault(context: Context, path: String): String {
        val name = if (path.startsWith("content://")) displayName(context, Uri.parse(path)) ?: "media_${System.currentTimeMillis()}.mp4"
        else File(path).name
        var target = File(vaultDir(context), name)
        if (target.exists()) target = File(vaultDir(context), "${System.currentTimeMillis()}_$name")
        if (path.startsWith("content://")) {
            val input = context.contentResolver.openInputStream(Uri.parse(path))
                ?: throw java.io.IOException("Could not read the file.")
            try {
                input.use { src -> target.outputStream().use { src.copyTo(it) } }
            } catch (e: Exception) {
                target.delete()
                throw e
            }
        } else {
            File(path).copyTo(target, overwrite = false)
        }
        deleteStoredMedia(context, path)
        return target.absolutePath
    }

    /** Copies any readable media into the vault and leaves the original alone. */
    fun copyUriToVault(context: Context, uri: Uri): File {
        val name = displayName(context, uri) ?: "media_${System.currentTimeMillis()}"
        var target = File(vaultDir(context), name)
        if (target.exists()) target = File(vaultDir(context), "${System.currentTimeMillis()}_$name")
        val input = context.contentResolver.openInputStream(uri) ?: throw java.io.IOException("Could not read the file.")
        try {
            input.use { src -> target.outputStream().use { src.copyTo(it) } }
        } catch (ex: Exception) {
            target.delete()
            throw ex
        }
        return target
    }

    /** Publishes a vaulted file back to the public library. Returns the new media path. */
    fun restoreFromVault(context: Context, path: String): String {
        val file = File(path)
        if (!file.exists()) throw java.io.IOException("The vault file is missing.")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return publishMedia(context, file)
        // Before Android 10 files live in a normal folder, so move it back there for the gallery to find.
        val dir = currentSaveDir(context).apply { mkdirs() }
        val target = File(dir, file.name)
        file.copyTo(target, overwrite = true)
        file.delete()
        return publishMedia(context, target)
    }

    fun inVault(context: Context, path: String): Boolean = path.startsWith(vaultDir(context).path + File.separator)

    /**
     * Saves a finished copy made from a library item. A copy of a private item stays in the vault; anything else goes to
     * the gallery. [file] is a temporary file that the caller may delete afterwards.
     */
    fun publishCopy(context: Context, file: File, sourceId: String): String {
        val hidden = historyItem(context, sourceId)?.optBoolean("vault") == true
        if (!hidden && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return publishMedia(context, file)
        // Before Android 10 the gallery only finds files in a normal folder, so the copy has to move there.
        val dir = if (hidden) vaultDir(context) else currentSaveDir(context).apply { mkdirs() }
        var target = File(dir, file.name)
        if (target.exists()) target = File(dir, "${System.currentTimeMillis()}_${file.name}")
        try { file.copyTo(target) } catch (e: Exception) { target.delete(); throw e }
        return if (hidden) target.path else publishMedia(context, target)
    }

    fun publishMedia(context: Context, file: File): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), null, null)
            return file.absolutePath
        }
        val ext = file.extension.lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        val (collection, folder) = when {
            mime.startsWith("image/") -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_PICTURES
            mime.startsWith("video/") -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_MOVIES
            mime.startsWith("audio/") -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_MUSIC
            else -> MediaStore.Downloads.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_DOWNLOADS
        }
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/Orbit")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values)
            ?: throw java.io.IOException("Could not create a media library entry.")
        try {
            file.inputStream().use { input ->
                val output = resolver.openOutputStream(uri)
                    ?: throw java.io.IOException("Could not open media library entry.")
                output.use { input.copyTo(it) }
            }
            if (resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) <= 0) {
                throw java.io.IOException("Could not finish saving media to the library.")
            }
            file.delete()
            return uri.toString()
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    fun deleteStoredMedia(context: Context, path: String) {
        if (path.startsWith("content://")) {
            context.contentResolver.delete(Uri.parse(path), null, null)
        } else {
            val file = File(path)
            if (file.exists() && !file.delete()) throw java.io.IOException("Could not delete ${file.name}.")
            MediaScannerConnection.scanFile(context, arrayOf(path), null, null)
        }
    }

    /** Path or content URI of the saved file for a download id (running job first, then history). */
    fun findMediaPath(context: Context, id: String): String? {
        if (MediaLibrary.isDeviceId(id)) return MediaLibrary.deviceUri(id)?.toString()
        jobsById[id]?.file?.takeIf { it.isNotBlank() }?.let { if (mediaExists(context, it)) return it }
        val item = historyItem(context, id) ?: return null
        return item.optString("file").takeIf { mediaExists(context, it) }
    }

    fun historyItem(context: Context, id: String): JSONObject? {
        val arr = readHistory(context)
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            if (item.optString("id") == id) return item
        }
        return null
    }

    /** Library id of photo [index] of a download: the first one keeps the download's own id. */
    fun photoId(jobId: String, index: Int) = if (index == 0) jobId else "${jobId}_${index + 1}"

    /** Older versions kept a post's photos behind one entry, which hid all but the first. Each becomes its own item. */
    @Synchronized
    fun splitPhotoPosts(context: Context) {
        val arr = readHistory(context)
        val next = JSONArray()
        var changed = false
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val files = item.optJSONArray("files")
            if (files == null || files.length() < 2 || item.optBoolean("vault")) { next.put(item); continue }
            changed = true
            for (n in 0 until files.length()) {
                val path = files.optString(n)
                if (!mediaExists(context, path)) continue
                next.put(JSONObject(item.toString()).apply {
                    remove("files")
                    put("id", photoId(item.optString("id"), n))
                    put("title", item.optString("title").replace(Regex("""\s*\(\d+ Photos\)$"""), ""))
                    put("file", path)
                    if (n > 0) put("thumb", "")
                    put("size", try { context.contentResolver.openAssetFileDescriptor(mediaUri(context, path), "r")?.use { it.length } ?: 0L } catch (_: Exception) { 0L })
                })
            }
        }
        if (changed) writeHistory(context, next)
    }

    fun currentDefaultQuality(context: Context): String {
        return prefs(context).getString("default_quality", "best") ?: "best"
    }

    private fun historyFile(context: Context): File = File(context.filesDir, "history.json")

    @Synchronized
    fun readHistory(context: Context): JSONArray {
        val f = historyFile(context)
        return try {
            JSONArray(AtomicFile(f).openRead().bufferedReader(Charsets.UTF_8).use { it.readText() })
        } catch (_: Exception) {
            JSONArray()
        }
    }

    @Synchronized
    fun writeHistory(context: Context, arr: JSONArray) {
        val atomicFile = AtomicFile(historyFile(context))
        var stream: java.io.FileOutputStream? = null
        try {
            stream = atomicFile.startWrite()
            stream.write(arr.toString().toByteArray(Charsets.UTF_8))
            atomicFile.finishWrite(stream)
        } catch (_: Exception) {
            if (stream != null) atomicFile.failWrite(stream)
        }
    }

    @Synchronized
    fun clearHistory(context: Context) = writeHistory(context, JSONArray())

    /**
     * True only when every file of a history entry is certainly deleted. A content URI that Android answers with
     * zero rows is gone; one it refuses to answer (no permission, storage busy) is kept, so nothing is dropped by mistake.
     */
    fun historyItemGone(context: Context, item: JSONObject): Boolean {
        val files = item.optJSONArray("files")
        val paths = if (files != null && files.length() > 0) (0 until files.length()).map { files.optString(it) } else listOf(item.optString("file"))
        return paths.isNotEmpty() && paths.all { p ->
            when {
                p.isBlank() -> true
                p.startsWith("content://") -> try {
                    // Items in the trash (or still being written) still count as there: they can come back.
                    val cursor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        context.contentResolver.query(Uri.parse(p), arrayOf(MediaStore.MediaColumns._ID), android.os.Bundle().apply {
                            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
                            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                        }, null)
                    } else context.contentResolver.query(Uri.parse(p), arrayOf(MediaStore.MediaColumns._ID), null, null, null)
                    cursor?.use { it.count == 0 } ?: false
                } catch (_: Exception) { false }
                else -> File(p).let { !it.exists() && it.parentFile?.exists() == true }
            }
        }
    }

    /** Drops history entries by id without touching any files. */
    @Synchronized
    fun removeHistoryEntries(context: Context, ids: Set<String>) {
        val arr = readHistory(context)
        val next = JSONArray()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            if (item.optString("id") !in ids) next.put(item)
        }
        writeHistory(context, next)
    }

    /** Updates fields of one history entry in place. */
    @Synchronized
    fun updateHistoryItem(context: Context, id: String, change: (JSONObject) -> Unit) {
        val arr = readHistory(context)
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            if (item.optString("id") == id) { change(item); break }
        }
        writeHistory(context, arr)
    }

    @Synchronized
    /** Removes the entry and its files. Returns files Android wouldn't let Orbit delete itself (made before a reinstall). */
    fun deleteHistoryItem(context: Context, id: String): List<String> {
        val blocked = ArrayList<String>()
        val remove = { p: String ->
            try { deleteStoredMedia(context, p) } catch (_: SecurityException) { if (mediaExists(context, p)) blocked.add(p) }
            Unit
        }
        val arr = readHistory(context)
        val next = JSONArray()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            if (item.optString("id") != id) {
                next.put(item)
                continue
            }
            val paths = item.optJSONArray("files")
            if (paths != null && paths.length() > 0) {
                for (j in 0 until paths.length()) remove(paths.optString(j))
            } else {
                val path = item.optString("file")
                if (path.isNotBlank()) {
                    val legacyAlbum = if (path.startsWith("content://")) emptyList() else
                        File(path).parentFile?.listFiles()?.filter { it.isFile && it.name.contains("[$id]") }
                            ?.map { it.absolutePath }.orEmpty()
                    (legacyAlbum.ifEmpty { listOf(path) }).forEach { remove(it) }
                }
            }
        }
        writeHistory(context, next)
        return blocked
    }

    @Synchronized
    fun addHistoryItem(
        context: Context,
        id: String,
        title: String,
        site: String,
        thumb: String,
        quality: String,
        file: String,
        size: Long,
        files: List<String> = emptyList(),
        url: String = "",
        height: Int = 0,
        codec: String = "",
        shareReady: Boolean = false
    ) {
        val arr = readHistory(context)
        val next = JSONArray()
        val item = JSONObject().apply {
            put("id", id)
            put("title", title)
            put("site", site)
            put("url", url)
            put("thumb", thumb)
            put("quality", quality)
            put("file", file)
            put("size", size)
            if (height > 0) put("height", height)
            if (codec.isNotBlank()) put("codec", codec)
            put("share_ready", shareReady)
            put("share_v", SHARE_RULES)
            if (files.isNotEmpty()) put("files", JSONArray(files))
            put("t", System.currentTimeMillis() / 1000L)
            if (inVault(context, file)) put("vault", true)
        }
        next.put(item)
        for (i in 0 until minOf(arr.length(), 399)) {
            val old = arr.optJSONObject(i) ?: continue
            if (old.optString("id") != id) {
                next.put(old)
            }
        }
        writeHistory(context, next)
    }

    fun extractUrl(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val regex = Regex("""https?://[^\s]+""", RegexOption.IGNORE_CASE)
        val match = regex.find(text)?.value ?: return null
        return match.trimEnd('.', ',', ';', '!', '?', ')', ']', '}', '"', '\'')
    }

    fun cleanErrorMessage(raw: String?): String = ErrorText.friendly(raw)

    fun openMediaFile(context: Context, file: File): Boolean {
        if (!file.exists()) return false
        val ext = file.extension.lowercase()
        val mime = when (ext) {
            "mp3", "m4a", "opus", "wav" -> "audio/*"
            "mp4", "mkv", "webm" -> "video/*"
            "jpg", "jpeg", "png", "webp", "gif" -> "image/*"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
        }
        return try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(intent, file.name).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
            true
        } catch (_: Exception) {
            false
        }
    }

    data class DownloadJob(
        val id: String,
        val url: String,
        var title: String,
        var site: String = "Video",
        var thumb: String = "",
        var quality: String = "best",
        var state: String = "downloading",
        var percent: Double = 0.0,
        var speed: String = "",
        var eta: String = "",
        var file: String = "",
        var size: Long = 0L,
        var error: String = "",
        var isImage: Boolean = false,
        var directUrl: String = "",
        var imageUrls: List<String> = emptyList(),
        var shareReady: Boolean = true,
        var stage: String = "",
        /** Made from a private item: its name and picture stay out of notifications and lists. */
        val hidden: Boolean = false
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id)
            put("title", if (hidden) "Private video" else title)
            put("site", site)
            put("url", url)
            put("thumb", thumb)
            put("quality", quality)
            put("state", state)
            put("stage", stage)
            put("shareReady", shareReady)
            put("percent", percent)
            put("speed", speed)
            put("eta", eta)
            put("file", if (hidden) "" else file)
            put("size", size)
            put("error", error)
            put("isImage", isImage)
            val imgArr = JSONArray()
            imageUrls.forEach { imgArr.put(it) }
            put("imageUrls", imgArr)
            put("count", imageUrls.size)
        }
    }

    val activeJobs = java.util.concurrent.CopyOnWriteArrayList<DownloadJob>()
    val jobsById = java.util.concurrent.ConcurrentHashMap<String, DownloadJob>()

    // ---- Unfinished downloads survive the app process being killed ----------------------------
    // Android (especially Xiaomi/Oppo/Vivo/Huawei skins) can kill Orbit while it is in the
    // background. Every running job is recorded here and resumed when the service restarts.

    private const val PENDING_KEY = "pending_jobs"
    const val MAX_RESUME_ATTEMPTS = 3

    @Synchronized
    fun savePending(context: Context, job: DownloadJob, attempts: Int) {
        val root = try { JSONObject(prefs(context).getString(PENDING_KEY, "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
        root.put(job.id, JSONObject().apply {
            put("url", job.url)
            put("title", job.title)
            put("site", job.site)
            put("thumb", job.thumb)
            put("quality", job.quality)
            put("isImage", job.isImage)
            put("directUrl", job.directUrl)
            put("shareReady", job.shareReady)
            put("attempts", attempts)
            put("paused", job.state == "paused" && job.stage == "Paused")   // paused by the user: comes back paused
            put("imageUrls", JSONArray(job.imageUrls))
        })
        prefs(context).edit().putString(PENDING_KEY, root.toString()).apply()
    }

    @Synchronized
    fun removePending(context: Context, id: String) {
        val root = try { JSONObject(prefs(context).getString(PENDING_KEY, "{}") ?: "{}") } catch (_: Exception) { return }
        if (root.has(id)) {
            root.remove(id)
            prefs(context).edit().putString(PENDING_KEY, root.toString()).apply()
        }
    }

    @Synchronized
    fun loadPending(context: Context): List<Pair<DownloadJob, Int>> {
        val root = try { JSONObject(prefs(context).getString(PENDING_KEY, "{}") ?: "{}") } catch (_: Exception) { return emptyList() }
        val out = mutableListOf<Pair<DownloadJob, Int>>()
        for (id in root.keys().asSequence().toList()) {
            val o = root.optJSONObject(id) ?: continue
            val imgs = o.optJSONArray("imageUrls")
            val urls = (0 until (imgs?.length() ?: 0)).mapNotNull { imgs?.optString(it)?.takeIf { s -> s.isNotBlank() } }
            out += DownloadJob(
                id = id,
                url = o.optString("url"),
                title = o.optString("title", "Downloading…"),
                site = o.optString("site", "Video"),
                thumb = o.optString("thumb"),
                quality = o.optString("quality", "best"),
                state = if (o.optBoolean("paused")) "paused" else "queued",
                isImage = o.optBoolean("isImage"),
                directUrl = o.optString("directUrl"),
                imageUrls = urls,
                shareReady = o.optBoolean("shareReady", true)
            ) to o.optInt("attempts", 0)
        }
        return out
    }

    fun currentShareReady(context: Context): Boolean = prefs(context).getBoolean("share_ready", true)

    data class CustomMediaInfo(
        val title: String,
        val site: String,
        val uploader: String,
        val duration: Int = 0,
        val thumbnail: String = "",
        val directVideoUrl: String = "",
        val imageUrls: List<String> = emptyList(),
        val mediaType: String = "video"
    )

    fun resolveDirectImage(rawUrl: String): CustomMediaInfo? {
        val clean = extractUrl(rawUrl) ?: rawUrl
        val lower = clean.lowercase()
        val path = try { Uri.parse(clean).path?.lowercase() ?: "" } catch (_: Exception) { "" }
        val isImgExt = path.endsWith(".jpg") || path.endsWith(".jpeg") || path.endsWith(".png") ||
                path.endsWith(".webp") || path.endsWith(".gif") || path.endsWith(".bmp") ||
                path.endsWith(".avif") || path.endsWith(".heic") ||
                lower.contains("format=jpg") || lower.contains("format=png") || lower.contains("format=webp") ||
                lower.contains(".jpg?") || lower.contains(".jpeg?") || lower.contains(".png?") || lower.contains(".webp?")
        if (!isImgExt) return null
        val fileName = path.substringAfterLast("/").substringBefore(".").ifBlank { "Image" }
        return CustomMediaInfo(
            title = fileName,
            site = try { Uri.parse(clean).host?.removePrefix("www.")?.substringBefore(".")?.replaceFirstChar { it.uppercase() } ?: "Image" } catch (_: Exception) { "Image" },
            uploader = try { Uri.parse(clean).host ?: "" } catch (_: Exception) { "" },
            duration = 0,
            thumbnail = clean,
            directVideoUrl = clean,
            imageUrls = listOf(clean),
            mediaType = "image"
        )
    }

    fun resolveTikTok(rawUrl: String): CustomMediaInfo? {
        val clean = extractUrl(rawUrl) ?: rawUrl
        if (!clean.contains("tiktok.com", ignoreCase = true)) return null
        return resolveViaTikwm(clean, "TikTok")
    }

    /** The public converter behind TikTok and Douyin downloads. It allows one request per second, so a "busy" answer is retried once. */
    fun resolveViaTikwm(clean: String, site: String): CustomMediaInfo? {
        for (attempt in 0..1) {
            val (busy, info) = tikwmOnce(clean, site)
            if (info != null || !busy) return info
            try { Thread.sleep(1300) } catch (_: InterruptedException) { return null }
        }
        return null
    }

    /** Returns (busy, info): busy=true means the service refused because of its rate limit. */
    private fun tikwmOnce(clean: String, site: String): Pair<Boolean, CustomMediaInfo?> {
        try {
            val apiUrl = "https://www.tikwm.com/api/?hd=1&url=" + java.net.URLEncoder.encode(clean, "UTF-8")
            val conn = (java.net.URL(apiUrl).openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 12000
                readTimeout = 15000
                setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode != 200) { conn.disconnect(); return Pair(false, null) }
            val resText = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            conn.disconnect()
            val root = JSONObject(resText)
            if (root.optInt("code", -1) != 0) {
                return Pair(root.optString("msg").contains("limit", ignoreCase = true), null)
            }
            val data = root.optJSONObject("data") ?: return Pair(false, null)
            val title = data.optString("title").ifBlank { "$site media" }.take(80)
            val uploader = data.optJSONObject("author")?.optString("nickname")?.ifBlank { site } ?: site
            val cover = data.optString("origin_cover").ifBlank { data.optString("cover") }
            val imagesArr = data.optJSONArray("images")
            if (imagesArr != null && imagesArr.length() > 0) {
                val imgs = mutableListOf<String>()
                for (i in 0 until imagesArr.length()) {
                    val u = imagesArr.optString(i)
                    if (u.isNotBlank()) imgs.add(u)
                }
                if (imgs.isNotEmpty()) {
                    return Pair(false, CustomMediaInfo(title, site, uploader, 0, imgs.first(), imgs.first(), imgs, "image"))
                }
            }
            val playUrl = data.optString("hdplay").ifBlank { data.optString("play") }
            if (playUrl.isNotBlank()) {
                return Pair(false, CustomMediaInfo(title, site, uploader, data.optInt("duration", 0), cover, playUrl, emptyList(), "video"))
            }
        } catch (_: Exception) {}
        return Pair(false, null)
    }

    /* Site sign-in: cookies from the user's own login, kept in the app's private storage and used only by yt-dlp on this phone. */
    data class SignInSite(val key: String, val name: String, val loginUrl: String, val hosts: List<String>, val cookieUrls: List<String>, val domain: String)
    val signInSites = listOf(
        SignInSite("reddit", "Reddit", "https://www.reddit.com/login/", listOf("reddit.com", "redd.it"), listOf("https://www.reddit.com", "https://reddit.com"), ".reddit.com"),
        SignInSite("vimeo", "Vimeo", "https://vimeo.com/log_in", listOf("vimeo.com"), listOf("https://vimeo.com", "https://player.vimeo.com"), ".vimeo.com"),
        SignInSite("instagram", "Instagram", "https://www.instagram.com/accounts/login/", listOf("instagram.com"), listOf("https://www.instagram.com"), ".instagram.com"),
        SignInSite("facebook", "Facebook", "https://m.facebook.com/login/", listOf("facebook.com", "fb.watch"), listOf("https://www.facebook.com", "https://m.facebook.com"), ".facebook.com"),
        SignInSite("x", "X", "https://x.com/i/flow/login", listOf("x.com", "twitter.com"), listOf("https://x.com"), ".x.com"),
        SignInSite("douyin", "Douyin", "https://www.douyin.com/", listOf("douyin.com", "iesdouyin.com"), listOf("https://www.douyin.com"), ".douyin.com")
    )
    fun cookieFile(context: Context, key: String) = File(File(context.filesDir, "accounts").apply { mkdirs() }, "$key.txt")
    fun signedIn(context: Context, key: String) = cookieFile(context, key).length() > 0
    fun cookiesForUrl(context: Context, url: String): File? {
        val host = try { Uri.parse(url).host.orEmpty().lowercase() } catch (_: Exception) { "" }
        val site = signInSites.firstOrNull { s -> s.hosts.any { host == it || host.endsWith(".$it") } } ?: return null
        return cookieFile(context, site.key).takeIf { it.length() > 0 }
    }
    val pausedIds: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /* Notification history: what really happened to each download, kept across app restarts (newest 100). */
    private fun noticesFile(context: Context) = File(context.filesDir, "notices.json")

    @Synchronized
    fun readNotices(context: Context): JSONArray = try {
        val f = noticesFile(context)
        if (f.exists()) JSONArray(f.readText()) else JSONArray()
    } catch (_: Exception) { JSONArray() }

    @Synchronized
    fun addNotice(context: Context, id: String, state: String, title: String, body: String, thumb: String = "", url: String = "") {
        val old = readNotices(context)
        val next = JSONArray()
        next.put(JSONObject().put("id", id).put("state", state).put("title", title).put("body", body)
            .put("t", System.currentTimeMillis() / 1000L).put("read", false).put("thumb", thumb).put("url", url))
        for (i in 0 until minOf(old.length(), 99)) {
            val o = old.optJSONObject(i) ?: continue
            if (!(o.optString("id") == id && o.optString("state") == state)) next.put(o)
        }
        try { noticesFile(context).writeText(next.toString()) } catch (_: Exception) {}
    }

    @Synchronized
    fun markNoticesRead(context: Context) {
        val a = readNotices(context)
        for (i in 0 until a.length()) a.optJSONObject(i)?.put("read", true)
        try { noticesFile(context).writeText(a.toString()) } catch (_: Exception) {}
    }

    @Synchronized
    fun clearNotices(context: Context) { noticesFile(context).delete() }

    /** Removes one notice (swiped away in the page), matched by its download id and time. */
    /** Everything the Updates list says about one item. */
    @Synchronized
    fun forgetNotices(context: Context, id: String) {
        val next = JSONArray()
        val a = readNotices(context)
        for (i in 0 until a.length()) a.optJSONObject(i)?.let { if (it.optString("id") != id) next.put(it) }
        if (next.length() != a.length()) try { noticesFile(context).writeText(next.toString()) } catch (_: Exception) {}
    }

    @Synchronized
    fun removeNotice(context: Context, id: String, t: Long) {
        val a = readNotices(context)
        val next = JSONArray()
        for (i in 0 until a.length()) {
            val n = a.optJSONObject(i) ?: continue
            if (!(n.optString("id") == id && n.optLong("t") == t)) next.put(n)
        }
        try { noticesFile(context).writeText(next.toString()) } catch (_: Exception) {}
    }

    /**
     * The player.vimeo.com address of a Vimeo link. yt-dlp's Vimeo player extractor reads it without an account and
     * picks the proper H.264 stream; handing yt-dlp the raw HLS playlist instead makes it report "DRM protected".
     */
    fun vimeoPlayerUrl(rawUrl: String): String? {
        val m = Regex("""vimeo\.com/(?:video/|channels/[^/]+/|groups/[^/]+/videos/)?(\d+)(?:/([0-9a-f]{6,}))?""", RegexOption.IGNORE_CASE).find(rawUrl) ?: return null
        val hash = m.groupValues[2].ifBlank { Regex("""[?&]h=([0-9a-f]+)""").find(rawUrl)?.groupValues?.get(1).orEmpty() }
        return "https://player.vimeo.com/video/${m.groupValues[1]}" + if (hash.isNotBlank()) "?h=$hash" else ""
    }

    /** Public Vimeo videos: the embed page carries the HLS stream that yt-dlp's login-walled web client no longer reaches. */
    fun resolveVimeo(rawUrl: String): CustomMediaInfo? {
        val m = Regex("""vimeo\.com/(?:video/|channels/[^/]+/|groups/[^/]+/videos/)?(\d+)(?:/([0-9a-f]{6,}))?""", RegexOption.IGNORE_CASE).find(rawUrl) ?: return null
        val hash = m.groupValues[2].ifBlank { Regex("""[?&]h=([0-9a-f]+)""").find(rawUrl)?.groupValues?.get(1).orEmpty() }
        return try {
            val page = "https://player.vimeo.com/video/${m.groupValues[1]}" + if (hash.isNotBlank()) "?h=$hash" else ""
            val conn = (java.net.URL(page).openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 15000
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36")
            }
            if (conn.responseCode != 200) { conn.disconnect(); return null }
            val html = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            conn.disconnect()
            val at = html.indexOf("playerConfig")
            if (at < 0) return null
            val cfg = org.json.JSONTokener(html.substring(html.indexOf('{', at))).nextValue() as? JSONObject ?: return null
            val hls = cfg.optJSONObject("request")?.optJSONObject("files")?.optJSONObject("hls") ?: return null
            val cdns = hls.optJSONObject("cdns") ?: return null
            val cdn = cdns.optJSONObject(hls.optString("default_cdn")) ?: cdns.keys().asSequence().mapNotNull { cdns.optJSONObject(it) }.firstOrNull() ?: return null
            val stream = cdn.optString("url").takeIf { it.isNotBlank() } ?: return null
            val video = cfg.optJSONObject("video")
            CustomMediaInfo(
                title = video?.optString("title").orEmpty().ifBlank { "Vimeo video" },
                site = "Vimeo",
                uploader = video?.optJSONObject("owner")?.optString("name").orEmpty(),
                duration = video?.optInt("duration", 0) ?: 0,
                thumbnail = video?.optJSONObject("thumbs")?.let { t -> t.optString("base").ifBlank { t.optString("1280") } }.orEmpty(),
                directVideoUrl = stream,
                imageUrls = emptyList(),
                mediaType = "video"
            )
        } catch (_: Exception) { null }
    }

    fun resolveTwitter(rawUrl: String): CustomMediaInfo? {
        val clean = extractUrl(rawUrl) ?: rawUrl
        if (!clean.contains("twitter.com", ignoreCase = true) &&
            !clean.contains("x.com", ignoreCase = true) &&
            !clean.contains("t.co/", ignoreCase = true)
        ) return null
        try {
            var resolvedUrl = clean
            if (resolvedUrl.contains("t.co/", ignoreCase = true)) {
                val c = (java.net.URL(resolvedUrl).openConnection() as java.net.HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 8000
                    readTimeout = 8000
                }
                if (c.responseCode in 300..399) {
                    resolvedUrl = c.getHeaderField("Location") ?: resolvedUrl
                }
                c.disconnect()
            }
            val match = Regex("""(?:twitter\.com|x\.com)/[^/]+/status/(\d+)""", RegexOption.IGNORE_CASE).find(resolvedUrl)
                ?: return null
            val tweetId = match.groupValues[1]

            try {
                val fxConn = (java.net.URL("https://api.fxtwitter.com/i/status/$tweetId").openConnection() as java.net.HttpURLConnection).apply {
                    connectTimeout = 10000
                    readTimeout = 12000
                    setRequestProperty("User-Agent", "Orbit/1.0")
                    setRequestProperty("Accept", "application/json")
                }
                if (fxConn.responseCode == 200) {
                    val body = fxConn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    fxConn.disconnect()
                    val tweet = JSONObject(body).optJSONObject("tweet")
                    if (tweet != null) {
                        val title = tweet.optString("text").ifBlank { "X Post" }.take(80)
                        val uploader = tweet.optJSONObject("author")?.optString("name")?.ifBlank { "X" } ?: "X"
                        val media = tweet.optJSONObject("media")
                        val videos = media?.optJSONArray("videos")
                        if (videos != null && videos.length() > 0) {
                            val vObj = videos.optJSONObject(0)
                            val vUrl = vObj?.optString("url") ?: ""
                            val vThumb = vObj?.optString("thumbnail_url") ?: ""
                            val vDur = vObj?.optDouble("duration", 0.0)?.toInt() ?: 0
                            if (vUrl.isNotBlank()) {
                                return CustomMediaInfo(
                                    title = title,
                                    site = "X",
                                    uploader = uploader,
                                    duration = vDur,
                                    thumbnail = vThumb,
                                    directVideoUrl = vUrl,
                                    imageUrls = emptyList(),
                                    mediaType = "video"
                                )
                            }
                        }
                        val photos = media?.optJSONArray("photos")
                        if (photos != null && photos.length() > 0) {
                            val pList = mutableListOf<String>()
                            for (i in 0 until photos.length()) {
                                val pUrl = photos.optJSONObject(i)?.optString("url") ?: ""
                                if (pUrl.isNotBlank()) {
                                    pList.add(if (pUrl.contains("?")) pUrl else "$pUrl?name=orig")
                                }
                            }
                            if (pList.isNotEmpty()) {
                                return CustomMediaInfo(
                                    title = title,
                                    site = "X",
                                    uploader = uploader,
                                    duration = 0,
                                    thumbnail = pList.first(),
                                    directVideoUrl = pList.first(),
                                    imageUrls = pList,
                                    mediaType = "image"
                                )
                            }
                        }
                    }
                } else {
                    fxConn.disconnect()
                }
            } catch (_: Exception) {}

            val synConn = (java.net.URL("https://cdn.syndication.twimg.com/tweet-result?id=$tweetId&token=x").openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 12000
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            if (synConn.responseCode == 200) {
                val synBody = synConn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                synConn.disconnect()
                val synJson = JSONObject(synBody)
                val title = synJson.optString("text").ifBlank { "X Post" }.take(80)
                val uploader = synJson.optJSONObject("user")?.optString("name")?.ifBlank { "X" } ?: "X"
                val photos = synJson.optJSONArray("photos")
                if (photos != null && photos.length() > 0) {
                    val pList = mutableListOf<String>()
                    for (i in 0 until photos.length()) {
                        val u = photos.optJSONObject(i)?.optString("url") ?: ""
                        if (u.isNotBlank()) pList.add(if (u.contains("?")) u else "$u?name=orig")
                    }
                    if (pList.isNotEmpty()) {
                        return CustomMediaInfo(
                            title = title,
                            site = "X",
                            uploader = uploader,
                            duration = 0,
                            thumbnail = pList.first(),
                            directVideoUrl = pList.first(),
                            imageUrls = pList,
                            mediaType = "image"
                        )
                    }
                }
            } else {
                synConn.disconnect()
            }
        } catch (_: Exception) {}
        return null
    }

    fun resolveInstagram(rawUrl: String): CustomMediaInfo? {
        val clean = extractUrl(rawUrl) ?: rawUrl
        if (!clean.contains("instagram.com", ignoreCase = true)) return null
        try {
            var currentUrl = clean
            val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
            if (currentUrl.contains("/share/", ignoreCase = true)) {
                for (i in 0..4) {
                    val c = (java.net.URL(currentUrl).openConnection() as java.net.HttpURLConnection).apply {
                        instanceFollowRedirects = false
                        connectTimeout = 8000
                        readTimeout = 8000
                        setRequestProperty("User-Agent", ua)
                    }
                    val code = c.responseCode
                    val loc = c.getHeaderField("Location")
                    c.disconnect()
                    if (code in 300..399 && !loc.isNullOrBlank()) {
                        currentUrl = if (loc.startsWith("http")) loc else java.net.URL(java.net.URL(currentUrl), loc).toString()
                    } else {
                        break
                    }
                }
            }
            val scMatch = Regex("""instagram\.com/(?:[^/]+/)?(?:p|reel|reels|tv)/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE).find(currentUrl)
                ?: return null
            val shortcode = scMatch.groupValues[1]

            val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
            var pk = java.math.BigInteger.ZERO
            val base = java.math.BigInteger.valueOf(64)
            for (ch in shortcode.take(11)) {
                val idx = alphabet.indexOf(ch)
                if (idx < 0) break
                pk = pk.multiply(base).add(java.math.BigInteger.valueOf(idx.toLong()))
            }
            val mediaId = pk.toString()

            val postBody = "variables=" + java.net.URLEncoder.encode("""{"media_id":"$mediaId"}""", "UTF-8") +
                    "&doc_id=27130156389949648&lsd=AVqbxe3J_YA"
            val gqlConn = (java.net.URL("https://www.instagram.com/api/graphql").openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 12000
                readTimeout = 15000
                setRequestProperty("User-Agent", ua)
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                setRequestProperty("X-IG-App-ID", "936619743392459")
                setRequestProperty("X-FB-LSD", "AVqbxe3J_YA")
                setRequestProperty("X-ASBD-ID", "129477")
                setRequestProperty("Sec-Fetch-Site", "same-origin")
                setRequestProperty("Referer", "https://www.instagram.com/p/$shortcode/")
            }
            gqlConn.outputStream.use { it.write(postBody.toByteArray(Charsets.UTF_8)) }
            if (gqlConn.responseCode == 200) {
                val gqlText = gqlConn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                gqlConn.disconnect()
                val info = JSONObject(gqlText)
                    .optJSONObject("data")
                    ?.optJSONObject("xig_polaris_media")
                    ?.optJSONObject("if_not_gated_logged_out")
                if (info != null) {
                    val uploader = info.optJSONObject("user")?.optString("username")?.ifBlank { "Instagram" } ?: "Instagram"
                    val title = info.optJSONObject("caption")?.optString("text")?.ifBlank { "Instagram Post" }?.take(80) ?: "Instagram Post"
                    val mediaType = info.optInt("media_type", 0)
                    val topImg = info.optJSONObject("image_versions2")?.optJSONArray("candidates")?.optJSONObject(0)?.optString("url")
                        ?.ifBlank { info.optString("display_uri") } ?: info.optString("display_uri")

                    if (mediaType == 1 && topImg.isNotBlank()) {
                        return CustomMediaInfo(
                            title = title,
                            site = "Instagram",
                            uploader = uploader,
                            duration = 0,
                            thumbnail = topImg,
                            directVideoUrl = topImg,
                            imageUrls = listOf(topImg),
                            mediaType = "image"
                        )
                    } else if (mediaType == 2) {
                        val vUrl = info.optJSONArray("video_versions")?.optJSONObject(0)?.optString("url") ?: ""
                        if (vUrl.isNotBlank()) {
                            return CustomMediaInfo(
                                title = title,
                                site = "Instagram",
                                uploader = uploader,
                                duration = 0,
                                thumbnail = topImg,
                                directVideoUrl = vUrl,
                                imageUrls = emptyList(),
                                mediaType = "video"
                            )
                        }
                    } else if (mediaType == 8) {
                        val carousel = info.optJSONArray("carousel_media")
                        if (carousel != null && carousel.length() > 0) {
                            val photoList = mutableListOf<String>()
                            var firstVideoUrl = ""
                            for (i in 0 until carousel.length()) {
                                val item = carousel.optJSONObject(i) ?: continue
                                val itemType = item.optInt("media_type", 1)
                                val itemImg = item.optJSONObject("image_versions2")?.optJSONArray("candidates")?.optJSONObject(0)?.optString("url")
                                    ?.ifBlank { item.optString("display_uri") } ?: item.optString("display_uri")
                                val itemVid = item.optJSONArray("video_versions")?.optJSONObject(0)?.optString("url") ?: ""
                                if (itemType == 1 && itemImg.isNotBlank()) {
                                    photoList.add(itemImg)
                                } else if (itemType == 2 && itemVid.isNotBlank() && firstVideoUrl.isBlank()) {
                                    firstVideoUrl = itemVid
                                } else if (itemImg.isNotBlank() && itemVid.isBlank()) {
                                    photoList.add(itemImg)
                                }
                            }
                            if (photoList.isNotEmpty()) {
                                return CustomMediaInfo(
                                    title = title,
                                    site = "Instagram",
                                    uploader = uploader,
                                    duration = 0,
                                    thumbnail = photoList.first(),
                                    directVideoUrl = photoList.first(),
                                    imageUrls = photoList,
                                    mediaType = "image"
                                )
                            } else if (firstVideoUrl.isNotBlank()) {
                                return CustomMediaInfo(
                                    title = title,
                                    site = "Instagram",
                                    uploader = uploader,
                                    duration = 0,
                                    thumbnail = topImg,
                                    directVideoUrl = firstVideoUrl,
                                    imageUrls = emptyList(),
                                    mediaType = "video"
                                )
                            }
                        }
                    }
                }
            } else {
                gqlConn.disconnect()
            }

            val botConn = (java.net.URL("https://www.instagram.com/p/$shortcode/").openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 12000
                setRequestProperty("User-Agent", "facebookexternalhit/1.1 (+http://www.facebook.com/externalhit_uatext.php)")
            }
            if (botConn.responseCode == 200) {
                val botHtml = botConn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                botConn.disconnect()
                val hasOgVideo = Regex("""property=["']og:video""", RegexOption.IGNORE_CASE).containsMatchIn(botHtml)
                if (!hasOgVideo && !currentUrl.contains("/reel/", ignoreCase = true)) {
                    val ogImgMatch = Regex("""property=["']og:image["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(botHtml)
                        ?: Regex("""content=["']([^"']+)["'][^>]+property=["']og:image["']""", RegexOption.IGNORE_CASE).find(botHtml)
                    val imgUrl = ogImgMatch?.groupValues?.getOrNull(1)?.replace("&amp;", "&")?.trim() ?: ""
                    if (imgUrl.isNotBlank()) {
                        val titleMatch = Regex("""property=["']og:title["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(botHtml)
                        val title = titleMatch?.groupValues?.getOrNull(1)?.replace("&amp;", "&")?.take(80) ?: "Instagram Photo"
                        return CustomMediaInfo(
                            title = title,
                            site = "Instagram",
                            uploader = "Instagram",
                            duration = 0,
                            thumbnail = imgUrl,
                            directVideoUrl = imgUrl,
                            imageUrls = listOf(imgUrl),
                            mediaType = "image"
                        )
                    }
                }
            } else {
                botConn.disconnect()
            }
        } catch (_: Exception) {}
        return null
    }

    fun resolveSocialAndWebImage(rawUrl: String): CustomMediaInfo? {
        val clean = extractUrl(rawUrl) ?: rawUrl
        if (!clean.startsWith("http://") && !clean.startsWith("https://")) return null

        resolveTikTok(clean)?.takeIf { it.mediaType == "image" }?.let { return it }
        resolveInstagram(clean)?.takeIf { it.mediaType == "image" }?.let { return it }
        resolveTwitter(clean)?.takeIf { it.mediaType == "image" }?.let { return it }
        resolvePinterest(clean)?.takeIf { it.mediaType == "image" }?.let { return it }
        resolveXiaohongshu(clean)?.takeIf { it.mediaType == "image" }?.let { return it }
        // Facebook shows its photos only to a real browser now (its preview bot gets an empty page). Photo and post
        // links were already tried by the callers, so only other Facebook links are opened here.
        if (FacebookWeb.isFacebook(clean) && !FacebookWeb.isPhotoOrPostUrl(clean)) {
            appContext?.let { ctx -> try { FacebookWeb.resolve(ctx, clean) } catch (_: Throwable) { null } }?.let { return it }
        }

        try {
            var currentUrl = clean
            val isSocialWall = currentUrl.contains("facebook.com", true) ||
                    currentUrl.contains("fb.com", true) ||
                    currentUrl.contains("threads.net", true) ||
                    currentUrl.contains("threads.com", true) ||
                    currentUrl.contains("instagram.com", true)
            val ua = if (isSocialWall) {
                "facebookexternalhit/1.1 (+http://www.facebook.com/externalhit_uatext.php)"
            } else {
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
            }
            var html = ""

            for (i in 0..5) {
                val conn = (java.net.URL(currentUrl).openConnection() as java.net.HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 12000
                    readTimeout = 15000
                    setRequestProperty("User-Agent", ua)
                    setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8")
                    setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                }
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (!loc.isNullOrBlank()) {
                        currentUrl = if (loc.startsWith("http")) loc else java.net.URL(java.net.URL(currentUrl), loc).toString()
                        continue
                    }
                }
                val contentType = conn.contentType?.lowercase() ?: ""
                if (contentType.startsWith("image/")) {
                    conn.disconnect()
                    val fileName = try {
                        Uri.parse(currentUrl).path?.substringAfterLast("/")?.substringBefore(".")?.ifBlank { "Photo" } ?: "Photo"
                    } catch (_: Exception) { "Photo" }
                    return CustomMediaInfo(
                        title = fileName,
                        site = try { Uri.parse(currentUrl).host?.removePrefix("www.")?.substringBefore(".")?.replaceFirstChar { it.uppercase() } ?: "Image" } catch (_: Exception) { "Image" },
                        uploader = try { Uri.parse(currentUrl).host ?: "" } catch (_: Exception) { "" },
                        duration = 0,
                        thumbnail = currentUrl,
                        directVideoUrl = currentUrl,
                        imageUrls = listOf(currentUrl),
                        mediaType = "image"
                    )
                }

                html = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                currentUrl = conn.url.toString()
                conn.disconnect()
                break
            }

            if (html.isBlank()) return null
            val siteName = try { Uri.parse(currentUrl).host?.removePrefix("www.")?.substringBefore(".")?.replaceFirstChar { it.uppercase() } ?: "Web" } catch (_: Exception) { "Web" }
            // Video posts also expose og:image for their thumbnail. Never treat that as the download.
            val videoMetadata = Regex(
                """<meta\b[^>]*(?:og:video(?::(?:url|secure_url))?|twitter:player:stream|og:type["'][^>]*video|content=["']video[^"']*["'][^>]*og:type|twitter:card["'][^>]*player)[^>]*>""",
                RegexOption.IGNORE_CASE
            )
            if (videoMetadata.containsMatchIn(html)) return null

            // 1. Reddit Galleries and Image Posts
            if (currentUrl.contains("reddit.com", ignoreCase = true) || currentUrl.contains("redd.it", ignoreCase = true)) {
                val matches = Regex("""https://(?:i|preview)\.redd\.it/[a-zA-Z0-9_-]+\.(?:jpg|jpeg|png|webp|gif)""").findAll(html)
                val redditImages = mutableListOf<String>()
                val seen = mutableSetOf<String>()
                for (m in matches) {
                    val direct = m.value.replace("preview.redd.it", "i.redd.it").substringBefore("?")
                    if (!seen.contains(direct)) {
                        seen.add(direct)
                        redditImages.add(direct)
                    }
                }
                if (redditImages.isNotEmpty()) {
                    val titleMatch = Regex("""<title>(.*?)</title>""", RegexOption.IGNORE_CASE).find(html)
                    val rawTitle = titleMatch?.groupValues?.getOrNull(1)?.replace(Regex("""\s*:\s*r/\w+.*"""), "")?.trim()?.ifBlank { "Reddit Photos" } ?: "Reddit Photos"
                    return CustomMediaInfo(
                        title = rawTitle.take(80),
                        site = "Reddit",
                        uploader = "Reddit",
                        duration = 0,
                        thumbnail = redditImages.first(),
                        directVideoUrl = redditImages.first(),
                        imageUrls = redditImages,
                        mediaType = "image"
                    )
                }
            }

            // 2. Universal OpenGraph & Twitter Image Fallback (Facebook, Threads, Blogs, Web)
            val ogMatches = Regex("""<meta[^>]+(?:property|name)=["'](?:og:image:secure_url|og:image|twitter:image)["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE).findAll(html)
            val ogImages = mutableListOf<String>()
            val seen = mutableSetOf<String>()
            for (m in ogMatches) {
                var u = m.groupValues[1].replace("&amp;", "&").trim()
                if (u.startsWith("//")) u = "https:$u"
                if (u.startsWith("http") && !seen.contains(u)) {
                    seen.add(u)
                    ogImages.add(u)
                }
            }
            if (ogImages.isEmpty()) {
                val reversedOg = Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+(?:property|name)=["'](?:og:image:secure_url|og:image|twitter:image)["']""", RegexOption.IGNORE_CASE).findAll(html)
                for (m in reversedOg) {
                    var u = m.groupValues[1].replace("&amp;", "&").trim()
                    if (u.startsWith("//")) u = "https:$u"
                    if (u.startsWith("http") && !seen.contains(u)) {
                        seen.add(u)
                        ogImages.add(u)
                    }
                }
            }

            if (ogImages.isNotEmpty()) {
                val titleMatch = Regex("""<meta[^>]+property=["']og:title["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(html)
                    ?: Regex("""<title[^>]*>(.*?)</title>""", RegexOption.IGNORE_CASE).find(html)
                val rawTitle = titleMatch?.groupValues?.getOrNull(1)?.replace("&amp;", "&")?.trim()?.ifBlank { "$siteName Image" } ?: "$siteName Image"

                return CustomMediaInfo(
                    title = rawTitle.take(80),
                    site = siteName,
                    uploader = siteName,
                    duration = 0,
                    thumbnail = ogImages.first(),
                    directVideoUrl = ogImages.first(),
                    imageUrls = ogImages,
                    mediaType = "image"
                )
            }

        } catch (_: Exception) {}
        return null
    }

    fun resolvePinterest(rawUrl: String): CustomMediaInfo? {
        if (!rawUrl.contains("pinterest.", ignoreCase = true) && !rawUrl.contains("pin.it", ignoreCase = true)) {
            return null
        }
        try {
            var currentUrl = extractUrl(rawUrl) ?: rawUrl
            val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
            for (i in 0..5) {
                val conn = (java.net.URL(currentUrl).openConnection() as java.net.HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 10000
                    readTimeout = 12000
                    setRequestProperty("User-Agent", ua)
                    setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                }
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (!loc.isNullOrBlank()) {
                        currentUrl = if (loc.startsWith("http")) loc else java.net.URL(java.net.URL(currentUrl), loc).toString()
                        continue
                    }
                }
                val html = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                conn.disconnect()
                val ogImgMatch = Regex("""property=["']og:image["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(html)
                    ?: Regex("""content=["']([^"']+)["'][^>]+property=["']og:image["']""", RegexOption.IGNORE_CASE).find(html)
                val ogTitleMatch = Regex("""property=["']og:title["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(html)
                val title = ogTitleMatch?.groupValues?.getOrNull(1)?.replace("&amp;", "&")?.ifBlank { "Pinterest Pin" } ?: "Pinterest Pin"
                val imgUrl = ogImgMatch?.groupValues?.getOrNull(1)?.replace("&amp;", "&") ?: ""

                val videoMatch = Regex("""https://v\d*\.pinimg\.com/videos/[^"'\s\\]+\.mp4""").find(html)
                if (videoMatch != null) {
                    return CustomMediaInfo(
                        title = title,
                        site = "Pinterest",
                        uploader = "Pinterest",
                        duration = 0,
                        thumbnail = imgUrl,
                        directVideoUrl = videoMatch.value,
                        imageUrls = emptyList(),
                        mediaType = "video"
                    )
                }

                val origMatch = Regex("""https://i\.pinimg\.com/originals/[a-zA-Z0-9/_.-]+\.(?:jpg|jpeg|png|webp|gif)""").find(html)
                val bestImg = origMatch?.value ?: imgUrl
                if (bestImg.isNotBlank()) {
                    return CustomMediaInfo(
                        title = title,
                        site = "Pinterest",
                        uploader = "Pinterest",
                        duration = 0,
                        thumbnail = imgUrl.ifBlank { bestImg },
                        directVideoUrl = bestImg,
                        imageUrls = listOf(bestImg),
                        mediaType = "image"
                    )
                }
                break
            }
        } catch (_: Exception) {}
        return null
    }

    fun resolveXiaohongshu(rawUrl: String): CustomMediaInfo? {
        if (!rawUrl.contains("xhslink.com", ignoreCase = true) && !rawUrl.contains("xiaohongshu.com", ignoreCase = true)) {
            return null
        }
        try {
            var currentUrl = rawUrl
            val mobileUa = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"
            for (i in 0..5) {
                val c = (java.net.URL(currentUrl).openConnection() as java.net.HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 12000
                    readTimeout = 15000
                    setRequestProperty("User-Agent", mobileUa)
                    setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                }
                val code = c.responseCode
                if (code in 300..399) {
                    val loc = c.getHeaderField("Location")
                    if (!loc.isNullOrBlank()) {
                        currentUrl = loc
                        continue
                    }
                }
                val html = c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val regex = Regex("""window\.__INITIAL_STATE__\s*=\s*(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
                val match = regex.find(html) ?: return null
                val jsonStr = match.groupValues[1].trim().trimEnd(';').replace("undefined", "null")
                val root = JSONObject(jsonStr)
                val note = root.optJSONObject("noteData")?.optJSONObject("data")?.optJSONObject("noteData") ?: return null

                val title = note.optString("title").ifBlank { note.optString("desc").take(60) }.ifBlank { "Xiaohongshu Post" }
                val uploader = note.optJSONObject("user")?.optString("nickname") ?: "Xiaohongshu"
                val duration = note.optJSONObject("video")?.optInt("duration", 0) ?: 0

                val imgList = note.optJSONArray("imageList")
                val imageUrls = mutableListOf<String>()
                if (imgList != null) {
                    for (j in 0 until imgList.length()) {
                        val item = imgList.optJSONObject(j) ?: continue
                        var u = item.optString("urlOriginal").ifBlank {
                            item.optString("urlDefault").ifBlank { item.optString("url") }
                        }
                        val infoList = item.optJSONArray("infoList")
                        if (infoList != null && infoList.length() > 0) {
                            val lastInfo = infoList.optJSONObject(infoList.length() - 1)
                            val best = lastInfo?.optString("url")
                            if (!best.isNullOrBlank()) u = best
                        }
                        if (u.isNotBlank()) imageUrls.add(u)
                    }
                }
                val thumb = imageUrls.firstOrNull() ?: ""

                val h264List = note.optJSONObject("video")?.optJSONObject("media")?.optJSONObject("stream")?.optJSONArray("h264")
                var videoUrl = ""
                if (h264List != null && h264List.length() > 0) {
                    videoUrl = h264List.optJSONObject(0)?.optString("masterUrl") ?: ""
                }
                if (videoUrl.isBlank()) {
                    val h265List = note.optJSONObject("video")?.optJSONObject("media")?.optJSONObject("stream")?.optJSONArray("h265")
                    if (h265List != null && h265List.length() > 0) {
                        videoUrl = h265List.optJSONObject(0)?.optString("masterUrl") ?: ""
                    }
                }
                if (videoUrl.isNotBlank()) {
                    return CustomMediaInfo(
                        title = title,
                        site = "Xiaohongshu",
                        uploader = uploader,
                        duration = duration,
                        thumbnail = thumb,
                        directVideoUrl = videoUrl,
                        imageUrls = imageUrls,
                        mediaType = "video"
                    )
                } else if (imageUrls.isNotEmpty()) {
                    return CustomMediaInfo(
                        title = title,
                        site = "Xiaohongshu",
                        uploader = uploader,
                        duration = 0,
                        thumbnail = thumb,
                        directVideoUrl = imageUrls.first(),
                        imageUrls = imageUrls,
                        mediaType = "image"
                    )
                }
                break
            }
        } catch (_: Exception) {}
        return null
    }
}
