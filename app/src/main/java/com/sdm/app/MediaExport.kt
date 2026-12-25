package com.sdm.app

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.system.Os
import org.json.JSONArray
import java.io.IOException
import java.nio.ByteBuffer

// Export uses Android's codecs and container support. Encoded samples pass straight
// from extractor to muxer without decoding, transcoding or rewriting the originals.
private class Input(val reader: MediaExtractor, val format: MediaFormat) {
    var output = -1
    var start = -1L
    var count = 0
    val time get() = (reader.sampleTime - start).coerceAtLeast(0L)
}

fun exportMedia(context: Context, db: History, t: Transfer, job: HttpJob, dest: Destination) {
    if (Build.VERSION.SDK_INT < 26) throw IOException("MP4 export requires Android 8 or newer")
    val inputs = ArrayList<Input>()
    val audioOnly = t.stream.startsWith("audio:")
    val sources = JSONArray(t.stream.substringAfter(':'))
    t.bytes.set(0)
    t.total = -1
    try {
        var bufferSize = 256 * 1024
        for (i in 0 until sources.length()) {
            job.check()
            val reader = MediaExtractor()
            try {
                reader.setDataSource(context, Uri.parse(sources.getString(i)), null)
                val kind = if (i == 0 && !audioOnly) "video/" else "audio/"
                val track = (0 until reader.trackCount).firstOrNull {
                    reader.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith(kind) == true
                } ?: throw IOException("No supported ${kind.dropLast(1)} track in source ${i + 1}")
                val format = reader.getTrackFormat(track)
                if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE))
                    bufferSize = maxOf(bufferSize, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                else if (kind == "video/") bufferSize = maxOf(bufferSize, 4 * 1024 * 1024)
                reader.selectTrack(track)
                if (reader.sampleTrackIndex < 0) throw IOException("Empty media track")
                inputs.add(Input(reader, format).apply { start = reader.sampleTime })
            } catch (e: Exception) { reader.release(); throw e }
        }
        val buffer = ByteBuffer.allocateDirect(bufferSize.coerceAtMost(16 * 1024 * 1024))
        val info = MediaCodec.BufferInfo()
        dest.open().use { pfd ->
            db.save(t)
            Os.ftruncate(pfd.fileDescriptor, 0)
            val muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                for (input in inputs) input.output = muxer.addTrack(input.format)
                muxer.start()
                while (true) {
                    job.check()
                    var next: Input? = null
                    for (input in inputs) if (input.reader.sampleTrackIndex >= 0 && (next == null || input.time < next.time)) next = input
                    val source = next ?: break
                    val reader = source.reader
                    if (reader.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED != 0)
                        throw IOException("Encrypted samples cannot be exported")
                    buffer.clear()
                    val n = reader.readSampleData(buffer, 0)
                    if (n < 0 || n > buffer.capacity()) throw IOException("Unsupported sample size")
                    val flags = if (reader.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    info.set(0, n, source.time, flags)
                    muxer.writeSampleData(source.output, buffer, info)
                    source.count++
                    t.bytes.addAndGet(n.toLong())
                    reader.advance()
                }
                if (inputs.any { it.count == 0 }) throw IOException("Missing media track")
                muxer.stop()
            } finally { muxer.release() }
            Os.fsync(pfd.fileDescriptor)
            t.total = pfd.statSize
            t.bytes.set(t.total)
        }
    } finally { for (input in inputs) input.reader.release() }
}
