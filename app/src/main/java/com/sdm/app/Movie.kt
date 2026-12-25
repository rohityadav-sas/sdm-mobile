package com.sdm.app

import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import java.io.*
import java.nio.ByteBuffer

// ISO BMFF for the two YouTube VOD layouts. Android's stock MP4 muxer rejects
// VP9 on some phones. The TS extractor can also drop the final reordered frame.
// Feed original encoded access units into a single interleaved, seekable movie.
private class Boxes : ByteArrayOutputStream() {
    fun u16(n: Int) { write(n ushr 8); write(n) }
    fun u32(n: Int) { u16(n ushr 16); u16(n) }
    fun u64(n: Long) { u32((n ushr 32).toInt()); u32(n.toInt()) }
    fun ascii(s: String) { write(s.toByteArray(Charsets.US_ASCII)) }
    inline fun box(name: String, body: () -> Unit) {
        val start = count
        u32(0)
        ascii(name)
        body()
        val length = count - start
        for (i in 0..3) buf[start + i] = (length ushr (24 - 8 * i)).toByte()
    }
    fun matrix() {
        u32(65536); u64(0); u32(0); u32(65536); u64(0); u32(0); u32(1 shl 30)
    }
}

// Compress time and chunk tables as samples arrive. Keep only index data in RAM.
private class Runs {
    val data = Boxes()
    var value = 0
    private var count = 0
    fun add(v: Int) {
        if (v != value) flush()
        value = v
        count++
    }
    fun flush() {
        if (count != 0) { data.u32(count); data.u32(value); count = 0 }
    }
}

private class Index(val video: Boolean, val scale: Int) {
    val durations = Runs()
    private val offsets = Runs()
    private val sizes = Boxes()
    private val sync = Boxes()
    private val chunks = Boxes()
    private val mapping = Boxes()
    var samples = 0
    var delay = 0
    var time = 0L
    var duration = 0L
    private var start = 0
    private var perChunk = 0
    val millis get() = duration * 1000 / scale

    fun chunk(offset: Long) {
        closeChunk()
        chunks.u64(offset)
    }
    private fun closeChunk() {
        if (samples == start) return
        if (samples - start != perChunk) {
            perChunk = samples - start
            mapping.u32(chunks.size() / 8)
            mapping.u32(perChunk)
            mapping.u32(1)
        }
        start = samples
    }
    fun add(length: Int, dts: Long, delta: Int, key: Boolean) {
        if (samples == 0) delay = delta
        else {
            val step = dts - time
            if (step !in 1..scale.toLong() * 10) throw IOException("Invalid media timestamps")
            durations.add(step.toInt())
        }
        time = dts
        sizes.u32(length)
        samples++
        if (video) {
            offsets.add(delta)
            if (key) sync.u32(samples)
        }
    }
    fun finish() {
        if (samples == 0) throw IOException("Empty stream")
        val last = if (!video) 1024 else durations.value.coerceAtLeast(1)
        durations.add(last)
        duration = time + last
        durations.flush()
        offsets.flush()
        closeChunk()
        if (duration > 0xffffffffL) throw IOException("Track too long for MP4")
    }

    fun write(movie: Boxes, id: Int, width: Int, height: Int, desc: Boxes) = with(movie) {
        fun table(name: String, data: Boxes, stride: Int, flags: Int = 0) = box(name) {
            u32(flags); u32(data.size() / stride); data.writeTo(this)
        }
        box("trak") {
            box("tkhd") {
                u32(7); u64(0); u32(id); u32(0); u32(millis.toInt()); u64(0)
                u32(0); u16(if (video) 0 else 256); u16(0); matrix()
                u32(width shl 16); u32(height shl 16)
            }
            if (delay > 0) box("edts") {
                box("elst") { u32(0); u32(1); u32(millis.toInt()); u32(delay); u32(65536) }
            }
            box("mdia") {
                box("mdhd") {
                    u32(0); u64(0); u32(scale); u32(duration.toInt()); u16(0x55c4); u16(0)
                }
                box("hdlr") {
                    u64(0); ascii(if (video) "vide" else "soun"); u64(0); u32(0); write(0)
                }
                box("minf") {
                    if (video) box("vmhd") { u32(1); u64(0) }
                    else box("smhd") { u64(0) }
                    box("dinf") { box("dref") { u32(0); u32(1); box("url ") { u32(1) } } }
                    box("stbl") {
                        box("stsd") { u32(0); u32(1); desc.writeTo(this) }
                        table("stts", durations.data, 8)
                        if (video) {
                            if (offsets.data.size() > 8 || delay != 0) table("ctts", offsets.data, 8)
                            table("stss", sync, 4)
                        }
                        table("stsc", mapping, 12)
                        box("stsz") { u64(0); u32(samples); sizes.writeTo(this) }
                        table("co64", chunks, 8)
                    }
                }
            }
        }
    }
}

private fun ByteArray.u(i: Int) = this[i].toInt() and 255

private class Aac(file: File) : Closeable {
    private val input = DataInputStream(file.inputStream().buffered(65536))
    private val data = ByteArray(8192)
    private val rates = intArrayOf(96000,88200,64000,48000,44100,32000,24000,22050,16000,12000,11025,8000,7350)
    private val rateIndex: Int
    private val channels: Int
    private val profile: Int
    private var more = header()
    val index: Index
    init {
        if (!more) throw IOException("Missing AAC")
        rateIndex = (data.u(2) shr 2) and 15
        channels = (data.u(2) and 1) * 4 + (data.u(3) shr 6)
        profile = 1 + (data.u(2) shr 6)
        index = Index(false, rates.getOrNull(rateIndex) ?: throw IOException("Bad AAC sample rate"))
    }
    private fun header(): Boolean {
        val first = input.read()
        if (first < 0) return false
        input.readFully(data, 1, 6)
        if (first != 255 || data.u(1) and 246 != 240) throw IOException("Invalid ADTS frame")
        return true
    }
    fun drain(out: MovieOutput, until: Long) {
        out.job.check()
        if (!more || index.samples * 1024L * 1000 / index.scale >= until) return
        index.chunk(out.pos)
        do {
            if (index.samples % 64 == 0) out.job.check()
            val crc = data.u(1) and 1 == 0
            val length = ((data.u(3) and 3) shl 11) + (data.u(4) shl 3) + (data.u(5) shr 5) - if (crc) 9 else 7
            if (length <= 0) throw IOException("Invalid AAC length")
            if (crc) input.readShort()
            input.readFully(data, 0, length)
            out.bytes(data, 0, length)
            index.add(length, index.samples * 1024L, 0, true)
            more = header()
        } while (more && index.samples * 1024L * 1000 / index.scale < until)
    }
    fun description() = Boxes().apply {
        box("mp4a") {
            u64(1); u64(0); u16(channels); u16(16); u32(0); u32(index.scale shl 16)
            box("esds") {
                u32(0); u16(0x0319); u16(2); write(0)
                u16(0x0411); write(0x40); write(0x15); write(0); u16(8192); u32(0); u32(0)
                u16(0x0502); u16((profile shl 11) or (rateIndex shl 7) or (channels shl 3))
                u16(0x0601); write(2)
            }
        }
    }
    override fun close() = input.close()
}

private class MovieOutput(val stream: DataOutputStream, val job: HttpJob, val audio: Aac) {
    var pos = 0L
    val video = Index(true, 90000)
    private var nextChunk = 0L
    fun bytes(b: ByteArray, from: Int, n: Int) { stream.write(b, from, n); pos += n }
    fun frame(dts: Long) {
        job.check()
        if (dts >= nextChunk) {
            if (nextChunk != 0L) audio.drain(this, dts / 90)
            nextChunk = dts + 45000
            video.chunk(pos)
        }
    }
}

private fun timestamp(packet: ByteArray, at: Int): Long =
    ((packet.u(at).toLong() and 14) shl 29) or (packet.u(at+1).toLong() shl 22) or
        ((packet.u(at+2).toLong() and 254) shl 14) or (packet.u(at+3).toLong() shl 7) or (packet.u(at+4).toLong() shr 1)

private fun visual(type: String, f: Format, config: Boxes.() -> Unit) = Boxes().apply {
    box(type) {
        u64(1); u64(0); u64(0); u16(f.width); u16(f.height); u32(72 shl 16); u32(72 shl 16)
        u32(0); u16(1); write(ByteArray(32)); u16(24); u16(65535)
        config()
    }
}

// YouTube HLS video-only MPEG-TS has one H.264 access unit per PES packet.
// Preserve both decode and presentation timestamps, including reordered B frames.
private fun MovieOutput.avc(file: File, format: Format): Boxes {
    var sps: ByteArray? = null
    var pps: ByteArray? = null
    var buf = ByteArray(128 * 1024)
    var size = 0
    var pts = 0L
    var dts = 0L
    var base = -1L
    fun emit() {
        if (size == 0) return
        frame(dts)
        val start = pos
        var key = false
        var nal = -1
        fun unit(end: Int) {
            if (nal !in 0 until end) return
            val type = buf.u(nal) and 31
            if (type == 7 && sps == null) sps = buf.copyOfRange(nal, end)
            if (type == 8 && pps == null) pps = buf.copyOfRange(nal, end)
            if (type == 5) key = true
            stream.writeInt(end - nal)
            pos += 4
            bytes(buf, nal, end - nal)
        }
        var i = 2
        while (i < size) {
            if (buf[i] == 1.toByte() && buf[i-1] == 0.toByte() && buf[i-2] == 0.toByte()) {
                unit(if (i >= 3 && buf[i-3] == 0.toByte()) i - 3 else i - 2)
                nal = i + 1
                i += 3
            } else i++
        }
        unit(size)
        if (nal < 0 || pos == start) throw IOException("Missing H.264 frame")
        video.add((pos - start).toInt(), dts, (pts - dts).toInt(), key)
        size = 0
    }
    val p = ByteArray(188)
    var pid = -1
    DataInputStream(file.inputStream().buffered(131072)).use { input ->
        if (file.length() % 188 != 0L) throw IOException("Truncated transport stream")
        var remaining = file.length()
        while (remaining > 0) {
            input.readFully(p)
            remaining -= 188
            if (p.u(0) != 71 || p.u(1) and 128 != 0) throw IOException("Invalid TS packet")
            val channel = (p.u(1) and 31) * 256 + p.u(2)
            if (p.u(3) and 16 == 0 || (pid >= 0 && channel != pid)) continue
            var i = if (p.u(3) and 32 != 0) 5 + p.u(4) else 4
            if (i >= 188) continue
            if (p.u(1) and 64 != 0) {
                if (i > 169 || p.u(i) != 0 || p.u(i+1) != 0 || p.u(i+2) != 1 || p.u(i+3) !in 224..239) continue
                emit()
                pid = channel
                pts = timestamp(p, i+9)
                dts = if (p.u(i+7) and 64 != 0) timestamp(p, i+14) else pts
                if (base < 0) base = dts
                pts = (pts - base) and 0x1ffffffffL
                dts = (dts - base) and 0x1ffffffffL
                i += 9 + p.u(i+8)
            }
            if (channel != pid || i >= 188) continue
            if (size + 188 > buf.size) {
                if (buf.size >= 16 * 1024 * 1024) throw IOException("Frame too large")
                buf = buf.copyOf(buf.size * 2)
            }
            p.copyInto(buf, size, i, 188)
            size += 188 - i
        }
        emit()
    }
    return visual("avc1", format) {
        box("avcC") {
            val sequence = sps ?: throw IOException("Missing SPS")
            val picture = pps ?: throw IOException("Missing PPS")
            write(1); write(sequence, 1, 3); write(255); write(225)
            u16(sequence.size); write(sequence); write(1); u16(picture.size); write(picture)
        }
    }
}

internal fun vp9Tick(us: Long, previous: Long) = maxOf(previous + 1, us * 9 / 100)

private fun MovieOutput.vp9(file: File, format: Format): Boxes {
    val reader = MediaExtractor()
    try {
        reader.setDataSource(file.path)
        val track = (0 until reader.trackCount).firstOrNull {
            reader.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_VP9
        } ?: throw IOException("Missing VP9 video track")
        reader.selectTrack(track)
        var buf = ByteBuffer.allocate(512 * 1024)
        val limit = 16 * 1024 * 1024
        fun grow(required: Long) {
            if (required > limit) throw IOException("VP9 frame too large")
            buf = ByteBuffer.allocate(maxOf(required.toInt(), minOf(limit, buf.capacity() * 2)))
        }
        val base = reader.sampleTime
        var previous = base
        while (reader.sampleTrackIndex >= 0) {
            val time = reader.sampleTime
            if (time < previous) throw IOException("Invalid VP9 timestamps")
            previous = time
            val dts = vp9Tick(time - base, if (video.samples == 0) -1 else video.time)
            frame(dts)
            val size = if (Build.VERSION.SDK_INT >= 28) reader.sampleSize else -1L
            if (size > buf.capacity()) grow(size)
            var n: Int
            while (true) {
                buf.clear()
                try {
                    n = reader.readSampleData(buf, 0)
                } catch (e: IllegalArgumentException) {
                    // Older extractors signal insufficient capacity without a sample-size API.
                    if (size >= 0 || buf.capacity() >= limit) throw e
                    grow(buf.capacity() + 1L)
                    continue
                }
                if (n <= buf.capacity()) break
                grow(n.toLong())
            }
            if (n <= 0 || size >= 0 && size != n.toLong()) throw IOException("Missing VP9 sample")
            bytes(buf.array(), 0, n)
            video.add(n, dts, 0, reader.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
            reader.advance()
        }
    } finally { reader.release() }
    return visual("vp09", format) {
        box("vpcC") {
            val fields = format.codec.split('.')
            u32(1 shl 24)
            write(fields.getOrNull(1)?.toIntOrNull() ?: 0)
            write(fields.getOrNull(2)?.toIntOrNull() ?: 41)
            write((fields.getOrNull(3)?.toIntOrNull() ?: 8) shl 4)
            write(fields.getOrNull(5)?.toIntOrNull() ?: 1)
            write(fields.getOrNull(6)?.toIntOrNull() ?: 1)
            write(fields.getOrNull(7)?.toIntOrNull() ?: 1)
            u16(0)
        }
    }
}

internal fun writeMovie(files: List<File>, format: Format, t: Transfer, pfd: ParcelFileDescriptor, job: HttpJob) {
    Aac(files.last()).use { audio ->
        val fd = pfd.fileDescriptor
        Os.ftruncate(fd, 0)
        val output = ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(fd))
        DataOutputStream(output.buffered(131072)).use { sink ->
            val movie = MovieOutput(sink, job, audio)
            val header = Boxes().apply {
                box("ftyp") { ascii("isom"); u32(512); ascii("isomiso2mp41") }
                u32(1); ascii("mdat"); u64(0)
            }
            header.writeTo(sink)
            movie.pos = header.size().toLong()
            val picture = when {
                format.video == null -> null
                format.codec.startsWith("avc") -> movie.avc(files.first(), format)
                else -> movie.vp9(files.first(), format)
            }
            audio.drain(movie, Long.MAX_VALUE)
            val video = movie.video
            if (picture != null) video.finish()
            audio.index.finish()
            if (picture != null && kotlin.math.abs(video.millis - audio.index.millis) > 1500)
                throw IOException("Incomplete audio or video track")
            val moov = Boxes().apply {
                box("moov") {
                    box("mvhd") {
                        u32(0); u64(0); u32(1000); u32(maxOf(video.millis, audio.index.millis).toInt())
                        u32(65536); u16(256); u16(0); u64(0); matrix(); write(ByteArray(24)); u32(3)
                    }
                    if (picture != null) video.write(this, 1, format.width, format.height, picture)
                    audio.index.write(this, 2, 0, 0, audio.description())
                }
            }
            moov.writeTo(sink)
            sink.flush()
            val length = ByteBuffer.allocate(8).putLong(movie.pos - header.size() + 16).array()
            writeAt(fd, length, 8, header.size() - 8L)
        }
        Os.fsync(fd)
        t.total = pfd.statSize
        t.bytes.set(t.total)
    }
}
