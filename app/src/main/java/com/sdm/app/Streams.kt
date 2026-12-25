package com.sdm.app

import android.content.Context
import android.os.SystemClock
import android.system.Os
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.*
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val MAX_PARTS = 50000
private const val MAX_PLAYLIST = 4 * 1024 * 1024
internal data class HlsKey(val uri: String, val iv: ByteArray?)
internal data class Part(val link: String, val range: String? = null, val key: HlsKey? = null, val seq: Long = 0L)
internal data class Track(val title: String, val url: String, val key: String, val ext: String,
                         val parts: List<Part> = emptyList(), val info: Map<String, String> = emptyMap())
private val inspector = Executors.newCachedThreadPool()

internal fun HttpJob.inspect(url: String): List<Track> = retry {
    status("Fetching stream manifest…")
    val c = get(url, playlist = true)
    try {
        if (c.responseCode != 200) throw InvalidResponse("Incomplete manifest")
        val input = c.inputStream
        val text = ByteArrayOutputStream()
        val buf = ByteArray(16384)
        while (true) {
            check()
            val n = input.read(buf)
            if (n == -1) break
            if (text.size() + n > MAX_PLAYLIST) throw InvalidResponse("Manifest too large")
            text.write(buf, 0, n)
        }
        consumed(c)
        status("Reading stream tracks…")
        val body = text.toString("UTF-8").trimStart('\uFEFF', ' ', '\n', '\r', '\t')
        when {
            body.startsWith("#EXTM3U") -> hls(c.url, body)
            body.startsWith("<") -> dash(c.url, body)
            else -> throw InvalidResponse("Unrecognized stream manifest")
        }
    } finally { close(c) }
}

private val attributes = Regex("""([\w-]+)=("[^"]*"|[^,]+)""")
internal fun attrs(line: String) = attributes.findAll(line.substringAfter(':')).associate {
    it.groupValues[1] to it.groupValues[2].trim('"')
}

private fun parseHexIv(raw: String): ByteArray {
    val hex = raw.trim().removePrefix("0x").removePrefix("0X")
    if (hex.isEmpty() || hex.length > 32) throw InvalidResponse("Invalid HLS encryption IV")
    val padded = hex.padStart(32, '0')
    val out = ByteArray(16)
    for (i in 0 until 16) {
        out[i] = padded.substring(i * 2, i * 2 + 2).toIntOrNull(16)?.toByte()
            ?: throw InvalidResponse("Invalid HLS encryption IV")
    }
    return out
}

private fun seqToIv(seq: Long): ByteArray {
    val out = ByteArray(16)
    var v = seq
    for (i in 15 downTo 8) {
        out[i] = (v and 0xffL).toByte()
        v = v ushr 8
    }
    return out
}

private fun hls(base: URL, body: String): List<Track> {
    val tracks = ArrayList<Track>()
    val parts = ArrayList<Part>()
    var pending: String? = null
    var videoInfo = emptyMap<String, String>()
    var byteRange: String? = null
    var offset = 0L
    var ended = false
    var ext = "ts"
    var mediaSeq = 0L
    var segIndex = 0L
    var currentKey: HlsKey? = null
    fun part(link: String, range: String?, keyed: Boolean = true) {
        val resolved = httpUrl(URL(base, link).toString()).toString()
        val span = range?.let {
            val length = it.substringBefore('@').toLong()
            val start = if ('@' in it) it.substringAfter('@').toLong() else {
                require(parts.lastOrNull()?.link == resolved) { "Missing byte range offset" }
                offset
            }
            require(length > 0 && start in 0..Long.MAX_VALUE - length)
            offset = start + length
            "$start-${offset - 1}"
        }
        require(parts.size < MAX_PARTS) { "Playlist is too long" }
        val seq = mediaSeq + segIndex
        if (keyed) segIndex++
        parts.add(Part(resolved, span, if (keyed) currentKey else null, seq))
    }
    for (raw in body.lineSequence()) {
        val line = raw.trim()
        when {
            line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                mediaSeq = line.substringAfter(':').trim().toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            }
            line.startsWith("#EXT-X-STREAM-INF:") -> {
                val m = attrs(line)
                videoInfo = m
                val quality = m["RESOLUTION"]?.substringAfter('x')?.plus("p") ?: "Video"
                val speed = m["BANDWIDTH"]?.toLongOrNull()?.let { " · ${it / 1000} kb/s" }.orEmpty()
                pending = quality + speed + if (m["AUDIO"] != null) " · separate audio" else ""
            }
            line.startsWith("#EXT-X-MEDIA:") -> {
                val m = attrs(line)
                val path = m["URI"] ?: continue
                val kind = m["TYPE"] ?: continue
                if (kind == "AUDIO" || kind == "SUBTITLES") {
                    tracks.add(Track("$kind · ${m["NAME"] ?: m["LANGUAGE"].orEmpty()}",
                        URL(base, path).toString(), "hls", if (kind == "AUDIO") "m4a" else "vtt", info = m))
                }
            }
            line.startsWith("#EXT-X-KEY:") -> {
                val m = attrs(line)
                val method = m["METHOD"]?.uppercase().orEmpty()
                when (method) {
                    "NONE" -> currentKey = null
                    "AES-128" -> {
                        val kf = m["KEYFORMAT"]
                        if (kf != null && !kf.equals("identity", ignoreCase = true)) {
                            throw InvalidResponse("DRM-protected streams are unsupported")
                        }
                        val keyUri = m["URI"] ?: throw InvalidResponse("Missing HLS encryption key")
                        val resolvedKey = httpUrl(URL(base, keyUri).toString()).toString()
                        val iv = m["IV"]?.let(::parseHexIv)
                        currentKey = HlsKey(resolvedKey, iv)
                    }
                    else -> throw InvalidResponse("Encrypted streams ($method) are unsupported")
                }
            }
            line.startsWith("#EXT-X-MAP:") -> {
                val m = attrs(line)
                ext = "mp4"
                part(m.getValue("URI"), m["BYTERANGE"], keyed = currentKey != null)
            }
            line.startsWith("#EXT-X-BYTERANGE:") -> byteRange = line.substringAfter(':')
            line == "#EXT-X-ENDLIST" -> ended = true
            line.isEmpty() || line.startsWith('#') -> Unit
            pending != null -> {
                tracks.add(Track(pending, URL(base, line).toString(), "hls", "ts", info = videoInfo))
                pending = null
            }
            else -> {
                part(line, byteRange, keyed = true)
                if (parts.size == 1) {
                    val suffix = URL(base, line).path.substringAfterLast('.').lowercase()
                    if (suffix in setOf("aac","vtt","mp3","mp4","m4a")) ext = suffix
                }
                byteRange = null
            }
        }
    }
    if (tracks.isNotEmpty()) return tracks
    if (!ended || parts.isEmpty()) throw InvalidResponse("Only completed, on-demand playlists are supported")
    return listOf(Track("HLS · ${parts.size} segments", base.toString(), "hls", ext, parts))
}

// A compact model of the DASH elements needed for on-demand representations.
private class Node(val tag: String, val attrs: Map<String, String>) {
    val children = ArrayList<Node>()
    var text = ""
    fun first(name: String) = children.firstOrNull { it.tag == name }
    fun all(name: String) = children.filter { it.tag == name }
    operator fun get(key: String) = attrs[key].orEmpty()
    fun resolve(base: URL) = first("BaseURL")?.let { URL(base, it.text.trim()) } ?: base
}

private val templateVar = Regex("""[$](RepresentationID|Bandwidth|Number|Time)(?:%0(\d+)d)?[$]""")
private val durationPattern = Regex("""PT(?:(\d+)H)?(?:(\d+)M)?(?:([\d.]+)S)?""")
private fun seconds(value: String): Double {
    val d = durationPattern.matchEntire(value) ?: throw InvalidResponse("Missing DASH duration")
    return (d.groupValues[1].toDoubleOrNull() ?: 0.0) * 3600 +
        (d.groupValues[2].toDoubleOrNull() ?: 0.0) * 60 + (d.groupValues[3].toDoubleOrNull() ?: 0.0)
}

private fun dash(base: URL, body: String): List<Track> {
    if (body.contains("<!DOCTYPE", true)) throw InvalidResponse("Invalid manifest")
    val xml = Xml.newPullParser()
    xml.setInput(body.reader())
    val stack = arrayListOf(Node("", emptyMap()))
    var nodes = 0
    while (xml.next() != XmlPullParser.END_DOCUMENT) {
        when (xml.eventType) {
            XmlPullParser.START_TAG -> {
                require(++nodes <= 80000 && stack.size < 24) { "Manifest too complex" }
                if (xml.name == "ContentProtection") throw InvalidResponse("Protected streams are unsupported")
                val node = Node(xml.name, (0 until xml.attributeCount).associate { xml.getAttributeName(it) to xml.getAttributeValue(it) })
                stack.last().children.add(node)
                stack.add(node)
            }
            XmlPullParser.TEXT -> if (stack.last().tag == "BaseURL") stack.last().text = xml.text
            XmlPullParser.END_TAG -> stack.removeAt(stack.lastIndex)
        }
    }
    val mpd = stack.first().first("MPD") ?: throw InvalidResponse("Expected a DASH manifest")
    if (mpd["type"] == "dynamic") throw InvalidResponse("Live streams are unsupported")
    val period = mpd.all("Period").singleOrNull() ?: throw InvalidResponse("Expected one DASH period")
    val root = period.resolve(mpd.resolve(base))
    val tracks = ArrayList<Track>()
    var total = 0
    for (group in period.all("AdaptationSet")) for (rep in group.all("Representation")) {
        val url = rep.resolve(group.resolve(root))
        val kind = rep["mimeType"].ifEmpty { group["mimeType"] }.ifEmpty { group["contentType"] }
        val title = rep["height"].ifEmpty { group["height"] }.let { if (it.isBlank()) kind else "${it}p · $kind" } +
            " · ${(rep["bandwidth"].toLongOrNull() ?: 0) / 1000} kb/s " + group["lang"]
        val ext = when {
            "webm" in kind -> "webm"
            "audio" in kind -> "m4a"
            "vtt" in kind -> "vtt"
            else -> "mp4"
        }
        val parts = ArrayList<Part>()
        fun add(path: String, range: String? = null) {
            require(++total <= 100000 && parts.size < MAX_PARTS) { "Too many DASH segments" }
            parts.add(Part(URL(url, path).toString(), range?.ifEmpty { null }))
        }
        val list = rep.first("SegmentList") ?: group.first("SegmentList")
        val template = rep.first("SegmentTemplate") ?: group.first("SegmentTemplate")
        when {
            list != null -> {
                list.first("Initialization")?.let { add(it["sourceURL"], it["range"]) }
                for (s in list.all("SegmentURL")) add(s["media"], s["mediaRange"])
            }
            template != null -> {
                var number = template["startNumber"].toLongOrNull() ?: 1L
                val offset = template["presentationTimeOffset"].ifEmpty { "0" }.toLong()
                val scale = template["timescale"].ifEmpty { "1" }.toLong()
                require(offset >= 0 && scale > 0)
                var time = offset
                fun periodEnd(): Long {
                    val duration = if (period["duration"].isNotEmpty()) seconds(period["duration"])
                        else seconds(mpd["mediaPresentationDuration"]) - seconds(period["start"].ifEmpty { "PT0S" })
                    require(duration > 0)
                    return Math.addExact(offset, kotlin.math.ceil(duration * scale).toLong())
                }
                fun expand(value: String) = templateVar.replace(value) { match ->
                    val v = when (match.groupValues[1]) {
                        "Time" -> time.toString()
                        "Number" -> number.toString()
                        "Bandwidth" -> rep["bandwidth"]
                        else -> rep["id"]
                    }
                    v.padStart((match.groupValues[2].toIntOrNull() ?: 0).coerceIn(0, 20), '0')
                }
                if (template["initialization"].isNotEmpty()) add(expand(template["initialization"]))
                require(template["media"].isNotEmpty())
                val timeline = template.first("SegmentTimeline")
                fun append(count: Long, length: Long) {
                    require(count in 1..MAX_PARTS.toLong() && length > 0) { "Unsupported DASH segment count" }
                    repeat(count.toInt()) {
                        add(expand(template["media"]))
                        number = Math.addExact(number, 1L)
                        time = Math.addExact(time, length)
                    }
                }
                fun until(end: Long, length: Long) {
                    require(length > 0 && end > time) { "Invalid DASH timeline" }
                    append(1 + (end - time - 1) / length, length)
                }
                if (timeline != null) {
                    val entries = timeline.all("S")
                    time = 0L // Explicit timeline ticks are already in the media timescale.
                    for ((i, s) in entries.withIndex()) {
                        if (s["t"].isNotEmpty()) time = s["t"].toLong()
                        require(time >= 0)
                        val length = s["d"].toLong()
                        val repeat = s["r"].ifEmpty { "0" }.toLong()
                        if (repeat == -1L) {
                            val end = if (i == entries.lastIndex) periodEnd()
                                else entries[i + 1]["t"].toLongOrNull() ?: throw InvalidResponse("Missing DASH repeat boundary")
                            until(end, length)
                        } else append(1 + repeat, length)
                    }
                } else until(periodEnd(), template["duration"].toLong())
            }
            url != base -> add("")
            else -> continue
        }
        if (parts.isNotEmpty()) tracks.add(Track(title, base.toString(), "dash:${tracks.size}:${rep["id"]}", ext, parts))
    }
    if (tracks.isEmpty()) throw InvalidResponse("No supported DASH tracks")
    return tracks
}

fun Ui.inspectStream(url: String, name: String, referrer: String, add: (String, String, String) -> Unit) {
    val job = HttpJob(referrer)
    val (wait, stateText) = progressModal("Reading stream", "Connecting to server…") { job.cancel() }
    job.onStatus = { text ->
        runOnUiThread { if (!job.stopped && !isDestroyed && !isFinishing) stateText.text = text }
    }
    inspector.execute {
        val result = runCatching { job.inspect(url) }
        runOnUiThread {
            if (job.stopped || isDestroyed || isFinishing) return@runOnUiThread
            wait.dismiss()
            result.onFailure { toast(it.message ?: "Could not inspect stream") }.onSuccess { tracks ->
                fun fileFor(index: Int, track: Track): String {
                    val stem = name.ifEmpty { urlName(url) }.substringBeforeLast('.')
                    return safeName(
                        if (name.contains('.') && tracks.size == 1) name
                        else stem + (if (tracks.size > 1) "-${index + 1}" else "") + "." + track.ext
                    )
                }
                // Single-track streams start immediately — no redundant "HLS · N segments" popup.
                if (tracks.size == 1) {
                    val track = tracks.first()
                    add(track.url, fileFor(0, track), track.key)
                    return@onSuccess
                }
                val initial = BooleanArray(tracks.size)
                initial[tracks.indexOfFirst { it.ext != "m4a" && it.ext != "vtt" }.coerceAtLeast(0)] = true
                multiChoiceSheet(
                    title = "Select tracks",
                    labels = tracks.map { it.title },
                    initialSelected = initial,
                    confirmText = "Download"
                ) { selected ->
                    for ((index, track) in tracks.withIndex()) if (selected[index]) {
                        add(track.url, fileFor(index, track), track.key)
                    }
                }
            }
        }
    }
}

private fun HttpJob.fetchKey(uri: String, cache: ConcurrentHashMap<String, ByteArray>): ByteArray {
    cache[uri]?.let { return it }
    val bytes = retry {
        val c = get(uri, playlist = true)
        try {
            if (c.responseCode != 200) throw InvalidResponse("Could not fetch stream key (HTTP ${c.responseCode})")
            val out = ByteArrayOutputStream()
            val buf = ByteArray(64)
            c.inputStream.use { input ->
                while (true) {
                    check()
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > 64) throw InvalidResponse("Invalid HLS key response")
                    out.write(buf, 0, n)
                }
            }
            consumed(c)
            val key = out.toByteArray()
            if (key.size != 16) throw InvalidResponse("Invalid HLS AES-128 key length (${key.size})")
            key
        } finally { close(c) }
    }
    cache[uri] = bytes
    return bytes
}

private data class FetchOutcome(val written: Long, val credit: Long)

private fun HttpJob.fetch(
    part: Part,
    file: File,
    t: Transfer,
    keyCache: ConcurrentHashMap<String, ByteArray>,
    forceFreshConn: Boolean = false
): FetchOutcome {
    val cipher = part.key?.let { k ->
        val rawKey = fetchKey(k.uri, keyCache)
        val iv = k.iv ?: seqToIv(part.seq)
        Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(rawKey, "AES"), IvParameterSpec(iv))
        }
    }
    val extra = if (forceFreshConn) mapOf("Connection" to "close") else emptyMap()
    return retry {
        val c = get(part.link, part.range, extraHeaders = extra)
        var written = 0L
        try {
            val length = if (part.range != null) {
                val r = c.range()
                if (c.responseCode != 206 || "${r.start}-${r.end - 1}" != part.range)
                    throw InvalidResponse("Wrong stream byte range")
                r.end - r.start
            } else {
                if (c.responseCode != 200) throw InvalidResponse("Partial stream segment")
                c.contentLengthLong
            }
            val input = c.inputStream
            val buf = ByteArray(32768)
            FileOutputStream(file).use { out ->
                while (true) {
                    check()
                    val n = input.read(buf)
                    if (n < 0) break
                    Bandwidth.acquire(n, this)
                    t.meter?.received?.addAndGet(n.toLong())
                    if (cipher != null) {
                        val plain = cipher.update(buf, 0, n)
                        if (plain != null && plain.isNotEmpty()) out.write(plain)
                    } else {
                        out.write(buf, 0, n)
                    }
                    written += n
                }
                if (cipher != null) {
                    val tail = cipher.doFinal()
                    if (tail != null && tail.isNotEmpty()) out.write(tail)
                }
            }
            consumed(c)
            if (written == 0L || (length >= 0 && length != written)) throw IOException("Incomplete segment")
            FetchOutcome(written, PART)
        } catch (e: Throwable) {
            throw e
        } finally { close(c) }
    }
}

private class SegAttempt(
    val idx: Int,
    val file: File,
    val segJob: HttpJob,
    val startedAt: Long,
    val isHedge: Boolean
)
private data class SegDone(val attempt: SegAttempt, val outcome: FetchOutcome)

// Out-of-order fetch with in-order commit on a dedicated background writer thread.
// Keeping pwrite/fsync/SQLite off the coordinator ensures slow eMMC flushes never
// freeze segment scheduling or drop active connections down to 0/16 or 1/16.
internal fun HttpJob.segments(
    t: Transfer, parts: List<Part>, start: Int, window: Int,
    create: (Int) -> File, save: () -> Unit,
    seededReady: Map<Int, File> = emptyMap(),
    onReady: ((Int, Long) -> Unit)? = null,
    onPauseReady: ((Map<Int, File>) -> Unit)? = null,
    commit: (File) -> Unit
) {
    val progress = checkNotNull(t.parts)
    val keyCache = ConcurrentHashMap<String, ByteArray>()
    val completion = java.util.concurrent.ExecutorCompletionService<SegDone>(workers)
    val inFlight = HashMap<Future<SegDone>, SegAttempt>()
    val attemptsByIdx = HashMap<Int, ArrayList<SegAttempt>>()
    val hedgeCount = HashMap<Int, Int>()
    val lastStartByIdx = HashMap<Int, Long>()
    val ready = HashMap<Int, File>(seededReady)
    val maxAhead = (window * 2).coerceIn(16, 32)
    val maxInFlightWithHedge = (window + 4).coerceAtMost(32)
    val parentRef = this
    var primary: Throwable? = null
    var userPaused = false

    val sentinel = File("")
    val commitQueue = java.util.concurrent.LinkedBlockingQueue<File>(maxAhead + 16)
    val writerError = java.util.concurrent.atomic.AtomicReference<Throwable?>()
    val writerAbort = java.util.concurrent.atomic.AtomicBoolean(false)
    val writerExec = java.util.concurrent.Executors.newSingleThreadExecutor()
    val writerFuture = writerExec.submit {
        try {
            while (true) {
                val head = commitQueue.take()
                if (head === sentinel) break
                try {
                    if (!writerAbort.get()) {
                        commit(head)
                    }
                } finally {
                    head.delete()
                }
            }
        } catch (e: Throwable) {
            writerError.compareAndSet(null, e)
            parentRef.fail(e)
        }
    }

    fun launch(idx: Int, isHedge: Boolean) {
        val baseFile = create(idx)
        val seq = if (isHedge) (hedgeCount[idx] ?: 0) + 1 else 0
        val file = if (isHedge) File(baseFile.parentFile, "${baseFile.name}.h$seq") else baseFile
        if (isHedge) hedgeCount[idx] = seq
        val now = SystemClock.elapsedRealtime()
        lastStartByIdx[idx] = now
        val segJob = HttpJob(referrer = parentRef.referrer, network = parentRef.network)
        val attempt = SegAttempt(idx, file, segJob, now, isHedge)
        attemptsByIdx.getOrPut(idx) { ArrayList() }.add(attempt)
        val part = parts[idx]
        val future = completion.submit(Callable {
            try {
                t.live.incrementAndGet()
                val outcome = parentRef.attached(segJob) {
                    segJob.fetch(part, file, t, keyCache, forceFreshConn = isHedge)
                }
                SegDone(attempt, outcome)
            } finally {
                t.live.decrementAndGet()
            }
        })
        inFlight[future] = attempt
    }

    fun cancelTwins(idx: Int, winner: SegAttempt?) {
        val list = attemptsByIdx.remove(idx) ?: return
        for (a in list) {
            if (a !== winner) a.segJob.cancel(false)
        }
    }

    try {
        var next = start
        var commitIdx = start
        while (commitIdx < parts.size) {
            check()
            writerError.get()?.let { throw it }
            // Count unique active segment indices toward `window` so hedges never starve regular slots.
            while (attemptsByIdx.size < window && inFlight.size < maxInFlightWithHedge &&
                next < parts.size && (next - commitIdx) < maxAhead
            ) {
                val idx = next++
                if (ready.containsKey(idx)) continue
                launch(idx, isHedge = false)
            }

            // Proactive hedging only for genuinely stalled head-of-line or tail segments.
            if (!ready.containsKey(commitIdx) && inFlight.size < maxInFlightWithHedge) {
                val hedges = hedgeCount[commitIdx] ?: 0
                val lastStart = lastStartByIdx[commitIdx] ?: 0L
                val elapsed = SystemClock.elapsedRealtime() - lastStart
                val holThreshold = if (ready.size >= maxAhead / 2) 1000L else 1800L
                val holStall = ready.size >= 4 && hedges < 3 && elapsed >= holThreshold
                val tailStall = next >= parts.size && hedges < 2 && elapsed >= 1500L
                if (holStall || tailStall) {
                    launch(commitIdx, isHedge = true)
                }
            }

            if (inFlight.isEmpty()) break
            // Poll briefly so hedges fire promptly even when only a stalled socket remains.
            val done = completion.poll(250L, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
            val attempt = inFlight.remove(done) ?: continue
            val result = try {
                done.get()
            } catch (e: ExecutionException) {
                attempt.file.delete()
                val cause = e.cause ?: e
                val list = attemptsByIdx[attempt.idx]
                list?.remove(attempt)
                if (attempt.segJob.stopped && !stopped) continue
                if (!list.isNullOrEmpty()) continue // Another hedged attempt for this segment is still running.
                attemptsByIdx.remove(attempt.idx)
                throw cause
            } catch (e: Throwable) {
                attempt.file.delete()
                attemptsByIdx[attempt.idx]?.remove(attempt)
                if (attempt.segJob.stopped && !stopped) continue
                throw e
            }

            val idx = result.attempt.idx
            if (idx < commitIdx || ready.containsKey(idx)) {
                result.attempt.file.delete()
                continue
            }
            cancelTwins(idx, result.attempt)
            lastStartByIdx.remove(idx)
            hedgeCount.remove(idx)
            ready[idx] = result.attempt.file
            progress.bytes.addAndGet(result.outcome.written)
            progress.loaded.addAndGet(PART)
            onReady?.invoke(idx, result.attempt.file.length())
            // Hand contiguous completed files straight to the background writer (non-blocking).
            while (true) {
                val head = ready.remove(commitIdx) ?: break
                check()
                if (!commitQueue.offer(head)) {
                    // Only wait if the writer queue is completely full; fail cleanly on stop/writer error.
                    while (!commitQueue.offer(head, 200L, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                        check()
                        writerError.get()?.let { head.delete(); throw it }
                    }
                }
                commitIdx++
            }
        }
    } catch (e: Throwable) {
        userPaused = parentRef.isUserPause() && writerError.get() == null
        if (!userPaused) {
            writerAbort.set(true)
            primary = fail(e)
        } else {
            primary = e
        }
        throw primary
    } finally {
        val drainingPause = (userPaused || parentRef.isUserPause()) && writerError.get() == null && !writerAbort.get()
        if (!drainingPause && primary != null) writerAbort.set(true)
        for (attempt in inFlight.values) {
            attempt.segJob.cancel(false)
        }
        // Future.cancel alone may report success while a writer still owns the file.
        for (future in inFlight.keys) {
            if (future is Runnable && workers.remove(future)) future.cancel(false)
        }
        for ((future, attempt) in inFlight) {
            runCatching { future.get() }
            attempt.file.delete()
        }
        // Drain every already-downloaded contiguous segment on user pause; discard only on fatal abort.
        if (drainingPause) {
            while (!commitQueue.offer(sentinel, 100L, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                if (writerError.get() != null || writerFuture.isDone) {
                    val dropped = commitQueue.poll()
                    if (dropped != null && dropped !== sentinel) dropped.delete()
                    break
                }
            }
        } else {
            while (!commitQueue.offer(sentinel)) {
                val dropped = commitQueue.poll()
                if (dropped != null && dropped !== sentinel) dropped.delete()
            }
        }
        runCatching { writerFuture.get() }
        writerExec.shutdown()
        while (true) {
            val leftover = commitQueue.poll() ?: break
            if (leftover !== sentinel) leftover.delete()
        }
        val keepReady = drainingPause && writerError.get() == null && onPauseReady != null
        if (keepReady) {
            onPauseReady!!.invoke(ready)
        } else {
            for (file in ready.values) file.delete()
            ready.clear()
            onPauseReady?.invoke(emptyMap())
        }
        writerError.get()?.let {
            if (primary == null) primary = fail(it)
            else if (primary !== it) primary.addSuppressed(it)
        }
        try { save() } catch (e: Throwable) {
            if (primary == null) throw fail(e)
            if (primary !== e) primary.addSuppressed(e)
        }
        if (primary != null) throw primary
    }
}

class StreamDownload(private val context: Context, private val db: History, private val t: Transfer,
                     private val job: HttpJob, private val dest: Destination) {
    fun run() {
        val track = job.inspect(t.url).firstOrNull { it.key == t.stream && it.parts.isNotEmpty() }
            ?: throw InvalidResponse("Stream selection changed. Choose a new track.")
        val parts = track.parts
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        fun stableUriKey(raw: String): String = runCatching {
            val u = android.net.Uri.parse(raw)
            "${u.scheme.orEmpty()}://${u.host.orEmpty()}${u.path.orEmpty()}"
        }.getOrDefault(raw)
        for (part in parts) {
            digest.update(stableUriKey(part.link).toByteArray())
            digest.update(0.toByte())
            part.range?.let { digest.update(it.toByteArray()) }
            digest.update(0.toByte())
            part.key?.uri?.let { digest.update(stableUriKey(it).toByteArray()) }
            digest.update(0.toByte())
        }
        val signature = android.util.Base64.encodeToString(digest.digest(), android.util.Base64.NO_WRAP)
        if (t.uri.isEmpty() && (t.name.endsWith(".ts") || t.name.endsWith(".m4a")) && t.stream == "hls") {
            val suffix = if (t.name.endsWith(".m4a") && track.ext == "mp4") "m4a" else track.ext
            t.name = t.name.substringBeforeLast('.') + "." + suffix
        }
        dest.open().use { pfd ->
            val fd = pfd.fileDescriptor
            val state = t.recovery.split(':')
            var index = 0
            var offset = 0L
            if (state.size == 3 && state[0] == signature) {
                val pos = state[1].toIntOrNull()
                val end = state[2].toLongOrNull()
                if (pos != null && pos in 1..parts.size && end != null && end in pos.toLong()..pfd.statSize) {
                    index = pos
                    offset = end
                }
            }
            val progress = StreamProgress(1)
            progress.register(parts.size, index, offset)
            t.parts = progress
            t.bytes.set(offset)
            t.validator = signature
            Os.ftruncate(fd, offset)
            fun save() {
                Os.fsync(fd)
                t.recovery = "$signature:$index:$offset"
                db.save(t)
            }
            save()
            var lastSave = SystemClock.elapsedRealtime()
            var lastEstUpdate = 0L
            val buffer = ByteArray(256 * 1024)
            // Backfill total size estimate if the user tapped Download before Detected media finished probing.
            if (t.total <= 0L && t.estimatedTotal <= 0L) {
                val headers = buildMap {
                    if (t.referrer.isNotBlank()) {
                        put("Referer", t.referrer)
                        runCatching {
                            val u = URL(t.referrer)
                            put("Origin", "${u.protocol}://${u.authority}")
                        }
                    }
                }
                inspector.execute {
                    val res = runCatching { VideoEngine.probeUrlSize(t.url, headers, job) }.getOrNull()
                    if (res != null && res.first > 0L && t.total <= 0L && !job.stopped) {
                        t.estimatedTotal = res.first
                        t.exactEstimate = res.second
                    }
                }
            }
            val hlsWindow = minOf(t.connections, 16)
            t.connectionCap = hlsWindow
            try {
                job.segments(t, parts, index, hlsWindow,
                    { File.createTempFile("sdm-", ".part", context.cacheDir) },
                    { Os.ftruncate(fd, offset); save() }) { file ->
                    FileInputStream(file).use { input ->
                        var pos = offset
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            writeAt(fd, buffer, n, pos)
                            pos += n
                        }
                        offset = pos
                    }
                    t.bytes.set(offset)
                    index++
                    t.status = "Segment $index of ${parts.size}"
                    progress.committed.set(index)
                    // Continuously refine approximate HLS total size from actual committed segments
                    // so variable-bitrate streams converge smoothly instead of hitting 99% early.
                    if (t.total <= 0L && !t.exactEstimate && index >= 8) {
                        val remSegs = (parts.size - index).coerceAtLeast(0)
                        val liveBytes = progress.bytes.get().coerceAtLeast(offset)
                        val liveEst = (offset + (offset.toDouble() / index) * remSegs).toLong().coerceAtLeast(liveBytes)
                        val curEst = t.estimatedTotal
                        val nowEst = SystemClock.elapsedRealtime()
                        if (curEst <= 0L || liveBytes > curEst ||
                            (nowEst - lastEstUpdate >= 2000L && kotlin.math.abs(liveEst - curEst).toDouble() / curEst >= 0.05)
                        ) {
                            t.estimatedTotal = liveEst
                            lastEstUpdate = nowEst
                        }
                    }
                    if (SystemClock.elapsedRealtime() - lastSave >= 15000) {
                        save()
                        lastSave = SystemClock.elapsedRealtime()
                    }
                }
            } finally {
                t.connectionCap = 0
            }
            t.total = offset
        }
    }
}
