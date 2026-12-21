package dev.chethiya.orbit

import android.content.Context
import android.graphics.BitmapFactory
import android.util.AtomicFile
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * What is in each photo and video ("dog", "beach", "food") and the words written in it, so Ask Orbit can find them.
 * Everything is recognised on the phone by models inside the app: no picture, label or text leaves it.
 * Works through the library a little at a time while Orbit is open, newest first, and remembers what it has seen.
 */
object SmartIndex {
    private const val TAG = "OrbitSmart"
    private const val MAX_ITEMS = 6000
    /** Screens on show. Counted, because Android starts a new screen before it stops the old one. */
    val screens = java.util.concurrent.atomic.AtomicInteger()
    private val visible get() = screens.get() > 0
    @Volatile private var running = false
    @Volatile private var total = 0
    private val items = LinkedHashMap<String, JSONArray>()   // id → [labels separated by commas, text]
    private var loaded = false

    private fun file(c: Context) = File(c.filesDir, "smart2.json")

    @Synchronized
    private fun load(c: Context) {
        if (loaded) return
        loaded = true
        try {
            val o = JSONObject(AtomicFile(file(c)).openRead().bufferedReader().use { it.readText() })
            for (k in o.keys()) items[k] = o.getJSONArray(k)
        } catch (_: Exception) {}
    }

    @Synchronized
    private fun save(c: Context) {
        val f = AtomicFile(file(c))
        val out = try { f.startWrite() } catch (_: Exception) { return }
        try { out.write(JSONObject(items as Map<*, *>).toString().toByteArray()); f.finishWrite(out) } catch (_: Exception) { f.failWrite(out) }
    }

    @Synchronized private fun put(id: String, v: JSONArray) { items[id] = v }
    @Synchronized private fun has(id: String) = items.containsKey(id)

    @Synchronized
    fun json(c: Context): JSONObject {
        load(c)
        return JSONObject().put("items", JSONObject(items as Map<*, *>)).put("total", total).put("done", items.size).put("running", running)
    }

    /** Vault items are never looked at, and are forgotten when they move there. */
    @Synchronized
    fun forget(c: Context, id: String) { load(c); if (items.remove(id) != null) save(c) }

    fun start(c: Context) {
        synchronized(this) { if (running) return; running = true }
        val app = c.applicationContext
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            try { work(app) } catch (e: Throwable) { Log.w(TAG, "Stopped", e) } finally { running = false }
        }, "orbit-smart").start()
    }

    private fun work(c: Context) {
        load(c)
        val ids = ArrayList<String>()
        val history = OrbitEngine.readHistory(c)
        for (i in 0 until history.length()) {
            val h = history.optJSONObject(i) ?: continue
            if (!h.optBoolean("vault") && h.optString("quality") != "audio") ids += h.optString("id")
        }
        val device = MediaLibrary.list(c, history, everything = true)
        for (i in 0 until device.length()) device.optJSONArray(i)?.optString(0)?.let { ids += it }
        val wanted = ids.take(MAX_ITEMS)
        total = wanted.size
        synchronized(this) { val keep = wanted.toHashSet(); items.keys.retainAll(keep) }
        val todo = wanted.filterNot { has(it) }
        if (todo.isEmpty()) return
        val labeler = ImageLabeling.getClient(ImageLabelerOptions.Builder().setConfidenceThreshold(0.7f).build())
        val reader = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        var fresh = 0
        var missing = 0
        try {
            for (id in todo) {
                // Only while Orbit is on screen: this must never cost battery in the background.
                if (!visible) { Log.i(TAG, "Paused after $fresh, Orbit is not on screen"); return }
                val path = OrbitEngine.findMediaPath(c, id) ?: run { missing++; null } ?: continue
                val bytes = try { MediaLibrary.thumbnail(c, id, path, 512) } catch (_: Throwable) { null }
                val bmp = bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                if (bmp == null || bmp.width < 32 || bmp.height < 32) { put(id, JSONArray().put("").put("")); continue }
                val image = InputImage.fromBitmap(bmp, 0)
                val labels = try { Tasks.await(labeler.process(image), 15, TimeUnit.SECONDS).sortedByDescending { it.confidence }.take(8).joinToString(",") { it.text.lowercase() } }
                    catch (_: Exception) { "" }
                val text = try { Tasks.await(reader.process(image), 15, TimeUnit.SECONDS).text.replace(Regex("\\s+"), " ").trim().take(220) }
                    catch (_: Exception) { "" }
                put(id, JSONArray().put(labels).put(text))
                bmp.recycle()
                if (++fresh % 40 == 0) save(c)
                Thread.sleep(15)
            }
        } finally {
            Log.i(TAG, "Looked at $fresh of ${todo.size}, $missing not found")
            save(c)
            labeler.close()
            reader.close()
        }
    }
}
