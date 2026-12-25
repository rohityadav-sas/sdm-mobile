package com.sdm.app

import android.net.Uri
import android.os.SystemClock
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.atomic.AtomicReference

open class InvalidResponse(message: String) : IOException(message)
class AuthRejected(val status: Int) : InvalidResponse("HTTP $status")
class Busy(val delay: Long) : IOException("Server busy")

fun httpUrl(value: String): URL {
    val u = URL(value)
    if ((u.protocol != "https" && u.protocol != "http") || u.host.isBlank() || u.userInfo != null ||
        value.any { it <= ' ' || it == '\\' }) throw InvalidResponse("Enter an HTTP or HTTPS link")
    return u
}

data class ContentRange(val start: Long, val end: Long, val size: Long)

private val rangePattern = Regex("""bytes\s+(\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)
fun HttpURLConnection.range(): ContentRange {
    val m = rangePattern.matchEntire(getHeaderField("Content-Range").orEmpty().trim())
    if (m != null) {
        val a = m.groupValues[1].toLongOrNull()
        val b = m.groupValues[2].toLongOrNull()
        val n = m.groupValues[3].toLongOrNull()
        if (a != null && b != null && n != null && a <= b && b < n &&
            (contentLengthLong < 0 || contentLengthLong == b - a + 1)) return ContentRange(a, b + 1, n)
    }
    throw InvalidResponse("Invalid Content-Range")
}

// A 416 only proves that the file is empty with an explicit zero-length range.
internal fun HttpURLConnection.emptyRange() =
    getHeaderField("Content-Range").orEmpty().trim().equals("bytes */0", ignoreCase = true)

private val encodedName = Regex("""(?i)(?:^|;)\s*filename\*\s*=\s*[^']*'[^']*'([^;]+)""")
private val plainName = Regex("(?i)(?:^|;)\\s*filename\\s*=\\s*(?:\"([^\"]+)\"|([^;]+))")
fun HttpURLConnection.fileName(): String {
    val h = getHeaderField("Content-Disposition").orEmpty()
    val encoded = encodedName.find(h)?.groupValues?.get(1)
    val plain = plainName.find(h)?.groupValues
    return safeName(if (encoded != null) Uri.decode(encoded) else
        plain?.get(1)?.ifEmpty { plain[2] }.orEmpty()).ifEmpty { urlName(url.toString()) }
}

val HttpURLConnection.tag: String
    get() = getHeaderField("ETag")?.takeUnless { it.startsWith("W/") }
        ?: getHeaderField("Last-Modified").orEmpty()

private fun parseCompactUtcEpoch(s: String): Long? {
    if (s.length != 16 || s[8] != 'T' || s[15] != 'Z') return null
    val y = s.substring(0, 4).toIntOrNull() ?: return null
    val mo = s.substring(4, 6).toIntOrNull() ?: return null
    val d = s.substring(6, 8).toIntOrNull() ?: return null
    val h = s.substring(9, 11).toIntOrNull() ?: return null
    val mi = s.substring(11, 13).toIntOrNull() ?: return null
    val se = s.substring(13, 15).toIntOrNull() ?: return null
    if (y !in 1970..2100 || mo !in 1..12 || d !in 1..31 || h > 23 || mi > 59 || se > 60) return null
    val yr = if (mo <= 2) y - 1L else y.toLong()
    val era = Math.floorDiv(yr, 400L)
    val yoe = yr - era * 400L
    val doy = (153L * (if (mo > 2) mo - 3 else mo + 9) + 2L) / 5L + d - 1L
    val doe = yoe * 365L + yoe / 4L - yoe / 100L + doy
    val days = era * 146097L + doe - 719468L
    return if (days < 0) null else days * 86400L + h * 3600L + mi * 60L + se
}

// Returns effective remaining seconds for short-lived signed URLs (S3 SigV4, GCS, CloudFront, Akamai).
internal fun urlExpiryRemainingSecs(rawUrl: String, nowEpoch: Long = System.currentTimeMillis() / 1000L): Long? {
    val u = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return null
    val names = runCatching { u.queryParameterNames }.getOrNull() ?: return null
    var amzDate: Long? = null
    var amzExpires: Long? = null
    var googDate: Long? = null
    var googExpires: Long? = null
    var epochExp: Long? = null
    for (k in names) {
        val v = u.getQueryParameter(k)?.trim() ?: continue
        when (k.lowercase()) {
            "x-amz-date" -> amzDate = parseCompactUtcEpoch(v)
            "x-amz-expires" -> amzExpires = v.toLongOrNull()?.takeIf { it > 0 }
            "x-goog-date" -> googDate = parseCompactUtcEpoch(v)
            "x-goog-expires" -> googExpires = v.toLongOrNull()?.takeIf { it > 0 }
            "expires", "exp" -> v.toLongOrNull()?.takeIf { it in 1_500_000_000L..4_102_444_800L }?.let {
                epochExp = if (epochExp == null) it else minOf(epochExp!!, it)
            }
            "hdnts", "hdnea" -> for (tok in v.split('~')) {
                if (tok.startsWith("exp=")) tok.substring(4).toLongOrNull()?.takeIf { it in 1_500_000_000L..4_102_444_800L }?.let {
                    epochExp = if (epochExp == null) it else minOf(epochExp!!, it)
                }
            }
        }
    }
    amzExpires?.let { ttl ->
        val exp = amzDate?.plus(ttl) ?: (nowEpoch + ttl)
        return minOf((exp - nowEpoch).coerceAtLeast(0L), ttl)
    }
    googExpires?.let { ttl ->
        val exp = googDate?.plus(ttl) ?: (nowEpoch + ttl)
        return minOf((exp - nowEpoch).coerceAtLeast(0L), ttl)
    }
    return epochExp?.let { (it - nowEpoch).coerceAtLeast(0L) }
}

// One budget for all transfers. Reserve small reads so limits stay responsive even
// with dozens of connections. Never hold the lock while waiting for the next slot.
object Bandwidth {
    @Volatile var limit = 0L
    private var next = 0L
    private var generation = 0
    @Synchronized fun reset(value: Long) {
        limit = value
        next = 0
        generation++
    }

    fun acquire(count: Int, job: HttpJob) {
        if (limit == 0L) return
        val ticket: Int
        val start: Long
        synchronized(this) {
            if (limit == 0L) return
            ticket = generation
            start = maxOf(next, System.nanoTime())
            next = start + count * 1_000_000_000L / limit
        }
        while (true) {
            job.check()
            val left = (start - System.nanoTime()) / 1_000_000L
            if (left <= 0 || synchronized(this) { ticket != generation }) return
            Thread.sleep(minOf(left, 80))
        }
    }
}

internal fun workerPool(size: Int) = (Executors.newFixedThreadPool(size) as ThreadPoolExecutor).apply {
    setKeepAliveTime(12, TimeUnit.SECONDS)
    allowCoreThreadTimeOut(true)
}

class HttpJob(internal val referrer: String = "", internal val network: android.net.Network? = null) {
    @Volatile var onStatus: ((String) -> Unit)? = null
    fun status(text: String) {
        if (!stopped) onStatus?.invoke(text)
    }
    // Never let a new range, redirect or retry fall back to cellular after Wi-Fi loss.
    private fun connect(url: URL) =
        (network?.openConnection(url) ?: url.openConnection()) as HttpURLConnection

    companion object {
        private val closer = workerPool(16)
    }
    private val children = ConcurrentHashMap.newKeySet<HttpJob>()
    private val failure = AtomicReference<Throwable?>()

    // A failed attempt cancels its siblings, but the parent can still refresh the URL.
    fun <T> attached(child: HttpJob, block: () -> T): T {
        children.add(child)
        try {
            if (stopped) child.cancel(false)
            check()
            return block()
        } finally { children.remove(child) }
    }

    fun fail(cause: Throwable): Throwable {
        if (failure.compareAndSet(null, cause)) cancel(false)
        return failure.get()!!
    }

    fun <T> guarded(block: () -> T): T {
        try {
            check()
            return block()
        } catch (e: Throwable) { throw fail(e) }
    }
    private val open = ConcurrentHashMap.newKeySet<HttpURLConnection>()
    private val cancelHooks = ConcurrentHashMap.newKeySet<() -> Unit>()
    @Volatile var stopped = false
        private set

    @Volatile var paused = false
        private set

    internal fun isUserPause(): Boolean = paused && failure.get() == null

    fun onCancel(action: () -> Unit): () -> Unit {
        cancelHooks.add(action)
        if (stopped) action()
        return { cancelHooks.remove(action) }
    }

    fun cancel(byUser: Boolean = true) {
        val propagatePause = byUser && failure.get() == null
        if (propagatePause) paused = true
        if (stopped) return
        stopped = true
        for (child in children) child.cancel(propagatePause)
        for (hook in cancelHooks) if (cancelHooks.remove(hook)) closer.execute { runCatching { hook() } }
        // Never serialize a whole transfer behind one blocked platform disconnect.
        for (c in open) if (open.remove(c)) closer.execute { runCatching { c.disconnect() } }
    }

    fun check() {
        if (stopped) throw (failure.get() ?: IOException("Paused"))
    }

    fun waitFor(ms: Long) {
        val until = SystemClock.elapsedRealtime() + ms
        do {
            check()
            val left = until - SystemClock.elapsedRealtime()
            if (left <= 0) return
            Thread.sleep(minOf(100L, left))
        } while (true)
    }

    // A fully consumed body returns its connection to Android's keep-alive pool.
    fun consumed(c: HttpURLConnection) {
        c.inputStream.close()
        open.remove(c)
    }

    fun close(c: HttpURLConnection) {
        if (open.remove(c)) c.disconnect()
    }

    fun <T> playerRequest(url: String, configure: (HttpURLConnection) -> Unit, read: (HttpURLConnection) -> T): T {
        check()
        val c = connect(httpUrl(url))
        open.add(c)
        try {
            check()
            c.instanceFollowRedirects = false
            c.connectTimeout = 6000
            c.readTimeout = 8000
            c.useCaches = false
            c.setRequestProperty("User-Agent", PLAYER_AGENT)
            configure(c)
            if (c.responseCode != 200) throw IOException("YouTube HTTP ${c.responseCode}")
            return read(c)
        } finally { close(c) }
    }

    fun get(
        link: String,
        range: String? = null,
        validator: String = "",
        playlist: Boolean = false,
        readTimeoutMs: Int = 15000,
        extraHeaders: Map<String, String> = emptyMap()
    ): HttpURLConnection {
        var target = httpUrl(link)
        for (hop in 0..10) {
            check()
            val c = connect(target)
            open.add(c)
            var handedOff = false
            try {
                check()
                c.connectTimeout = 12000
                c.readTimeout = readTimeoutMs
                c.useCaches = false
                c.instanceFollowRedirects = false
                for ((k, v) in extraHeaders) {
                    if (k.isNotBlank() && v.isNotBlank() &&
                        !k.equals("Accept-Encoding", true) &&
                        !k.equals("Range", true) &&
                        !k.equals("If-Range", true) &&
                        !k.equals("Host", true)
                    ) {
                        c.setRequestProperty(k, v)
                    }
                }
                if (!playlist) c.setRequestProperty("Accept-Encoding", "identity")
                if ((target.host.endsWith(".googlevideo.com") || target.host == "manifest.googlevideo.com") &&
                    extraHeaders.keys.none { it.equals("User-Agent", true) }
                ) {
                    c.setRequestProperty("User-Agent", activePlayerAgent)
                }
                if (referrer.isNotEmpty()) {
                    val origin = URL(referrer)
                    val sameAuthority = origin.protocol == target.protocol && origin.authority == target.authority
                    val baseHost = origin.host.lowercase().removePrefix("www.")
                    val targetHost = target.host.lowercase()
                    val sameSite = baseHost.isNotEmpty() && (targetHost == baseHost || targetHost.endsWith(".$baseHost"))
                    if (sameAuthority) {
                        c.setRequestProperty("Referer", referrer)
                        c.setRequestProperty("Origin", "${origin.protocol}://${origin.authority}")
                        android.webkit.CookieManager.getInstance().getCookie(target.toString())?.let { c.setRequestProperty("Cookie", it) }
                    } else if (sameSite) {
                        c.setRequestProperty("Referer", "${origin.protocol}://${origin.authority}/")
                        c.setRequestProperty("Origin", "${origin.protocol}://${origin.authority}")
                    } else if (target.protocol == "https") {
                        c.setRequestProperty("Referer", "${origin.protocol}://${origin.authority}/")
                    }
                }
                if (range != null) c.setRequestProperty("Range", "bytes=$range")
                if (validator.isNotEmpty()) c.setRequestProperty("If-Range", validator)
                when (val status = c.responseCode) {
                    301, 302, 303, 307, 308 -> {
                        val location = c.getHeaderField("Location") ?: throw InvalidResponse("Missing redirect location")
                        target = httpUrl(URL(target, location).toString())
                    }
                    429, 503 -> throw Busy((c.getHeaderField("Retry-After")?.toLongOrNull() ?: 1).coerceIn(1, 30) * 1000)
                    200, 206, 416 -> {
                        if (c.contentEncoding?.equals("identity", true) == false) throw InvalidResponse("Unexpected content encoding")
                        handedOff = true
                        return c
                    }
                    in 500..599, 408 -> throw IOException("HTTP $status")
                    401, 403, 410 -> throw AuthRejected(status)
                    else -> throw InvalidResponse("HTTP $status")
                }
            } finally {
                if (!handedOff) close(c)
            }
        }
        throw InvalidResponse("Too many redirects")
    }

    fun <T> retry(times: Int = 4, block: () -> T): T {
        var failures = 0
        while (true) {
            check()
            try {
                return block()
            } catch (e: IOException) {
                if (stopped || e is InvalidResponse || ++failures >= times) throw e
                waitFor(if (e is Busy) e.delay else minOf(5000L, 250L shl minOf(failures, 5)))
            }
        }
    }
}
