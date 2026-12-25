package com.sdm.app

import android.content.Context
import android.os.SystemClock
import android.system.Os
import java.io.FileDescriptor
import java.io.IOException
import java.net.HttpURLConnection
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

private const val BUFFER = 65536
private const val MIB = 1048576L
private const val MAX_ADOPT_GAP = 2L * MIB
internal val workers = workerPool(32)

// Up to eight active jobs each own one direct lane. Even if all are running,
// sixteen extra long-lived reads leave eight workers for short media requests.
internal class DirectSlots(private val requested: Int) : java.io.Closeable {
    companion object { private val extras = Semaphore(16) }
    var count = 1
        private set
    init { grow() }

    fun grow(): Int {
        val before = count
        while (count < requested && extras.tryAcquire()) count++
        return count - before
    }
    override fun close() = extras.release(count - 1)
}

private class Segment(val origStart: Long, @Volatile var pos: Long, @Volatile var end: Long) {
    constructor(start: Long, end: Long) : this(start, start, end)
    var active = false
    var httpEnd = 0L
    var authFailed = false
    var disconnected = false
    var owner = 0L
}

private class Plan(size: Long, count: Int, saved: String, @Volatile var linkExpiring: Boolean = false, val expiresAtMs: Long = 0L) {
    private val segments = ArrayList<Segment>()
    private var nextOwner = 0L
    var available = count
    private var coolingUntil = 0L
    init {
        if (saved.isEmpty()) {
            val step = size / count
            for (i in 0 until count) segments.add(Segment(i * step, if (i == count - 1) size else (i + 1) * step))
        } else {
            for (pair in saved.split(',')) {
                val start = pair.substringBefore('-').toLong()
                val end = pair.substringAfter('-').toLong()
                require(start >= 0 && start < end && end <= size) { "Invalid recovery range" }
                segments.add(Segment(start, end))
            }
            segments.sortBy { it.pos }
            for (i in 1 until segments.size) require(segments[i - 1].end <= segments[i].pos) { "Overlapping recovery ranges" }
            // Pre-split resumed gaps for short-expiry links so all connections launch upfront.
            if (linkExpiring && count > 1) {
                while (segments.size < count) {
                    val largest = segments.maxByOrNull { it.end - it.pos } ?: break
                    val rem = largest.end - largest.pos
                    if (rem < 2 * MIB) break
                    val mid = largest.pos + rem / 2
                    val tailEnd = largest.end
                    largest.end = mid
                    segments.add(Segment(mid, tailEnd))
                }
                segments.sortBy { it.pos }
            }
        }
    }

    private fun splittingAllowed(): Boolean =
        !linkExpiring && (expiresAtMs == 0L || SystemClock.elapsedRealtime() + 15_000L < expiresAtMs)

    private fun hasUpstreamCover(skip: Segment, bytePos: Long): Boolean =
        segments.any { it !== skip && it.active && !it.disconnected && it.pos <= bytePos && (it.httpEnd == 0L || it.httpEnd > bytePos) }

    @Synchronized fun remaining() = segments.sumOf { it.end - it.pos }
    @Synchronized fun snapshot(): Pair<String, Long> {
        var remaining = 0L
        val result = StringBuilder()
        for (s in segments) {
            val start = s.pos
            if (start >= s.end) continue
            if (result.isNotEmpty()) result.append(',')
            result.append(start).append('-').append(s.end)
            remaining += s.end - start
        }
        return result.toString() to remaining
    }

    @Synchronized fun backOff(s: Segment, owner: Long, delay: Long): Boolean {
        if (s.owner != owner) { available = maxOf(0, available - 1); return true }
        if (available <= 1) return false
        s.active = false
        s.owner = 0L
        s.httpEnd = 0L
        s.disconnected = false
        available--
        coolingUntil = SystemClock.elapsedRealtime() + delay
        return true
    }

    @Synchronized fun releaseOnAuthError(s: Segment, owner: Long, expired: Boolean): Boolean {
        if (s.owner != owner) { available = maxOf(0, available - 1); return true }
        linkExpiring = true
        if (s.pos == s.origStart && s.pos < s.end) {
            val parent = segments.firstOrNull { it !== s && it.active && !it.disconnected && it.end == s.pos && it.httpEnd >= s.end }
            if (parent != null) {
                synchronized(parent) { parent.end = s.end }
                s.pos = s.end
                s.active = false
                s.owner = 0L
                s.httpEnd = 0L
                s.disconnected = false
                available = maxOf(0, available - 1)
                return true
            }
        }
        if (available > 1) {
            s.active = false
            s.owner = 0L
            s.httpEnd = 0L
            s.disconnected = false
            s.authFailed = true
            available--
            return true
        }
        return false
    }

    @Synchronized fun hasAuthFailed(): Boolean = segments.any { it.authFailed && it.pos < it.end }

    @Synchronized fun adoptNext(current: Segment, owner: Long, streamPos: Long, httpEnd: Long): Pair<Segment, Long>? {
        if (streamPos >= httpEnd || current.owner != owner) return null
        val allowGap = !splittingAllowed()
        val next = segments.filter { seg ->
            seg !== current && seg.pos < seg.end && seg.pos >= streamPos && seg.pos < httpEnd &&
                (!seg.active || (allowGap && seg.disconnected && seg.httpEnd == 0L)) &&
                (seg.pos == streamPos || (allowGap && (seg.pos - streamPos) <= MAX_ADOPT_GAP && segments.none { other ->
                    other !== current && other.active && !other.disconnected &&
                        other.pos > streamPos && other.pos <= seg.pos && (other.httpEnd == 0L || other.httpEnd > seg.pos)
                }))
        }.minByOrNull { it.pos } ?: return null
        current.active = false
        current.owner = 0L
        current.httpEnd = 0L
        val newOwner = ++nextOwner
        next.active = true
        next.owner = newOwner
        next.disconnected = false
        next.authFailed = false
        next.httpEnd = httpEnd
        return next to newOwner
    }

    @Synchronized fun finishSegment(s: Segment, owner: Long) {
        if (s.owner == owner) {
            s.active = false
            s.owner = 0L
            s.httpEnd = 0L
            s.disconnected = false
        }
    }

    @Synchronized fun markDisconnected(s: Segment, owner: Long) {
        if (s.owner == owner) {
            s.httpEnd = 0L
            s.disconnected = true
        }
    }

    @Synchronized fun setStream(s: Segment, owner: Long, httpEnd: Long): Boolean {
        if (s.owner != owner) return false
        s.httpEnd = httpEnd
        s.disconnected = false
        return true
    }

    @Synchronized fun isOwner(s: Segment, owner: Long) = s.owner == owner

    @Synchronized fun dropSuperseded() {
        available = maxOf(0, available - 1)
    }

    @Synchronized fun next(): Pair<Segment, Long>? {
        segments.removeAll { it.pos >= it.end && !it.active }
        val free = segments.firstOrNull { !it.active && it.pos < it.end && !(it.authFailed && linkExpiring) }
        if (free != null) {
            val owner = ++nextOwner
            free.active = true
            free.owner = owner
            free.disconnected = false
            return free to owner
        }
        if (splittingAllowed()) {
            val largest = segments.filter { it.active && !it.disconnected }.maxByOrNull { it.end - it.pos }
            if (largest != null && SystemClock.elapsedRealtime() >= coolingUntil) {
                synchronized(largest) {
                    val start = largest.pos
                    val left = largest.end - start
                    if (left >= 8 * BUFFER) {
                        val owner = ++nextOwner
                        val tail = Segment(start + left / 2, largest.end).apply { active = true; this.owner = owner }
                        largest.end = tail.pos
                        segments.add(tail)
                        return tail to owner
                    }
                }
            }
        }
        available--
        return null
    }
}

internal fun writeAt(fd: FileDescriptor, data: ByteArray, count: Int, offset: Long) {
    var written = 0
    while (written < count) {
        val n = Os.pwrite(fd, data, written, count - written, offset + written)
        if (n <= 0) throw IOException("Disk write failed")
        written += n
    }
}

class Engine(private val context: Context, private val db: History, private val t: Transfer, private val job: HttpJob) {
    private val dest = Destination(context, t)

    fun run() {
        job.check()
        job.onStatus = { t.status = it }
        if (t.recovery != "ready") {
            if (t.stream.startsWith("ytdlp:")) VideoEngine.download(context, db, t, job, dest)
            else if (t.stream.startsWith("yt:")) {
                try {
                    downloadYoutube(context, db, t, job, dest)
                } catch (e: Exception) {
                    if (job.stopped) throw e
                    t.status = "Switching to yt-dlp fallback…"
                    VideoEngine.download(context, db, t, job, dest)
                }
            }
            else if (t.exporting) exportMedia(context, db, t, job, dest)
            else if (t.stream.isNotEmpty()) StreamDownload(context, db, t, job, dest).run()
            else direct()
            t.recovery = "ready"
            db.save(t)
        }
        t.status = "Publishing file…"
        dest.publish()
        t.finished = System.currentTimeMillis()
        if (t.usesVideoDir()) t.workDir(context).deleteRecursively()
        t.recovery = ""
        t.status = ""
        db.save(t)
    }

    private fun direct(
        targetUrl: String = t.url,
        extraHeaders: Map<String, String> = emptyMap(),
        keepName: Boolean = false
    ) {
        t.status = "Connecting…"
        val probe = job.retry { job.get(targetUrl, "0-", extraHeaders = extraHeaders) }
        try {
            val ranged = probe.responseCode == 206
            val size = when (probe.responseCode) {
                206 -> probe.range().also { if (it.start != 0L) throw InvalidResponse("Response starts at the wrong byte") }.size
                416 -> if (probe.emptyRange()) 0L
                    else throw InvalidResponse("Server rejected the byte range")
                else -> probe.contentLengthLong
            }
            val mime = probe.contentType.orEmpty().substringBefore(';').trim().lowercase()
            if (mime == "text/html" && !probe.getHeaderField("Content-Disposition").orEmpty().startsWith("attachment", true)
                && !probe.url.path.endsWith(".html", true) && !probe.url.path.endsWith(".htm", true)) {
                throw InvalidResponse("This is a web page. Open it in Browser to find media.")
            }
            if (!ranged && t.recovery.isNotEmpty() && t.bytes.get() > 0)
                throw InvalidResponse("Server no longer supports resume. Restart to download again.")
            if (t.uri.isEmpty()) {
                if (mime.isNotEmpty()) t.mime = mime
                if (!keepName) t.name = t.customName.ifEmpty { probe.fileName() }
            }
            dest.open().use { pfd ->
                val fd = pfd.fileDescriptor
                val remExpiry = urlExpiryRemainingSecs(probe.url.toString()) ?: urlExpiryRemainingSecs(targetUrl)
                val imminentExpiry = remExpiry != null && remExpiry <= 3L
                val shortExpiry = remExpiry != null && remExpiry <= 120L
                val openRange = remExpiry != null && remExpiry <= 600L
                val expiresAtMs = remExpiry?.let { SystemClock.elapsedRealtime() + it * 1000L } ?: 0L
                val maxConns = if (imminentExpiry) 1L else t.connections.toLong()
                val requested = (size / MIB).coerceIn(1L, maxConns).toInt()
                val saved = if (ranged && t.recovery.isNotEmpty() && t.total == size &&
                    t.validator.isNotBlank() && t.validator == probe.tag && pfd.statSize == size) {
                    try {
                        Plan(size, requested, t.recovery, shortExpiry, expiresAtMs).takeIf { size - it.remaining() == t.bytes.get() }
                    } catch (_: IllegalArgumentException) { null }
                } else null
                if (saved == null) {
                    val previous = t.recovery
                    t.recovery = ""
                    t.bytes.set(0)
                    if (previous.isNotEmpty()) db.save(t)
                    Os.ftruncate(fd, 0)
                }
                t.total = size
                t.validator = probe.tag
                if (ranged) {
                    DirectSlots(requested).use { slots ->
                        val plan = saved ?: Plan(size, slots.count, "", shortExpiry, expiresAtMs)
                        plan.available = slots.count
                        Os.ftruncate(fd, size)
                        db.save(t)
                        if (saved != null) job.close(probe)
                        t.status = if (saved != null) "Resuming download…" else "Connecting…"
                        multi(fd, plan, slots, probe.url.toString(), if (saved == null) probe else null, openRange, extraHeaders)
                        if (plan.remaining() != 0L || t.bytes.get() != size) throw IOException("Download incomplete")
                    }
                } else {
                    db.save(t)
                    if (size != 0L) {
                        t.live.set(1)
                        try { read(probe, fd, Segment(0, if (size < 0) Long.MAX_VALUE else size), 0L, null, ByteArray(BUFFER), false) }
                        finally { t.live.set(0) }
                    }
                    t.total = t.bytes.get()
                    Os.fsync(fd)
                }
            }
        } finally {
            job.close(probe)
        }
    }

    internal fun directUrl(targetUrl: String, extraHeaders: Map<String, String>) =
        direct(targetUrl = targetUrl, extraHeaders = extraHeaders, keepName = true)

    private fun multi(
        fd: FileDescriptor,
        plan: Plan,
        slots: DirectSlots,
        url: String,
        probe: HttpURLConnection?,
        openRange: Boolean,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val error = AtomicReference<Exception>()
        val first = AtomicReference(probe)
        var active = slots.count
        val latch = CountDownLatch(1)
        fun fail(e: Exception) {
            if (error.compareAndSet(null, e)) job.cancel(false)
        }
        fun launch() {
            workers.execute {
                try {
                    val buffer = ByteArray(BUFFER)
                    while (!job.stopped) {
                        var (s, owner) = plan.next() ?: break
                        var failures = 0
                        while (s.pos < s.end) {
                            job.check()
                            if (!plan.isOwner(s, owner)) { plan.dropSuperseded(); return@execute }
                            t.live.incrementAndGet()
                            try {
                                val initial = if (s.pos == 0L) first.getAndSet(null) else null
                                val expiring = openRange || plan.linkExpiring || plan.expiresAtMs > 0L
                                val range = if (openRange || plan.linkExpiring) "${s.pos}-" else "${s.pos}-${s.end - 1}"
                                val c = initial ?: job.get(url, range, t.validator, readTimeoutMs = if (expiring) 45_000 else 15_000, extraHeaders = extraHeaders)
                                if (initial != null && expiring) runCatching { c.readTimeout = 45_000 }
                                try {
                                    val nextPair = read(c, fd, s, owner, plan, buffer, true)
                                    s = nextPair.first
                                    owner = nextPair.second
                                } finally { job.close(c) }
                                failures = 0
                            } catch (e: AuthRejected) {
                                val expired = urlExpiryRemainingSecs(url)?.let { it <= 0L } == true
                                if (plan.releaseOnAuthError(s, owner, expired)) return@execute
                                throw if (expired) InvalidResponse("Download link expired. Start again for a fresh link.") else e
                            } catch (e: IOException) {
                                if (!plan.isOwner(s, owner)) { plan.dropSuperseded(); return@execute }
                                plan.markDisconnected(s, owner)
                                if (e is InvalidResponse || ++failures >= 8) throw e
                                if (e is Busy && plan.backOff(s, owner, e.delay)) return@execute
                                job.waitFor(if (e is Busy) e.delay else minOf(5000L, 250L shl failures))
                            } finally { t.live.decrementAndGet() }
                        }
                        plan.finishSegment(s, owner)
                    }
                } catch (e: Exception) { fail(e) }
                finally {
                    synchronized(plan) { if (--active == 0) latch.countDown() }
                }
            }
        }
        repeat(active) { launch() }
        fun checkpoint() {
            // Capture the ranges first. No checkpoint can refer to bytes written after fsync.
            val (snapshot, remaining) = plan.snapshot()
            Os.fsync(fd)
            t.recovery = snapshot
            db.save(t, t.total - remaining)
        }
        while (!latch.await(5, TimeUnit.SECONDS)) {
            try {
                checkpoint()
                // Reuse capacity freed by other files without undoing HTTP backoff or ramping expired links.
                synchronized(plan) {
                    if (!job.stopped && active > 0 && !plan.linkExpiring && plan.available == slots.count) {
                        val extra = slots.grow()
                        active += extra
                        plan.available += extra
                        repeat(extra) { launch() }
                    }
                }
            } catch (e: Exception) { fail(e) }
        }
        if (error.get() != null || job.stopped || plan.remaining() > 0) {
            try { checkpoint() } catch (e: Exception) { throw error.get()?.also { it.addSuppressed(e) } ?: e }
        } else Os.fsync(fd)
        error.get()?.let { throw it }
        job.check()
        if (plan.hasAuthFailed() && (plan.linkExpiring || urlExpiryRemainingSecs(url)?.let { it <= 0L } == true)) {
            throw InvalidResponse("Download link expired. Click the link again to resume.")
        }
    }

    private fun read(
        c: HttpURLConnection,
        fd: FileDescriptor,
        initialSeg: Segment,
        initialOwner: Long,
        plan: Plan?,
        buffer: ByteArray,
        ranged: Boolean,
    ): Pair<Segment, Long> {
        var s = initialSeg
        var owner = initialOwner
        val httpEnd = if (ranged) {
            if (c.responseCode != 206) throw InvalidResponse("Server ignored a byte range")
            val r = c.range()
            if (r.start != s.pos || r.size != t.total || (c.tag.isNotEmpty() && c.tag != t.validator && t.validator.isNotEmpty()))
                throw InvalidResponse("Remote file changed or range mismatch")
            if (plan != null && !plan.setStream(s, owner, r.end)) return s to owner
            r.end
        } else s.end
        var streamPos = s.pos
        val input = c.inputStream
        while (true) {
            while (streamPos < s.pos && streamPos < httpEnd) {
                job.check()
                val toSkip = minOf(buffer.size.toLong(), s.pos - streamPos).toInt()
                val n = input.read(buffer, 0, toSkip)
                if (n < 0) throw IOException("Response ended early")
                streamPos += n
            }
            val limitEnd = minOf(s.end, httpEnd)
            if (s.pos >= limitEnd) {
                if (plan != null && s.pos >= s.end && streamPos < httpEnd) {
                    val adopted = plan.adoptNext(s, owner, streamPos, httpEnd)
                    if (adopted != null) {
                        s = adopted.first
                        owner = adopted.second
                        continue
                    }
                }
                break
            }
            job.check()
            val maxRead = if (Bandwidth.limit == 0L) BUFFER else 8192
            val n = input.read(buffer, 0, minOf(maxRead.toLong(), limitEnd - s.pos).toInt())
            if (n < 0) {
                if (httpEnd != Long.MAX_VALUE && s.pos < limitEnd) throw IOException("Response ended early")
                break
            }
            streamPos += n
            Bandwidth.acquire(n, job)
            // A split may have shortened this segment during the network read.
            val used = minOf(n.toLong(), s.end - s.pos).toInt()
            if (used > 0) {
                writeAt(fd, buffer, used, s.pos)
                t.meter?.received?.addAndGet(used.toLong())
                synchronized(s) { s.pos += used }
                t.bytes.addAndGet(used.toLong())
            }
            val leftover = n - used
            if (leftover > 0 && plan != null && s.pos >= s.end && streamPos - leftover < httpEnd) {
                val adopted = plan.adoptNext(s, owner, streamPos - leftover, httpEnd)
                if (adopted != null) {
                    s = adopted.first
                    owner = adopted.second
                    var off = used
                    var curPos = streamPos - leftover
                    while (off < n) {
                        if (curPos < s.pos) {
                            val skip = minOf((n - off).toLong(), s.pos - curPos).toInt()
                            off += skip
                            curPos += skip
                            continue
                        }
                        val take = minOf((n - off).toLong(), s.end - s.pos).toInt()
                        if (take <= 0) break
                        writeAt(fd, buffer.copyOfRange(off, off + take), take, s.pos)
                        t.meter?.received?.addAndGet(take.toLong())
                        synchronized(s) { s.pos += take }
                        t.bytes.addAndGet(take.toLong())
                        off += take
                        curPos += take
                    }
                }
            }
        }
        // A split or an open-ended probe can leave part of the response unread.
        if (streamPos == httpEnd || httpEnd == Long.MAX_VALUE) job.consumed(c)
        return s to owner
    }
}
