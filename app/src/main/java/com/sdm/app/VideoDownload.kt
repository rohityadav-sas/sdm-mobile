package com.sdm.app

import android.content.Context
import android.util.AtomicFile
import java.io.*
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

private val trackPool = Executors.newCachedThreadPool()
internal fun Transfer.workDir(context: Context) = File(context.cacheDir, "video-$id")

internal fun downloadYoutube(context: Context, db: History, t: Transfer, job: HttpJob, dest: Destination) {
    fun attempt(refresh: Boolean) {
        val attempt = HttpJob(network = job.network)
        job.attached(attempt) { fetchVideo(context, db, t, attempt, dest, refresh) }
    }
    // Refresh expired playlist URLs once without changing the selected format.
    try {
        attempt(false)
    } catch (e: InvalidResponse) {
        val retryable = e.message in listOf(
            "HTTP 403", "HTTP 404", "HTTP 410",
            "Missing stream segments", "Selected quality is no longer available"
        )
        if (!retryable) throw e
        job.check()
        attempt(true)
    }
}

private fun fetchVideo(context: Context, db: History, t: Transfer, job: HttpJob, dest: Destination, refresh: Boolean) {
    val dir = t.workDir(context)
    if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create temporary folder")
    val video = job.lookupVideo(t.url, refresh)
    val format = video.formats.firstOrNull { it.key == t.stream }
        ?: throw InvalidResponse("Selected quality is no longer available")
    t.status = "Downloading streams…"
    val sources = listOfNotNull(format.video, format.audio)
    val files = sources.indices.map { File(dir, if (it == sources.lastIndex) "audio" else "video") }
    val progress = StreamProgress(sources.size)
    t.total = -1
    if (format.estimate > 0L) {
        t.estimatedTotal = format.estimate
        t.exactEstimate = format.exactSize
    }
    val clenTotal = java.util.concurrent.atomic.AtomicLong(0L)
    val clenHits = java.util.concurrent.atomic.AtomicInteger(0)
    val readyTracks = java.util.concurrent.atomic.AtomicInteger(0)
    val trackTotals = java.util.concurrent.atomic.AtomicLongArray(sources.size)
    t.parts = progress
    val tasks = sources.indices.map { i ->
        trackPool.submit(Callable {
            job.guarded {
                val parts = video.playlist(job, sources[i])
                val trackClen = parts.firstOrNull()?.link?.let { youtubeClen(it) } ?: 0L
                if (trackClen > 0L) {
                    val sum = clenTotal.addAndGet(trackClen)
                    if (clenHits.incrementAndGet() == sources.size) {
                        t.estimatedTotal = sum
                        t.exactEstimate = true
                    }
                }
                val capped = minOf(t.connections, 16)
                val slots = if (sources.size == 1) capped else if (i == 0) (capped * 3 / 4).coerceAtLeast(1) else (capped - capped * 3 / 4).coerceAtLeast(1)
                job.assemble(parts, files[i], t, slots, i == sources.lastIndex, i, sources.size, readyTracks, trackTotals)
            }
        })
    }
    // Reserve storage concurrently. Never refresh until both writers have exited.
    val output = try { dest.open() } catch (e: Throwable) {
        val first = job.fail(e)
        tasks.forEach { runCatching { it.get() } }
        throw first
    }
    output.use {
        try { db.save(t) } catch (e: Throwable) { job.fail(e) }
        for (task in tasks) {
            try { task.get() } catch (e: ExecutionException) { job.fail(e.cause ?: e) }
        }
        job.check()
        t.merging = true
        t.status = "Merging audio and video…"
        try {
            writeMovie(files, format, t, output, job)
        } finally {
            t.merging = false
            t.status = ""
        }
    }
}

// A bounded window downloads in parallel. Only the writer advances the committed
// offset. The two track checkpoints are independent of short-lived signed URLs.
private fun HttpJob.assemble(
    parts: List<Part>,
    file: File,
    t: Transfer,
    window: Int,
    audio: Boolean,
    trackIndex: Int,
    trackCount: Int,
    readyTracks: java.util.concurrent.atomic.AtomicInteger,
    trackTotals: java.util.concurrent.atomic.AtomicLongArray
) {
    // Signed query parameters change on refresh. The stream revision and itag
    // describe the media itself, so partial bytes cannot cross renditions.
    val revision = mediaRevision(parts.first().link)
    val state = AtomicFile(File(file.path + ".state"))
    val readyState = AtomicFile(File(file.path + ".ready"))
    val dir = file.parentFile
    var index = 0
    var offset = 0L
    if (revision.isNotEmpty() && file.exists()) runCatching {
        DataInputStream(state.openRead()).use {
            val previous = it.readUTF()
            val count = it.readInt()
            val pos = it.readInt()
            val end = it.readLong()
            if (previous == revision && count == parts.size && pos in 1..count && end in 1..file.length()) {
                index = pos
                offset = end
            }
        }
    }
    val seededReady = HashMap<Int, File>()
    val seededSizes = HashMap<Int, Long>()
    if (revision.isNotEmpty() && dir != null && index < parts.size) runCatching {
        DataInputStream(readyState.openRead()).use { data ->
            val previous = data.readUTF()
            val count = data.readInt()
            val n = data.readInt()
            if (previous == revision && count == parts.size && n in 1..128) {
                repeat(n) {
                    val idx = data.readInt()
                    val name = data.readUTF()
                    val len = data.readLong()
                    if (idx in (index + 1) until count && '/' !in name && '\\' !in name && name.isNotEmpty() && len > 0L) {
                        val candidate = File(dir, name)
                        if (candidate.isFile && candidate.length() == len) {
                            seededReady[idx] = candidate
                            seededSizes[idx] = len
                        }
                    }
                }
            }
        }
    }
    val trackLock = Any()
    var remainingSeededBytes = seededSizes.values.sum()
    var keptReady = emptyMap<Int, File>()
    fun publishBytes(trackBytes: Long) {
        trackTotals.set(trackIndex, trackBytes)
        if (readyTracks.get() == trackCount) {
            var sum = 0L
            for (i in 0 until trackCount) sum += trackTotals.get(i)
            t.bytes.set(sum)
        }
    }
    val progress = checkNotNull(t.parts)
    progress.register(parts.size, index, offset, seededReady.size, remainingSeededBytes)
    trackTotals.set(trackIndex, offset + remainingSeededBytes)
    if (readyTracks.incrementAndGet() == trackCount) {
        var sum = 0L
        for (i in 0 until trackCount) sum += trackTotals.get(i)
        t.bytes.set(sum)
    }
    RandomAccessFile(file, "rw").use { out ->
        out.setLength(offset)
        out.seek(offset)
        val buf = ByteArray(65536)
        fun save() {
            out.setLength(offset)
            out.fd.sync()
            val temp = state.startWrite()
            try {
                val data = DataOutputStream(temp)
                data.writeUTF(revision)
                data.writeInt(parts.size)
                data.writeInt(index)
                data.writeLong(offset)
                state.finishWrite(temp)
            } catch (e: IOException) { state.failWrite(temp); throw e }
            if (keptReady.isNotEmpty() && revision.isNotEmpty()) {
                val rTemp = readyState.startWrite()
                try {
                    val data = DataOutputStream(rTemp)
                    data.writeUTF(revision)
                    data.writeInt(parts.size)
                    data.writeInt(keptReady.size)
                    for ((idx, f) in keptReady) {
                        data.writeInt(idx)
                        data.writeUTF(f.name)
                        data.writeLong(f.length())
                    }
                    readyState.finishWrite(rTemp)
                } catch (e: IOException) { readyState.failWrite(rTemp) }
            } else {
                readyState.delete()
            }
        }
        segments(
            t = t,
            parts = parts,
            start = index,
            window = window,
            create = { seq -> File(file.path + ".$seq") },
            save = ::save,
            seededReady = seededReady,
            onReady = { idx, len ->
                synchronized(trackLock) {
                    if (seededSizes.putIfAbsent(idx, len) == null) {
                        remainingSeededBytes += len
                        publishBytes(offset + remainingSeededBytes)
                    }
                }
            },
            onPauseReady = { saved ->
                synchronized(trackLock) {
                    keptReady = saved
                    remainingSeededBytes = saved.values.sumOf { it.length() }
                    publishBytes(offset + remainingSeededBytes)
                }
            }
        ) { segment ->
            FileInputStream(segment).use { input ->
                if (audio) skipTimestampTag(input, buf)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            }
            val nextOff = out.filePointer
            synchronized(trackLock) {
                seededSizes.remove(index)?.let { remainingSeededBytes = (remainingSeededBytes - it).coerceAtLeast(0L) }
                offset = nextOff
                index++
                publishBytes(offset + remainingSeededBytes)
            }
            progress.committed.incrementAndGet()
            if (index % 16 == 0 && index < parts.size) save()
        }
    }
}

private fun skipTimestampTag(input: FileInputStream, buf: ByteArray) {
    var pos = 0L
    if (input.read(buf, 0, 10) == 10 && buf[0] == 73.toByte() && buf[1] == 68.toByte() && buf[2] == 51.toByte()) {
        for (i in 6..9) pos = pos * 128 + (buf[i].toInt() and 127)
        pos += 10
        if (pos >= input.channel.size()) throw IOException("Invalid audio segment")
    }
    input.channel.position(pos)
}
