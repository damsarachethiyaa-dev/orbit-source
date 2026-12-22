package dev.chethiya.orbit

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Foreground service that owns every download and conversion.
 *
 * Guarantees:
 *  - startForeground() runs first on every start command, so Android never kills the app for a
 *    missed foreground promotion, whatever the intent contains.
 *  - One foreground notification summarises all work; results/errors get their own notifications.
 *  - Running jobs are persisted and resumed if the system kills the process in the background.
 *  - At most [MAX_PARALLEL] heavy jobs run at once so low-memory phones are not overwhelmed.
 */
class DownloadService : Service() {

    companion object {
        const val ACTION_START_DOWNLOAD = "dev.chethiya.orbit.action.START_DOWNLOAD"
        const val ACTION_CANCEL_DOWNLOAD = "dev.chethiya.orbit.action.CANCEL_DOWNLOAD"
        const val ACTION_CANCEL_ALL = "dev.chethiya.orbit.action.CANCEL_ALL"
        const val ACTION_RESUME = "dev.chethiya.orbit.action.RESUME"
        const val ACTION_IMPORT = "dev.chethiya.orbit.action.IMPORT"
        const val ACTION_CONVERT = "dev.chethiya.orbit.action.CONVERT"
        const val EXTRA_URL = "extra_url"
        const val EXTRA_JOB_ID = "extra_job_id"
        const val EXTRA_DIRECT_URL = "extra_direct_url"
        const val EXTRA_QUALITY = "extra_quality"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_SITE = "extra_site"
        const val EXTRA_THUMB = "extra_thumb"
        const val EXTRA_IS_IMAGE = "extra_is_image"
        const val EXTRA_IMAGE_URLS = "extra_image_urls"
        const val EXTRA_SHARE_READY = "extra_share_ready"
        const val EXTRA_SOURCE_ID = "extra_source_id"
        const val EXTRA_MODE = "extra_mode"
        const val EXTRA_CLEAR_NOTIFICATION = "extra_clear_notification"
        const val ACTION_PAUSE_DOWNLOAD = "dev.chethiya.orbit.action.PAUSE"
        const val ACTION_RESUME_DOWNLOAD = "dev.chethiya.orbit.action.RESUME_ONE"
        const val CHANNEL_ID = "orbit_downloads_channel"
        private const val ORBIT_BLUE = 0xFF1A73E8.toInt()
        private const val ERROR_RED = 0xFFD93025.toInt()
        private const val RESULT_GROUP = "orbit_results"
        const val CHANNEL_NAME = "Downloads in progress"
        const val RESULT_CHANNEL_ID = "orbit_results_channel"
        const val RESULT_CHANNEL_NAME = "Finished downloads"

        private const val TAG = "OrbitService"
        private const val FOREGROUND_ID = 1
        private const val RESULT_SUMMARY_ID = 2
        private const val MAX_PARALLEL = 2
        private const val PARALLEL_PHOTOS = 3
        private const val WAKE_LOCK_MS = 15 * 60 * 1000L
        private const val WAKE_RENEW_MS = 10 * 60 * 1000L
        private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        fun notifIdFor(jobId: String) = (jobId.hashCode() and 0x7fffffff) % 90000 + 1000
        private val VIDEO_EXT = setOf("mp4", "mkv", "webm", "mov", "m4v", "mp3", "m4a", "opus", "wav", "flac", "ogg", "aac")
    }

    private val handler = Handler(Looper.getMainLooper())
    private val activeJobIds = ConcurrentHashMap.newKeySet<String>()
    private val slots = Semaphore(MAX_PARALLEL, true)
    /** Sharing and converting never queue behind downloads (which may be waiting for Wi-Fi). */
    private val toolSlots = Semaphore(1, true)
    private fun slotsFor(job: OrbitEngine.DownloadJob) = if (job.quality == "share" || job.quality == "convert") toolSlots else slots
    /** Ids whose worker thread has not ended yet; a paused download may only start again after its old run is over. */
    private val liveRuns = ConcurrentHashMap.newKeySet<String>()
    private val resuming = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var lastStartId = 0
    private val speedRegex = Regex("""at\s+([0-9.]+[KMGTP]?i?B/s)""", RegexOption.IGNORE_CASE)

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val lockMutex = Any()
    private var lastForegroundUpdate = 0L

    private val renewLocks = object : Runnable {
        override fun run() {
            if (activeJobIds.isNotEmpty()) {
                acquireLocks()
                handler.postDelayed(this, WAKE_RENEW_MS)
            }
        }
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        OrbitEngine.init(applicationContext)
        OrbitEngine.executor.execute { cleanStaleTempFiles() }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        networkWatcher?.let {
            try { (getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager).unregisterNetworkCallback(it) } catch (_: Exception) {}
        }
        networkWatcher = null
        releaseLocks()
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // stopWithTask="false": swiping Orbit away from Recents must not stop running downloads.
        if (activeJobIds.isEmpty()) super.onTaskRemoved(rootIntent)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        // Always satisfy the startForegroundService() contract first, whatever the intent holds.
        promoteToForeground()
        when (intent?.action) {
            ACTION_START_DOWNLOAD -> handleStart(intent)
            ACTION_CONVERT -> handleConvert(intent)
            ACTION_IMPORT -> {
                val files = intent.clipData?.let { c -> (0 until c.itemCount).mapNotNull { c.getItemAt(it).uri } }.orEmpty()
                val key = "import_$startId"
                liveRuns.add(key)
                SharedImport.importAsync(this, files, intent.getStringExtra(EXTRA_SITE) ?: "Shared") { liveRuns.remove(key); scheduleIdleCheck() }
            }
            ACTION_CANCEL_DOWNLOAD -> intent.getStringExtra(EXTRA_JOB_ID)?.let { cancelDownload(it) }
            ACTION_CANCEL_ALL -> activeJobIds.toList().forEach { cancelDownload(it) }
            ACTION_PAUSE_DOWNLOAD -> intent.getStringExtra(EXTRA_JOB_ID)?.let { pauseDownload(it) }
            ACTION_RESUME_DOWNLOAD -> intent.getStringExtra(EXTRA_JOB_ID)?.let { resumeDownload(it) }
            // ACTION_RESUME, or a null intent when Android restarts the service after killing the process.
            else -> resumePending()
        }
        scheduleIdleCheck()
        return START_STICKY
    }

    private fun promoteToForeground() {
        try {
            val n = buildForegroundNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(FOREGROUND_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(FOREGROUND_ID, n)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not enter foreground: ${e.message}")
        }
    }

    /** Stops the service on the main thread once nothing is running, so it cannot race a new start command. */
    private fun scheduleIdleCheck() {
        handler.post {
            waitingForNetwork.removeAll { OrbitEngine.jobsById[it]?.state != "paused" }
            if (activeJobIds.isEmpty() && waitingForNetwork.isEmpty() && resuming.isEmpty() && liveRuns.isEmpty()) {
                handler.removeCallbacks(renewLocks)
                releaseLocks()
                // Only stops when no newer start command is on its way; a plain stopSelf() would throw that download away.
                if (stopSelfResult(lastStartId)) stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                updateForegroundNotification(force = true)
            }
        }
    }

    // ------------------------------------------------------------------ locks

    private fun acquireLocks() {
        synchronized(lockMutex) {
            try {
                if (wakeLock == null) {
                    val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                    wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Orbit::DownloadWakeLock")
                        ?.apply { setReferenceCounted(false) }
                }
                wakeLock?.acquire(WAKE_LOCK_MS)
            } catch (_: Exception) {}
            try {
                if (wifiLock == null) {
                    val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    @Suppress("DEPRECATION")
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    } else {
                        WifiManager.WIFI_MODE_FULL
                    }
                    wifiLock = wm?.createWifiLock(mode, "Orbit::DownloadWifiLock")?.apply { setReferenceCounted(false) }
                }
                if (wifiLock?.isHeld == false) wifiLock?.acquire()
            } catch (_: Exception) {}
        }
    }

    private fun releaseLocks() {
        synchronized(lockMutex) {
            try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
            try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
        }
    }

    // ------------------------------------------------------------------ job intake

    private fun handleStart(intent: Intent) {
        val rawUrl = intent.getStringExtra(EXTRA_URL)
        val cleanUrl = OrbitEngine.extractUrl(rawUrl) ?: rawUrl?.trim()
        if (cleanUrl.isNullOrBlank()) return

        val jobId = intent.getStringExtra(EXTRA_JOB_ID)?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString().substring(0, 8)
        if (!activeJobIds.add(jobId)) return // already running
        // "Retry" on a failed download: its old notification has done its job.
        intent.getIntExtra(EXTRA_CLEAR_NOTIFICATION, 0).takeIf { it != 0 }?.let {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(it)
            postResultSummary()
        }

        val passedImageUrls = intent.getStringArrayListExtra(EXTRA_IMAGE_URLS) ?: arrayListOf()
        val isImage = intent.getBooleanExtra(EXTRA_IS_IMAGE, false)
        var job = OrbitEngine.jobsById[jobId]
        if (job == null) {
            job = OrbitEngine.DownloadJob(
                id = jobId,
                url = cleanUrl,
                title = intent.getStringExtra(EXTRA_TITLE)?.ifBlank { null } ?: "Downloading…",
                site = intent.getStringExtra(EXTRA_SITE) ?: "Video",
                thumb = intent.getStringExtra(EXTRA_THUMB) ?: "",
                quality = intent.getStringExtra(EXTRA_QUALITY) ?: OrbitEngine.currentDefaultQuality(this),
                state = "queued",
                isImage = isImage,
                directUrl = intent.getStringExtra(EXTRA_DIRECT_URL) ?: "",
                imageUrls = if (isImage) passedImageUrls else emptyList(),
                shareReady = intent.getBooleanExtra(EXTRA_SHARE_READY, OrbitEngine.currentShareReady(this))
            )
            OrbitEngine.activeJobs.add(0, job)
            OrbitEngine.jobsById[jobId] = job
        } else {
            job.state = "queued"
            if (job.isImage && job.imageUrls.isEmpty() && passedImageUrls.isNotEmpty()) job.imageUrls = passedImageUrls
        }
        OrbitEngine.savePending(this, job, 0)
        launch(job) { runDownload(job) }
    }

    private fun resumePending() {
        for ((job, attempts) in OrbitEngine.loadPending(this)) {
            if (activeJobIds.contains(job.id) || resuming.contains(job.id) || waitingForNetwork.contains(job.id)) continue
            if (job.state == "paused") {
                // Paused by the user before Android closed Orbit: back in the list, ready to continue.
                if (OrbitEngine.jobsById[job.id] == null) {
                    job.stage = "Paused"
                    OrbitEngine.activeJobs.add(0, job)
                    OrbitEngine.jobsById[job.id] = job
                    OrbitEngine.pausedIds.add(job.id)
                }
                continue
            }
            if (attempts >= OrbitEngine.MAX_RESUME_ATTEMPTS || job.url.isBlank()) {
                OrbitEngine.removePending(this, job.id)
                continue
            }
            activeJobIds.add(job.id)
            if (OrbitEngine.jobsById[job.id] == null) {
                OrbitEngine.activeJobs.add(0, job)
                OrbitEngine.jobsById[job.id] = job
            }
            job.stage = "Resuming…"
            OrbitEngine.savePending(this, job, attempts + 1)
            launch(job) { runDownload(job) }
        }
    }

    private fun handleConvert(intent: Intent) {
        val sourceId = intent.getStringExtra(EXTRA_SOURCE_ID) ?: return
        val mode = intent.getStringExtra(EXTRA_MODE) ?: "share"
        val jobId = intent.getStringExtra(EXTRA_JOB_ID)?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString().substring(0, 8)
        if (!activeJobIds.add(jobId)) return
        val item = OrbitEngine.historyItem(this, sourceId)
        val hidden = item?.optBoolean("vault") == true
        val job = OrbitEngine.DownloadJob(
            id = jobId,
            url = "",
            title = if (mode == "fixall") "Sound in old downloads"
                else item?.optString("title").orEmpty().ifBlank { intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Video" } },
            site = item?.optString("site").orEmpty().ifBlank { "Orbit" },
            thumb = if (hidden) "" else item?.optString("thumb").orEmpty(),
            quality = if (mode.startsWith("sound") || mode.startsWith("send")) "share" else "convert",
            state = "queued",
            shareReady = true,
            hidden = hidden
        )
        job.stage = when {
            mode == "chat" -> "Preparing smaller copy"
            mode.startsWith("trim:") -> "Preparing trim"
            mode.startsWith("sound") || mode.startsWith("send") -> "Preparing to share"
            else -> "Preparing share-ready copy"
        }
        OrbitEngine.activeJobs.add(0, job)
        OrbitEngine.jobsById[jobId] = job
        launch(job) { runConvert(job, sourceId, mode) }
    }

    private fun launch(job: OrbitEngine.DownloadJob, body: () -> Unit) {
        acquireLocks()
        liveRuns.add(job.id)
        handler.removeCallbacks(renewLocks)
        handler.postDelayed(renewLocks, WAKE_RENEW_MS)
        updateForegroundNotification(force = true)
        OrbitEngine.executor.execute {
            try {
                waitForSlot(job)
                try {
                    if (job.state == "queued") job.state = "downloading"
                    body()
                } finally {
                    slotsFor(job).release()
                }
            } catch (e: Throwable) {
                // Throwable: running out of memory on a huge file fails this download, not the whole app.
                handleFailure(job, if (e is Exception) e else IOException(e.message ?: "Not enough memory for this file.", e))
            } finally {
                finishJob(job)
            }
        }
    }

    private fun waitForSlot(job: OrbitEngine.DownloadJob) {
        while (!slotsFor(job).tryAcquire(500, TimeUnit.MILLISECONDS)) {
            if (!isActive(job)) throw CancellationException("cancelled while queued")
            if (job.stage.isBlank()) job.stage = "Waiting for a free slot"
        }
        if (job.stage == "Waiting for a free slot") job.stage = ""
        if (!isActive(job)) {
            slotsFor(job).release()
            throw CancellationException("cancelled while queued")
        }
    }

    private fun isActive(job: OrbitEngine.DownloadJob) = activeJobIds.contains(job.id) && job.state != "cancelled"

    /** Keeps the partial files; yt-dlp and the direct downloader both continue from them. */
    private fun pauseDownload(jobId: String) {
        val job = OrbitEngine.jobsById[jobId] ?: return
        if (job.state != "downloading" && job.state != "queued") return
        job.state = "paused"
        job.stage = "Paused"
        job.speed = ""; job.eta = ""
        OrbitEngine.pausedIds.add(jobId)
        activeJobIds.remove(jobId)
        try { YoutubeDL.getInstance().destroyProcessById(jobId) } catch (_: Exception) {}
        OrbitEngine.savePending(this, job, 0)   // remembered as paused, also when Android closes Orbit meanwhile
        updateForegroundNotification(force = true)
    }

    private fun resumeDownload(jobId: String) {
        val job = OrbitEngine.jobsById[jobId] ?: return
        if (job.state != "paused") { resuming.remove(jobId); return }
        if (liveRuns.contains(jobId)) {
            // The run that was paused is still winding down. Starting now would let it fail the new one.
            resuming.add(jobId)
            job.stage = "Resuming…"
            handler.postDelayed({ resumeDownload(jobId); scheduleIdleCheck() }, 200)
            return
        }
        resuming.remove(jobId)
        if (!activeJobIds.add(jobId)) return
        OrbitEngine.pausedIds.remove(jobId)
        waitingForNetwork.remove(jobId)
        job.state = "queued"
        job.stage = "Resuming…"
        OrbitEngine.savePending(this, job, 0)
        launch(job) { runDownload(job) }
    }

    /* A dropped connection pauses the download instead of failing it, and it continues by itself when the network returns. */
    private val waitingForNetwork: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private var networkWatcher: android.net.ConnectivityManager.NetworkCallback? = null
    private fun networkUp(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
    private fun watchNetwork() {
        if (networkWatcher != null) return
        val cb = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                handler.postDelayed({ waitingForNetwork.toList().forEach { resumeDownload(it) }; scheduleIdleCheck() }, 1500)
            }
        }
        (getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager).registerDefaultNetworkCallback(cb)
        networkWatcher = cb
    }

    private fun cancelDownload(jobId: String) {
        if (OrbitEngine.pausedIds.remove(jobId)) cleanupJobFiles(jobId)
        waitingForNetwork.remove(jobId)
        resuming.remove(jobId)
        OrbitEngine.jobsById[jobId]?.state = "cancelled"
        activeJobIds.remove(jobId)
        try { YoutubeDL.getInstance().destroyProcessById(jobId) } catch (_: Exception) {}
        OrbitEngine.removePending(this, jobId)
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(notifIdFor(jobId))
    }

    private fun finishJob(job: OrbitEngine.DownloadJob) {
        activeJobIds.remove(job.id)
        // Paused or waiting for the network: kept, so it isn't forgotten if Android closes Orbit.
        if (job.state != "paused") OrbitEngine.removePending(this, job.id)
        job.stage = if (job.state == "done" || job.state == "paused") job.stage else ""
        if (job.state == "done" && job.quality == "share") {
            // Sharing isn't a download: once the share sheet is open, take its card off the downloads list.
            // Done right away: the service may stop as soon as this returns, which drops pending handler callbacks.
            OrbitEngine.jobsById.remove(job.id)
            OrbitEngine.activeJobs.remove(job)
        } else if (job.state == "done" && !job.hidden) {
            OrbitEngine.addNotice(this, job.id, "done", job.title.ifBlank { "Download" },
                when { job.quality == "convert" && job.file.isBlank() -> job.stage.ifBlank { "Done" }; job.quality == "convert" -> "Converted copy saved"; job.isImage -> job.stage.ifBlank { "Photo saved" }; job.quality == "audio" -> "Audio saved"; else -> "Video saved" }, job.thumb, job.url)
        }
        liveRuns.remove(job.id)
        scheduleIdleCheck()
    }

    private fun handleFailure(job: OrbitEngine.DownloadJob, e: Exception) {
        if (job.state == "paused") return                 // the user paused it: keep the partial files
        if (isActive(job) && isTransient(e) && !networkUp()) {
            job.state = "paused"
            job.stage = "Waiting for connection"
            job.speed = ""; job.eta = ""
            OrbitEngine.pausedIds.add(job.id)
            waitingForNetwork.add(job.id)
            handler.post { watchNetwork() }
            return
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notifId = notifIdFor(job.id)
        val cancelled = !isActive(job) || e is CancellationException ||
            e.javaClass.simpleName.contains("Cancel", ignoreCase = true) || e is InterruptedException
        cleanupJobFiles(job.id)
        if (cancelled) {
            job.state = "cancelled"
            nm.cancel(notifId)
            return
        }
        Log.w(TAG, "Job ${job.id} failed", e)
        val message = OrbitEngine.cleanErrorMessage(e.message)
        job.state = "error"
        job.error = message
        job.stage = ""
        val title = when {
            job.quality == "convert" -> "Conversion failed"
            job.quality == "share" -> "Sharing failed"
            job.isImage -> "Photo download failed"
            else -> "Download failed"
        }
        // A link that failed before its title was read says "Download failed", not "Downloading…".
        val shownTitle = if (job.hidden || hasPlaceholderTitle(job)) title else job.title
        OrbitEngine.addNotice(this, job.id, "error", shownTitle, message, job.thumb, job.url)
        if (!OrbitEngine.prefs(this).getBoolean("notify_failed", true)) { nm.cancel(notifId); return }   // still listed under Updates
        val notification = NotificationCompat.Builder(this, RESULT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_nf_error)
            .setContentTitle(if (hasPlaceholderTitle(job)) title else shortTitle(job))
            .setContentText(ShortText.error(message))
            .setSubText(prettySite(job.site))
            .setShowWhen(true)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setColor(ERROR_RED)
            .setGroup(RESULT_GROUP)
            .setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(
                this, notifId + 3,
                Intent(this, MainActivity::class.java).apply {
                    action = "dev.chethiya.orbit.OPEN_VIEW"
                    putExtra(MainActivity.EXTRA_OPEN_VIEW, "download")
                    addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            ))
            .apply {
                // One tap tries the same link again, without opening Orbit.
                if (job.url.isNotBlank() && job.quality != "convert" && job.quality != "share") {
                    val retry = Intent(this@DownloadService, DownloadService::class.java).apply {
                        action = ACTION_START_DOWNLOAD
                        putExtra(EXTRA_JOB_ID, UUID.randomUUID().toString().substring(0, 8))
                        putExtra(EXTRA_CLEAR_NOTIFICATION, notifId)
                        putExtra(EXTRA_URL, job.url)
                        putExtra(EXTRA_DIRECT_URL, job.directUrl)
                        putExtra(EXTRA_QUALITY, job.quality)
                        putExtra(EXTRA_TITLE, job.title)
                        putExtra(EXTRA_SITE, job.site)
                        putExtra(EXTRA_THUMB, job.thumb)
                        putExtra(EXTRA_IS_IMAGE, job.isImage)
                        putExtra(EXTRA_SHARE_READY, job.shareReady)
                        putStringArrayListExtra(EXTRA_IMAGE_URLS, ArrayList(job.imageUrls))
                    }
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    val pRetry = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) PendingIntent.getForegroundService(this@DownloadService, notifId + 4, retry, flags)
                        else PendingIntent.getService(this@DownloadService, notifId + 4, retry, flags)
                    addAction(R.drawable.ic_nf_retry, "Retry", pRetry)
                }
            }
            .build()
        nm.notify(notifId, notification)
        postResultSummary()
    }

    /** Groups finished and failed downloads under one expandable "Orbit" entry once there are two or more. */
    private fun postResultSummary() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val results = nm.activeNotifications.filter { it.notification.group == RESULT_GROUP && it.id != RESULT_SUMMARY_ID }
            if (results.size < 2) { nm.cancel(RESULT_SUMMARY_ID); return }
            val style = NotificationCompat.InboxStyle()
            results.take(6).forEach { sbn ->
                val title = sbn.notification.extras.getCharSequence(Notification.EXTRA_TITLE) ?: return@forEach
                val text = sbn.notification.extras.getCharSequence(Notification.EXTRA_TEXT) ?: ""
                style.addLine("$title · $text")
            }
            val summary = NotificationCompat.Builder(this, RESULT_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setColor(ORBIT_BLUE)
                .setContentTitle("${results.size} downloads finished")
                .setStyle(style)
                .setGroup(RESULT_GROUP)
                .setGroupSummary(true)
                .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
                .setAutoCancel(true)
                .setContentIntent(openAppIntent())
                .build()
            nm.notify(RESULT_SUMMARY_ID, summary)
        } catch (_: Exception) {}
    }

    // ------------------------------------------------------------------ notifications

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW).apply {
                description = "Live progress while Orbit downloads"
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(RESULT_CHANNEL_ID, RESULT_CHANNEL_NAME, NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Finished and failed downloads"
            }
        )
    }

    private fun openAppIntent(): PendingIntent {
        val appIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(this, 0, appIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun runningJobs(): List<OrbitEngine.DownloadJob> =
        OrbitEngine.activeJobs.filter { activeJobIds.contains(it.id) && it.state in setOf("queued", "downloading", "processing") }

    // ---- notification look: real title, site, thumbnail, speed and time left, Material icons

    private val thumbCache = ConcurrentHashMap<String, android.graphics.Bitmap>()
    private val thumbLoading: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The video's thumbnail for the progress notification, fetched once in the background and kept per download. */
    private fun jobThumb(j: OrbitEngine.DownloadJob): android.graphics.Bitmap? {
        thumbCache[j.id]?.let { return it }
        val url = j.thumb
        if (!url.startsWith("http") || !thumbLoading.add(j.id)) return null
        OrbitEngine.executor.execute {
            try {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply { connectTimeout = 6000; readTimeout = 8000; setRequestProperty("User-Agent", UA) }
                val bytes = conn.inputStream.use { it.readBytes() }
                conn.disconnect()
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= 320) sample *= 2
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
                    ?.let { thumbCache[j.id] = it; updateForegroundNotification(force = true) }
            } catch (_: Exception) {}
        }
        return null
    }

    private fun prettySite(site: String): String? = when (site.lowercase(Locale.ROOT)) {
        "", "video", "orbit" -> null
        "youtube", "youtubetab" -> "YouTube"
        "tiktok" -> "TikTok"
        "facebook" -> "Facebook"
        "instagram" -> "Instagram"
        "twitter", "x" -> "X"
        "soundcloud" -> "SoundCloud"
        "vimeo" -> "Vimeo"
        else -> site.replaceFirstChar { it.uppercase() }
    }

    private fun shownTitle(j: OrbitEngine.DownloadJob) = when {
        !hasPlaceholderTitle(j) -> shortTitle(j)
        j.quality == "share" -> "Preparing to share"
        else -> "Reading link…"
    }

    /** "Night drive" instead of the whole caption; a post without words becomes "TikTok video". */
    private fun shortTitle(j: OrbitEngine.DownloadJob, max: Int = 36): String {
        if (j.hidden) return "Private video"
        val kind = when { j.isImage -> "photo"; j.quality == "audio" -> "audio"; else -> "video" }
        return ShortText.title(j.title, max, listOfNotNull(prettySite(j.site), kind).joinToString(" ").replaceFirstChar { it.uppercase() })
    }

    private fun servicePending(requestCode: Int, act: String, jobId: String? = null): PendingIntent =
        PendingIntent.getService(this, requestCode, Intent(this, DownloadService::class.java).apply {
            action = act
            jobId?.let { putExtra(EXTRA_JOB_ID, it) }
        }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun buildForegroundNotification(): Notification {
        val running = runningJobs()
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setColor(ORBIT_BLUE)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openAppIntent())

        when (running.size) {
            0 -> if (waitingForNetwork.isNotEmpty()) builder.setContentTitle("Waiting for connection").setContentText("Continues when you're back online")
                else builder.setContentTitle("Orbit").setContentText("Getting ready…").setProgress(0, 0, true)
            1 -> {
                val j = running[0]
                val pct = j.percent.toInt().coerceIn(0, 100)
                val text = describe(j)
                builder.setContentTitle(shownTitle(j))
                    .setContentText(text)
                    .setSubText(if (pct > 0 && j.state == "downloading") "$pct%" else prettySite(j.site))   // collapsed notifications hide the text line
                    .setProgress(100, pct, j.state == "queued" || j.state == "processing" || (pct == 0 && j.speed.isBlank()))
                jobThumb(j)?.let { builder.setLargeIcon(it) }
                if (j.state == "downloading" && !j.isImage && j.quality != "convert" && j.quality != "share") {
                    builder.addAction(R.drawable.ic_nf_pause, "Pause", servicePending(3, ACTION_PAUSE_DOWNLOAD, j.id))
                }
                builder.addAction(R.drawable.ic_nf_close, "Cancel", servicePending(1, ACTION_CANCEL_DOWNLOAD, j.id))
            }
            else -> {
                val avg = running.map { it.percent }.average().toInt().coerceIn(0, 100)
                val inbox = NotificationCompat.InboxStyle()
                running.take(5).forEach { inbox.addLine("${if (hasPlaceholderTitle(it)) "Reading link…" else shortTitle(it, 26)}  ·  ${if (it.state == "queued") "waiting" else "${it.percent.toInt()}%"}") }
                if (running.size > 5) inbox.addLine("and ${running.size - 5} more")
                builder.setContentTitle("${running.size} downloads")
                    .setContentText("$avg%" + (running.mapNotNull { it.speed.takeIf { s -> s.isNotBlank() } }.firstOrNull()?.let { "  ·  ${tidySpeed(it)}" } ?: ""))
                    .setStyle(inbox)
                    .setProgress(100, avg, false)
                    .addAction(R.drawable.ic_nf_close, "Cancel all", servicePending(2, ACTION_CANCEL_ALL))
            }
        }
        return builder.build()
    }

    /** "45%  ·  7.0 MB/s  ·  0:42 left", or what the download is doing right now. */
    private fun describe(j: OrbitEngine.DownloadJob): String {
        if (j.stage.isNotBlank()) return if (j.isImage && j.speed.isNotBlank()) "${j.stage}  ·  ${j.speed}" else j.stage
        if (j.state == "queued") return "Waiting to start"
        val parts = mutableListOf("${j.percent.toInt()}%")
        if (j.speed.isNotBlank()) parts += tidySpeed(j.speed)
        if (j.eta.isNotBlank() && j.eta != "0:00") parts += "${j.eta} left"
        return parts.joinToString("  ·  ")
    }

    private fun tidySpeed(speed: String) = speed.replace(Regex("""([0-9.]+)\s*([KMG])i?B/s"""), "$1 $2B/s")

    private fun updateForegroundNotification(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastForegroundUpdate < 700) return
        lastForegroundUpdate = now
        try {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(FOREGROUND_ID, buildForegroundNotification())
        } catch (_: Exception) {}
    }

    private fun showCompletedNotification(job: OrbitEngine.DownloadJob, path: String, fileName: String, allPaths: List<String> = listOf(path)) {
        // Switched off (still listed under Updates), or made from a private item.
        if (job.hidden || !OrbitEngine.prefs(this).getBoolean("notify_done", true)) {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(notifIdFor(job.id))
            return
        }
        val mime = mimeFor(fileName)
        val uri = OrbitEngine.mediaUri(this, path)
        val type = contentResolver.getType(uri) ?: mime

        // Tapping opens the item inside Orbit's own viewer.
        val open = Intent(this, MainActivity::class.java).apply {
            action = "dev.chethiya.orbit.OPEN_ITEM.${job.id}"
            putExtra(MainActivity.EXTRA_OPEN_ID, job.id)
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val notifId = notifIdFor(job.id)
        val pOpen = PendingIntent.getActivity(this, notifId + 1, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        // A post with several photos shares all of them.
        val uris = ArrayList(allPaths.map { OrbitEngine.mediaUri(this, it) })
        val send = Intent(if (uris.size > 1) Intent.ACTION_SEND_MULTIPLE else Intent.ACTION_SEND).apply {
            this.type = if (uris.size > 1) "image/*" else type
            if (uris.size > 1) putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris) else putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri("", uri).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val pShare = PendingIntent.getActivity(
            this, notifId + 2, Intent.createChooser(send, "Share with…").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val preview = try {
            MediaLibrary.thumbnail(applicationContext, job.id, path, 720)?.let { android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size) }
        } catch (_: Exception) { null }
        val what = when { job.quality == "convert" -> "Copy saved"; job.isImage -> job.stage.ifBlank { "Photo saved" }; job.quality == "audio" -> "Audio saved"; else -> "Video saved" }
        val detail = listOfNotNull(what, job.size.takeIf { it > 0 }?.let { humanSize(it) }).joinToString("  ·  ")
        val isPlayable = !job.isImage
        val note = NotificationCompat.Builder(this, RESULT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_nf_done)
            .setContentTitle(shortTitle(job))
            .setContentText(detail)
            .setSubText(prettySite(job.site))
            .setColor(ORBIT_BLUE)
            .setGroup(RESULT_GROUP)
            .setShowWhen(true)
            .setWhen(System.currentTimeMillis())
            .apply {
                if (preview != null) {
                    setLargeIcon(preview)
                    setStyle(NotificationCompat.BigPictureStyle().bigPicture(preview).bigLargeIcon(null as android.graphics.Bitmap?).setSummaryText(detail))
                }
            }
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setContentIntent(pOpen)
            .addAction(if (isPlayable) R.drawable.ic_nf_play else R.drawable.ic_nf_done, if (isPlayable) "Play" else "Open", pOpen)
            .addAction(R.drawable.ic_nf_share, "Share", pShare)
            .build()
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(notifId, note)
        postResultSummary()
    }

    private fun humanSize(bytes: Long): String = when {
        bytes >= 1_000_000_000 -> String.format(Locale.US, "%.2f GB", bytes / 1e9)
        bytes >= 1_000_000 -> String.format(Locale.US, "%.1f MB", bytes / 1e6)
        else -> "${(bytes / 1000).coerceAtLeast(1)} KB"
    }

    private fun mimeFor(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (ext) {
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "opus", "wav", "flac", "ogg", "aac" -> "audio/*"
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "jpg", "jpeg" -> "image/jpeg"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
        }
    }

    // ------------------------------------------------------------------ retry helper

    private fun isTransient(e: Exception): Boolean {
        val m = (e.message ?: "").lowercase(Locale.ROOT)
        // yt-dlp ended without saying why: Android stopped its process in the background. It continues where it was.
        if (e is com.yausername.youtubedl_android.YoutubeDLException && !m.contains("error:")) return true
        if (listOf("private", "sign in", "login", "unsupported url", "unavailable", "drm", "copyright", "geo", "age-restricted", "removed").any { m.contains(it) }) return false
        if (e is java.net.SocketTimeoutException || e is java.net.UnknownHostException || e is java.net.SocketException || e is javax.net.ssl.SSLException) return true
        return listOf("timed out", "timeout", "reset", "refused", "unable to download", "temporary failure", "unreachable",
            "http error 5", "read error", "incompleteread", "connection", "ended before", "dropped", "eof", "http 5", "http 429")
            .any { m.contains(it) }
    }

    /** Failures a newer yt-dlp can fix, as opposed to private, removed or blocked posts and network trouble. */
    private fun mayBeOldYtDlp(e: Exception): Boolean {
        val m = (e.message ?: "").lowercase(Locale.ROOT)
        if (listOf("private", "drm", "copyright", "removed", "unsupported url", "age-restricted", "confirm your age", "logged-in", "no space left").any { m.contains(it) }) return false
        return m.contains("error:") && networkUp()
    }

    private fun <T> withRetry(job: OrbitEngine.DownloadJob, tries: Int = 4, block: () -> T): T {
        var attempt = 1
        while (true) {
            if (!isActive(job)) throw CancellationException("cancelled")
            try {
                return block()
            } catch (e: Exception) {
                if (!isActive(job) || e is CancellationException || attempt >= tries || !isTransient(e)) throw e
                val wait = 2000L * attempt
                // Photos download side by side: their own count stays on screen while one of them tries again.
                if (!job.isImage) job.stage = "Reconnecting…"
                updateForegroundNotification(force = true)
                var waited = 0L
                while (waited < wait) {
                    if (!isActive(job)) throw CancellationException("cancelled")
                    Thread.sleep(250); waited += 250
                }
                if (!job.isImage) job.stage = ""
                attempt++
            }
        }
    }

    // ------------------------------------------------------------------ files

    private fun saveDir(): File = OrbitEngine.currentSaveDir(this).also { it.mkdirs() }

    private fun baseName(job: OrbitEngine.DownloadJob) =
        "${OrbitEngine.safeName(if (hasPlaceholderTitle(job)) job.site.ifBlank { "Video" } else job.title, "orbit_${job.id}")} [${job.id}]"

    /** Removes everything a job left in the save directory (intermediate formats, partials, thumbnails). */
    private fun cleanupJobFiles(jobId: String) {
        try {
            saveDir().listFiles()?.filter { it.isFile && it.name.contains("[$jobId]") }?.forEach { it.delete() }
            File(cacheDir, "convert").listFiles()?.filter { it.name.contains(jobId) }?.forEach { it.delete() }
        } catch (_: Exception) {}
    }

    /** Partial files from jobs that were never resumed would otherwise pile up forever. */
    private fun cleanStaleTempFiles() {
        try {
            val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(3)
            val pending = OrbitEngine.loadPending(this).map { it.first.id }
            saveDir().listFiles()?.filter {
                it.isFile && it.lastModified() < cutoff && pending.none { id -> it.name.contains("[$id]") } &&
                    (it.name.endsWith(".part") || it.name.endsWith(".ytdl") || it.name.endsWith(".orbitpart") || Regex("""\.f\d+\.\w+$""").containsMatchIn(it.name))
            }?.forEach { it.delete() }
            File(cacheDir, "convert").listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }
        } catch (_: Exception) {}
    }

    // ------------------------------------------------------------------ routing

    /** Settings → "Wi-Fi only": a download waits (without failing) while the phone is on mobile data. */
    private fun waitForWifiIfNeeded(job: OrbitEngine.DownloadJob) {
        if (!OrbitEngine.prefs(this).getBoolean("wifi_only", false)) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        while (isActive(job) && cm.isActiveNetworkMetered) {
            if (job.stage != "Waiting for Wi-Fi") { job.stage = "Waiting for Wi-Fi"; updateForegroundNotification(force = true) }
            Thread.sleep(2000)
        }
        if (!isActive(job)) throw CancellationException("cancelled")
        if (job.stage == "Waiting for Wi-Fi") job.stage = ""
    }

    private fun runDownload(job: OrbitEngine.DownloadJob) {
        OrbitEngine.initLatch.await(30, TimeUnit.SECONDS)
        waitForWifiIfNeeded(job)
        val vimeo = if (OrbitEngine.cookiesForUrl(this, job.url) == null) OrbitEngine.resolveVimeo(job.url) else null
        if (vimeo != null) {
            if (job.title.isBlank() || job.title == "Downloading…") { job.title = vimeo.title; job.site = vimeo.site; job.thumb = vimeo.thumbnail }
            runVideoDownload(job, OrbitEngine.vimeoPlayerUrl(job.url) ?: vimeo.directVideoUrl)
            return
        }
        val url = job.url
        val passedDirectUrl = job.directUrl.takeIf { it.isNotBlank() }

        // Case 1: explicitly an image job from inside the app
        if (job.isImage) {
            val resolved = when {
                job.imageUrls.isNotEmpty() -> job.imageUrls
                else -> {
                    val social = OrbitEngine.resolveSocialAndWebImage(url)
                    if (social != null && social.imageUrls.isNotEmpty()) {
                        if (job.title.isBlank() || job.title == "Downloading…") job.title = social.title
                        if (job.site.isBlank() || job.site == "Video") job.site = social.site
                        social.imageUrls
                    } else {
                        listOf(passedDirectUrl ?: url)
                    }
                }
            }
            runImageBatchDownload(job, resolved)
            return
        }

        // Case 2: quick share ("Share to Orbit") where nothing about the link is known yet
        val isQuickShare = job.title.isBlank() || job.title == "Downloading…"
        // WeChat only plays Channels videos inside WeChat: say so clearly instead of a generic failure.
        if (ChinaSites.isWeChatChannels(OrbitEngine.extractUrl(url) ?: url)) throw IOException(ErrorText.friendly("WeChat Channels link"))
        if (isQuickShare) {
            val directImg = OrbitEngine.resolveDirectImage(url)
            val pin = if (directImg == null) OrbitEngine.resolvePinterest(url) else null
            val xhs = if (directImg == null && pin == null) OrbitEngine.resolveXiaohongshu(url) else null
            val china = if (directImg == null && pin == null && xhs == null) (ChinaSites.resolveDouyin(url) ?: ChinaSites.resolveWeChat(url)) else null
            val fbUrl = OrbitEngine.extractUrl(url) ?: url
            val fb = if (directImg == null && pin == null && xhs == null && china == null && FacebookWeb.isPhotoOrPostUrl(fbUrl))
                try { FacebookWeb.resolve(applicationContext, fbUrl) } catch (_: Throwable) { null } else null
            val tt = if (directImg == null && pin == null && xhs == null && china == null && fb == null) OrbitEngine.resolveTikTok(url) else null
            val ig = if (directImg == null && pin == null && xhs == null && china == null && tt == null) OrbitEngine.resolveInstagram(url) else null
            val tw = if (directImg == null && pin == null && xhs == null && china == null && tt == null && ig == null) OrbitEngine.resolveTwitter(url) else null

            val preResolved = listOfNotNull(directImg, pin, xhs, china, fb, tt, ig, tw).firstOrNull()
            if (preResolved != null && preResolved.mediaType == "image" && preResolved.imageUrls.isNotEmpty()) {
                job.isImage = true
                job.title = preResolved.title
                job.site = preResolved.site
                job.thumb = preResolved.thumbnail
                job.imageUrls = preResolved.imageUrls
                runImageBatchDownload(job, preResolved.imageUrls)
                return
            }

            val direct = listOfNotNull(xhs, pin, china).firstOrNull { it.mediaType == "video" && it.directVideoUrl.isNotBlank() }
            if (direct != null) {
                job.title = direct.title; job.site = direct.site; job.thumb = direct.thumbnail
                finishVideo(job, downloadDirect(job, direct.directVideoUrl))
                return
            }

            val info = try {
                OrbitEngine.readInfo(url, YoutubeDLRequest(url).apply {
                    OrbitEngine.cookiesForUrl(this@DownloadService, url)?.let { addOption("--cookies", it.absolutePath) }
                    addOption("--no-playlist")
                    addOption("--socket-timeout", "20")
                })
            } catch (e: Exception) {
                android.util.Log.w("OrbitDownload", "Could not read link details, downloading anyway", e)
                null
            }
            if (info != null) {
                job.title = info.title ?: "Video"
                job.site = info.extractorKey ?: info.extractor ?: "Video"
                job.thumb = info.thumbnail ?: ""
                runVideoDownload(job, url)
                return
            }
            val fallback = listOfNotNull(ig, tt, tw).firstOrNull { it.mediaType == "video" && it.directVideoUrl.isNotBlank() }
            if (fallback != null) {
                job.title = fallback.title; job.site = fallback.site; job.thumb = fallback.thumbnail
                finishVideo(job, downloadDirect(job, fallback.directVideoUrl))
                return
            }
            val noImageFallback = listOf("youtube.", "youtu.be", "twitch.", "vimeo.", "dailymotion.", "soundcloud.", "bilibili.", "rumble.", "kick.com", "odysee.", "twitter.com", "x.com")
                .any { url.substringAfter("://").substringBefore("/").lowercase(Locale.ROOT).contains(it) }
            val fallbackImg = if (noImageFallback) null else OrbitEngine.resolveSocialAndWebImage(url)
            if (fallbackImg != null && fallbackImg.imageUrls.isNotEmpty()) {
                job.isImage = true
                job.title = fallbackImg.title; job.site = fallbackImg.site; job.thumb = fallbackImg.thumbnail
                job.imageUrls = fallbackImg.imageUrls
                runImageBatchDownload(job, fallbackImg.imageUrls)
                return
            }
        }

        // Case 3: a known video job from inside the app
        val downloadUrl = passedDirectUrl ?: url
        if ((passedDirectUrl != null && passedDirectUrl != url) || isDirectStream(downloadUrl)) {
            val file = try {
                downloadDirect(job, downloadUrl)
            } catch (e: Exception) {
                // Addresses handed out by TikTok, Instagram and others run out after a while (a retry, a resumed download).
                // Read the post again instead of giving up.
                if (!isActive(job) || passedDirectUrl == null || passedDirectUrl == url || (isTransient(e) && !networkUp())) throw e
                Log.w(TAG, "Saved address no longer works, reading the post again", e)
                cleanupJobFiles(job.id)
                job.directUrl = ""
                null
            }
            if (file != null) {
                finishVideo(job, file)
                return
            }
        }
        try {
            runVideoDownload(job, url)
        } catch (videoErr: Exception) {
            if (!isActive(job)) throw videoErr
            val fallback = sequenceOf<() -> OrbitEngine.CustomMediaInfo?>(
                { OrbitEngine.resolveInstagram(url) }, { OrbitEngine.resolveTikTok(url) }, { OrbitEngine.resolveTwitter(url) },
                { ChinaSites.resolveDouyin(url) }, { OrbitEngine.resolveXiaohongshu(url) }, { OrbitEngine.resolvePinterest(url) }
            ).mapNotNull { try { it() } catch (_: Exception) { null } }.firstOrNull { it.mediaType == "video" && it.directVideoUrl.isNotBlank() } ?: throw videoErr
            cleanupJobFiles(job.id)
            finishVideo(job, downloadDirect(job, fallback.directVideoUrl))
        }
    }

    private fun isDirectStream(url: String): Boolean {
        val clean = url.substringBefore("?").lowercase(Locale.ROOT)
        return clean.endsWith(".mp4") || clean.endsWith(".mov") || clean.endsWith(".webm") || clean.endsWith(".m4v") ||
            url.contains("sns-video") || url.contains("xhscdn.com") || url.contains("pinimg.com/videos/")
    }

    // ------------------------------------------------------------------ HTTP

    private fun refererFor(url: String): String {
        val host = try { Uri.parse(url).host?.lowercase(Locale.ROOT) ?: "" } catch (_: Exception) { "" }
        return when {
            host.contains("xhscdn.com") || host.contains("xiaohongshu") -> "https://www.xiaohongshu.com/"
            host.contains("tiktok") || host.contains("byteoversea") -> "https://www.tiktok.com/"
            host.contains("douyin") || host.contains("zjcdn") || host.contains("bytecdn") || host.contains("douyinpic") -> "https://www.douyin.com/"
            host.endsWith("qpic.cn") || host.endsWith("weixin.qq.com") || host.endsWith("video.qq.com") -> "https://mp.weixin.qq.com/"
            host.contains("pinimg.com") || host.contains("pinterest") -> "https://www.pinterest.com/"
            host.contains("cdninstagram") || host.contains("fbcdn") || host.contains("instagram") -> "https://www.instagram.com/"
            host.contains("twimg.com") || host.contains("twitter") || host.contains("x.com") -> "https://twitter.com/"
            host.contains("redd.it") || host.contains("reddit") -> "https://www.reddit.com/"
            host.isNotBlank() -> "https://$host/"
            else -> ""
        }
    }

    /** Opens [initialUrl], following redirects by hand (also http→https) and optionally resuming from byte [rangeFrom]. */
    private fun openConnection(initialUrl: String, isVideo: Boolean, rangeFrom: Long = 0L): HttpURLConnection {
        var currentUrl = initialUrl.replace("&amp;", "&").trim()
        val referer = refererFor(currentUrl)
        var useReferer = true
        var browserUa = true
        repeat(8) {
            val u = URL(currentUrl)
            val conn = (u.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 30000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", if (browserUa) UA else "Orbit/${BuildConfig.VERSION_NAME} (Android)")
                setRequestProperty("Accept", if (isVideo) "*/*" else "image/*,*/*;q=0.8")
                if (useReferer && referer.isNotBlank()) setRequestProperty("Referer", referer)
                if (rangeFrom > 0) setRequestProperty("Range", "bytes=$rangeFrom-")
            }
            val code = conn.responseCode
            when {
                code in 300..399 -> {
                    val loc = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (loc.isNullOrBlank()) throw IOException("The server sent an invalid redirect.")
                    currentUrl = URL(u, loc).toString()
                }
                code == 403 && useReferer && referer.isNotBlank() -> {
                    conn.disconnect()
                    useReferer = false
                }
                code == 403 && browserUa -> {   // some servers refuse a browser name that doesn't come from a browser
                    conn.disconnect()
                    browserUa = false
                }
                code >= 400 && currentUrl.contains("i.pinimg.com/originals/") -> {
                    conn.disconnect()
                    currentUrl = currentUrl.replace("/originals/", "/736x/")
                }
                else -> return conn
            }
        }
        throw IOException("Too many redirects.")
    }

    // ------------------------------------------------------------------ photos

    private fun runImageBatchDownload(job: OrbitEngine.DownloadJob, rawImageUrls: List<String>) {
        val dir = saveDir()
        val cleanUrls = rawImageUrls.map { it.replace("&amp;", "&").trim() }.filter { it.isNotBlank() }
        val total = cleanUrls.size
        if (total == 0) throw IOException("No photo found at that link.")
        val saved = mutableListOf<String>()
        val sizes = mutableListOf<Long>()
        var totalBytes = 0L
        var firstName = ""
        val prefix = OrbitEngine.safeName(job.title, "orbit_${job.id}")

        try {
            // Up to three photos at a time: big albums arrive much faster, and they are still saved in order.
            val meter = SpeedMeter()
            val bytesIn = java.util.concurrent.atomic.AtomicLong()
            val part = java.util.concurrent.atomic.AtomicIntegerArray(total)   // each photo's progress, 0..1000
            var failure: Exception? = null
            val pool = java.util.concurrent.Executors.newFixedThreadPool(minOf(PARALLEL_PHOTOS, total))
            val stop = java.util.concurrent.atomic.AtomicBoolean(false)
            fun paint() {
                val sum = (0 until total).sumOf { part.get(it) }
                job.percent = (sum / 10.0 / total).coerceIn(0.0, 99.0)
                meter.sample(bytesIn.get(), System.currentTimeMillis()).takeIf { it > 0 }?.let { job.speed = formatSpeed(it) }
                updateForegroundNotification()
            }
            if (total > 1) job.stage = "0 of $total photos"
            updateForegroundNotification(force = true)
            try {
                val waiting = cleanUrls.mapIndexed { index, imgUrl ->
                    pool.submit(java.util.concurrent.Callable {
                        withRetry(job) {
                            downloadOneImage(imgUrl, dir, prefix, job.id, index, total, { isActive(job) && !stop.get() }) { n, expected, written ->
                                bytesIn.addAndGet(n.toLong())
                                if (expected > 0) part.set(index, (written * 1000 / expected).toInt().coerceIn(0, 1000))
                                paint()
                            }
                        }
                    })
                }
                for ((index, task) in waiting.withIndex()) {
                    val downloaded = try {
                        task.get()
                    } catch (e: java.util.concurrent.ExecutionException) {
                        val cause = e.cause as? Exception ?: IOException("A photo could not be saved.")
                        // Cancelled, or the connection is gone: stop here. A single broken photo doesn't lose the others.
                        if (!isActive(job) || cause is CancellationException || (isTransient(cause) && !networkUp())) throw cause
                        Log.w(TAG, "Photo ${index + 1} of $total failed", cause)
                        if (failure == null) failure = cause
                        part.set(index, 1000)
                        continue
                    }
                    // WebP / AVIF / HEIC → JPEG, so the photo opens on every phone, PC and app.
                    val target = MediaTools.photoToJpeg(downloaded) ?: downloaded
                    val bytes = target.length()
                    val path = OrbitEngine.publishMedia(applicationContext, target)
                    if (saved.isEmpty()) firstName = target.name
                    saved += path
                    sizes += bytes
                    totalBytes += bytes
                    part.set(index, 1000)
                    if (total > 1) job.stage = "${saved.size} of $total photos"
                    paint()
                }
            } finally {
                stop.set(true)
                pool.shutdownNow()
                pool.awaitTermination(5, TimeUnit.SECONDS)   // nothing may still be writing when a failed job's files are removed
            }
            if (saved.isEmpty()) throw failure ?: IOException("No photo found at that link.")
            val count = saved.size
            job.stage = when { count < total -> "$count of $total photos saved"; count > 1 -> "$count photos saved"; else -> "" }
            job.speed = ""
            job.file = saved.first()
            job.size = totalBytes
            job.percent = 100.0
            // Every photo of a post is its own library item ("id", "id_2", "id_3"…), so all of them can be seen,
            // shared, hidden and deleted one by one. Added last to first: the first photo ends up on top.
            for (i in saved.indices.reversed()) {
                OrbitEngine.addHistoryItem(
                    context = applicationContext, id = OrbitEngine.photoId(job.id, i), title = job.title,
                    site = job.site, thumb = if (i == 0) job.thumb else "", quality = "photo",
                    file = saved[i], size = sizes[i], url = job.url
                )
            }
            job.state = "done"   // only now: the buttons that appear need the library entries
            runCatching { showCompletedNotification(job, saved.first(), firstName, saved) }
        } catch (e: Exception) {
            saved.forEach { runCatching { OrbitEngine.deleteStoredMedia(this, it) } }
            throw e
        }
    }

    private fun downloadOneImage(
        imgUrl: String, dir: File, prefix: String, jobId: String, index: Int, total: Int, stillActive: () -> Boolean,
        onBytes: (chunk: Int, expected: Long, written: Long) -> Unit
    ): File {
        val conn = openConnection(imgUrl, isVideo = false)
        try {
            if (conn.responseCode >= 400) throw IOException("Server returned HTTP ${conn.responseCode} for the photo.")
            val type = conn.contentType.orEmpty().lowercase(Locale.ROOT)
            if (type.startsWith("text/") || type.startsWith("video/") || type.contains("json")) {
                throw IOException("The link did not return a photo.")
            }
            val ext = when {
                type.contains("png") -> "png"
                type.contains("webp") -> "webp"
                type.contains("gif") -> "gif"
                type.contains("avif") -> "avif"
                type.contains("heic") || type.contains("heif") -> "heic"
                type.contains("bmp") -> "bmp"
                imgUrl.contains(".png", true) -> "png"
                imgUrl.contains(".webp", true) -> "webp"
                imgUrl.contains(".gif", true) -> "gif"
                imgUrl.contains(".avif", true) -> "avif"
                imgUrl.contains(".heic", true) -> "heic"
                else -> "jpg"
            }
            val name = if (total > 1) "$prefix (${index + 1} of $total) [$jobId].$ext" else "$prefix [$jobId].$ext"
            val target = File(dir, name)
            val expected = conn.contentLengthLong
            val buffer = ByteArray(65536)
            var written = 0L
            try {
                conn.inputStream.use { input ->
                    FileOutputStream(target).use { out ->
                        while (true) {
                            val n = input.read(buffer)
                            if (n == -1) break
                            if (!stillActive()) throw CancellationException("cancelled")
                            out.write(buffer, 0, n)
                            written += n
                            onBytes(n, expected, written)
                        }
                    }
                }
                if (expected > 0 && written < expected) throw IOException("Connection dropped before the photo finished.")
                if (written == 0L) throw IOException("The photo was empty.")
            } catch (e: Exception) {
                target.delete()
                throw e
            }
            // Name the file by what it really is: Facebook serves JPEGs from addresses ending in .png, and a JPEG
            // called .png is refused by some phones and apps.
            val head = target.inputStream().use { s -> ByteArray(16).also { s.read(it) } }
            val real = MediaTools.imageExtension(head)
            if (real != null && real != ext) {
                val renamed = File(dir, name.removeSuffix(".$ext") + ".$real")
                if (target.renameTo(renamed)) return renamed
            }
            return target
        } finally {
            conn.disconnect()
        }
    }

    // ------------------------------------------------------------------ videos

    /** Resumable HTTP download of one media file. Returns the finished file in the save directory. */
    private fun downloadDirect(job: OrbitEngine.DownloadJob, downloadUrl: String): File {
        val dir = saveDir()
        val base = baseName(job)
        val part = File(dir, "$base.orbitpart")
        var ext = "mp4"
        val meter = SpeedMeter()
        var lastUi = 0L

        withRetry(job) {
            val have = if (part.exists()) part.length() else 0L
            val conn = openConnection(downloadUrl, isVideo = true, rangeFrom = have)
            try {
                val code = conn.responseCode
                if (code == 416 && have > 0) return@withRetry // the partial file already holds everything
                if (code >= 400) throw IOException("Server returned HTTP $code.")
                val type = conn.contentType.orEmpty().lowercase(Locale.ROOT)
                if (type.startsWith("text/") || type.contains("json")) throw IOException("The link did not return a video stream.")
                ext = when {
                    type.contains("webm") -> "webm"
                    type.contains("quicktime") -> "mov"
                    else -> when (Uri.parse(downloadUrl).path?.substringAfterLast('.')?.lowercase(Locale.ROOT)) {
                        "webm" -> "webm"
                        "mov" -> "mov"
                        "m4v" -> "m4v"
                        else -> "mp4"
                    }
                }
                val resuming = code == 206 && have > 0
                val remaining = conn.contentLengthLong
                val total = if (remaining > 0) (if (resuming) have + remaining else remaining) else -1L
                var downloaded = if (resuming) have else 0L
                meter.sample(downloaded, System.currentTimeMillis())
                val buffer = ByteArray(262144)

                conn.inputStream.use { input ->
                    FileOutputStream(part, resuming).use { out ->
                        while (true) {
                            val n = input.read(buffer)
                            if (n == -1) break
                            if (!isActive(job)) throw CancellationException("cancelled")
                            out.write(buffer, 0, n)
                            downloaded += n
                            val now = System.currentTimeMillis()
                            if (now - lastUi > 500) {
                                lastUi = now
                                if (total > 0) job.percent = (downloaded.toDouble() / total * 100.0).coerceIn(0.0, 99.0)
                                if (job.stage == "Resuming…") job.stage = ""   // moving again: show the numbers
                                val perSec = meter.sample(downloaded, now)
                                if (perSec > 0) job.speed = formatSpeed(perSec)
                                if (total > 0 && perSec > 0) {
                                    val eta = ((total - downloaded) / perSec).toLong()
                                    job.eta = "${eta / 60}:${(eta % 60).toString().padStart(2, '0')}"
                                }
                                updateForegroundNotification()
                            }
                        }
                    }
                }
                if (total > 0 && downloaded < total) throw IOException("Connection dropped before the video finished.")
            } finally {
                conn.disconnect()
            }
        }

        if (!part.exists() || part.length() == 0L) throw IOException("The video file was empty.")
        val finalFile = File(dir, "$base.$ext")
        if (finalFile.exists()) finalFile.delete()
        if (!part.renameTo(finalFile)) {
            part.copyTo(finalFile, overwrite = true)
            part.delete()
        }
        job.speed = ""
        job.eta = ""
        return finalFile
    }

    private fun formatSpeed(bytesPerSec: Double): String =
        if (bytesPerSec > 1024 * 1024) String.format(Locale.US, "%.1f MB/s", bytesPerSec / (1024.0 * 1024.0))
        else String.format(Locale.US, "%d KB/s", (bytesPerSec / 1024.0).toLong())

    /** True while a shared link's real title is still unknown. */
    private fun hasPlaceholderTitle(job: OrbitEngine.DownloadJob) =
        job.title.isBlank() || job.title == "Downloading…"

    private fun runVideoDownload(job: OrbitEngine.DownloadJob, downloadUrl: String) {
        val dir = saveDir()
        if (!isActive(job)) throw CancellationException("cancelled")
        job.stage = "Starting…"
        updateForegroundNotification(force = true)

        // When the title is still unknown, let yt-dlp name the file from the video's own title.
        val namedByYtDlp = hasPlaceholderTitle(job)
        val template = if (namedByYtDlp) File(dir, "%(title).120B [${job.id}].%(ext)s").absolutePath
            else File(dir, "${baseName(job)}.%(ext)s").absolutePath
        val req = YoutubeDLRequest(downloadUrl).apply {
            OrbitEngine.cookiesForUrl(this@DownloadService, job.url)?.let { addOption("--cookies", it.absolutePath) }
            addOption("--no-playlist")
            addOption("--newline")
            addOption("--continue")
            addOption("--no-mtime")
            addOption("-o", template)
            addOption("--socket-timeout", "30")
            addOption("--retries", "10")
            addOption("--fragment-retries", "10")
            addOption("--extractor-retries", "3")
            addOption("-N", "8")                       // 8 parallel fragment connections: much faster on DASH/HLS sites
            addOption("--throttled-rate", "100K")
            val prefs = OrbitEngine.prefs(this@DownloadService)
            if (job.quality == "audio") {
                addOption("-x")
                if (prefs.getString("audio_format", "mp3") == "m4a") {
                    // M4A keeps the site's own AAC stream untouched: original quality, no re-encoding.
                    addOption("-f", "ba[acodec^=mp4a]/ba/b[height<=480]/b")
                    addOption("--audio-format", "m4a")
                } else {
                    // Without a sound-only stream, a small video carries the same sound: no need to fetch it in 4K.
                    addOption("-f", "ba/b[height<=480]/b")
                    addOption("--audio-format", "mp3")
                    addOption("--audio-quality", "0")
                }
                addOption("--embed-thumbnail")
                addOption("--embed-metadata")
            } else {
                addOption("-f", SharePolicy.FORMAT_NO_DRM)
                addOption("-S", SharePolicy.formatSort(job.quality, job.shareReady))
                addOption("--merge-output-format", "mp4")
                addOption("--remux-video", "mp4")
                addOption("--postprocessor-args", "Merger:-movflags +faststart")
                addOption("--embed-metadata")          // title, uploader and date travel inside the file
                if (prefs.getBoolean("subtitles", false)) {
                    val lang = Locale.getDefault().language.ifBlank { "en" }
                    addOption("--write-subs")
                    addOption("--sub-langs", if (lang == "en") "en.*" else "$lang.*,en.*")
                    addOption("--embed-subs")
                }
            }
        }

        var lastPct = -1
        val known = OrbitEngine.ytClient?.takeIf { OrbitEngine.isYouTube(downloadUrl) }
        if (known != null) OrbitEngine.useClient(req, known)
        val attempt = { withRetry(job, tries = 3) { OrbitEngine.withYtDlp {
            val whole = YtProgress()
            YoutubeDL.getInstance().execute(req, job.id) { _, etaSeconds, line ->
                if (!isActive(job)) return@execute
                line.lineSequence().forEach { whole.line(it) }
                job.percent = whole.percent
                val p = whole.percent.toInt()
                if (etaSeconds >= 0) job.eta = "${etaSeconds / 60}:${(etaSeconds % 60).toString().padStart(2, '0')}"
                if (line.isNotBlank()) {
                    speedRegex.find(line)?.groupValues?.getOrNull(1)?.let { job.speed = it }
                    if (line.contains("[Merger]") || line.contains("[ExtractAudio]") || line.contains("[Fixup") || line.contains("[VideoRemuxer]")) {
                        job.state = "processing"
                        job.stage = "Finishing…"
                    } else if (job.state == "processing") {
                        job.state = "downloading"
                    }
                }
                if (job.state == "downloading" && job.stage == "Starting…" && p > 0) job.stage = ""
                if (p != lastPct || job.state == "processing") {
                    lastPct = p
                    updateForegroundNotification()
                }
            }
        } } }
        try {
            attempt()
        } catch (e: Exception) {
            if (!isActive(job)) throw e
            if (OrbitEngine.isBotCheck(e)) {
                var last: Exception = e
                val passed = OrbitEngine.ytClients.filter { it != known }.any { clients ->
                    if (!isActive(job)) throw CancellationException("cancelled")
                    job.stage = "Trying another way…"
                    updateForegroundNotification(force = true)
                    OrbitEngine.useClient(req, clients)
                    try { attempt(); OrbitEngine.ytClient = clients; true } catch (again: Exception) {
                        if (!isActive(job)) throw again
                        Log.i(TAG, "YouTube client $clients refused: ${again.message?.takeLast(200)}")
                        last = again
                        false
                    }
                }
                if (!passed) throw if (OrbitEngine.isBotCheck(last)) last else e
            } else {
            if (!mayBeOldYtDlp(e)) throw e
            // The site probably changed: fetch the newest yt-dlp and try once more before telling the user it failed.
            job.stage = "Updating downloader…"
            updateForegroundNotification(force = true)
            if (!OrbitEngine.updateYtDlpAfterFailure(applicationContext)) throw e
            job.stage = "Starting…"
            attempt()
            }
        }
        if (!isActive(job)) throw CancellationException("cancelled")

        val found = saveDir().listFiles()?.filter { f ->
            f.isFile && f.name.contains("[${job.id}]") &&
                f.extension.lowercase(Locale.ROOT) in VIDEO_EXT &&
                !Regex("""\.f\d+\.\w+$""").containsMatchIn(f.name) && !f.name.endsWith(".conv.mp4")
        }?.maxByOrNull { it.lastModified() } ?: throw IOException("Download finished, but the output file could not be found.")
        if (namedByYtDlp) {
            found.name.substringBeforeLast(" [${job.id}]").trim().takeIf { it.isNotBlank() && it != "NA" }?.let { job.title = it }
            if (hasPlaceholderTitle(job)) job.title = "Video"
        }
        job.speed = ""
        job.eta = ""
        finishVideo(job, found)
    }

    /**
     * Shared tail of every video/audio download: publish it to the gallery, record real metadata and notify.
     */
    private fun finishVideo(job: OrbitEngine.DownloadJob, downloaded: File) {
        var file = downloaded
        var probe: MediaTools.Probe? = null
        val isAudio = job.quality == "audio" || file.extension.lowercase(Locale.ROOT) in setOf("mp3", "m4a", "opus", "wav", "flac", "ogg", "aac")

        if (!isAudio) {
            probe = MediaTools.probe(this, file)
            val p = probe
            if (p != null && job.shareReady && !p.videoReady && minOf(p.width, p.height) in 1..SharePolicy.SHARE_MAX_SHORT_SIDE) {
                // VP9 / AV1 / HEVC (YouTube "best", TikTok HD): iPhones and many apps can't play it. Make the saved
                // file H.264 with the phone's hardware encoder (up to 1080p, portrait too); 4K and above stay as they are and are converted
                // only when shared.
                job.state = "processing"
                job.stage = "Optimizing…"
                updateForegroundNotification(force = true)
                val conv = File(file.parentFile, "${file.nameWithoutExtension}.conv.mp4")
                val ok = MediaTools.convert(this, file, conv, p, MediaTools.Preset.SHARE,
                    onProgress = { pct -> job.stage = "Optimizing · ${pct.toInt()}%"; updateForegroundNotification() },
                    isCancelled = { !isActive(job) })
                if (!isActive(job)) { conv.delete(); throw CancellationException("cancelled") }
                if (ok) {
                    file.delete()
                    val mp4 = File(file.parentFile, "${file.nameWithoutExtension}.mp4")
                    if (conv.renameTo(mp4)) { file = mp4; probe = MediaTools.probe(this, file) ?: probe }
                    else file = conv
                } else {
                    conv.delete()
                    Log.w(TAG, "Could not convert ${p.codecLabel} download; it will be converted when shared")
                }
            }
            val q = probe
            if (q != null && !q.audioReady) {
                // Opus, Vorbis, HE-AAC or surround sound: re-encode only the sound to plain stereo AAC, copying the
                // picture as is, so the file keeps its sound for iPhone users and in every chat app.
                job.state = "processing"
                job.stage = "Fixing sound…"
                updateForegroundNotification(force = true)
                val fixed = File(file.parentFile, "${file.nameWithoutExtension}.aac.mp4")
                if (MediaTools.audioToAac(this, file, fixed)) {
                    file.delete()
                    val mp4 = File(file.parentFile, "${file.nameWithoutExtension}.mp4")
                    if (fixed.renameTo(mp4)) { file = mp4; probe = MediaTools.probe(this, file) ?: probe }
                    else file = fixed
                } else {
                    fixed.delete()
                }
            }
        }

        val size = file.length()
        val savedPath = OrbitEngine.publishMedia(applicationContext, file)
        job.file = savedPath
        job.size = size
        job.percent = 100.0
        job.stage = "" // drop "Finishing…" / "Fixing sound…" once the file is saved
        OrbitEngine.addHistoryItem(
            context = applicationContext, id = job.id, title = job.title, site = job.site, thumb = job.thumb,
            quality = job.quality, file = savedPath, size = size, url = job.url,
            height = probe?.height ?: 0, codec = probe?.codecLabel.orEmpty(), shareReady = probe?.shareReady ?: isAudio
        )
        job.state = "done"   // only now: the buttons that appear need the library entry
        cleanupJobFiles(job.id)
        runCatching { showCompletedNotification(job, savedPath, file.name) }
    }

    // ------------------------------------------------------------------ conversion of existing library files

    private fun runTrim(job: OrbitEngine.DownloadJob, sourceId: String, startMs: Long, endMs: Long) {
        val sourcePath = OrbitEngine.findMediaPath(this, sourceId) ?: throw IOException("The original file is no longer on this device.")
        val tmpDir = File(cacheDir, "convert").apply { mkdirs() }
        val input = File(tmpDir, "in_${job.id}.mp4")
        val output = File(tmpDir, "${OrbitEngine.safeName(job.title, "video")} (trimmed) ${job.id}.mp4")
        try {
            job.state = "processing"
            job.stage = "Reading the original…"
            updateForegroundNotification(force = true)
            (contentResolver.openInputStream(OrbitEngine.mediaUri(this, sourcePath)) ?: throw IOException("Could not read the original file."))
                .use { src -> input.outputStream().use { src.copyTo(it) } }
            if (!isActive(job)) throw CancellationException("cancelled")
            job.stage = "Trimming…"
            updateForegroundNotification(force = true)
            if (!MediaTools.trim(this, input, output, startMs, endMs)) throw IOException("This video couldn't be trimmed. The original file is untouched.")
            val probe = MediaTools.probe(this, output)
            val newId = UUID.randomUUID().toString().substring(0, 8)
            val size = output.length()
            val path = OrbitEngine.publishCopy(applicationContext, output, sourceId)
            OrbitEngine.addHistoryItem(
                context = applicationContext, id = newId, title = "${job.title.removeSuffix(".mp4")} (trimmed)", site = job.site, thumb = job.thumb,
                quality = "best", file = path, size = size, height = probe?.height ?: 0, codec = probe?.codecLabel.orEmpty(), shareReady = probe?.shareReady ?: false
            )
            job.file = path
            job.size = size
            job.percent = 100.0
            job.stage = "Saved as a new copy"
            job.state = "done"
        } finally {
            input.delete()
            output.delete()
        }
    }

    /**
     * Sends a video to [pkg] (null = the share sheet) in a form that app plays, with sound:
     *  - already fine → the original file, untouched;
     *  - Opus/Vorbis sound → only the sound becomes AAC (seconds, full quality);
     *  - Instagram, Facebook, TikTok, Messenger and a non-H.264 video → an H.264 copy (hardware encoder);
     *  - [fit] and bigger than the app's usual limit → a copy sized to fit.
     * Copies go to a temporary share folder; the library is never changed.
     */
    private fun runSend(job: OrbitEngine.DownloadJob, sourceId: String, pkg: String?, fit: Boolean) {
        val sourcePath = OrbitEngine.findMediaPath(this, sourceId) ?: throw IOException("The original file is no longer on this device.")
        val sourceUri = OrbitEngine.mediaUri(this, sourcePath)
        val tmpDir = File(cacheDir, "convert").apply { mkdirs() }
        // Copies made for earlier shares are only needed while the chat app reads them.
        val shareDir = File(tmpDir, "share").apply { mkdirs(); listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > TimeUnit.HOURS.toMillis(6) }?.forEach { it.delete() } }
        val input = File(tmpDir, "in_${job.id}.mp4")
        val output = File(shareDir, "${OrbitEngine.safeName(job.title, "video")}.mp4")
        val limit = SharePolicy.limitBytes(pkg)
        val item = OrbitEngine.historyItem(this, sourceId)
        val knownSize = item?.optLong("size", 0L) ?: 0L

        fun sendOriginal() {
            job.stage = "Shared"
            job.file = sourcePath
            job.percent = 100.0
            job.state = "done"
            openShare(sourceUri, pkg)
        }

        try {
            job.state = "processing"
            // Files Orbit already checked with the current rules (H.264 + plain stereo AAC) are sent as they are,
            // unless a smaller copy was asked for. Older entries are checked again: their sound may be HE-AAC.
            val checked = item?.optBoolean("share_ready", false) == true && item.optInt("share_v", 1) >= OrbitEngine.SHARE_RULES &&
                item.optInt("height", 0) in 1..SharePolicy.SHARE_MAX_SHORT_SIDE // taller ones are checked for 4K
            if (checked && !(fit && limit != null && knownSize > limit)) {
                sendOriginal()
                return
            }
            job.stage = "Getting the video ready…"
            updateForegroundNotification(force = true)
            (contentResolver.openInputStream(sourceUri) ?: throw IOException("Could not read the original file."))
                .use { src -> input.outputStream().use { src.copyTo(it) } }
            if (!isActive(job)) throw CancellationException("cancelled")
            val probe = MediaTools.probe(this, input)
            if (probe == null) {
                sendOriginal()
                return
            }
            val action = SharePolicy.decide(pkg, probe.vcodec, probe.pixFmt, probe.acodec, input.length(), fit, probe.audioProfile, probe.channels,
                probe.sampleRate, minOf(probe.shownWidth, probe.shownHeight))
            val progress: (Double) -> Unit = { p -> job.percent = p; job.stage = "${job.stage.substringBefore(" ·")} · ${p.toInt()}%"; updateForegroundNotification() }
            val ok = when (action) {
                SharePolicy.Action.ORIGINAL -> { sendOriginal(); return }
                SharePolicy.Action.FIX_AUDIO -> {
                    job.stage = "Fixing the sound…"
                    updateForegroundNotification(force = true)
                    MediaTools.audioToAac(this, input, output)
                }
                SharePolicy.Action.CONVERT_H264 -> {
                    job.stage = "Making a copy this app plays"
                    updateForegroundNotification(force = true)
                    MediaTools.convert(this, input, output, probe, MediaTools.Preset.SHARE, progress, { !isActive(job) },
                        maxShortSide = SharePolicy.SHARE_MAX_SHORT_SIDE)
                }
                SharePolicy.Action.FIT_SIZE -> {
                    job.stage = "Making a smaller copy"
                    updateForegroundNotification(force = true)
                    MediaTools.convert(this, input, output, probe, MediaTools.Preset.CHAT, progress, { !isActive(job) }, limit,
                        SharePolicy.SHARE_MAX_SHORT_SIDE)
                }
            }
            if (!isActive(job)) throw CancellationException("cancelled")
            if (!ok) {
                output.delete()
                throw IOException("The video couldn't be prepared for sharing. The original file is untouched.")
            }
            job.size = output.length()
            job.percent = 100.0
            job.stage = "Shared"
            job.state = "done"
            openShare(androidx.core.content.FileProvider.getUriForFile(this, "$packageName.fileprovider", output), pkg)
        } finally {
            input.delete()
        }
    }

    /**
     * Settings → "Fix sound in old downloads": every saved video whose sound is Opus/Vorbis/etc. gets AAC sound,
     * written back into the same file, so it keeps its place, name and date. The video stream is copied untouched.
     */
    private fun runFixAllSound(job: OrbitEngine.DownloadJob) {
        val tmpDir = File(cacheDir, "convert").apply { mkdirs() }
        val history = OrbitEngine.readHistory(this)
        val candidates = (0 until history.length()).mapNotNull { history.optJSONObject(it) }.filter {
            val q = it.optString("quality")
            q != "image" && q != "photo" && q != "audio" && !it.optBoolean("vault") &&
                (!it.optBoolean("share_ready", false) || it.optInt("share_v", 1) < OrbitEngine.SHARE_RULES) && it.optString("file").isNotBlank()
        }
        job.state = "processing"
        var fixed = 0
        var skipped = 0
        for ((index, item) in candidates.withIndex()) {
            if (!isActive(job)) throw CancellationException("cancelled")
            val id = item.optString("id")
            val path = item.optString("file")
            job.percent = index * 100.0 / candidates.size.coerceAtLeast(1)
            job.stage = "Checking ${index + 1} of ${candidates.size}" + if (fixed > 0) " · $fixed fixed" else ""
            updateForegroundNotification()
            if (!OrbitEngine.mediaExists(this, path)) continue
            val input = File(tmpDir, "fix_in_${job.id}.mp4")
            val output = File(tmpDir, "fix_out_${job.id}.mp4")
            try {
                val uri = OrbitEngine.mediaUri(this, path)
                (contentResolver.openInputStream(uri) ?: continue).use { src -> input.outputStream().use { src.copyTo(it) } }
                val probe = MediaTools.probe(this, input) ?: continue
                if (probe.audioReady) {
                    OrbitEngine.updateHistoryItem(this, id) { it.put("share_ready", probe.shareReady); it.put("share_v", OrbitEngine.SHARE_RULES) }
                    continue
                }
                if (!MediaTools.audioToAac(this, input, output)) { skipped++; continue }
                // Write the fixed file over the original, then record what it now contains.
                (contentResolver.openOutputStream(uri, "wt") ?: throw IOException("Could not write the file.")).use { out -> output.inputStream().use { it.copyTo(out) } }
                val outProbe = MediaTools.probe(this, output)
                OrbitEngine.updateHistoryItem(this, id) {
                    it.put("size", output.length())
                    outProbe?.let { p -> it.put("codec", p.codecLabel); it.put("share_ready", p.shareReady); it.put("share_v", OrbitEngine.SHARE_RULES) }
                }
                fixed++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Could not fix sound for $id", e)   // e.g. a file Android no longer lets Orbit change after a reinstall
                skipped++
            } finally {
                input.delete()
                output.delete()
            }
        }
        job.percent = 100.0
        job.stage = when {
            fixed == 0 && skipped == 0 -> "All your videos already have sound that plays everywhere"
            skipped == 0 -> "Fixed the sound in $fixed video${if (fixed == 1) "" else "s"}"
            else -> "Fixed $fixed, couldn't change $skipped"
        }
        job.state = "done"
    }

    /** Opens the share sheet (or one chat app) for a finished video. Orbit is in front, since the user just tapped Share. */
    private fun openShare(uri: Uri, pkg: String?) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri("", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        OrbitEngine.markSharing()
        handler.post {
            try {
                if (pkg != null) startActivity(send.setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                else startActivity(Intent.createChooser(send, "Share").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: Exception) {
                Log.w(TAG, "Could not open the share sheet", e)
            }
        }
    }

    private fun runConvert(job: OrbitEngine.DownloadJob, sourceId: String, mode: String) {
        if (mode.startsWith("trim:")) {
            val p = mode.split(":")
            runTrim(job, sourceId, p[1].toLong(), p[2].toLong())
            return
        }
        // "send:<pkg>" / "sendfit:<pkg>" (empty pkg = share sheet); "sound[:pkg]" is the older name for "send".
        if (mode == "sound" || mode.startsWith("sound:") || mode.startsWith("send:") || mode.startsWith("sendfit:")) {
            runSend(job, sourceId, mode.substringAfter(":", "").ifBlank { null }, fit = mode.startsWith("sendfit:"))
            return
        }
        if (mode == "fixall") {
            runFixAllSound(job)
            return
        }
        val preset = if (mode == "chat") MediaTools.Preset.CHAT else MediaTools.Preset.SHARE
        val label = if (mode == "chat") "smaller copy" else "share-ready"
        val sourcePath = OrbitEngine.findMediaPath(this, sourceId) ?: throw IOException("The original file is no longer on this device.")
        val tmpDir = File(cacheDir, "convert").apply { mkdirs() }
        val input = File(tmpDir, "in_${job.id}.mp4")
        val base = OrbitEngine.safeName(job.title, "video")
        val output = File(tmpDir, "$base (${if (mode == "chat") "chat" else "share-ready"}) ${job.id}.mp4")

        try {
            job.state = "processing"
            job.stage = "Reading the original…"
            val uri = OrbitEngine.mediaUri(this, sourcePath)
            val sourceSize = contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
            if (sourceSize > 0 && tmpDir.usableSpace < sourceSize * 2) {
                throw IOException("Not enough free storage to convert this video.")
            }
            (contentResolver.openInputStream(uri) ?: throw IOException("Could not read the original file."))
                .use { src -> input.outputStream().use { src.copyTo(it) } }
            if (!isActive(job)) throw CancellationException("cancelled")

            val probe = MediaTools.probe(this, input) ?: throw IOException("Could not read this video's format.")
            if (mode != "chat" && probe.shareReady) {
                job.stage = "Already plays in WeChat, WhatsApp and Telegram. Nothing to convert."
                job.percent = 100.0
                job.file = sourcePath
                job.state = "done"
                return
            }

            job.stage = "Converting ${probe.codecLabel} to $label…"
            updateForegroundNotification(force = true)
            val ok = MediaTools.convert(
                this, input, output, probe, preset,
                onProgress = { p -> job.percent = p; job.stage = "Converting · ${p.toInt()}%"; updateForegroundNotification() },
                isCancelled = { !isActive(job) }
            )
            if (!isActive(job)) throw CancellationException("cancelled")
            if (!ok) throw IOException("The conversion did not finish. The original file is untouched.")

            val outProbe = MediaTools.probe(this, output)
            val newId = job.id // the app shares the copy by this id as soon as the job is done
            val size = output.length()
            val path = OrbitEngine.publishCopy(applicationContext, output, sourceId)
            OrbitEngine.addHistoryItem(
                context = applicationContext, id = newId,
                title = "${job.title} (${if (mode == "chat") "chat" else "share-ready"})",
                site = job.site, thumb = job.thumb, quality = "best", file = path, size = size,
                height = outProbe?.height ?: 0, codec = outProbe?.codecLabel.orEmpty(), shareReady = outProbe?.shareReady ?: true
            )
            job.file = path
            job.size = size
            job.percent = 100.0
            job.stage = "Saved as a new copy"
            job.state = "done"
            runCatching { showCompletedNotification(job, path, output.name.ifBlank { "video.mp4" }) }
        } finally {
            input.delete()
            output.delete()
        }
    }
}
