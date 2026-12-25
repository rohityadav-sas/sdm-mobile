package com.sdm.app

import android.app.Activity
import android.app.Instrumentation
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread

/** Native instrumented checks. No test library, external network or release history needed. */
class TransferChecks : Instrumentation() {
    private val bytes = ByteArray(4 * 1024 * 1024 + 79).apply { java.util.Random(7).nextBytes(this) }
    private val requests = ConcurrentLinkedQueue<String>()
    private val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
    private val base = "http://127.0.0.1:${server.localPort}/"
    private val history by lazy { History(targetContext) }
    private val created = ArrayList<Transfer>()
    private val results = StringBuilder()
    @Volatile private var slow = true

    private var live: String? = null
    private var checkProgress = false
    private var checkWifi = false
    private var localMovie = false
    private var metadata: String? = null
    private var checkSites: String? = null
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        checkProgress = arguments?.getString("progress") == "yes"
        checkWifi = arguments?.getString("wifi") == "yes"
        live = arguments?.getString("video")
        localMovie = arguments?.getString("movie") == "yes"
        metadata = arguments?.getString("inspect")
        checkSites = arguments?.getString("sites")
        start()
    }
    override fun onStart() {
        thread {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: IOException) { return@thread }
                thread { runCatching { socket.use { serve(it) } } }
            }
        }
        val result = runCatching {
            check(android.os.Build.VERSION.SDK_INT >= 29) { "These checks use MediaStore Downloads" }
            if (checkSites == "only") {
                liveSites()
                return@runCatching
            }
            speedChecks()
            check(safeName("../x/unsafe?.zip") == "unsafe_.zip")
            test("single", bytes.copyOf(20000))
            test("empty", byteArrayOf())
            test("empty-mixed", byteArrayOf())
            checkPreferencesAndFolders()
            for (scheme in listOf("http", "https")) {
                val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse("$scheme://example.org/page"))
                    .setPackage(targetContext.packageName)
                check(targetContext.packageManager.queryIntentActivities(intent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
                    .any { it.activityInfo.name == MainActivity::class.java.name })
            }
            results.appendLine("OK Open with for HTTP and HTTPS")
            val probe = HttpJob()
            for (path in listOf("empty-mixed", "416", "416-no-range")) {
                val response = probe.get(base + path, "0-0")
                try { check(response.emptyRange() == (path == "empty-mixed")) }
                finally { probe.close(response) }
            }
            results.appendLine("OK 416 preview and download consistency")
            test("redirect", bytes.copyOf(20000))
            test("bad", null)
            test("truncated", null)
            test("416", null)
            test("416-no-range", null)
            test("unknown-size", null)
            test("redirect.m3u8", bytes.copyOf(40000), "hls")
            test("ranges", bytes)
            test("capped", bytes)
            test("list.m3u8", bytes.copyOf(40000), "hls")
            test("dash.mpd", bytes.copyOf(40000), "dash:0:v")
            test("live.m3u8", null, "hls")
            test("crypt.m3u8", null, "hls")
            resume()
            recovery()
            streamChecks()
            cancellation()
            scheduling()
            cleanup()
            ytdlpChecks()
            restart()
            if (checkWifi) wifiQueue()
            redirectHeaders()
            test("short.m3u8", null, "hls")
            check(youtubeId("https://youtu.be/jNQXAC9IVRw?t=1") == "jNQXAC9IVRw")
            check(youtubeId("https://notyoutube.com/watch?v=jNQXAC9IVRw") == null)
            results.appendLine("OK YouTube links")
            check(firstLink("Check this out! https://youtu.be/jNQXAC9IVRw\nShared") == "https://youtu.be/jNQXAC9IVRw")
            check(firstLink("no link") == null && firstLink("file:///private") == null)
            val wifi = Transfer(-888, base, "test.zip", "", 3, wifiOnly = true)
            wifi.total = 858L * 1024 * 1024
            wifi.bytes.set(218L * 1024 * 1024)
            wifi.speed = 40L * 1024 * 1024
            check(wifi.amount() == "218 / 858 MB" && wifi.eta() == 16L)
            try {
                history.save(wifi)
                val restored = history.load().first { it.id == wifi.id }
                check(restored.state == State.PAUSED)
                wifi.resumeOnWifi = true
                history.save(wifi)
                check(history.load().first { it.id == wifi.id }.state == State.WAITING)
                wifi.error = "HTTP 404"
                history.save(wifi)
                check(history.load().first { it.id == wifi.id }.state == State.FAILED)
                wifi.error = ""
                wifi.finished = 1
                history.save(wifi)
                check(history.load().first { it.id == wifi.id }.state == State.COMPLETE)
                check(restored.queuedState(false) == State.WAITING && restored.queuedState(true) == State.QUEUED)
                check(Transfer(-1, base, "", "", 1).queuedState(false) == State.QUEUED)
            } finally { history.remove(wifi.id) }
            results.appendLine("OK shared links, compact progress, Wi-Fi waiting and queue eligibility")
            if (checkProgress) progressRow()
            if (localMovie) localMovie()
            live?.let { liveVideo(it) }
            if (checkSites == "yes") liveSites()
            metadata?.let { id ->
                val info = HttpJob().lookupVideo("https://youtu.be/$id", true)
                results.appendLine("Metadata only: ${info.formats.map { it.label }}")
            }
        }
        server.close()
        for (t in created) {
            runCatching { Destination(targetContext, t).delete() }
            t.workDir(targetContext).deleteRecursively()
            history.remove(t.id)
        }
        history.close()
        finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
            putString("stream", results.toString() + (result.exceptionOrNull()?.stackTraceToString() ?: "All checks passed"))
        })
    }

    private fun checkPreferencesAndFolders() {
        val prefs = targetContext.getSharedPreferences("transfer-checks", 0)
        try {
            prefs.edit().putInt("low", Int.MIN_VALUE).putInt("high", Int.MAX_VALUE)
                .putString("text", "wrong type").putInt("valid", 8).apply()
            for (key in listOf("low", "high", "text", "unset"))
                check(prefs.setting(key, 4, 1, 8) == 4)
            check(prefs.setting("valid", 4, 1, 8) == 8)
        } finally { prefs.edit().clear().apply() }
        check(treeId(Uri.parse("content://example/tree/primary%3ASDM")) == "primary:SDM")
        for (bad in listOf("", "content://example/document/1", "file:///tree/foo", "content://example/tree/")) {
            check(treeId(Uri.parse(bad)) == null)
            check(runCatching { documentRoot(bad) }.exceptionOrNull() is IOException)
        }
        results.appendLine("OK invalid settings and folder URIs")
    }

    private fun localMovie() {
        val cache = targetContext.cacheDir
        val files = listOf(java.io.File(cache, "fixture.ts"), java.io.File(cache, "fixture.aac"))
        val format = Format("yt:270", "1080p", 1080, "test", "test", 1920, "avc1")
        val file = create("movie.mp4")
        val dest = Destination(targetContext, file)
        dest.open().use { writeMovie(files, format, file, it, HttpJob()) }
        dest.publish()
        copyResult(file, "fixture.mp4")
        results.appendLine("OK local 1080p")
        val vp9 = File(cache, "fixture.webm")
        if (vp9.exists()) {
            val f = format.copy(codec = "vp09", width = 3840, height = 2160)
            val out = create("vp9.mp4")
            val target = Destination(targetContext, out)
            target.open().use { writeMovie(listOf(vp9, files.last()), f, out, it, HttpJob()) }
            target.publish()
            copyResult(out, "vp9.mp4")
            results.appendLine("OK local 4K VP9")
            val mixed = File(cache, "audio-first.mkv")
            if (mixed.exists()) {
                val reader = android.media.MediaExtractor()
                try {
                    reader.setDataSource(mixed.path)
                    check(reader.getTrackFormat(0).getString("mime")?.startsWith("audio/") == true)
                } finally { reader.release() }
                val muxed = create("mixed.mp4")
                val destination = Destination(targetContext, muxed)
                destination.open().use { writeMovie(listOf(mixed, files.last()), f, muxed, it, HttpJob()) }
                destination.publish()
                copyResult(muxed, "mixed.mp4")
                results.appendLine("OK VP9 after an audio track")
            }
            val invalid = create("missing-vp9.mp4")
            Destination(targetContext, invalid).open().use { descriptor ->
                val failure = runCatching {
                    writeMovie(listOf(File(cache, "fixture.mp4"), files.last()), f, invalid, descriptor, HttpJob())
                }.exceptionOrNull()
                check(failure is IOException && failure.message == "Missing VP9 video track")
            }
            results.appendLine("OK missing VP9 rejected")
        }
    }

    // Only run against a public test clip explicitly selected by the developer.
    private fun liveVideo(id: String) {
        val url = "https://youtu.be/$id"
        val formats = ArrayList<String>()
        for (round in 0..2) {
            val start = SystemClock.elapsedRealtime()
            val video = HttpJob().lookupVideo(url, true)
            val elapsed = SystemClock.elapsedRealtime() - start
            check(HttpJob().lookupVideo(url) === video)
            if (round == 0) results.appendLine(video.formats.map { it.label }.toString())
            val choice = video.formats.first()
            results.appendLine("Inspect $elapsed ms")
            if (round == 0) formats.addAll(video.formats.map { it.key })
            video.prepare(choice)
            val first = SystemClock.elapsedRealtime()
            val file = Transfer(-100L-round, url, "SDM-check-$round.mp4", "", 16, choice.key)
            created.add(file)
            Engine(targetContext,history,file,HttpJob()).run()
            results.appendLine("Download ${choice.label} ${SystemClock.elapsedRealtime() - first} ms ${file.total} bytes")
            copyResult(file, "main$round")
        }
        for ((i, key) in formats.drop(1).withIndex()) {
            val file = Transfer(-200L-i, url, "SDM-check-alt-$i." + if (key.endsWith("audio")) "m4a" else "mp4", "", 16, key)
            created.add(file)
            Engine(targetContext,history,file,HttpJob()).run()
            results.appendLine("Alt $key ${file.total} bytes")
            copyResult(file, "alt$i")
        }
    }

    private fun copyResult(file: Transfer, name: String) {
        val output = java.io.File(targetContext.cacheDir, name)
        targetContext.contentResolver.openInputStream(Uri.parse(file.uri))!!.use { input ->
            output.outputStream().use { input.copyTo(it) }
        }
        val reader = android.media.MediaExtractor()
        try {
            reader.setDataSource(output.path)
            val types = (0 until reader.trackCount).map { reader.getTrackFormat(it).getString("mime").orEmpty() }
            check(types.any { it.startsWith("audio/") })
            if (file.stream != "yt:audio" && file.stream != "ytdlp:audio") check(types.any { it.startsWith("video/") })
        } finally { reader.release() }
    }

    private fun liveSites() {
        val log = { s: String -> android.util.Log.i("SDM-SITE-TEST", s); results.appendLine(s) }
        val t0 = SystemClock.elapsedRealtime()
        var lastStatus = ""
        val updMsg = VideoEngine.update(targetContext) { st ->
            if (st != lastStatus) {
                lastStatus = st
                android.util.Log.i("SDM-SITE-TEST", "STATUS +${SystemClock.elapsedRealtime() - t0}ms: $st")
            }
        }
        log("OK update (${SystemClock.elapsedRealtime() - t0}ms): $updMsg")
        VideoEngine.ensureInit(targetContext)
        val v0 = SystemClock.elapsedRealtime()
        val ver = VideoEngine.versionViaPython(targetContext)
        log("OK yt-dlp binary version (cold #1): $ver (${SystemClock.elapsedRealtime() - v0}ms)")
        val v1 = SystemClock.elapsedRealtime()
        val ver2 = VideoEngine.versionViaPython(targetContext)
        log("OK yt-dlp binary version (cached pyc #2): $ver2 (${SystemClock.elapsedRealtime() - v1}ms)")

        val sites = listOf(
            "instagram" to "https://www.instagram.com/reel/DhS5-xnu-gZ/",
            "facebook" to "https://www.facebook.com/watch/?v=10153231379946729",
            "dailymotion" to "https://www.dailymotion.com/video/x84sh87",
            "youtube-ytdlp" to "https://youtu.be/jNQXAC9IVRw"
        )
        for ((label, url) in sites) {
            val s0 = SystemClock.elapsedRealtime()
            val job = HttpJob()
            job.onStatus = { st -> android.util.Log.i("SDM-SITE-TEST", "[$label] $st") }
            val video = if (label == "youtube-fast") job.lookupVideo(url, true) else VideoEngine.inspect(targetContext, url, job)
            val pick = video.formats.first()
            log("OK [$label] inspect ${SystemClock.elapsedRealtime() - s0}ms title='${video.title.take(40)}' formats=${video.formats.map { "${it.label}(${it.key})" }}")
            val d0 = SystemClock.elapsedRealtime()
            val transfer = Transfer(-300L - created.size, url, "SDM-test-$label.mp4", "", 8, pick.key)
            created.add(transfer)
            Engine(targetContext, history, transfer, HttpJob()).run()
            check(transfer.finished > 0L && transfer.total > 1024L) { "[$label] incomplete: finished=${transfer.finished} total=${transfer.total} err=${transfer.error}" }
            copyResult(transfer, "site-$label")
            log("OK [$label] download+verify ${SystemClock.elapsedRealtime() - d0}ms ${transfer.total} bytes pick=${pick.label}")
        }
        // Also verify YouTube fast-path inspect + download!
        val y0 = SystemClock.elapsedRealtime()
        val ytUrl = "https://youtu.be/jNQXAC9IVRw"
        val ytVideo = HttpJob().lookupVideo(ytUrl, true)
        val ytPick = ytVideo.formats.first()
        ytVideo.prepare(ytPick)
        log("OK [youtube-fast] inspect ${SystemClock.elapsedRealtime() - y0}ms formats=${ytVideo.formats.map { it.label }}")
        val y1 = SystemClock.elapsedRealtime()
        val ytTransfer = Transfer(-350L, ytUrl, "SDM-test-yt-fast.mp4", "", 8, ytPick.key)
        created.add(ytTransfer)
        Engine(targetContext, history, ytTransfer, HttpJob()).run()
        check(ytTransfer.finished > 0L && ytTransfer.total > 1024L) { "[youtube-fast] incomplete: ${ytTransfer.error}" }
        copyResult(ytTransfer, "site-yt-fast")
        log("OK [youtube-fast] download+verify ${SystemClock.elapsedRealtime() - y1}ms ${ytTransfer.total} bytes")
    }

    private fun create(path: String, key: String = ""): Transfer {
        val t = Transfer(-1L - created.size, base + path, "SDM-check-$path", "", 4, key)
        created.add(t)
        return t
    }

    private fun verify(t: Transfer, expected: ByteArray) {
        check(t.finished > 0 && t.bytes.get() == expected.size.toLong()) { "Wrong size for ${t.url}" }
        targetContext.contentResolver.openInputStream(Uri.parse(t.uri))!!.use {
            check(it.readBytes().contentEquals(expected)) { "Corrupt data for ${t.url}" }
        }
    }

    private fun test(path: String, expected: ByteArray?, key: String = "") {
        val t = create(path, key)
        val result = runCatching { Engine(targetContext, history, t, HttpJob()).run() }
        if (expected == null) check(result.isFailure && t.finished == 0L) { "Accepted $path" }
        else { result.getOrThrow(); verify(t, expected) }
        results.appendLine("OK $path")
    }

    private fun resume() {
        val t = create("slow")
        val job = HttpJob()
        val worker = thread { runCatching { Engine(targetContext, history, t, job).run() } }
        val start = SystemClock.elapsedRealtime()
        while (worker.isAlive && t.bytes.get() < 128 * 1024 && SystemClock.elapsedRealtime() - start < 8000) Thread.sleep(10)
        job.cancel()
        worker.join()
        val saved = history.load().first { it.id == t.id }
        check(saved.recovery.isNotEmpty() && saved.bytes.get() in 1L until bytes.size.toLong())
        requests.clear()
        slow = false
        Engine(targetContext, history, saved, HttpJob()).run()
        verify(saved, bytes)
        check(requests.any { it.startsWith("bytes=") && !it.startsWith("bytes=0-") })
        results.appendLine("OK pause, restore, resume")
    }

    private fun recovery() {
        val size = bytes.size.toLong()
        for (case in listOf("no-tag", "invalid", "overlap", "unordered", "mismatch")) {
            val t = create(case)
            t.total = size
            t.validator = if (case == "no-tag") "" else "\"fixed\""
            t.recovery = when (case) {
                "invalid" -> "123-bad"
                "overlap" -> "0-40,20-$size"
                "unordered" -> "5000-$size,0-5000"
                else -> "3000-$size"
            }
            t.bytes.set(when (case) {
                "unordered", "mismatch" -> 0
                else -> 3000
            })
            // The partial file contains zeroes. Trusting stale or malformed ranges
            // would leave the prefix corrupt even when the final length is correct.
            Destination(targetContext, t).open().use { android.system.Os.ftruncate(it.fileDescriptor, size) }
            Engine(targetContext, history, t, HttpJob()).run()
            verify(t, bytes)
        }
        results.appendLine("OK missing validators, invalid, overlapping and unordered ranges")
    }

    private fun speedChecks() {
        val meter = SpeedMeter(0)
        var at = 0L
        repeat(5) { at += 120; check(meter.sample(at) == 0L) }
        repeat(40) { step ->
            at += 120
            meter.received.addAndGet(if (step % 2 == 0) 1_344_000 else 576_000)
            val speed = meter.sample(at)
            if (step >= 20) check(speed in 7_600_000L..8_400_000L) { "Burst speed $speed" }
        }
        check(meter.sample(at + 3000) == 0L)
        val constant = SpeedMeter(0)
        at = 0L
        val jitter = intArrayOf(115, 128, 118, 124, 113, 130, 119, 122)
        repeat(70) { step ->
            at += jitter[step % jitter.size]
            constant.received.set(at * 2097152 / 1000)
            check(kotlin.math.abs(constant.sample(at) - 2097152) < 20)
        }
        check(rate(2097152) == "2.00 MB/s")
        // Long-stall safety: a stall past the 3s ring window must not divide by zero, return NaN, or go negative.
        val stalled = SpeedMeter(0)
        stalled.received.set(2L * 1024 * 1024)
        stalled.sample(1000)
        val postStall = stalled.sample(10_000)
        check(postStall >= 0L && postStall <= 2L * 1024 * 1024) { "Post-stall bad speed: $postStall" }
        results.appendLine("OK desktop speed window, burst smoothing, stall safety, timer jitter")
        val t = create("combined", "yt:1")
        val tracks = StreamProgress(2)
        t.parts = tracks
        t.state = State.RUNNING
        tracks.register(4, 1, 1024)
        check(t.fraction() == 0.0)
        tracks.register(4, 1, 512)
        t.bytes.set(1536)
        check(t.fraction() == 0.25 && tracks.bytes.get() == 1536L)
        tracks.loaded.addAndGet(PART / 2)
        check(t.fraction() == 0.3125)
        history.save(t)
        val saved = history.load().first { it.id == t.id }
        check(saved.fraction() == 0.25 && saved.bytes.get() == 1536L)
        tracks.loaded.set(8 * PART)
        t.merging = true
        check(t.fraction() == 0.99)
        t.total = 1536
        check(t.fraction() == 1.0)
        results.appendLine("OK dual-track percentage, partial segments, pause checkpoint and merge")
    }

    private fun progressRow() {
        // Launch through the instrumentation shell on devices that restrict background starts.
        val name = MainActivity::class.java.name
        val monitor = addMonitor(name, null, false)
        val command = "am start -W -n ${targetContext.packageName}/$name"
        android.os.ParcelFileDescriptor.AutoCloseInputStream(uiAutomation.executeShellCommand(command)).use {
            it.readBytes()
        }
        val activity = checkNotNull(waitForMonitorWithTimeout(monitor, 5000)) { "Could not open debug downloads" }
        waitForIdleSync()
        val root = activity.window.decorView
        val samples = ArrayList<Long>()
        val labels = HashSet<String>()
        var line = ""
        val finished = CountDownLatch(1)
        val t = create("sample.m3u8", "hls")
        t.name = "Sample video - 1080p.mp4"
        t.saved = true
        slow = true
        fun read(view: android.view.View) {
            if (!view.isShown) return
            if (view is android.widget.ListView) {
                view.getChildAt(0)?.let { read(it) }
            } else if (view is android.view.ViewGroup) {
                for (i in 0 until view.childCount) read(view.getChildAt(i))
            } else if (view is android.widget.TextView) {
                val text = view.text.toString()
                if (text.endsWith("%") && text != "0%") labels.add(text)
                if ("B/s" in text) line = text
            }
        }
        try {
            runOnMainSync {
                val draw = Downloads.progress
                Downloads.progress = {
                    draw?.invoke()
                    if (t.speed > 0 && t.bytes.get() == 0L && t.fraction() > 0) {
                        samples.add(SystemClock.elapsedRealtime())
                        root.findViewById<android.view.View>(android.R.id.content)?.let { read(it) }
                    }
                }
                val refresh = Downloads.changed
                Downloads.changed = {
                    refresh?.invoke()
                    if (t.complete || t.state == State.FAILED) finished.countDown()
                }
                Downloads.items.add(0, t)
                Downloads.pump()
            }
            check(finished.await(15, TimeUnit.SECONDS) && t.complete) { "Progress transfer: ${t.error}" }
            verify(t, bytes.copyOf(2097152))
            check(samples.size >= 12 && labels.size >= 8 && line.isNotEmpty()) { "Row: ${samples.size} $labels $line" }
            val cadence = (samples.last() - samples.first()) / (samples.size - 1)
            check(cadence < 230)
            results.appendLine("OK on-screen speed and percentage before first segment commit, ${cadence}ms mean, ${labels.size} percentages, $line")
        } finally {
            slow = false
            runOnMainSync { activity.finish() }
            waitForIdleSync()
        }
    }

    private fun streamChecks() {
        val parts = HttpJob().inspect(base + "timeline.mpd").single().parts
        check(parts.map { it.link.substringAfterLast('/') } == listOf("10", "12", "14", "17"))
        val audio = Track("audio", base + "audio", "hls", "aac", info = mapOf("TYPE" to "AUDIO"))
        fun track(w: Int, id: Int) = Track("video", base + "video?itag=$id", "hls", "ts",
            info = mapOf("RESOLUTION" to "${w}x1080", "CODECS" to "avc1"))
        val formats = videoFormats(listOf(audio, track(608, 1), track(1920, 2)),
            mapOf((608 to 1080) to "600p", (1920 to 1080) to "1080p"))
        check(formats.size == 3 && formats.first { it.key == "yt:1" }.label.startsWith("600p"))
        check(mediaRevision(base + "itag/22/lmt/10") == mediaRevision(base + "video?itag=22&lmt=10"))
        check(mediaRevision(base + "video").isEmpty())
        check(vp9Tick(0, -1) == 0L && vp9Tick(4, 0) == 1L && vp9Tick(1000, 1) == 90L)
        results.appendLine("OK DASH repeat boundaries, format dimensions, query revisions, VP9 ticks")
    }

    private fun cancellation() {
        val parent = HttpJob()
        val attempt = HttpJob()
        val transfer = create("canceled").apply { parts = StreamProgress(1) }
        val files = ArrayList<File>()
        val result = runCatching {
            parent.attached(attempt) {
                attempt.segments(transfer, listOf(Part(base + "busy"), Part(base + "expired")), 0, 2,
                    { File.createTempFile("test", ".part", targetContext.cacheDir).also { files.add(it) } },
                    { throw IOException("checkpoint") }) { error("Unexpected commit") }
            }
        }.exceptionOrNull()
        check(result is InvalidResponse && result.message == "HTTP 403") { "Lost HTTP failure: $result" }
        check(result.suppressed.any { it.message == "checkpoint" })
        check(!parent.stopped && attempt.stopped && transfer.live.get() == 0 && files.none { it.exists() })
        val child = HttpJob()
        parent.attached(child) { parent.cancel() }
        check(child.stopped)
        results.appendLine("OK sibling cancellation, primary error, cleanup, refresh and pause")
    }

    private fun scheduling() {
        val slots = List(8) { DirectSlots(32) }
        val release = CountDownLatch(1)
        try {
            check(slots.all { it.count >= 1 } && slots.sumOf { it.count } <= 24)
            val started = CountDownLatch(slots.sumOf { it.count })
            val timedOut = CountDownLatch(1)
            repeat(slots.sumOf { it.count }) {
                workers.execute {
                    started.countDown()
                    if (!release.await(10, TimeUnit.SECONDS)) timedOut.countDown()
                }
            }
            check(started.await(5, TimeUnit.SECONDS))
            test("list.m3u8", bytes.copyOf(40000), "hls")
            check(timedOut.count == 1L)
        } finally {
            release.countDown()
            slots.first().close()
            try { check(slots.last().grow() > 0) }
            finally { slots.drop(1).forEach { it.close() } }
        }
        results.appendLine("OK media while all direct workers are occupied")
    }

    private fun cleanup() {
        val dir = File(targetContext.cacheDir, "cleanup-test")
        try {
            val saved = create("saved", "yt:1")
            val active = File(dir, "video-${saved.id}").apply { mkdirs() }
            val stale = File(dir, "video-100").apply { mkdirs() }
            val other = File(dir, "video-unknown").apply { mkdirs() }
            pruneCache(dir, listOf(saved))
            check(active.exists() && !stale.exists() && other.exists())
        } finally { dir.deleteRecursively() }
        results.appendLine("OK orphan cache cleanup")
    }

    private fun ytdlpChecks() {
        for (url in listOf(
            "https://www.instagram.com/reel/abc/",
            "https://www.facebook.com/watch/?v=123",
            "https://fb.watch/abc/",
            "https://www.dailymotion.com/video/x123",
            "https://x.com/user/status/123",
            "https://www.tiktok.com/@u/video/123",
            "https://www.reddit.com/r/all/comments/123/x/"
        )) check(isVideoPage(url)) { "Not recognized as video page: $url" }
        check(!isVideoPage("https://example.com/file.mp4"))
        val sample = org.json.JSONObject("""
            {"id":"r1","title":"Reel","is_live":false,"formats":[
                {"format_id":"v1","vcodec":"avc1.640028","acodec":"none","width":1080,"height":1920,"ext":"mp4","tbr":4000,"filesize":5000000},
                {"format_id":"v2","vcodec":"vp09.00.40.08","acodec":"none","width":720,"height":1280,"ext":"webm","tbr":1800,"filesize":2000000},
                {"format_id":"a1","vcodec":"none","acodec":"mp4a.40.2","ext":"m4a","tbr":128,"filesize":400000}
            ]}
        """.trimIndent())
        val video = VideoEngine.parseVideoJson("https://www.instagram.com/reel/r1/", sample)
        check(video.title == "Reel" && video.formats.size == 2)
        check(video.formats[0].label == "1080p · H.264" && video.formats[0].estimate == 5400000L)
        check(video.formats[0].key == "ytdlp:s:v1+a1")
        check(video.formats.last().key == "ytdlp:audio")
        // Instagram-style response: progressive pre-muxed MP4s omit vcodec/acodec, while DASH is VP9-only + AAC-only.
        val igSample = org.json.JSONObject("""
            {"id":"ig1","title":"Video by test","is_live":false,"duration":10.0,"formats":[
                {"format_id":"dash-a","vcodec":"none","acodec":"mp4a.40.5","ext":"m4a","tbr":128,"url":"https://cdn.example.com/a.m4a"},
                {"format_id":"1","ext":"mp4","url":"https://cdn.example.com/v1.mp4"},
                {"format_id":"dash-v","vcodec":"vp09.00.40.08","acodec":"none","width":1080,"height":1920,"ext":"mp4"}
            ]}
        """.trimIndent())
        val igVideo = VideoEngine.parseVideoJson("https://www.instagram.com/reel/ig1/", igSample)
        check(igVideo.formats.none { it.key.startsWith("ytdlp:s:") }) { "Must not pair VP9 with AAC for MediaMuxer" }
        check(igVideo.formats.first().key == "ytdlp:best") { "Expected pre-muxed MP4 fallback first: ${igVideo.formats.map { it.key }}" }
        check(igVideo.formats.first().probeUrl == "https://cdn.example.com/v1.mp4") { "Missing probeUrl for progressive MP4" }
        check(igVideo.formats.last().estimate == 160_000L) { "Expected bitrate*duration estimate for audio: ${igVideo.formats.last().estimate}" }
        // YouTube fast-path Audio only must carry a real bitrate*duration or adaptiveFormats fallback estimate.
        val ytTracks = listOf(
            Track("Audio", "https://rr.googlevideo.com/videoplayback?itag=140", "a1", "m4a", info = mapOf("TYPE" to "AUDIO", "DEFAULT" to "YES", "BANDWIDTH" to "128000")),
            Track("1080p", "https://rr.googlevideo.com/videoplayback?itag=270", "v1", "mp4", info = mapOf("RESOLUTION" to "1920x1080", "CODECS" to "avc1.640028", "BANDWIDTH" to "2000000"))
        )
        val ytParsed = videoFormats(ytTracks, emptyMap(), seconds = 100)
        check(ytParsed.last().estimate > 0L) { "YouTube audio estimate must be non-zero" }
        check(ytParsed.first().estimate > 2000000L * 100 / 8) { "YouTube video estimate must include audio" }
        // Even when #EXT-X-MEDIA omits BANDWIDTH, adaptiveFormats fallback bytes must populate Audio only.
        val ytNoBwTracks = listOf(
            Track("Audio", "https://rr.googlevideo.com/videoplayback?itag=234", "a1", "m4a", info = mapOf("TYPE" to "AUDIO", "DEFAULT" to "YES")),
            Track("1080p", "https://rr.googlevideo.com/videoplayback?itag=270", "v1", "mp4", info = mapOf("RESOLUTION" to "1920x1080", "CODECS" to "avc1.640028", "BANDWIDTH" to "2000000"))
        )
        val ytFallback = videoFormats(ytNoBwTracks, emptyMap(), seconds = 100, audioFallbackBytes = 1_600_000L)
        check(ytFallback.last().estimate == 1_600_000L) { "YouTube audio fallback estimate mismatch: ${ytFallback.last().estimate}" }
        check(ytFallback.first().estimate == 2000000L * 100 / 8 + 1_600_000L) { "YouTube video fallback must include audio" }

        // Desktop parity: 3:2 4K YouTube video where HLS itag (625) differs from adaptiveFormats itag (313)
        // and HLS BANDWIDTH is peak bitrate (280 MB), while adaptiveFormats contentLength gives exact 241.94 MB.
        val yt4kStreams = org.json.JSONObject("""
            {"adaptiveFormats":[
                {"itag":313,"mimeType":"video/webm; codecs=\"vp09.00.50.08\"","width":3000,"height":2000,"fps":25,"qualityLabel":"2160p","contentLength":"250924886"},
                {"itag":271,"mimeType":"video/webm; codecs=\"vp09.00.50.08\"","width":2160,"height":1440,"fps":25,"qualityLabel":"1440p","contentLength":"94151966"},
                {"itag":140,"mimeType":"audio/mp4; codecs=\"mp4a.40.2\"","averageBitrate":130000,"contentLength":"2768240"}
            ]}
        """.trimIndent())
        val yt4kHints = extractAdaptiveHints(yt4kStreams, 171L)
        val yt4kTracks = listOf(
            Track("Audio", "https://manifest.googlevideo.com/api/manifest/hls_playlist/itag/234/index.m3u8", "a", "m4a",
                info = mapOf("TYPE" to "AUDIO", "DEFAULT" to "YES", "GROUP-ID" to "234")),
            Track("4K", "https://manifest.googlevideo.com/api/manifest/hls_playlist/itag/625/index.m3u8", "v", "mp4",
                info = mapOf("RESOLUTION" to "3000x2000", "CODECS" to "vp09.00.50.08", "BANDWIDTH" to "13500000", "FRAME-RATE" to "25.000"))
        )
        val yt4kParsed = videoFormats(yt4kTracks, yt4kHints.labelsByDims, 171L, yt4kHints.audioHighBytes, yt4kHints)
        check(yt4kParsed.first().label == "2160p · VP9") { "Expected 2160p · VP9, got ${yt4kParsed.first().label}" }
        check(yt4kParsed.first().estimate == 250_924_886L + 2_768_240L) { "Expected exact adaptive size, got ${yt4kParsed.first().estimate}" }
        check(size(yt4kParsed.first().estimate, precise = true) == "241.94 MB") { "Expected 241.94 MB, got ${size(yt4kParsed.first().estimate, precise = true)}" }
        check(yt4kParsed.last().estimate == 2_768_240L) { "Expected exact AAC size, got ${yt4kParsed.last().estimate}" }
        check(size(yt4kParsed.last().estimate, precise = true) == "2.64 MB")
        check(yt4kParsed.first().subtitle() == "3000×2000 · 25fps · MP4 + AAC") { "Subtitle mismatch: ${yt4kParsed.first().subtitle()}" }
        check(youtubeClen("https://rr1---sn.googlevideo.com/videoplayback/sgovp/clen%3D250924886%3Bdur%3D171/seg1") == 250_924_886L)
        check(youtubeClen("https://rr1---sn.googlevideo.com/videoplayback/sgoap/clen%3d2768240%3Bdur%3D171/seg1") == 2_768_240L)
        check(youtubeClen("https://rr1---sn.googlevideo.com/videoplayback?clen=123456&itag=140") == 123_456L)
        check(youtubeClen("https://example.com/video?clen=123456") == null)

        // Desktop parity: yt-dlp parseVideoJson borrows 3:2 4K tier across sibling formats and populates split probe URLs.
        val splitSample = org.json.JSONObject("""
            {"id":"s4k","title":"3:2 4K","is_live":false,"formats":[
                {"format_id":"313","vcodec":"vp09.00.50.08","acodec":"none","width":3000,"height":2000,"fps":25,"format_note":"2160p","ext":"webm","url":"https://cdn.example.com/v313.webm"},
                {"format_id":"625","vcodec":"avc1.640033","acodec":"none","width":3000,"height":2000,"fps":25,"ext":"mp4","url":"https://cdn.example.com/v625.mp4"},
                {"format_id":"140","vcodec":"none","acodec":"mp4a.40.2","ext":"m4a","tbr":128,"url":"https://cdn.example.com/a140.m4a"}
            ]}
        """.trimIndent())
        val splitVideo = VideoEngine.parseVideoJson("https://example.com/watch", splitSample)
        val splitH264 = splitVideo.formats.first { it.key == "ytdlp:s:625+140" }
        check(splitH264.label == "2160p · H.264") { "Sibling tier borrowing failed: ${splitH264.label}" }
        check(splitH264.probeUrl == "https://cdn.example.com/v625.mp4" && splitH264.probeAudioUrl == "https://cdn.example.com/a140.m4a")

        // Structured --progress-template parsing (desktop SDM parity).
        val p1 = VideoEngine.parseProgressLine("SDM_PROG:616:1024:4096:0:3:10")
        check(p1 != null && p1.done == 1024L && p1.total == 4096L && !p1.approx && p1.fragIdx == 3 && p1.fragCount == 10)
        val p2 = VideoEngine.parseProgressLine("SDM_PROG:616:1024:0:8192.75:0:0")
        check(p2 != null && p2.done == 1024L && p2.total == 8192L && p2.approx)
        check(VideoEngine.parseProgressLine("unrelated output") == null)

        // Local HLS probe checks (redirect + #EXT-X-BYTERANGE exact sum).
        val hlsExact = VideoEngine.probeHlsSize(base + "redirect.m3u8", emptyMap(), HttpJob())
        check(hlsExact != null && hlsExact.first == 40_000L && hlsExact.second) { "HLS redirect/byterange probe failed: $hlsExact" }
        val hlsSample = VideoEngine.probeHlsSize(base + "sample.m3u8", emptyMap(), HttpJob())
        check(hlsSample != null && hlsSample.first == 2_097_152L && hlsSample.second) { "HLS byterange probe failed: $hlsSample" }

        // Live ETA & amount formatting with estimatedTotal on YouTube/HLS streams.
        val estTransfer = create("yt-est", "yt:625").apply {
            state = State.RUNNING
            total = -1L
            estimatedTotal = 253_693_126L
            exactEstimate = true
            bytes.set(50L * 1024 * 1024)
            speed = 10L * 1024 * 1024
        }
        check(estTransfer.amount() == "50 / 242 MB") { "Estimated amount mismatch: ${estTransfer.amount()}" }
        check(estTransfer.eta() != null && estTransfer.eta()!! in 18L..22L) { "Estimated ETA mismatch: ${estTransfer.eta()}" }
        // Linear byte-based fraction with estimatedTotal (no ~50% jump from tiny audio track segments).
        val estFrac = estTransfer.fraction()
        check(estFrac in 0.20..0.22) { "Expected linear ~20.7% fraction, got $estFrac" }
        check(!isVideoPage("https://www.instagram.com/media/clip.mp4"))

        check(VideoEngine.shouldRetryWithUpdate("ERROR: [Instagram] x: login required, rate-limit reached"))
        check(!VideoEngine.shouldRetryWithUpdate("ERROR: DRM-protected stream"))
        check(VideoEngine.cachedVersion(targetContext).isNotBlank())
        // AdBlock unit checks: block ads/popups/betting, never block media streams or video CDNs.
        for (bad in listOf(
            "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js",
            "https://static.doubleclick.net/instream/ad_status.js",
            "https://cdn.popads.net/pop.js",
            "https://1xbet-np.xyz/banner.js",
            "https://a.magsrv.com/ad-provider.js",
            "https://hdplay4u.net/popunder.js",
            "https://d7oc8z3lu6svo.cloudfront.net/?lzcod=1740695",
            "https://cdn.other.com/casino/gates-of-olympus.js"
        )) check(AdBlock.shouldBlockUrl(Uri.parse(bad), "hdplay4u.net")) { "AdBlock missed: $bad" }
        for (good in listOf(
            "https://rr1---sn-abc.googlevideo.com/videoplayback?expire=1",
            "https://scontent.cdninstagram.com/v/t50/clip.mp4",
            "https://video.fbcdn.net/hvideo/abc.mp4",
            "https://vod.dmcdn.net/sec/master.m3u8",
            "https://hdplay4u.net/stream/movie/seg1.ts",
            "https://cdn.other.com/watch/video.m3u8"
        )) check(!AdBlock.shouldBlockUrl(Uri.parse(good), "hdplay4u.net")) { "AdBlock false positive: $good" }
        check(AdBlock.isAdNavigation(Uri.parse("https://1xbet.com/en/line")))
        check(!AdBlock.isAdNavigation(Uri.parse("https://hdplay4u.net/watch/tt27988879")))
        check(VideoEngine.fallbackSelector("yt:audio", "Track.m4a") == "audio")
        check(VideoEngine.fallbackSelector("yt:299", "Clip - 1080p.mp4") == "h:1080")
        check(VideoEngine.fallbackSelector("yt:625", "SIENNA SPIRO - The End Of The World.mp4") == "h:2160")
        check("Browser" in VideoEngine.friendlyError("ERROR: [Instagram] DhS5: login required. Use --cookies-from-browser"))
        check("github.com" !in VideoEngine.friendlyError("ERROR: [x] 1: failed. See https://github.com/yt-dlp/yt-dlp/wiki/FAQ"))
        val t = create("ytdlp-dir", "ytdlp:best")
        check(t.usesVideoDir())
        val dir = File(targetContext.cacheDir, "cleanup-ytdlp")
        try {
            val keep = File(dir, "video-${t.id}").apply { mkdirs() }
            pruneCache(dir, listOf(t))
            check(keep.exists())
        } finally { dir.deleteRecursively() }
        results.appendLine("OK yt-dlp URL matching, format parsing, fallback selector, cache retention")
    }

    private fun restart() {
        val t = create("restart")
        t.validator = "old"
        t.recovery = "500-1000"
        t.bytes.set(500)
        t.total = 1000
        t.error = "old error"
        history.save(t)
        val loaded = CountDownLatch(1)
        val flushed = CountDownLatch(1)
        runOnMainSync {
            Downloads.changed = { if (Downloads.ready) loaded.countDown() }
            Downloads.init(targetContext)
        }
        check(loaded.await(5, TimeUnit.SECONDS))
        runOnMainSync {
            val saved = Downloads.items.first { it.id == t.id }
            Downloads.changed = { if (saved.saved) flushed.countDown() }
            Downloads.restart(saved)
            // Keep the job out of the service to check SQLite before any network work.
            Downloads.toggle(saved)
        }
        check(flushed.await(5, TimeUnit.SECONDS))
        runOnMainSync { Downloads.changed = null }
        val stored = history.load().first { it.id == t.id }
        check(stored.recovery.isEmpty() && stored.validator.isEmpty() && stored.total == -1L &&
            stored.bytes.get() == 0L && stored.error.isEmpty())
        results.appendLine("OK restart persisted before worker launch")
    }

    // Simulate losing the default network without disconnecting wireless ADB.
    // The real JobScheduler must supply a Wi-Fi network for the second half.
    private fun wifiQueue() {
        val monitor = object : WifiQueue(targetContext) {
            var offline = false
            override fun current(network: android.net.Network?): android.net.Network? =
                if (offline && network == null) null else super.current(network)
        }
        check(monitor.current() != null) { "Run -e wifi yes on a Wi-Fi connection" }
        val scheduler = targetContext.getSystemService(android.app.job.JobScheduler::class.java)
        fun pending() = scheduler.getPendingJob(WIFI_JOB)
        fun fixture(id: Long, path: String) = Transfer(id, base + path, "SDM-check-wifi-$path", "", 1,
            wifiOnly = true).also {
            it.saved = true
            it.resumeOnWifi = true
            created.add(it)
            history.save(it)
        }
        val manual = fixture(-801, "single")
        val active = fixture(-802, "slow")
        // Model a worker between checkpoints. Withhold its final save to simulate
        // process death after the pause reaches the disk executor.
        val interrupted = fixture(-803, "ranges").apply {
            state = State.RUNNING
            total = 1024
            recovery = "128-1024"
            history.save(this, 128)
            bytes.set(512)
            recovery = "512-1024"
        }
        val paused = CountDownLatch(1)
        val parked = CountDownLatch(1)
        val done = CountDownLatch(1)
        var eligible = false
        var resumed = false
        slow = true
        try {
            runOnMainSync {
                Downloads.wifi = monitor
                monitor.offline = true
                Downloads.changed = { if (manual.saved && manual.state == State.PAUSED) paused.countDown() }
                Downloads.items.add(manual)
                Downloads.pump()
                val info = pending()
                eligible = android.os.Build.VERSION.SDK_INT >= 28 && manual.state == State.WAITING && Downloads.service == null &&
                    info?.isPersisted == true && info.requiredNetwork?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
                Downloads.items.add(interrupted)
                Downloads.toggle(interrupted)
                // The waiting item's save is a barrier on the same disk executor.
                Downloads.toggle(manual)
            }
            check(eligible && paused.await(5, TimeUnit.SECONDS) && pending() == null)
            check(history.load().first { it.id == manual.id }.state == State.PAUSED)
            results.appendLine("OK Wi-Fi wait without service, manual pause cancels persisted job")
            val checkpoint = history.load().first { it.id == interrupted.id }
            check(checkpoint.state == State.PAUSED) { "Active pause restored as ${checkpoint.state}" }
            check(checkpoint.bytes.get() == 128L && checkpoint.recovery == "128-1024")
            results.appendLine("OK active Wi-Fi pause persists before worker exit and preserves committed ranges")
            runOnMainSync {
                monitor.offline = false
                Downloads.items.add(active)
                Downloads.changed = {
                    if (active.state == State.WAITING && Downloads.service == null && pending() != null) {
                        parked.countDown()
                    }
                    if (parked.count == 0L && active.state == State.RUNNING && Downloads.service == null) resumed = true
                    if (active.complete || active.state == State.FAILED) done.countDown()
                }
                Downloads.pump()
            }
            val start = SystemClock.elapsedRealtime()
            while (active.bytes.get() < 131072 && SystemClock.elapsedRealtime() - start < 8000) Thread.sleep(10)
            check(active.bytes.get() in 131072L until bytes.size.toLong()) { "No active Wi-Fi transfer: ${active.error}" }
            requests.clear()
            runOnMainSync {
                monitor.offline = true
                Downloads.pump()
            }
            check(parked.await(5, TimeUnit.SECONDS)) { "Wi-Fi loss did not release service" }
            slow = false
            check(done.await(45, TimeUnit.SECONDS) && resumed) { "No background Wi-Fi restart: ${active.state} ${active.error}" }
            verify(active, bytes)
            check(requests.any { it.startsWith("bytes=") && !it.startsWith("bytes=0-") })
            check(manual.state == State.PAUSED && manual.bytes.get() == 0L)
            check(history.load().first { it.id == active.id }.state == State.COMPLETE)
            results.appendLine("OK Wi-Fi loss releases foreground service, JobScheduler resumes exact ranges and leaves manual pause intact")
        } finally {
            slow = false
            runOnMainSync {
                Downloads.changed = null
                Downloads.items.remove(interrupted)
                Downloads.items.remove(manual)
                Downloads.items.remove(active)
                monitor.watch(false)
                monitor.schedule(false)
                Downloads.wifi = null
            }
        }
    }

    private fun redirectHeaders() {
        val cookies = android.webkit.CookieManager.getInstance()
        cookies.setCookie(base, "sdmcheck=1; Path=/")
        try {
            val job = HttpJob(base + "private")
            val response = job.get(base + "origin")
            try { check(response.responseCode == 200) }
            finally { job.close(response) }
        } finally { cookies.setCookie(base, "sdmcheck=; Max-Age=0; Path=/") }
        results.appendLine("OK cross-origin redirect headers")
    }

    private fun serve(socket: Socket) {
        val input = socket.getInputStream().bufferedReader()
        val path = input.readLine().split(" ")[1].removePrefix("/")
        var cookie = ""
        var referrer = ""
        var range = ""
        while (true) {
            val line = input.readLine() ?: return
            if (line.isEmpty()) break
            if (line.startsWith("Cookie:", true)) cookie = line.substringAfter(':').trim()
            if (line.startsWith("Referer:", true)) referrer = line.substringAfter(':').trim()
            if (line.startsWith("Range:", true)) range = line.substringAfter(':').trim()
        }
        requests.add(range)
        val output = socket.getOutputStream()
        fun response(status: String, extra: String, size: Int) {
            output.write("HTTP/1.1 $status\r\n${extra}Content-Length: $size\r\nConnection: close\r\n\r\n".toByteArray())
        }
        when (path) {
            "origin" -> if ("sdmcheck=1" in cookie && referrer == base + "private")
                response("302 Found", "Location: http://localhost:${server.localPort}/foreign\r\n", 0)
                else response("403 Forbidden", "", 0)
            "foreign" -> if (cookie.isEmpty() && referrer.isEmpty()) response("200 OK", "", 0)
                else response("403 Forbidden", "", 0)
            "short" -> output.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n10\r\nabc".toByteArray())
            "redirect" -> response("302 Found", "Location: /single\r\n", 0)
            "busy" -> response("503 Busy", "Retry-After: 2\r\n", 0)
            "expired" -> response("403 Forbidden", "", 0)
            "416-no-range" -> response("416 Invalid", "", 0)
            "unknown-size" -> response("206 Partial", "Content-Range: bytes 0-2/*\r\n", 3)
            "redirect.m3u8" -> response("302 Found", "Location: /nested/list.m3u8\r\n", 0)
            "empty-mixed" -> response("416 Invalid", "Content-Range:  ByTeS */0  \r\n", 0)
            "empty" -> response("416 Invalid", "Content-Range: bytes */0\r\n", 0)
            "416" -> response("416 Invalid", "Content-Range: bytes */12\r\n", 0)
            "redirect-part" -> response("404 Not Found", "", 0)
            "single", "truncated" -> {
                response("200 OK", "", 20000)
                output.write(bytes, 0, if (path == "truncated") 11 else 20000)
            }
            "sample.m3u8", "short.m3u8", "nested/list.m3u8", "timeline.mpd", "list.m3u8", "dash.mpd", "live.m3u8", "crypt.m3u8" -> {
                val data = when (path) {
                    "timeline.mpd" -> """<MPD><Period duration="PT10S"><AdaptationSet><Representation id="v">
                        <SegmentTemplate presentationTimeOffset="10" media="${'$'}Time${'$'}"><SegmentTimeline>
                        <S t="10" d="2" r="-1"/><S t="14" d="3" r="-1"/>
                        </SegmentTimeline></SegmentTemplate></Representation></AdaptationSet></Period></MPD>"""
                    "sample.m3u8" -> "#EXTM3U\n#EXT-X-BYTERANGE:2097152@0\nslow\n#EXT-X-ENDLIST\n"
                    "short.m3u8" -> "#EXTM3U\nshort\n#EXT-X-ENDLIST\n"
                    "nested/list.m3u8" -> "#EXTM3U\n#EXT-X-BYTERANGE:40000@0\nredirect-part\n#EXT-X-ENDLIST\n"
                    "dash.mpd" -> """<MPD><Period><AdaptationSet><Representation id="v"><SegmentList>
                        <SegmentURL media="part" mediaRange="0-19999"/>
                        <SegmentURL media="part" mediaRange="20000-39999"/>
                        </SegmentList></Representation></AdaptationSet></Period></MPD>"""
                    else -> "#EXTM3U\n" + (if (path.startsWith("crypt")) "#EXT-X-KEY:METHOD=AES-128\n" else "") +
                        "#EXT-X-BYTERANGE:20000@0\npart\n#EXT-X-BYTERANGE:20000\npart\n" +
                        if (path.startsWith("live")) "" else "#EXT-X-ENDLIST\n"
                }.toByteArray()
                response("200 OK", "", data.size)
                output.write(data)
            }
            else -> {
                val start = range.substringAfter('=').substringBefore('-').toInt()
                var end = range.substringAfter('-').toIntOrNull()?.plus(1) ?: bytes.size
                if (path == "capped") end = minOf(end, start + 200000)
                val claimed = if (path == "bad") start + 1 else start
                val tag = if (path == "no-tag") "" else "ETag: \"fixed\"\r\n"
                response("206 Partial", "${tag}Content-Range: bytes $claimed-${end - 1}/${bytes.size}\r\n", end - start)
                for (pos in start until end step 16384) {
                    output.write(bytes, pos, minOf(16384, end - pos))
                    if (path == "slow" && slow) Thread.sleep(35)
                }
            }
        }
    }
}
