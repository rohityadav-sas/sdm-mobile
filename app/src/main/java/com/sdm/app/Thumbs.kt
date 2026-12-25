package com.sdm.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal data class ThumbEntry(val bitmap: Bitmap, val durationMs: Long = 0L)

// Zero-dependency thumbnail & duration extractor cached in RAM (small LruCache)
// and on disk (cacheDir/thumbs) so scrolling stays instant with minimal memory.
internal object Thumbs {
    private val main = Handler(Looper.getMainLooper())
    private val pool = (Executors.newFixedThreadPool(2) as ThreadPoolExecutor).apply {
        setKeepAliveTime(10, TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
    }
    private val mem = object : LruCache<String, ThumbEntry>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ThumbEntry) = value.bitmap.byteCount
    }
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val failedPartial = ConcurrentHashMap.newKeySet<String>()
    private val failedRemote = ConcurrentHashMap.newKeySet<String>()
    private val videoExts = setOf("mp4", "m4v", "webm", "mkv", "mov", "avi", "ts", "3gp")
    private val imageExts = setOf("jpg", "jpeg", "png", "webp", "gif")

    fun formatDuration(ms: Long): String {
        if (ms < 1000L) return ""
        val totalSec = ms / 1000L
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    private fun extOf(t: Transfer): String = t.name.substringAfterLast('.', "").lowercase()

    fun isVisual(t: Transfer): Boolean {
        val ext = extOf(t)
        return ext in videoExts || ext in imageExts ||
            t.mime.startsWith("video/") || t.mime.startsWith("image/")
    }

    fun cacheKey(t: Transfer): String =
        if (t.complete) "${t.id}_done" else "${t.id}_part_${t.bytes.get() / (2 * 1024 * 1024)}"

    private fun diskFile(context: Context, key: String): File {
        val dir = File(context.cacheDir, "thumbs")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "$key.jpg")
    }

    private fun metaFile(context: Context, key: String): File {
        val dir = File(context.cacheDir, "thumbs")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "$key.dur")
    }

    fun peek(t: Transfer): ThumbEntry? {
        if (isVisual(t)) {
            mem.get("${t.id}_done")?.let { return it }
            if (!t.complete) {
                mem.get("${t.id}_part")?.let { return it }
                val snapshot = mem.snapshot()
                val prefix = "${t.id}_part"
                snapshot.entries.lastOrNull { it.key.startsWith(prefix) }?.value?.let { return it }
            }
        }
        if (t.thumbUrl.isNotBlank()) {
            mem.get("${t.id}_remote")?.let { return it }
        }
        return null
    }

    fun bind(
        context: Context,
        t: Transfer,
        image: ImageView,
        onReady: (ThumbEntry) -> Unit
    ): Boolean {
        peek(t)?.let {
            image.tag = "thumb:${t.id}"
            onReady(it)
            return true
        }
        val canLocal = isVisual(t) && t.uri.isNotBlank() && (t.complete || t.bytes.get() >= 512 * 1024L)
        val canRemote = !t.complete && t.thumbUrl.startsWith("http") && "${t.id}_remote" !in failedRemote
        if (!canLocal && !canRemote) return false

        val appCtx = context.applicationContext
        val expectedTag = "thumb:${t.id}"
        if (canLocal) {
            val key = if (t.complete) "${t.id}_done" else "${t.id}_part"
            if (!(!t.complete && key in failedPartial) && inFlight.add(key)) {
                val uriStr = t.uri
                val ext = extOf(t)
                val isVideo = ext in videoExts || t.mime.startsWith("video/")
                val isComplete = t.complete
                image.tag = expectedTag
                pool.execute {
                    var entry: ThumbEntry? = null
                    try {
                        val df = diskFile(appCtx, "${t.id}_done")
                        val mf = metaFile(appCtx, "${t.id}_done")
                        if (isComplete && df.exists() && df.length() > 0L) {
                            val bmp = BitmapFactory.decodeFile(df.path)
                            if (bmp != null) {
                                val dur = runCatching { mf.readText().trim().toLong() }.getOrDefault(t.durationMs)
                                entry = ThumbEntry(bmp, dur)
                            }
                        }
                        if (entry == null) {
                            val uri = Uri.parse(uriStr)
                            entry = if (isVideo) extractVideo(appCtx, uri, isComplete)
                            else extractImage(appCtx, uri)
                            if (entry != null && isComplete) {
                                runCatching {
                                    FileOutputStream(df).use { out ->
                                        entry!!.bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out)
                                    }
                                    if (entry!!.durationMs > 0L) mf.writeText(entry!!.durationMs.toString())
                                }
                            }
                        }
                        if (entry != null) {
                            mem.put(key, entry)
                            val finalEntry = entry
                            main.post {
                                if (image.tag == expectedTag) onReady(finalEntry)
                            }
                        } else if (!isComplete) {
                            failedPartial.add(key)
                        }
                    } catch (_: Throwable) {
                        if (!isComplete) failedPartial.add(key)
                    } finally {
                        inFlight.remove(key)
                    }
                }
                return false
            }
        }

        if (canRemote) {
            val rKey = "${t.id}_remote"
            if (!inFlight.add(rKey)) return false
            val remoteUrl = t.thumbUrl
            val durMs = t.durationMs
            image.tag = expectedTag
            pool.execute {
                var entry: ThumbEntry? = null
                try {
                    val rf = diskFile(appCtx, rKey)
                    if (rf.exists() && rf.length() > 0L) {
                        BitmapFactory.decodeFile(rf.path)?.let { entry = ThumbEntry(it, durMs) }
                    }
                    if (entry == null) {
                        val conn = (java.net.URL(remoteUrl).openConnection() as java.net.HttpURLConnection).apply {
                            connectTimeout = 4000
                            readTimeout = 4000
                            instanceFollowRedirects = true
                            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36")
                        }
                        try {
                            if (conn.responseCode in 200..299) {
                                val bytes = conn.inputStream.use { it.readBytes() }
                                if (bytes.isNotEmpty() && bytes.size <= 2 * 1024 * 1024) {
                                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                                    var sample = 1
                                    while (opts.outWidth / sample > 640 || opts.outHeight / sample > 640) sample *= 2
                                    val decOpts = BitmapFactory.Options().apply { inSampleSize = sample }
                                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decOpts)?.let { raw ->
                                        val scaled = downscale(raw, 320)
                                        entry = ThumbEntry(scaled, durMs)
                                        runCatching {
                                            FileOutputStream(rf).use { out ->
                                                scaled.compress(Bitmap.CompressFormat.JPEG, 82, out)
                                            }
                                        }
                                    }
                                }
                            }
                        } finally {
                            conn.disconnect()
                        }
                    }
                    val loaded = entry
                    if (loaded != null) {
                        mem.put(rKey, loaded)
                        main.post {
                            if (image.tag == expectedTag) onReady(loaded)
                        }
                    } else {
                        failedRemote.add(rKey)
                    }
                } catch (_: Throwable) {
                    failedRemote.add(rKey)
                } finally {
                    inFlight.remove(rKey)
                }
            }
        }
        return false
    }

    fun evict(id: Long, context: Context) {
        mem.remove("${id}_done")
        mem.remove("${id}_part")
        mem.remove("${id}_remote")
        failedPartial.remove("${id}_part")
        failedRemote.remove("${id}_remote")
        runCatching {
            val dir = File(context.cacheDir, "thumbs")
            File(dir, "${id}_done.jpg").delete()
            File(dir, "${id}_done.dur").delete()
            File(dir, "${id}_remote.jpg").delete()
        }
    }

    private fun extractVideo(context: Context, uri: Uri, allowMidFrame: Boolean): ThumbEntry? {
        val mmr = MediaMetadataRetriever()
        return try {
            if (uri.scheme == "content") {
                context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    mmr.setDataSource(pfd.fileDescriptor)
                } ?: return null
            } else {
                mmr.setDataSource(uri.path ?: return null)
            }
            val dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val timeUs = if (allowMidFrame && dur > 8000L) minOf(dur * 1000L / 8L, 30_000_000L) else 0L
            val raw = mmr.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: mmr.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: mmr.frameAtTime
                ?: return null
            ThumbEntry(downscale(raw, 320), dur)
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun extractImage(context: Context, uri: Uri): ThumbEntry? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        openUri(context, uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        var sample = 1
        while (opts.outWidth / sample > 560 || opts.outHeight / sample > 560) sample *= 2
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = openUri(context, uri)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) } ?: return null
        return ThumbEntry(downscale(bmp, 280), 0L)
    }

    private fun openUri(context: Context, uri: Uri) =
        if (uri.scheme == "content") context.contentResolver.openInputStream(uri)
        else uri.path?.let { File(it).takeIf(File::exists)?.inputStream() }

    private fun downscale(src: Bitmap, maxW: Int): Bitmap {
        if (src.width <= maxW) return src
        val h = (src.height * (maxW.toFloat() / src.width)).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(src, maxW, h, true)
        if (scaled !== src) src.recycle()
        return scaled
    }
}
