package dev.chethiya.orbit

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import android.widget.Toast
import java.io.File

/**
 * Videos and photos shared to Orbit as files (for example WeChat chat videos, which have no link) are copied into
 * the Orbit folder and the library, the same as a download.
 */
object SharedImport {

    /** The file addresses in a share, or empty when the share is only text. */
    fun streams(intent: Intent): List<Uri> {
        val out = mutableListOf<Uri>()
        if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
            val list = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            list?.let { out.addAll(it) }
        } else if (intent.action == Intent.ACTION_SEND) {
            val one = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
            one?.let { out.add(it) }
        }
        return out
    }

    /** Label for the library: which app the file came from, when Android tells us. */
    fun sourceLabel(referrerPackage: String?): String = when {
        referrerPackage == null -> "Shared"
        referrerPackage.startsWith("com.tencent.mm") -> "WeChat"
        referrerPackage == "com.whatsapp" || referrerPackage == "com.whatsapp.w4b" -> "WhatsApp"
        referrerPackage == "org.telegram.messenger" -> "Telegram"
        referrerPackage == "com.ss.android.ugc.aweme" -> "Douyin"
        else -> "Shared"
    }

    /** A safe file name: keeps the shared name when there is one, adds the right ending when it is missing. */
    fun fileName(display: String?, mime: String?, now: Long): String {
        val ext = mime?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
            ?: if (mime?.startsWith("image/") == true) "jpg" else "mp4"
        val base = display?.replace(Regex("""[\\/:*?"<>|\u0000-\u001f]"""), "_")?.trim()?.take(120)?.ifBlank { null }
            ?: "Orbit_$now"
        return if (base.contains('.')) base else "$base.$ext"
    }

    /** Copies the files on a background thread and shows a short message when done. */
    fun importAsync(context: Context, uris: List<Uri>, source: String, done: () -> Unit) {
        val app = context.applicationContext
        val main = Handler(Looper.getMainLooper())
        Thread {
            var saved = 0
            for ((i, uri) in uris.withIndex()) {
                try { if (importOne(app, uri, source, i)) saved++ } catch (e: Exception) {
                    android.util.Log.w("OrbitImport", "could not save shared file", e)
                }
            }
            val msg = when {
                saved == 0 -> "Orbit: could not save the shared file"
                saved == 1 -> "Orbit: saved to your library"
                else -> "Orbit: saved $saved files to your library"
            }
            main.post { Toast.makeText(app, msg, Toast.LENGTH_SHORT).show(); done() }
        }.start()
    }

    private fun importOne(context: Context, uri: Uri, source: String, index: Int): Boolean {
        val resolver = context.contentResolver
        val mime = resolver.getType(uri)
        if (mime != null && !mime.startsWith("video/") && !mime.startsWith("image/")) return false
        var display: String? = null
        try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) display = c.getString(0)
            }
        } catch (_: Exception) {}
        val now = System.currentTimeMillis()
        val name = fileName(display, mime, now + index)
        val tmpDir = File(context.cacheDir, "imports").apply { mkdirs() }
        val tmp = File(tmpDir, name)
        resolver.openInputStream(uri)?.use { input -> tmp.outputStream().use { input.copyTo(it) } } ?: return false
        val size = tmp.length()
        if (size <= 0L) { tmp.delete(); return false }
        val stored = OrbitEngine.publishMedia(context, tmp)
        val isImage = (mime ?: "").startsWith("image/") || name.substringAfterLast('.').lowercase() in setOf("jpg", "jpeg", "png", "webp", "gif", "heic")
        OrbitEngine.addHistoryItem(
            context, id = "import_${now}_$index", title = name.substringBeforeLast('.'), site = source, thumb = "",
            quality = if (isImage) "Photo" else "Original", file = stored, size = size, shareReady = isImage
        )
        return true
    }
}
