package com.sdm.app

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.*
import android.net.Network
import android.widget.Toast
import java.util.concurrent.Executors

val limits = longArrayOf(0, 512, 1024, 2048, 5120, 10240, 20480, 51200)

// A value saved by an older build must be valid for the current choices.
internal fun SharedPreferences.setting(key: String, default: Int, min: Int, max: Int): Int {
    val n = try { getInt(key, default) } catch (_: ClassCastException) { return default }
    return if (n in min..max) n else default
}

internal fun pruneCache(cache: java.io.File, history: List<Transfer>) {
    val files = cache.listFiles() ?: return
    val keep by lazy { history.filter { !it.complete && it.usesVideoDir() }.mapTo(HashSet()) { it.id } }
    for (file in files) {
        val name = file.name
        if (name.startsWith("sdm-") && name.endsWith(".part")) file.delete()
        if (!name.startsWith("video-") || !file.isDirectory) continue
        val id = name.substring(6).toLongOrNull() ?: continue
        if (id !in keep) file.deleteRecursively()
    }
}

object Downloads {
    private lateinit var app: Application
    private lateinit var db: History
    private val disk = Executors.newSingleThreadExecutor()
    private val jobs = Executors.newCachedThreadPool() // Admission is capped by the queue at eight jobs.
    private val main = Handler(Looper.getMainLooper())
    private val running = HashMap<Transfer, HttpJob>()
    private val removing = HashSet<Transfer>()
    internal var wifi: WifiQueue? = null
    private fun wifiQueue() = wifi ?: WifiQueue(app).also { wifi = it }
    internal val notices by lazy { TransferNotices(app) }
    private var background: WifiJob? = null
    private val pausedIds = HashSet<Long>()
    private var resumeIds: LongArray? = null
    val items = ArrayList<Transfer>()
    var changed: (() -> Unit)? = null
    var progress: (() -> Unit)? = null
    var service: DownloadService? = null
    var ready = false
        private set
    private var starting = false
    private var lastId = 0L
    private val prefs get() = app.getSharedPreferences("sdm", Context.MODE_PRIVATE)

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext as Application
        db = History(app)
        playerPrefs = prefs
        Bandwidth.reset(limits[prefs.setting("limit", 0, 0, limits.lastIndex)] * 1024)
        disk.execute {
            // A process kill may leave segment buffers behind. No worker can run before ready.
            val result = runCatching { db.load() }
            result.onSuccess { history ->
                pruneCache(app.cacheDir, history)
            }
            main.post {
                result.onSuccess {
                    items.addAll(it)
                    lastId = it.firstOrNull()?.id ?: 0
                    ready = true
                    if (service != null || background != null || it.any { t -> t.resumeOnWifi }) pump()
                    else changed?.invoke()
                }.onFailure {
                    message("Cannot read history · ${it.message}")
                    service?.stopSelf()
                    background?.finish(true)
                    background = null
                }
            }
        }
    }

    private fun message(text: String) {
        Toast.makeText(app, text, Toast.LENGTH_LONG).show()
    }

    private fun sameLink(a: String, b: String): Boolean {
        if (a == b) return true
        val ya = youtubeId(a)
        return ya != null && ya == youtubeId(b)
    }

    fun add(
        url: String,
        name: String,
        folder: String,
        connections: Int,
        stream: String = "",
        referrer: String = "",
        wifiOnly: Boolean = false,
        estimatedTotal: Long = -1L,
        exactEstimate: Boolean = false,
        thumbUrl: String = "",
        durationMs: Long = 0L
    ): Boolean {
        if (!ready) { message("Loading history…"); return false }
        if (items.any { sameLink(it.url, url) && it.stream == stream && !it.complete && it !in removing }) {
            message("Already in downloads")
            return false
        }
        lastId = maxOf(lastId + 1, System.currentTimeMillis())
        val t = Transfer(lastId, url, name, folder, connections, stream, referrer, wifiOnly)
        if (estimatedTotal > 0L) {
            t.estimatedTotal = estimatedTotal
            t.exactEstimate = exactEstimate
        }
        if (thumbUrl.isNotBlank()) t.thumbUrl = thumbUrl
        if (durationMs > 0L) t.durationMs = durationMs
        t.resumeOnWifi = wifiOnly
        items.add(0, t)
        // Queue admission is durable before the service starts a worker.
        disk.execute {
            val result = runCatching { db.save(t) }
            main.post {
                result.onFailure {
                    items.remove(t)
                    message("Could not save download · ${it.message}")
                }
                if (t.queueRevision == 0) t.saved = result.isSuccess
                pump()
            }
        }
        changed?.invoke()
        return true
    }

    fun restart(t: Transfer) {
        if (t.active || t.complete || !t.saved || t in removing) return
        t.saved = false
        t.resumeOnWifi = t.wifiOnly
        t.state = State.QUEUED
        val revision = ++t.queueRevision
        t.recovery = ""
        t.validator = ""
        t.total = -1
        t.estimatedTotal = -1
        t.exactEstimate = false
        t.savedFraction = -1.0
        t.parts = null
        t.bytes.set(0)
        t.status = ""
        t.error = ""
        disk.execute {
            val result = runCatching {
                if (t.usesVideoDir() && !t.workDir(app).deleteRecursively())
                    throw java.io.IOException("Cannot clear partial video")
                db.save(t)
            }
            main.post {
                if (revision != t.queueRevision) return@post
                t.saved = true
                result.onFailure {
                    t.state = State.FAILED
                    t.error = it.message ?: "Could not restart"
                    message(t.error)
                }
                pump()
            }
        }
        changed?.invoke()
    }

    private fun queue(t: Transfer) {
        t.error = ""
        t.status = ""
        t.state = State.QUEUED
        if (t.wifiOnly) {
            t.resumeOnWifi = true
            saveIntent(t)
        }
    }

    // A later resume cannot start a writer until the last user choice is durable.
    private fun saveIntent(t: Transfer) {
        val revision = ++t.queueRevision
        t.saved = false
        disk.execute {
            val result = runCatching { db.save(t) }
            main.post {
                if (revision != t.queueRevision || t in removing || t !in items) return@post
                t.saved = true
                result.onFailure {
                    t.state = State.FAILED
                    t.resumeOnWifi = false
                    t.error = "Could not save Wi-Fi queue"
                    message(t.error)
                }
                pump()
            }
        }
    }

    fun toggle(t: Transfer) {
        if (t in removing) return
        when (t.state) {
            State.RUNNING, State.QUEUED, State.WAITING -> pause(t)
            State.PAUSED, State.FAILED -> queue(t)
            else -> return
        }
        pump()
    }

    private fun pause(t: Transfer) {
        if (!t.scheduled && !t.active) return
        if (t !in removing) pausedIds.add(t.id)
        if (t.resumeOnWifi) {
            t.resumeOnWifi = false
            if (t.active) {
                disk.execute {
                    runCatching { db.pauseWifi(t) }.onFailure {
                        main.post { message("Could not save Wi-Fi pause") }
                    }
                }
            } else if (t !in removing) saveIntent(t)
        }
        if (t.scheduled) {
            t.status = ""
            t.state = State.PAUSED
        }
        if (t.state == State.RUNNING) {
            t.state = State.PAUSING
            t.status = "Pausing…"
            running[t]?.cancel()
        }
    }

    fun pauseAll(includeWaiting: Boolean = true) {
        for (t in items) if (includeWaiting || t.state != State.WAITING) pause(t)
        pump()
    }

    fun resumeAll() {
        for (t in items) if ((t.state == State.PAUSED || t.state == State.FAILED) && t !in removing) queue(t)
        pump()
    }

    fun clearCompleted() {
        val cleared = items.filter { it.complete }
        items.removeAll { it.complete }
        changed?.invoke()
        disk.execute {
            val notifications = app.getSystemService(NotificationManager::class.java)
            for (t in cleared) {
                notifications.cancel(t.id.toString(), 2)
                Thumbs.evict(t.id, app)
            }
            runCatching {
                val sql = db.writableDatabase
                sql.beginTransaction()
                try {
                    for (t in cleared) db.remove(t.id)
                    sql.setTransactionSuccessful()
                } finally { sql.endTransaction() }
            }.onFailure { main.post { message("Could not clear history") } }
        }
    }

    fun remove(t: Transfer, deleteFile: Boolean) {
        if (!removing.add(t)) return
        pausedIds.remove(t.id)
        if (pausedIds.isEmpty()) app.getSystemService(NotificationManager::class.java).cancel(3)
        pause(t)
        if (!t.active) discard(t, deleteFile)
        pump()
    }

    private fun discard(t: Transfer, deleteFile: Boolean) {
        disk.execute {
            val result = runCatching {
                if (deleteFile) Destination(app, t).delete()
                if (t.usesVideoDir()) t.workDir(app).deleteRecursively()
                db.remove(t.id)
                Thumbs.evict(t.id, app)
            }
            main.post {
                removing.remove(t)
                result.onSuccess {
                    items.remove(t)
                    app.getSystemService(NotificationManager::class.java).cancel(t.id.toString(), 2)
                }.onFailure {
                    if (t.wifiOnly && !t.complete) saveIntent(t)
                    message("Could not remove · ${it.message}")
                }
                changed?.invoke()
            }
        }
    }

    fun hidden() {
        if (running.keys.none { it.wifiOnly }) wifi?.watch(false)
    }

    internal fun jobStarted(job: WifiJob) {
        wifiQueue().dispatched()
        background = job
        // Even an obsolete job must finish after onStartJob returns.
        main.post { if (background === job) pump() }
    }

    internal fun jobStopped(job: WifiJob): Boolean {
        if (background !== job) return false
        background = null
        if (service != null) return false
        for ((t, worker) in running) if (t.wifiOnly && t.state == State.RUNNING) {
            t.state = State.PAUSING
            worker.cancel()
        }
        val retry = !ready || items.any { it.resumeOnWifi && (it.scheduled || it.active) }
        if (retry) wifiQueue().rescheduled()
        notices.clearProgress()
        return retry
    }

    fun pump() {
        if (!ready) return
        resumeIds?.let { ids ->
            resumeIds = null
            val requested = ids.toHashSet()
            for (t in items) if (t.id in requested && t.state == State.PAUSED && t !in removing) queue(t)
        }
        val next = items.asReversed().filter { it.scheduled && it.saved && it !in removing }
        val host = service
        val bg = background
        val needsWifi = running.keys.any { it.wifiOnly } || next.any { it.wifiOnly }
        val monitor = if (needsWifi) wifiQueue() else wifi
        monitor?.watch(needsWifi && (changed != null || host != null || bg != null))
        val link = when {
            !needsWifi -> null
            host == null && bg != null && Build.VERSION.SDK_INT >= 28 -> monitor?.current(bg.network)
            else -> monitor?.current()
        }
        for ((t, worker) in running) {
            if (t.wifiOnly && worker.network != link && !t.exporting && t.state == State.RUNNING) {
                t.state = State.PAUSING
                worker.cancel()
            }
        }
        for (t in next) {
            pausedIds.remove(t.id)
            t.state = t.queuedState(link != null)
        }
        // JobService owns background Wi-Fi transfers. A visible app can start immediately.
        val ordinary = next.any { !it.wifiOnly }
        val immediate = bg == null && changed != null && link != null && next.isNotEmpty()
        if (host == null && !starting && (ordinary || immediate)) {
            starting = true
            val intent = Intent(app, DownloadService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(intent) else app.startService(intent)
            } catch (e: Exception) {
                starting = false
                for (t in next) if (!t.wifiOnly) t.state = State.PAUSED
                message("Cannot start downloads · ${e.message}")
            }
        }
        if (host != null || bg != null) {
            var free = prefs.setting("parallel", 4, 1, 8) - running.size
            for (t in next) {
                if (free <= 0) break
                if (t.state != State.QUEUED || (host == null && !t.wifiOnly)) continue
                launch(t, if (t.wifiOnly) link else null)
                free--
            }
        }
        val blocked = next.count { it.state == State.WAITING }
        val defer = blocked > 0 || (host == null && !starting && next.any { it.wifiOnly && it.scheduled })
        if (bg != null && (host != null || running.isEmpty())) {
            background = null
            val retry = defer
            if (retry) monitor?.rescheduled()
            bg.finish(retry)
            if (host == null) notices.clearProgress()
        }
        if (background == null && monitor?.schedule(defer) == false) {
            message("Cannot schedule Wi-Fi downloads · reopen SDM on Wi-Fi")
        }

        host?.power(running.isNotEmpty())
        if (running.isEmpty()) {
            main.removeCallbacks(tick)
            if (host != null) {
                service = null
                host.stopForeground(Service.STOP_FOREGROUND_REMOVE)
                host.stopSelf()
            }
            if (pausedIds.isNotEmpty()) {
                notices.paused(items.filter { it.id in pausedIds && it.state == State.PAUSED })
                pausedIds.clear()
            }
            if (changed == null) monitor?.watch(false)
        } else if (host != null || background != null) {
            notices.update(running.keys, blocked)
        }
        changed?.invoke()
    }

    fun started(host: DownloadService, action: String?, ids: LongArray?) {
        service = host
        starting = false
        if (action == "resume") resumeIds = ids
        if (action == "pause") pauseAll() else pump()
    }

    private fun launch(t: Transfer, network: Network?) {
        val job = HttpJob(t.referrer, network)
        t.error = ""
        t.speed = 0L
        t.state = State.RUNNING
        t.meter = SpeedMeter(SystemClock.elapsedRealtime())
        if (running.isEmpty()) {
            main.removeCallbacks(tick)
            main.postDelayed(tick, DISPLAY_MS)
        }
        running[t] = job
        jobs.execute {
            val result = runCatching { Engine(app, db, t, job).run() }
            val failure = result.exceptionOrNull()
            // A socket can fail before the connectivity callback reaches the main thread.
            val lost = failure != null && network != null && !job.paused && wifi?.current(network) == null
            if (failure != null) {
                t.error = if (job.paused || lost) "" else failure.message ?: "Download failed"
                runCatching { db.save(t) }.onFailure { main.post { message("Could not save progress") } }
            }
            main.post {
                running.remove(t)
                t.speed = 0
                t.meter = null
                if (t.parts != null) {
                    t.savedFraction = t.segmentFraction(false)
                    t.parts = null
                }
                val retryOnWifi = t.resumeOnWifi && (job.paused || lost)
                val staleError = (job.paused || lost) && t.error.isNotEmpty()
                if (staleError) t.error = ""
                t.state = when {
                    t.finished > 0 -> State.COMPLETE
                    retryOnWifi -> State.WAITING
                    t.state == State.PAUSING || job.paused -> State.PAUSED
                    else -> State.FAILED
                }
                if (t.state != State.RUNNING) t.status = ""
                t.resumeOnWifi = t.state == State.WAITING
                if (t in removing) discard(t, true)
                else if (staleError) saveIntent(t)
                else if (t.complete && prefs.getBoolean("notify", true)) notices.completed(t)
                pump()
            }
        }
    }

    private var nextNotice = 0L
    private val tick = object : Runnable {
        override fun run() {
            if (running.isEmpty()) return
            val now = SystemClock.elapsedRealtime()
            for (t in running.keys) {
                t.speed = if (t.state == State.RUNNING && !t.exporting) t.meter?.sample(now) ?: 0 else 0
            }
            progress?.invoke()
            if (now >= nextNotice && (service != null || background != null)) {
                notices.update(running.keys)
                nextNotice = now + 1500
            }
            main.postDelayed(this, if (progress != null) DISPLAY_MS else 500)
        }
    }
}

class DownloadService : Service() {
    private var lock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        Downloads.init(this)
        startForeground(1, Downloads.notices.starting())
        lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SDM:transfer")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Downloads.started(this, intent?.action, intent?.getLongArrayExtra("ids"))
        return START_NOT_STICKY
    }

    fun power(active: Boolean) {
        val wake = lock ?: return
        if (active && !wake.isHeld) wake.acquire(6 * 60 * 60 * 1000L)
        else if (!active && wake.isHeld) wake.release()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Downloads.pauseAll(includeWaiting = false)
        stopSelf()
    }
    override fun onDestroy() {
        if (Downloads.service === this) {
            Downloads.service = null
            Downloads.pauseAll(includeWaiting = false)
        }
        power(false)
        super.onDestroy()
    }
    override fun onBind(intent: Intent?) = null
}

internal class TransferNotices(private val context: Context) {
    private val manager by lazy { context.getSystemService(NotificationManager::class.java) }
    private val open by lazy {
        PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE)
    }
    private fun notification(channel: String): Notification.Builder {
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(context, channel) else Notification.Builder(context)
        return b.setSmallIcon(R.drawable.ic_download).setContentIntent(open).setOnlyAlertOnce(true)
    }

    init {
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel("transfers", "Downloads", NotificationManager.IMPORTANCE_LOW))
            manager.createNotificationChannel(NotificationChannel("finished", "Completed", NotificationManager.IMPORTANCE_DEFAULT))
        }
    }

    fun starting(): Notification {
        manager.cancel(3)
        return notification("transfers").setContentTitle("Starting downloads…").setOngoing(true).build()
    }

    fun clearProgress() = manager.cancel(1)

    private fun control(resume: Boolean, title: String, ids: LongArray? = null): Notification.Action {
        val intent = Intent(context, DownloadService::class.java).setAction(if (resume) "resume" else "pause")
        if (ids != null) intent.putExtra("ids", ids)
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val pending = if (Build.VERSION.SDK_INT >= 26) PendingIntent.getForegroundService(context, 1, intent, flags)
            else PendingIntent.getService(context, 1, intent, flags)
        return Notification.Action.Builder(null, title, pending).build()
    }

    private fun customView(title: String, text: String, pct: Int, showBar: Boolean): android.widget.RemoteViews =
        android.widget.RemoteViews(context.packageName, R.layout.notif_download).apply {
            setTextViewText(R.id.notif_title, title)
            setTextViewText(R.id.notif_meta, text)
            if (showBar) {
                setViewVisibility(R.id.notif_bar, android.view.View.VISIBLE)
                if (pct >= 0) setProgressBar(R.id.notif_bar, 100, pct, false)
                else setProgressBar(R.id.notif_bar, 100, 0, true)
            } else {
                setViewVisibility(R.id.notif_bar, android.view.View.GONE)
            }
        }

    private fun fractionOf(items: Collection<Transfer>): Double = when {
        items.size == 1 -> items.first().fraction()
        items.all { it.total > 0 } -> items.sumOf { it.bytes.get().toDouble() } / items.sumOf { it.total.toDouble() }
        items.all { it.fraction() >= 0 } -> items.sumOf { it.fraction() } / items.size
        else -> -1.0
    }

    private var blocked = 0
    fun update(items: Set<Transfer>, waiting: Int = blocked) {
        blocked = waiting
        val t = items.singleOrNull()
        val title = t?.name ?: "${items.size} downloads"
        val speed = items.sumOf { if (it.exporting) 0L else it.speed }
        val text = when {
            t?.merging == true -> "Merging audio and video…"
            t?.exporting == true -> "Exporting media…"
            waiting > 0 -> "${rate(speed)} · $waiting waiting for Wi-Fi"
            t != null -> "${t.amount()} · ${rate(speed)}" + (t.eta()?.let { " · ${duration(it)}" } ?: "")
            else -> "${items.sumOf { it.bytes.get() }.let { size(it) }} · ${rate(speed)}"
        }
        val fraction = fractionOf(items)
        val pct = if (fraction < 0) -1 else (fraction * 100).toInt().coerceIn(0, 100)
        val views = customView(title, text, pct, showBar = true)
        val b = notification("transfers")
            .setOngoing(true)
            .setContentTitle(title)
            .setContentText(text)
            .setShowWhen(false)
            .setCustomContentView(views)
            .setCustomBigContentView(views)
            .setStyle(Notification.DecoratedCustomViewStyle())
            .addAction(control(false, if (items.size + waiting == 1) "Pause" else "Pause all"))
        if (pct >= 0) b.setSubText("$pct%")
        manager.notify(1, b.build())
    }

    fun paused(items: List<Transfer>) {
        if (items.isEmpty()) return
        val t = items.singleOrNull()
        val title = t?.name ?: "${items.size} downloads paused"
        val text = if (t != null) "Paused · ${t.amount()}" else "Paused"
        val showBar = items.all { it.fraction() >= 0 }
        val pct = if (showBar) (fractionOf(items) * 100).toInt().coerceIn(0, 100) else -1
        val views = customView(title, text, pct, showBar = showBar)
        val b = notification("transfers").setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true).setShowWhen(false)
            .setCustomContentView(views)
            .setCustomBigContentView(views)
            .setStyle(Notification.DecoratedCustomViewStyle())
            .addAction(control(true, if (t == null) "Resume all" else "Resume", items.map { it.id }.toLongArray()))
        if (pct >= 0) b.setSubText("$pct%")
        manager.notify(3, b.build())
    }

    fun completed(t: Transfer) {
        manager.notify(t.id.toString(), 2, notification("finished").setContentTitle("Download complete")
            .setContentText(t.name).setAutoCancel(true).build())
    }

}
