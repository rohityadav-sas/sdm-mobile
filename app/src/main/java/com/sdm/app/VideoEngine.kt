package com.sdm.app

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.SystemClock
import android.system.Os
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import com.yausername.youtubedl_android.YoutubeDL
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal fun Transfer.usesVideoDir() = stream.startsWith("yt:") || stream.startsWith("ytdlp:")

// Lazily initialized only when yt-dlp is actually needed, so cold launch and direct
// downloads never unpack Python or touch youtubedl-android.
// Native Android MediaMuxer replaces the 35 MB FFmpeg library for merging split tracks.
object VideoEngine {
    internal const val BUNDLED_VERSION = "2025.11.12"
    private const val CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L
    private const val FAIL_BACKOFF_MS = 15L * 60L * 1000L
    private const val RETRY_MIN_GAP_MS = 5L * 60L * 1000L
    private const val MIN_BINARY_BYTES = 500_000L
    private val tagInUrl = Regex("""/releases/tag/([A-Za-z0-9][A-Za-z0-9._-]{0,40})""")
    private val validTag = Regex("""^[A-Za-z0-9][A-Za-z0-9._-]{0,40}$""")
    private val progressPct = Regex("""\[download]\s+([\d.]+)%""")
    private val fragPattern = Regex("""\(frag\s+(\d+)/(\d+)\)""", RegexOption.IGNORE_CASE)
    private val zipappMain = (
        "#!/usr/bin/env python3\n" +
        "import sys, os.path\n" +
        "if __package__ is None and not getattr(sys, 'frozen', False):\n" +
        "    path = os.path.realpath(os.path.abspath(__file__))\n" +
        "    sys.path.insert(0, os.path.dirname(os.path.dirname(path)))\n" +
        "import yt_dlp\n" +
        "if __name__ == '__main__':\n" +
        "    yt_dlp.main()\n"
    ).toByteArray(Charsets.UTF_8)

    @Volatile private var ready = false
    @Volatile internal var browserUsed = false
    private val lock = Any()
    private val updateLock = Any()
    private val unpackLock = Any()
    private val bgUpdateRunning = AtomicBoolean(false)
    private const val VIDEO_CACHE_TTL_MS = 10L * 60L * 1000L
    private const val VIDEO_CACHE_MAX = 16
    private val videoCache = LinkedHashMap<String, Video>(VIDEO_CACHE_MAX, 0.75f, true)

    private fun cachedVideo(url: String): Video? = synchronized(videoCache) {
        val key = url.trim()
        val hit = videoCache[key] ?: return null
        if (SystemClock.elapsedRealtime() - hit.created > VIDEO_CACHE_TTL_MS) {
            videoCache.remove(key)
            return null
        }
        hit
    }

    private fun cacheVideo(url: String, video: Video) = synchronized(videoCache) {
        val key = url.trim()
        videoCache[key] = video
        while (videoCache.size > VIDEO_CACHE_MAX) {
            val eldest = videoCache.entries.firstOrNull()?.key ?: break
            videoCache.remove(eldest)
        }
    }

    private fun evictVideo(url: String) = synchronized(videoCache) {
        videoCache.remove(url.trim())
    }

    private fun isDirectMediaUrl(raw: String): Boolean {
        if (raw.isBlank() || (!raw.startsWith("http://") && !raw.startsWith("https://"))) return false
        val path = runCatching { android.net.Uri.parse(raw).path?.lowercase().orEmpty() }.getOrDefault("")
        return !path.endsWith(".m3u8") && !path.endsWith(".mpd") &&
            "/api/manifest/hls" !in path && "/api/manifest/dash" !in path && "hls_playlist" !in path
    }

    internal data class UpdateResult(val updated: Boolean, val version: String, val message: String)
    private data class PypiRelease(val version: String, val wheelUrl: String, val sha256: String)
    private data class PyResult(val exitCode: Int, val out: String, val err: String)

    fun ensureInit(context: Context, onStatus: ((String) -> Unit)? = null) {
        if (ready) return
        synchronized(lock) {
            if (ready) return
            onStatus?.invoke("Preparing video runtime…")
            YoutubeDL.getInstance().init(context.applicationContext)
            ensureUnpacked(context.applicationContext, onStatus)
            ready = true
        }
    }

    private fun ytdlpBaseDir(context: Context) = File(context.noBackupFilesDir, "youtubedl-android")
    private fun ytdlpZipapp(context: Context) = File(ytdlpBaseDir(context), "yt-dlp/yt-dlp")
    private fun ytdlpUnpackedDir(context: Context) = File(ytdlpBaseDir(context), "yt-dlp-dir")

    // Running yt-dlp from an unpacked directory with a persistent pycache lets Python
    // reuse compiled .pyc bytecode instead of inflating & reparsing ~900 files on every call.
    private fun ensureUnpacked(context: Context, onStatus: ((String) -> Unit)? = null): File = synchronized(unpackLock) {
        val zipapp = ytdlpZipapp(context)
        val outDir = ytdlpUnpackedDir(context)
        val stamp = File(outDir, ".stamp")
        val want = "${zipapp.length()}:${zipapp.lastModified()}"
        if (zipapp.isFile && stamp.isFile && runCatching { stamp.readText() }.getOrNull() == want && File(outDir, "__main__.py").isFile) {
            return@synchronized outDir
        }
        if (!zipapp.isFile) return@synchronized zipapp
        onStatus?.invoke("Optimizing video extractor…")
        val tmpDir = File(ytdlpBaseDir(context), "yt-dlp-dir.tmp")
        tmpDir.deleteRecursively()
        tmpDir.mkdirs()
        val buf = ByteArray(32 * 1024)
        val skip = zipapp.inputStream().use { findZipOffset(it) }
        if (skip < 0L) return@synchronized zipapp
        val canonical = tmpDir.canonicalPath + File.separator
        zipapp.inputStream().use { inp ->
            var left = skip
            while (left > 0L) {
                val skipped = inp.skip(left)
                if (skipped <= 0L) break
                left -= skipped
            }
            ZipInputStream(BufferedInputStream(inp, 32 * 1024)).use { zin ->
                while (true) {
                    val e = zin.nextEntry ?: break
                    if (!e.isDirectory) {
                        val dest = File(tmpDir, e.name)
                        if (dest.canonicalPath.startsWith(canonical)) {
                            dest.parentFile?.mkdirs()
                            dest.outputStream().use { out ->
                                while (true) {
                                    val n = zin.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                }
                            }
                        }
                    }
                    zin.closeEntry()
                }
            }
        }
        File(tmpDir, ".stamp").writeText(want)
        outDir.deleteRecursively()
        if (!tmpDir.renameTo(outDir)) {
            tmpDir.copyRecursively(outDir, overwrite = true)
            tmpDir.deleteRecursively()
        }
        outDir
    }

    fun cachedVersion(context: Context): String {
        val saved = context.getSharedPreferences("sdm", Context.MODE_PRIVATE).getString("ytdlp_ver", "").orEmpty()
        if (saved.isNotBlank()) return saved
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return BUNDLED_VERSION
        val libVer = runCatching { YoutubeDL.getInstance().version(context) }.getOrNull().orEmpty()
        return libVer.ifBlank { BUNDLED_VERSION }
    }

    private fun fetchPypiRelease(): PypiRelease {
        val conn = (URL("https://pypi.org/pypi/yt-dlp/json").openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 10_000
            setRequestProperty("User-Agent", "SDM-Android")
            setRequestProperty("Accept", "application/json")
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("PyPI returned HTTP $code")
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val version = json.optJSONObject("info")?.optString("version")?.trim().orEmpty()
            if (!validTag.matches(version)) throw IOException("Invalid yt-dlp version")
            val urls = json.optJSONArray("urls") ?: throw IOException("Missing PyPI files")
            var wheelUrl = ""
            var sha256 = ""
            for (i in 0 until urls.length()) {
                val u = urls.optJSONObject(i) ?: continue
                if (u.optString("packagetype") == "bdist_wheel" && u.optString("filename").endsWith(".whl")) {
                    wheelUrl = u.optString("url").trim()
                    sha256 = u.optJSONObject("digests")?.optString("sha256")?.trim().orEmpty()
                    break
                }
            }
            if (wheelUrl.isEmpty()) throw IOException("Missing yt-dlp wheel")
            PypiRelease(version, wheelUrl, sha256)
        } finally {
            conn.disconnect()
        }
    }

    private fun latestGithubTag(): String {
        // Prefer GitHub's releases/latest redirect (no API rate limit); fall back to the REST API.
        val redirect = runCatching {
            val conn = (URL("https://github.com/yt-dlp/yt-dlp/releases/latest").openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = "HEAD"
                connectTimeout = 6_000
                readTimeout = 8_000
                setRequestProperty("User-Agent", "SDM-Android")
            }
            try {
                conn.responseCode
                val loc = conn.getHeaderField("Location").orEmpty()
                tagInUrl.find(loc)?.groupValues?.get(1).orEmpty()
            } finally {
                conn.disconnect()
            }
        }.getOrDefault("")
        if (validTag.matches(redirect)) return redirect

        val conn = (URL("https://api.github.com/repos/yt-dlp/yt-dlp/releases/latest").openConnection() as HttpURLConnection).apply {
            connectTimeout = 6_000
            readTimeout = 8_000
            setRequestProperty("User-Agent", "SDM-Android")
            setRequestProperty("Accept", "application/vnd.github+json")
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("GitHub returned HTTP $code")
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val tag = JSONObject(body).optString("tag_name").trim()
            if (!validTag.matches(tag)) throw IOException("Invalid yt-dlp release tag")
            tag
        } finally {
            conn.disconnect()
        }
    }

    private fun openFollowingRedirects(startUrl: String, connectMs: Int = 6_000, readMs: Int = 10_000): HttpURLConnection {
        var current = startUrl
        repeat(6) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = connectMs
                readTimeout = readMs
                setRequestProperty("User-Agent", "SDM-Android")
            }
            val code = conn.responseCode
            if (code in 301..303 || code == 307 || code == 308) {
                val loc = conn.getHeaderField("Location") ?: run {
                    conn.disconnect()
                    throw IOException("Missing redirect location")
                }
                conn.disconnect()
                current = URL(URL(current), loc).toString()
            } else {
                if (code !in 200..299) {
                    conn.disconnect()
                    throw IOException("Download failed (HTTP $code)")
                }
                return conn
            }
        }
        throw IOException("Too many redirects")
    }

    private fun streamToFile(
        url: String,
        dest: File,
        tag: String,
        job: HttpJob?,
        onStatus: ((String) -> Unit)?,
        connectMs: Int,
        readMs: Int
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val conn = openFollowingRedirects(url, connectMs, readMs)
        try {
            val total = conn.contentLengthLong
            var received = 0L
            var lastEmit = 0L
            conn.inputStream.use { input ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        job?.check()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        received += n
                        val t = SystemClock.elapsedRealtime()
                        if (t - lastEmit >= 120L) {
                            lastEmit = t
                            val label = if (total > 0L) {
                                val pct = ((received * 100L) / total).coerceIn(0L, 100L)
                                "Downloading yt-dlp $tag · $pct% (${size(received)} / ${size(total)})…"
                            } else {
                                "Downloading yt-dlp $tag · ${size(received)}…"
                            }
                            onStatus?.invoke(label)
                        }
                    }
                    out.fd.sync()
                }
            }
        } finally {
            conn.disconnect()
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    // Repack the official PyPI wheel into an executable zipapp while preserving yt_dlp_ejs
    // from the existing zipapp so QuickJS YouTube challenge solving stays intact.
    private fun repackWheelToZipapp(wheel: File, existingZipapp: File, outZipapp: File, job: HttpJob?) {
        val buf = ByteArray(32 * 1024)
        outZipapp.outputStream().use { raw ->
            raw.write("#!/usr/bin/env python3\n".toByteArray(Charsets.UTF_8))
            val bos = BufferedOutputStream(raw, 32 * 1024)
            val zout = ZipOutputStream(bos)
            zout.setLevel(Deflater.BEST_SPEED)
            val written = HashSet<String>()
            zout.putNextEntry(ZipEntry("__main__.py"))
            zout.write(zipappMain)
            zout.closeEntry()
            written.add("__main__.py")

            ZipInputStream(BufferedInputStream(wheel.inputStream(), 32 * 1024)).use { zin ->
                while (true) {
                    job?.check()
                    val e = zin.nextEntry ?: break
                    if (!e.isDirectory && e.name.startsWith("yt_dlp/") && written.add(e.name)) {
                        zout.putNextEntry(ZipEntry(e.name))
                        while (true) {
                            val n = zin.read(buf)
                            if (n < 0) break
                            zout.write(buf, 0, n)
                        }
                        zout.closeEntry()
                    }
                    zin.closeEntry()
                }
            }

            if (existingZipapp.isFile) {
                val skip = existingZipapp.inputStream().use { findZipOffset(it) }
                if (skip >= 0L) {
                    existingZipapp.inputStream().use { inp ->
                        var left = skip
                        while (left > 0L) {
                            val skipped = inp.skip(left)
                            if (skipped <= 0L) break
                            left -= skipped
                        }
                        ZipInputStream(BufferedInputStream(inp, 32 * 1024)).use { zin ->
                            while (true) {
                                job?.check()
                                val e = zin.nextEntry ?: break
                                if (!e.isDirectory && e.name.startsWith("yt_dlp_ejs/") && written.add(e.name)) {
                                    zout.putNextEntry(ZipEntry(e.name))
                                    while (true) {
                                        val n = zin.read(buf)
                                        if (n < 0) break
                                        zout.write(buf, 0, n)
                                    }
                                    zout.closeEntry()
                                }
                                zin.closeEntry()
                            }
                        }
                    }
                }
            }
            zout.finish()
            bos.flush()
            raw.fd.sync()
        }
    }

    private fun findZipOffset(inp: java.io.InputStream): Long {
        val magic = byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4)
        val scan = ByteArray(1024)
        val n = inp.read(scan)
        if (n < 4) return -1L
        for (i in 0..(n - 4)) {
            if (scan[i] == magic[0] && scan[i + 1] == magic[1] && scan[i + 2] == magic[2] && scan[i + 3] == magic[3]) {
                return i.toLong()
            }
        }
        return -1L
    }

    private fun markInstalled(context: Context, tag: String, now: Long) {
        val app = context.applicationContext
        app.getSharedPreferences("youtubedl-android", Context.MODE_PRIVATE).edit()
            .putString("dlpVersion", tag)
            .putString("dlpVersionName", "yt-dlp $tag")
            .apply()
        app.getSharedPreferences("sdm", Context.MODE_PRIVATE).edit()
            .putString("ytdlp_ver", tag)
            .putLong("ytdlp_checked_at", now)
            .remove("ytdlp_retry_after")
            .apply()
    }

    private fun validateZipapp(file: File) {
        if (file.length() < MIN_BINARY_BYTES) throw IOException("Downloaded yt-dlp file is incomplete")
        val header = ByteArray(4)
        val read = file.inputStream().use { it.read(header) }
        val isShebang = read >= 2 && header[0] == '#'.code.toByte() && header[1] == '!'.code.toByte()
        val isZip = read >= 4 && header[0] == 'P'.code.toByte() && header[1] == 'K'.code.toByte() &&
            header[2] == 3.toByte() && header[3] == 4.toByte()
        if (!isShebang && !isZip) throw IOException("Downloaded yt-dlp file is invalid")
    }

    private fun updateInternal(
        context: Context,
        job: HttpJob?,
        onStatus: ((String) -> Unit)?
    ): UpdateResult = synchronized(updateLock) {
        val app = context.applicationContext
        ensureInit(app, onStatus)
        val current = cachedVersion(app)
        onStatus?.invoke("Checking for yt-dlp updates…")
        job?.check()
        val now = System.currentTimeMillis()
        val targetDir = File(File(app.noBackupFilesDir, "youtubedl-android"), "yt-dlp")
        val target = File(targetDir, "yt-dlp")
        if (!targetDir.isDirectory && !targetDir.mkdirs()) {
            throw IOException("Cannot prepare yt-dlp folder")
        }

        var pypiError: Throwable? = null
        val pypi = runCatching { fetchPypiRelease() }.onFailure {
            job?.check()
            pypiError = it
        }.getOrNull()
        val tag = pypi?.version ?: latestGithubTag()
        if (tag == current && target.isFile && target.length() >= MIN_BINARY_BYTES) {
            markInstalled(app, tag, now)
            return UpdateResult(false, tag, "yt-dlp $tag is up to date")
        }

        val tmp = File(targetDir, "yt-dlp.tmp")
        val wheel = File(targetDir, "yt-dlp.whl")
        onStatus?.invoke("Updating yt-dlp ($current → $tag)…")
        try {
            var installed = false
            if (pypi != null) {
                try {
                    val gotSha = streamToFile(pypi.wheelUrl, wheel, tag, job, onStatus, 8_000, 15_000)
                    if (pypi.sha256.isNotEmpty() && !gotSha.equals(pypi.sha256, ignoreCase = true)) {
                        throw IOException("yt-dlp checksum mismatch")
                    }
                    onStatus?.invoke("Installing yt-dlp $tag…")
                    repackWheelToZipapp(wheel, target, tmp, job)
                    validateZipapp(tmp)
                    installed = true
                } catch (e: Exception) {
                    job?.check()
                    pypiError = e
                    wheel.delete()
                    tmp.delete()
                }
            }
            if (!installed) {
                // Fallback: GitHub release zipapp with short timeouts so blocked CDNs fail fast.
                onStatus?.invoke("Trying GitHub mirror for $tag…")
                try {
                    streamToFile("https://github.com/yt-dlp/yt-dlp/releases/download/$tag/yt-dlp", tmp, tag, job, onStatus, 6_000, 8_000)
                    validateZipapp(tmp)
                } catch (e: Exception) {
                    if (pypiError != null) {
                        throw IOException("PyPI: ${pypiError!!.javaClass.simpleName}: ${pypiError!!.message}; GitHub: ${e.javaClass.simpleName}: ${e.message}", e)
                    }
                    throw e
                }
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            target.setExecutable(true, false)
        } finally {
            wheel.delete()
            tmp.delete()
        }

        markInstalled(app, tag, now)
        ensureUnpacked(app, onStatus)
        return UpdateResult(true, tag, "Updated yt-dlp to $tag")
    }

    fun update(context: Context, onStatus: ((String) -> Unit)? = null): String =
        updateInternal(context, null, onStatus).message

    internal fun shouldRetryWithUpdate(raw: String?): Boolean {
        val lower = raw.orEmpty().lowercase()
        return "login required" in lower || "rate-limit" in lower || "cookies" in lower ||
            "sign in" in lower || "unable to extract" in lower || "unsupported url" in lower ||
            "requested content is not available" in lower || "403" in lower || "429" in lower
    }

    // Never block format inspection or download start with a network update check.
    // Run due updates silently on a low-priority daemon thread after work succeeds.
    private fun scheduleBackgroundUpdate(context: Context) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences("sdm", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now < prefs.getLong("ytdlp_retry_after", 0L)) return
        val lastChecked = prefs.getLong("ytdlp_checked_at", 0L)
        val installed = cachedVersion(app)
        val needsUpdate = lastChecked == 0L || installed == BUNDLED_VERSION || (now - lastChecked) > CHECK_INTERVAL_MS
        if (!needsUpdate || !bgUpdateRunning.compareAndSet(false, true)) return
        Thread {
            try {
                updateInternal(app, null, null)
            } catch (_: Exception) {
                prefs.edit().putLong("ytdlp_retry_after", System.currentTimeMillis() + FAIL_BACKOFF_MS).apply()
            } finally {
                bgUpdateRunning.set(false)
            }
        }.apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
    }

    // Strip raw yt-dlp CLI flags and GitHub FAQ URLs into concise user-facing guidance.
    internal fun friendlyError(raw: String?): String {
        val text = raw.orEmpty().trim()
        if (text.isEmpty()) return "Could not load video details."
        val lower = text.lowercase()
        return when {
            "login required" in lower || "cookies" in lower || "sign in" in lower || "rate-limit" in lower || "429" in lower ->
                "Login required or rate-limited. Open this link in Browser, sign in, and try again."
            "private video" in lower || "video unavailable" in lower || "has been removed" in lower || "not available" in lower ->
                "This content is private or unavailable."
            "geo" in lower || "country" in lower || "region" in lower ->
                "This content isn't available in your region."
            "drm" in lower -> "DRM-protected streams aren't supported."
            "live" in lower -> "Live streams aren't supported."
            "unsupported url" in lower -> "This link isn't supported yet. Try opening it in Browser."
            "unexpected_eof_while_reading" in lower || "eof occurred in violation of protocol" in lower || "sslerror" in lower ->
                "Secure connection was reset by the server. Tap retry."
            "timed out" in lower || "timeout" in lower || "unable to resolve" in lower || "network" in lower ->
                "Connection failed. Check your internet and retry."
            else -> text
                .replace(Regex("""^ERROR:\s*(\[[^\]]+]\s*[^:]+:\s*)?"""), "")
                .replace(Regex("""\s*See\s+https://github\.com/yt-dlp/\S+.*$""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""\s*Use\s+--cookies\S*.*$""", RegexOption.IGNORE_CASE), "")
                .trim()
                .ifBlank { "Could not load video details." }
                .take(180)
        }
    }

    // Match desktop SDM's live stderr extraction step wording.
    internal fun stepFromStderr(line: String): String? {
        val l = line.trim()
        if (l.isEmpty() || l.startsWith("[debug]") || l.startsWith("ERROR:")) return null
        val low = l.lowercase()
        return when {
            "retrying (" in low -> "Retrying connection…"
            "extracting url:" in low -> "Resolving video link…"
            "setting up session" in low -> "Setting up session…"
            "checking post accessibility" in low -> "Checking post accessibility…"
            "extracting cookies" in low -> "Reading browser cookies…"
            "downloading webpage" in low -> "Fetching video page…"
            "downloading json metadata" in low || "player api json" in low || "api json" in low || "client config" in low -> "Fetching video metadata…"
            "downloading player " in low -> "Fetching stream script…"
            "solving js challenges" in low || "[jsc:" in low -> "Solving stream signature…"
            "downloading m3u8 information" in low || "downloading mpd manifest" in low -> "Reading stream manifest…"
            "downloading subtitle" in low || "subtitles" in low -> "Fetching subtitles…"
            "downloading 1 format" in low || "downloading format" in low -> "Preparing streams…"
            else -> null
        }
    }

    private fun baseArgs(context: Context, url: String, includeJsRuntime: Boolean): MutableList<String> {
        val args = mutableListOf(
            "--no-config",
            "--no-playlist",
            "--no-warnings",
            "--no-mtime",
            "--no-cache-dir",
            "--extractor-retries", "4",
            "--socket-timeout", "15"
        )
        if (includeJsRuntime) {
            val qjs = File(context.applicationInfo.nativeLibraryDir, "libqjs.so")
            if (qjs.isFile) {
                args.add("--js-runtimes")
                args.add("quickjs:${qjs.absolutePath}")
            }
        }
        // Only touch CookieManager if the user actually opened Browser — avoids loading
        // Chromium's ~150 MB libwebviewchromium.so on cold shared links.
        if (browserUsed && !youtubeLink(url)) {
            val cookie = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
            if (!cookie.isNullOrBlank()) {
                args.add("--add-header")
                args.add("Cookie:$cookie")
            }
        }
        return args
    }

    // Run libpython.so directly so stderr streams live phase updates (which
    // youtubedl-android's StreamGobbler swallows) and Python reuses cached .pyc files.
    private fun runPython(
        context: Context,
        args: List<String>,
        job: HttpJob,
        onStdoutLine: ((String) -> Unit)? = null,
        onStderrLine: ((String) -> Unit)? = null
    ): PyResult {
        val app = context.applicationContext
        val libPython = File(app.applicationInfo.nativeLibraryDir, "libpython.so")
        val base = ytdlpBaseDir(app)
        val pythonPkg = File(base, "packages/python")
        val entry = ensureUnpacked(app)
        val pycache = File(base, "pycache").apply { mkdirs() }

        val cmd = ArrayList<String>(args.size + 2)
        cmd.add(libPython.absolutePath)
        cmd.add(entry.absolutePath)
        cmd.addAll(args)

        val pb = ProcessBuilder(cmd).redirectErrorStream(false)
        pb.environment().apply {
            put("LD_LIBRARY_PATH", "${pythonPkg.absolutePath}/usr/lib")
            put("SSL_CERT_FILE", "${pythonPkg.absolutePath}/usr/etc/tls/cert.pem")
            put("PYTHONHOME", "${pythonPkg.absolutePath}/usr")
            put("PYTHONPYCACHEPREFIX", pycache.absolutePath)
            put("PYTHONDONTWRITEBYTECODE", "0")
            put("PYTHONUNBUFFERED", "1")
            put("HOME", app.cacheDir.absolutePath)
            put("TMPDIR", app.cacheDir.absolutePath)
            put("PATH", "${System.getenv("PATH").orEmpty()}:${pythonPkg.absolutePath}/usr/bin")
        }

        job.check()
        val proc = pb.start()
        val killed = AtomicBoolean(false)
        val detach = job.onCancel {
            killed.set(true)
            proc.destroy()
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                Thread {
                    runCatching { Thread.sleep(250); if (proc.isAlive) proc.destroyForcibly() }
                }.apply { isDaemon = true; start() }
            }
        }
        val outBuf = StringBuilder()
        val errBuf = StringBuilder()
        val outThread = Thread {
            runCatching {
                BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8), 16 * 1024).use { r ->
                    while (true) {
                        val line = r.readLine() ?: break
                        if (onStdoutLine != null) onStdoutLine(line)
                        if (outBuf.length < 4 * 1024 * 1024) {
                            if (outBuf.isNotEmpty()) outBuf.append('\n')
                            outBuf.append(line)
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        val errThread = Thread {
            runCatching {
                BufferedReader(InputStreamReader(proc.errorStream, Charsets.UTF_8), 8 * 1024).use { r ->
                    while (true) {
                        val line = r.readLine() ?: break
                        if (onStderrLine != null) onStderrLine(line)
                        if (errBuf.length < 128 * 1024) {
                            if (errBuf.isNotEmpty()) errBuf.append('\n')
                            errBuf.append(line)
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val code = proc.waitFor()
            outThread.join(2000)
            errThread.join(2000)
            if (killed.get()) {
                job.check()
                throw IOException("Paused")
            }
            return PyResult(code, outBuf.toString(), errBuf.toString())
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            proc.destroy()
            job.check()
            throw IOException("Interrupted", e)
        } finally {
            detach()
        }
    }

    internal fun versionViaPython(context: Context): String {
        ensureInit(context)
        return runPython(context, listOf("--version"), HttpJob()).out.trim()
    }

    internal fun inspect(context: Context, url: String, job: HttpJob, forceRefresh: Boolean = false): Video {
        if (!forceRefresh) cachedVideo(url)?.let { return it }
        ensureInit(context) { job.status(it) }
        val host = runCatching { httpUrl(url).host.removePrefix("www.") }.getOrDefault("site")
        val isYt = youtubeLink(url)
        var triedReactiveUpdate = false
        var sslRetries = 0
        while (true) {
            job.status("Starting video extractor…")
            val args = baseArgs(context, url, includeJsRuntime = isYt).apply {
                add("-J")
                add("--skip-download")
                add("--no-progress")
                add("-v")
                add("--")
                add(url)
            }
            var lastStep = ""
            val res = runPython(context, args, job, onStderrLine = { line ->
                val step = stepFromStderr(line)
                if (step != null && step != lastStep) {
                    lastStep = step
                    job.status(step)
                }
            })
            val stdout = res.out.trim()
            if (stdout.isEmpty() || stdout == "null" || (res.exitCode != 0 && !stdout.startsWith("{"))) {
                val rawErr = res.err.lines().lastOrNull { it.startsWith("ERROR:") }
                    ?: res.err.lines().lastOrNull { it.isNotBlank() && !it.startsWith("[debug]") }
                if (sslRetries < 2 && isTransientNetworkError(rawErr)) {
                    sslRetries++
                    job.status("Connection reset — retrying $host…")
                    job.waitFor(400L * sslRetries)
                    continue
                }
                if (!triedReactiveUpdate && shouldRetryWithUpdate(rawErr)) {
                    triedReactiveUpdate = true
                    val prefs = context.applicationContext.getSharedPreferences("sdm", Context.MODE_PRIVATE)
                    val lastChecked = prefs.getLong("ytdlp_checked_at", 0L)
                    if (System.currentTimeMillis() - lastChecked > RETRY_MIN_GAP_MS) {
                        val updated = runCatching {
                            job.status("Checking for newer yt-dlp…")
                            updateInternal(context, job) { job.status(it) }
                        }.onFailure { job.check() }.getOrNull()
                        if (updated?.updated == true) {
                            job.status("Updated to ${updated.version} — retrying $host…")
                            continue
                        }
                    }
                }
                throw InvalidResponse(friendlyError(rawErr))
            }
            job.status("Parsing video formats…")
            val json = runCatching { JSONObject(stdout) }.getOrElse {
                throw InvalidResponse("Could not read video metadata")
            }
            return parseVideoJson(url, json).also {
                cacheVideo(url, it)
                scheduleBackgroundUpdate(context)
            }
        }
    }

    private data class CachedProbe(val bytes: Long, val exact: Boolean, val atMs: Long)
    private val probeCache = ConcurrentHashMap<String, CachedProbe>()
    private const val PROBE_CACHE_TTL_MS = 5 * 60 * 1000L

    private fun openProbeConn(
        rawUrl: String, method: String, headers: Map<String, String>, range: String?, timeoutMs: Int
    ): HttpURLConnection {
        var current = httpUrl(rawUrl)
        for (hop in 0..5) {
            val conn = (current.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                useCaches = false
                requestMethod = method
                for ((k, v) in headers) {
                    if (k.isNotBlank() && v.isNotBlank() && !k.equals("Accept-Encoding", true)) {
                        setRequestProperty(k, v)
                    }
                }
                if (headers.keys.none { it.equals("User-Agent", true) }) {
                    setRequestProperty("User-Agent", activePlayerAgent)
                }
                setRequestProperty("Accept-Encoding", "identity")
                if (range != null) setRequestProperty("Range", "bytes=$range")
            }
            val code = conn.responseCode
            if (code in intArrayOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IOException("Missing redirect location")
                current = httpUrl(URL(current, loc).toString())
                continue
            }
            return conn
        }
        throw IOException("Too many redirects")
    }

    internal fun probeContentLength(url: String, headers: Map<String, String>, job: HttpJob): Long {
        if (url.isBlank()) return -1L
        val path = runCatching { android.net.Uri.parse(url).path?.lowercase().orEmpty() }.getOrDefault("")
        if (path.endsWith(".m3u8") || path.endsWith(".mpd") || "/api/manifest/hls" in path) return -1L
        return probeDirectLength(url, headers, job)
    }

    private fun probeDirectLength(url: String, headers: Map<String, String>, job: HttpJob, timeoutMs: Int = 3_500): Long {
        for (rangeProbe in listOf(false, true)) {
            job.check()
            val len = runCatching {
                val conn = openProbeConn(url, if (rangeProbe) "GET" else "HEAD", headers, if (rangeProbe) "0-0" else null, timeoutMs)
                val unhook = job.onCancel { runCatching { conn.disconnect() } }
                try {
                    when (conn.responseCode) {
                        206 -> conn.range().size
                        200 -> conn.contentLengthLong
                        else -> -1L
                    }
                } finally {
                    unhook()
                    conn.disconnect()
                }
            }.getOrDefault(-1L)
            if (len > 0L) return len
        }
        return -1L
    }

    private fun probeHeadOnly(url: String, headers: Map<String, String>, job: HttpJob, timeoutMs: Int = 2_200): Long {
        job.check()
        return runCatching {
            val conn = openProbeConn(url, "HEAD", headers, null, timeoutMs)
            val unhook = job.onCancel { runCatching { conn.disconnect() } }
            try {
                if (conn.responseCode in 200..299) conn.contentLengthLong else -1L
            } finally {
                unhook()
                conn.disconnect()
            }
        }.getOrDefault(-1L)
    }

    // Mirrors desktop SDM's probe_hls_stream_size_with_opts:
    // 1) 0-RTT YouTube /clen/ scan while streaming the first playlist lines (~100 ms, exact).
    // 2) Master -> best variant hop (up to 2 hops) resolving relative URIs against final redirected URL.
    // 3) 0-RTT #EXT-X-BYTERANGE sum when every segment declares a byte length (exact).
    // 4) 1-RTT 5-anchor HEAD/Range sampling with #EXTINF duration weighting (~1.5 s soft budget).
    // 5) Master BANDWIDTH * totalSecs / 8 fallback when segments reject HEAD/Range.
    internal fun probeHlsSize(m3u8Url: String, headers: Map<String, String>, job: HttpJob): Pair<Long, Boolean>? {
        var curUrl = m3u8Url
        var masterBw = 0L
        for (hop in 0 until 2) {
            job.check()
            var finalUrl = curUrl
            var clenHit = -1L
            val lines = ArrayList<String>(128)
            val ok = runCatching {
                val conn = openProbeConn(curUrl, "GET", headers, null, 3_500)
                val unhook = job.onCancel { runCatching { conn.disconnect() } }
                try {
                    if (conn.responseCode !in 200..299) return@runCatching false
                    finalUrl = conn.url.toString()
                    val base = URL(finalUrl)
                    var checkedFirstSeg = false
                    var totalChars = 0
                    BufferedReader(InputStreamReader(conn.inputStream)).use { reader ->
                        while (totalChars < 1024 * 1024) {
                            job.check()
                            val raw = reader.readLine() ?: break
                            totalChars += raw.length + 1
                            val trimmed = raw.trim()
                            lines.add(trimmed)
                            if (!checkedFirstSeg && trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                                checkedFirstSeg = true
                                val resolved = runCatching { URL(base, trimmed).toString() }.getOrDefault(trimmed)
                                val clen = youtubeClen(resolved)
                                if (clen != null && clen > 0L) {
                                    clenHit = clen
                                    break
                                }
                            }
                        }
                    }
                    true
                } finally {
                    unhook()
                    conn.disconnect()
                }
            }.getOrDefault(false)
            if (clenHit > 0L) return clenHit to true
            if (!ok || lines.isEmpty()) return null

            val base = runCatching { URL(finalUrl) }.getOrNull() ?: return null
            // Check if this is a master playlist.
            var bestVariantUrl: String? = null
            var bestVariantBw = -1L
            var pendingBw = -1L
            var isMaster = false
            for (line in lines) {
                when {
                    line.startsWith("#EXT-X-STREAM-INF:") -> {
                        isMaster = true
                        val m = attrs(line)
                        pendingBw = (m["AVERAGE-BANDWIDTH"] ?: m["BANDWIDTH"])?.toLongOrNull() ?: 0L
                    }
                    line.isEmpty() || line.startsWith("#") -> Unit
                    pendingBw >= 0L -> {
                        val resolved = runCatching { URL(base, line).toString() }.getOrNull()
                        if (resolved != null && pendingBw >= bestVariantBw) {
                            bestVariantBw = pendingBw
                            bestVariantUrl = resolved
                        }
                        pendingBw = -1L
                    }
                }
            }
            if (isMaster) {
                if (bestVariantUrl == null) return null
                if (bestVariantBw > 0L) masterBw = bestVariantBw
                curUrl = bestVariantUrl
                continue
            }

            // Parse media playlist segments, durations, init map, and byte ranges.
            data class Seg(val url: String, val secs: Double, val byteLen: Long?)
            val segs = ArrayList<Seg>()
            var initUrl: String? = null
            var initLen: Long? = null
            var nextSecs = 0.0
            var nextByteLen: Long? = null
            var totalSecs = 0.0
            for (line in lines) {
                when {
                    line.startsWith("#EXTINF:") -> {
                        nextSecs = line.substring(8).substringBefore(',').trim().toDoubleOrNull()
                            ?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
                    }
                    line.startsWith("#EXT-X-BYTERANGE:") -> {
                        nextByteLen = line.substring(17).substringBefore('@').trim().toLongOrNull()?.takeIf { it > 0L }
                    }
                    line.startsWith("#EXT-X-MAP:") -> {
                        val m = attrs(line)
                        m["URI"]?.let { u ->
                            initUrl = runCatching { URL(base, u).toString() }.getOrNull()
                            initLen = m["BYTERANGE"]?.substringBefore('@')?.toLongOrNull()?.takeIf { it > 0L }
                        }
                    }
                    line.isEmpty() || line.startsWith("#") -> Unit
                    else -> {
                        val resolved = runCatching { URL(base, line).toString() }.getOrNull()
                        if (resolved != null) {
                            segs.add(Seg(resolved, nextSecs, nextByteLen))
                            totalSecs += nextSecs
                        }
                        nextSecs = 0.0
                        nextByteLen = null
                    }
                }
            }
            if (segs.isEmpty()) return null
            // Mid-segment YouTube clen check (just in case segment 0 differed).
            youtubeClen(segs[segs.size / 2].url)?.let { return it to true }

            // 0-RTT exact #EXT-X-BYTERANGE sum.
            if (segs.all { it.byteLen != null }) {
                val segSum = segs.sumOf { it.byteLen ?: 0L }
                val initBytes = initLen ?: initUrl?.let { probeDirectLength(it, headers, job, 2_000).coerceAtLeast(0L) } ?: 0L
                val total = segSum + initBytes
                if (total > 0L) return total to true
            }

            // Sample up to 5 evenly-spaced anchor segments within a 2.0 s soft budget.
            val n = segs.size
            val anchors = if (n <= 5) (0 until n).toList() else listOf(0, n / 4, n / 2, (n * 3) / 4, n - 1).distinct()
            val deadline = SystemClock.elapsedRealtime() + 2_000L
            var resolvedCount = 0
            var resolvedBytes = 0L
            var resolvedSecs = 0.0
            var headSupported = true
            for ((idxPos, segIdx) in anchors.withIndex()) {
                job.check()
                if (idxPos > 0 && SystemClock.elapsedRealtime() >= deadline) break
                val len = if (headSupported) {
                    val h = probeHeadOnly(segs[segIdx].url, headers, job, 1_800)
                    if (h > 0L) h
                    else if (idxPos == 0) {
                        headSupported = false
                        probeDirectLength(segs[segIdx].url, headers, job, 1_800)
                    } else -1L
                } else {
                    probeDirectLength(segs[segIdx].url, headers, job, 1_800)
                }
                if (len > 0L) {
                    resolvedCount++
                    resolvedBytes += len
                    resolvedSecs += segs[segIdx].secs
                }
            }
            if (resolvedCount > 0 && resolvedBytes > 0L) {
                val initBytes = initLen ?: 0L
                if (resolvedCount == n) return (resolvedBytes + initBytes) to true
                val est = if (resolvedSecs > 0.0 && totalSecs > resolvedSecs) {
                    val rem = ((resolvedBytes.toDouble() / resolvedSecs) * (totalSecs - resolvedSecs)).roundToLong()
                    resolvedBytes + initBytes + rem
                } else {
                    (resolvedBytes / resolvedCount) * n + initBytes
                }
                if (est > 0L) return est to false
            }
            if (masterBw > 0L && totalSecs > 0.0) {
                val est = ((masterBw / 8.0) * totalSecs).roundToLong()
                if (est > 0L) return est to false
            }
            return null
        }
        return null
    }

    internal fun probeUrlSize(url: String, headers: Map<String, String>, job: HttpJob): Pair<Long, Boolean>? {
        if (url.isBlank()) return null
        youtubeClen(url)?.let { return it to true }
        val nowMs = SystemClock.elapsedRealtime()
        probeCache[url]?.takeIf { nowMs - it.atMs < PROBE_CACHE_TTL_MS }?.let { return it.bytes to it.exact }

        val path = runCatching { android.net.Uri.parse(url).path?.lowercase().orEmpty() }.getOrDefault("")
        val result = when {
            path.endsWith(".mpd") || "/api/manifest/dash" in path -> null
            path.endsWith(".m3u8") || "/api/manifest/hls" in path || "hls_playlist" in path -> probeHlsSize(url, headers, job)
            else -> probeDirectLength(url, headers, job).takeIf { it > 0L }?.let { it to true }
        }
        if (result != null && result.first > 0L) {
            if (probeCache.size >= 64) probeCache.clear()
            probeCache[url] = CachedProbe(result.first, result.second, nowMs)
        }
        return result
    }

    internal fun probeFormatSize(f: Format, job: HttpJob): Pair<Long, Boolean>? {
        if (f.exactSize && f.estimate > 0L) return f.estimate to true
        val vUrl = f.probeUrl
        val aUrl = f.probeAudioUrl
        if (vUrl.isBlank() && aUrl.isBlank()) return null
        return if (aUrl.isNotBlank() && vUrl.isNotBlank() && aUrl != vUrl) {
            val vRes = probeUrlSize(vUrl, f.probeHeaders, job) ?: return null
            job.check()
            val aRes = probeUrlSize(aUrl, f.probeHeaders, job)
            val total = vRes.first + (aRes?.first ?: 0L)
            if (total <= 0L) return null
            total to (vRes.second && (aRes?.second == true))
        } else {
            val target = vUrl.ifBlank { aUrl }
            probeUrlSize(target, f.probeHeaders, job)
        }
    }

    private fun isTransientNetworkError(raw: String?): Boolean {
        val low = raw?.lowercase().orEmpty()
        return "unexpected_eof_while_reading" in low ||
            "eof occurred in violation of protocol" in low ||
            "connection reset by peer" in low ||
            "remotedisconnected" in low ||
            "sslerror" in low
    }

    private fun cookieHeaderFromSetCookie(raw: String): String {
        if (raw.isBlank()) return ""
        val attrs = setOf("domain", "path", "expires", "max-age", "samesite", "secure", "httponly", "priority", "partitioned")
        val pairs = ArrayList<String>()
        for (part in raw.split(';')) {
            val item = part.trim()
            if (item.isEmpty()) continue
            val eq = item.indexOf('=')
            val name = (if (eq >= 0) item.substring(0, eq) else item).trim().lowercase()
            if (name in attrs) continue
            if (eq > 0) pairs.add(item)
        }
        return pairs.joinToString("; ")
    }

    private fun extractHeaders(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, String>()
        obj.optJSONObject("http_headers")?.let { h ->
            val it = h.keys()
            while (it.hasNext()) {
                val k = it.next()
                val v = h.optString(k)
                if (v.isNotBlank()) out[k] = v
            }
        }
        // Extractors like TikTok place required auth cookies (e.g. `tt_chain_token`) in a
        // separate `cookies` field on each format object rather than inside `http_headers`.
        val rawCookies = obj.optString("cookies")
        if (rawCookies.isNotBlank() && out.keys.none { it.equals("Cookie", true) }) {
            val header = cookieHeaderFromSetCookie(rawCookies)
            if (header.isNotEmpty()) out["Cookie"] = header
        }
        return out
    }

    private fun estimateFormatSize(f: JSONObject, duration: Double): Pair<Long, Boolean> {
        val exact = f.optLong("filesize", 0L)
        if (exact > 0L) return exact to true
        val rawUrl = f.optString("url")
        if (rawUrl.isNotEmpty()) {
            youtubeClen(rawUrl)?.let { return it to true }
        }
        val approx = f.optLong("filesize_approx", 0L)
        if (approx > 0L) return approx to false
        if (duration > 0.0) {
            val tbr = f.optDouble("tbr", 0.0).takeIf { it.isFinite() && it > 0.0 } ?: 0.0
            if (tbr > 0.0) return ((tbr * 1000.0 / 8.0) * duration).toLong() to false
            val vbr = f.optDouble("vbr", 0.0).takeIf { it.isFinite() && it > 0.0 } ?: 0.0
            val abr = f.optDouble("abr", 0.0).takeIf { it.isFinite() && it > 0.0 } ?: 0.0
            if (vbr + abr > 0.0) return (((vbr + abr) * 1000.0 / 8.0) * duration).toLong() to false
        }
        return 0L to false
    }

    internal fun parseVideoJson(url: String, json: JSONObject): Video {
        if (json.optBoolean("is_live")) throw InvalidResponse("Live streams are unsupported")
        val id = json.optString("id").ifBlank { url.hashCode().toUInt().toString() }
        val title = json.optString("title").ifBlank { "Video" }
        val duration = json.optDouble("duration", 0.0).takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        val topHeaders = extractHeaders(json)
        val formatsArray = json.optJSONArray("formats")

        data class AudioCand(
            val formatId: String, val ext: String, val acodec: String, val tbr: Double,
            val size: Long, val exact: Boolean, val directUrl: String, val headers: Map<String, String>
        )
        data class VideoCand(
            val tier: Int, val width: Int, val height: Int, val fps: Int, val codec: String, val score: Int,
            val formatId: String, val hasAudio: Boolean, val ext: String,
            val size: Long, val exact: Boolean, val tbr: Double,
            val directUrl: String, val headers: Map<String, String>
        )

        val audios = ArrayList<AudioCand>()
        val videos = ArrayList<VideoCand>()
        val tierByDims = HashMap<Pair<Int, Int>, Int>()
        var hasProgressiveMp4 = false
        var bestProgUrl = ""
        var bestProgSize = 0L
        var bestProgExact = false
        var bestProgHeaders: Map<String, String> = topHeaders

        // First pass: borrow canonical quality tiers (e.g. "2160p" for 3000x2000 3:2 streams) from sibling formats.
        if (formatsArray != null) {
            for (i in 0 until formatsArray.length()) {
                val f = formatsArray.optJSONObject(i) ?: continue
                val w = f.optInt("width", 0)
                val h = f.optInt("height", 0)
                val note = f.optString("format_note")
                if (w > 0 && h > 0 && note.isNotBlank()) {
                    parseNoteTier(note)?.let { tierByDims.putIfAbsent(w to h, it) }
                }
            }
            for (i in 0 until formatsArray.length()) {
                val f = formatsArray.optJSONObject(i) ?: continue
                if (f.optString("protocol").contains("drm", true) || f.optBoolean("has_drm")) continue
                val rawVcodec = if (f.isNull("vcodec")) "" else f.optString("vcodec").trim()
                val rawAcodec = if (f.isNull("acodec")) "" else f.optString("acodec").trim()
                val ext = f.optString("ext").lowercase().ifBlank { "mp4" }
                val fUrl = f.optString("url").takeIf { it.startsWith("http") }.orEmpty()
                val fHeaders = extractHeaders(f).ifEmpty { topHeaders }
                val (size, exact) = estimateFormatSize(f, duration)
                // Some extractors (e.g., Instagram progressive MP4s) omit vcodec/acodec entirely.
                if (rawVcodec.isEmpty() && rawAcodec.isEmpty()) {
                    if (ext == "mp4") {
                        hasProgressiveMp4 = true
                        if (fUrl.isNotEmpty()) {
                            bestProgUrl = fUrl
                            bestProgSize = size
                            bestProgExact = exact
                            bestProgHeaders = fHeaders
                        }
                    }
                    continue
                }
                val vcodec = rawVcodec.ifBlank { "none" }
                val acodec = rawAcodec.ifBlank { "none" }
                val idStr = f.optString("format_id")
                if (idStr.isBlank()) continue
                val tbr = f.optDouble("tbr", 0.0).takeIf { it.isFinite() && it > 0.0 } ?: 0.0
                if (vcodec == "none" && acodec != "none") {
                    audios.add(AudioCand(idStr, ext, acodec, tbr, size, exact, fUrl, fHeaders))
                    continue
                }
                if (vcodec == "none") continue
                val width = f.optInt("width", 0)
                val height = f.optInt("height", 0)
                if (width <= 0 && height <= 0) continue
                val noteTier = parseNoteTier(f.optString("format_note")) ?: tierByDims[width to height]
                val tier = noteTier ?: when {
                    width > 0 && height > 0 && height > width -> width
                    width > 0 && height > 0 && width * 9 > height * 16 -> (width * 9 + 8) / 16
                    height > 0 -> height
                    else -> width
                }
                val fps = f.optDouble("fps", 0.0).takeIf { it.isFinite() && it > 0.0 }?.roundToInt() ?: 0
                val codecName = when {
                    vcodec.startsWith("avc1") || vcodec.startsWith("h264") -> "H.264"
                    vcodec.startsWith("hvc1") || vcodec.startsWith("hev1") || vcodec.startsWith("h265") -> "HEVC"
                    vcodec.startsWith("vp09") || vcodec.startsWith("vp9") -> "VP9"
                    vcodec.startsWith("vp08") || vcodec.startsWith("vp8") -> "VP8"
                    vcodec.startsWith("av01") || vcodec.startsWith("av1") -> "AV1"
                    else -> vcodec.substringBefore('.').uppercase()
                }
                val codecRank = when (codecName) { "H.264" -> 4; "HEVC" -> 3; "VP9" -> 2; "VP8" -> 2; "AV1" -> 1; else -> 0 }
                videos.add(VideoCand(tier, width, height, fps, codecName, codecRank, idStr, acodec != "none", ext, size, exact, tbr, fUrl, fHeaders))
            }
        }

        // Prefer AAC/M4A for MP4 muxing; fall back to Opus/WebM only with VP8/VP9 video.
        val bestM4a = audios.filter { it.ext == "m4a" || it.acodec.startsWith("mp4a") }.maxByOrNull { it.tbr }
        val bestWebmAudio = audios.filter { it.ext == "webm" || it.acodec.startsWith("opus") || it.acodec.startsWith("vorbis") }.maxByOrNull { it.tbr }
        val bestAnyAudio = bestM4a ?: bestWebmAudio ?: audios.maxByOrNull { it.tbr }

        val picked = LinkedHashMap<String, VideoCand>()
        for (c in videos.sortedWith(compareByDescending<VideoCand> { it.tier }.thenByDescending { it.hasAudio }.thenByDescending { it.score }.thenByDescending { it.tbr })) {
            val key = "${c.tier}p · ${c.codec}"
            if (key !in picked) picked[key] = c
        }

        val formats = ArrayList<Format>()
        for ((label, c) in picked) {
            if (c.hasAudio) {
                formats.add(Format(
                    key = "ytdlp:m:${c.formatId}", label = label, height = c.height.takeIf { it > 0 } ?: c.tier,
                    video = url, audio = "", width = c.width, codec = c.codec,
                    estimate = c.size, probeUrl = c.directUrl, probeHeaders = c.headers, exactSize = c.exact,
                    fps = c.fps, ext = c.ext.ifBlank { "mp4" }, audioSummary = ""
                ))
            } else {
                // Android MediaMuxer only supports VP8/VP9 + Opus/Vorbis (WebM) and H.264/HEVC/AV1 + AAC (MP4).
                // Never pair VP8/VP9 video with AAC/M4A audio (e.g., Instagram DASH streams).
                val isWebm = c.codec == "VP8" || c.codec == "VP9"
                val audio = if (isWebm) bestWebmAudio else bestM4a
                if (audio != null) {
                    val est = if (c.size > 0L) c.size + audio.size else 0L
                    val exactBoth = c.exact && audio.exact && c.size > 0L && audio.size > 0L
                    formats.add(Format(
                        key = "ytdlp:s:${c.formatId}+${audio.formatId}", label = label,
                        height = c.height.takeIf { it > 0 } ?: c.tier,
                        video = url, audio = "", width = c.width, codec = c.codec,
                        estimate = est, probeUrl = c.directUrl, probeHeaders = c.headers.ifEmpty { audio.headers },
                        exactSize = exactBoth, fps = c.fps, probeAudioUrl = audio.directUrl,
                        ext = if (isWebm) "webm" else "mp4",
                        audioSummary = if (isWebm) "Opus" else "AAC"
                    ))
                }
            }
        }

        if (hasProgressiveMp4 || formats.isEmpty()) {
            val (topSize, topExact) = if (bestProgSize > 0L) bestProgSize to bestProgExact else estimateFormatSize(json, duration)
            val label = if (hasProgressiveMp4) "Best compatible · MP4" else "Best available"
            val best = Format(
                key = "ytdlp:best", label = label, height = 0, video = url, audio = "", width = 0,
                codec = if (hasProgressiveMp4) "MP4" else "", estimate = topSize,
                probeUrl = bestProgUrl, probeHeaders = bestProgHeaders, exactSize = topExact,
                ext = "mp4", audioSummary = ""
            )
            if (formats.isEmpty()) formats.add(0, best) else formats.add(best)
        }
        if (bestAnyAudio != null || formats.any { it.key == "ytdlp:best" }) {
            val aExt = bestAnyAudio?.ext?.ifBlank { "m4a" } ?: "m4a"
            val label = if (bestM4a != null) "Audio only · M4A" else "Audio only"
            formats.add(Format(
                key = "ytdlp:audio", label = label, height = 0, video = null, audio = url, width = 0,
                codec = aExt, estimate = bestAnyAudio?.size ?: 0L,
                probeUrl = bestAnyAudio?.directUrl.orEmpty(), probeHeaders = bestAnyAudio?.headers.orEmpty(),
                exactSize = bestAnyAudio?.exact == true, ext = aExt, audioSummary = ""
            ))
        }
        val thumb = json.optString("thumbnail").takeIf { it.startsWith("http") }.orEmpty()
        return Video(id, title, formats, SystemClock.elapsedRealtime(), thumb, (duration * 1000.0).toLong())
    }

    private fun ytItagHeight(itag: Int): Int? = when (itag) {
        628, 625, 313, 315, 401, 305, 337 -> 2160
        620, 623, 271, 308, 400, 304, 336 -> 1440
        270, 299, 137, 248, 303, 614, 616, 617, 399, 335 -> 1080
        232, 298, 136, 247, 302, 609, 612, 398, 334 -> 720
        231, 135, 244, 606, 397 -> 480
        230, 134, 243, 605, 396 -> 360
        229, 133, 242, 604, 395 -> 240
        269, 160, 278, 602, 394 -> 144
        else -> null
    }

    internal fun fallbackSelector(stream: String, name: String): String {
        if (stream == "yt:audio" || stream == "ytdlp:audio") return "audio"
        if (stream.startsWith("ytdlp:")) return stream.removePrefix("ytdlp:")
        val h = Regex("""(\d{3,4})p""").find(name)?.groupValues?.get(1)?.toIntOrNull()
        if (h != null) return "h:$h"
        if (stream.startsWith("yt:")) {
            val itag = stream.removePrefix("yt:").toIntOrNull()
            val mapped = itag?.let(::ytItagHeight)
            return if (mapped != null) "h:$mapped" else "h:0"
        }
        return "best"
    }

    internal data class YtDlpProgress(
        val done: Long, val total: Long, val approx: Boolean, val fragIdx: Int, val fragCount: Int
    )

    internal fun parseProgressLine(line: String): YtDlpProgress? {
        if (!line.startsWith("SDM_PROG:")) return null
        val p = line.substring(9).split(':')
        if (p.size < 4) return null
        fun num(s: String): Long = s.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }?.toLong() ?: 0L
        val done = num(p[1])
        val exact = num(p[2])
        val est = num(p[3])
        val fi = p.getOrNull(4)?.trim()?.toIntOrNull() ?: 0
        val fc = p.getOrNull(5)?.trim()?.toIntOrNull() ?: 0
        return YtDlpProgress(done, maxOf(exact, est), exact == 0L && est > 0L, fi, fc)
    }

    private val totalPattern = Regex("""of\s+~?\s*([\d.]+)\s*(B|KiB|MiB|GiB|KB|MB|GB)""", RegexOption.IGNORE_CASE)
    private fun parseTotalBytes(line: String): Long {
        val m = totalPattern.find(line) ?: return -1L
        val v = m.groupValues[1].toDoubleOrNull() ?: return -1L
        val mult = when (m.groupValues[2].lowercase()) {
            "b" -> 1.0; "kib" -> 1024.0; "mib" -> 1024.0 * 1024.0; "gib" -> 1024.0 * 1024.0 * 1024.0
            "kb" -> 1000.0; "mb" -> 1000.0 * 1000.0; "gb" -> 1000.0 * 1000.0 * 1000.0
            else -> return -1L
        }
        return (v * mult).toLong()
    }

    private fun runSingleDownload(
        context: Context, dir: File, prefix: String, url: String, formatExpr: String,
        t: Transfer, job: HttpJob, progressWeight: Double, progressBase: Long,
        resumePartial: Boolean = false
    ): File {
        val args = baseArgs(context, url, includeJsRuntime = youtubeLink(url)).apply {
            add("-f"); add(formatExpr)
            add("--continue")
            add("--newline")
            add("--progress-delta"); add("0.1")
            add("--progress-template")
            add("download:SDM_PROG:%(info.format_id|?)s:%(progress.downloaded_bytes|0)s:%(progress.total_bytes|0)s:%(progress.total_bytes_estimate|0)s:%(progress.fragment_index|0)s:%(progress.fragment_count|0)s")
            add("--retries"); add("4")
            add("--fragment-retries"); add("4")
            add("--concurrent-fragments"); add(t.connections.coerceIn(1, 8).toString())
            if (Bandwidth.limit > 0L) {
                add("--limit-rate"); add("${Bandwidth.limit}")
            }
            add("-o"); add(File(dir, "$prefix.%(ext)s").absolutePath)
            add("--"); add(url)
        }
        var partTotal = -1L
        var lastDone = 0L
        var seeded = !resumePartial
        val onOut: (String) -> Unit = onOut@{ line ->
            val structured = parseProgressLine(line)
            if (structured != null) {
                if (structured.total > 0L) {
                    partTotal = structured.total
                    t.total = if (progressBase > 0L) progressBase + structured.total else structured.total
                }
                val done = structured.done
                if (done > 0L) {
                    if (!seeded) {
                        seeded = true
                        lastDone = done
                    } else if (done > lastDone) {
                        t.meter?.received?.addAndGet(done - lastDone)
                        lastDone = done
                    }
                    t.bytes.set(progressBase + done)
                    if (partTotal > 0L) {
                        val frac = (done.toDouble() / partTotal).coerceIn(0.0, 1.0)
                        if (progressWeight == 1.0) t.savedFraction = frac
                    }
                }
                if (structured.fragCount > 0 && structured.fragIdx > 0) {
                    val f = (structured.fragIdx.toDouble() / structured.fragCount).coerceIn(0.0, 0.99)
                    if (partTotal <= 0L) t.savedFraction = f
                    if (t.speed == 0L) t.status = "Downloading segment ${structured.fragIdx} of ${structured.fragCount}…"
                }
                return@onOut
            }
            val found = parseTotalBytes(line)
            if (found > 0L) {
                partTotal = found
                t.total = if (progressBase > 0L) progressBase + found else found
            }
            val pct = progressPct.find(line)?.groupValues?.get(1)?.toDoubleOrNull()
            if (pct != null && pct in 0.0..100.0) {
                val frac = (pct / 100.0).coerceIn(0.0, 1.0)
                if (partTotal > 0L) {
                    val done = (partTotal * frac).toLong().coerceIn(0L, partTotal)
                    if (!seeded) {
                        // On resume, seed already-downloaded bytes once non-zero so they don't spike the speed meter.
                        if (done > 0L) {
                            seeded = true
                            lastDone = done
                        }
                    } else if (done > lastDone) {
                        t.meter?.received?.addAndGet(done - lastDone)
                        lastDone = done
                    }
                    t.bytes.set(progressBase + done)
                    if (progressWeight == 1.0) t.savedFraction = frac
                } else {
                    t.savedFraction = if (progressWeight == 1.0) frac else (frac * progressWeight).coerceIn(0.0, 0.99)
                }
            }
            val frag = fragPattern.find(line)
            if (frag != null) {
                val cur = frag.groupValues[1].toDoubleOrNull() ?: 0.0
                val all = frag.groupValues[2].toDoubleOrNull() ?: 0.0
                if (all > 0.0) {
                    val f = (cur / all).coerceIn(0.0, 0.99)
                    if (partTotal <= 0L) t.savedFraction = f
                    if (t.speed == 0L) t.status = "Downloading segment ${cur.toInt()} of ${all.toInt()}…"
                }
            } else if (lastDone == 0L) {
                stepFromStderr(line)?.let { t.status = it }
            }
        }
        val onErr: (String) -> Unit = { line ->
            stepFromStderr(line)?.let { if (lastDone == 0L) t.status = it }
        }
        var sslRetries = 0
        while (true) {
            val res = runPython(context, args, job, onStdoutLine = onOut, onStderrLine = onErr)
            job.check()
            if (res.exitCode != 0) {
                val detail = res.err.lines().lastOrNull { it.startsWith("ERROR:") } ?: res.err.lines().lastOrNull { it.isNotBlank() && !it.startsWith("[debug]") }
                if (sslRetries < 2 && isTransientNetworkError(detail)) {
                    sslRetries++
                    t.status = "Connection reset — retrying…"
                    job.waitFor(500L * sslRetries)
                    continue
                }
                throw IOException(friendlyError(detail))
            }
            break
        }
        return dir.listFiles()?.firstOrNull {
            it.isFile && it.name.startsWith("$prefix.") &&
                !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") && !it.name.endsWith(".temp")
        } ?: throw IOException("yt-dlp did not produce an output file")
    }

    private fun fetchDirectTrack(
        trackUrl: String,
        headers: Map<String, String>,
        destFile: File,
        t: Transfer,
        job: HttpJob,
        onProgress: (done: Long, total: Long) -> Unit
    ) {
        var restarted = false
        while (true) {
            val existing = if (destFile.isFile) destFile.length() else 0L
            var offset = existing
            val range = if (offset > 0L) "$offset-" else null
            val conn = job.retry { job.get(trackUrl, range, extraHeaders = headers, readTimeoutMs = 30_000) }
            try {
                val code = conn.responseCode
                val totalLen = when {
                    code == 206 -> {
                        val r = conn.range()
                        if (r.start != offset) {
                            if (!restarted) {
                                restarted = true
                                job.close(conn)
                                destFile.delete()
                                onProgress(0L, r.size)
                                continue
                            }
                            throw InvalidResponse("Range mismatch")
                        }
                        r.size
                    }
                    code == 200 -> {
                        if (offset > 0L) offset = 0L
                        conn.contentLengthLong
                    }
                    code == 416 && offset > 0L -> {
                        onProgress(offset, offset)
                        return
                    }
                    else -> throw InvalidResponse("HTTP $code")
                }
                onProgress(offset, totalLen)
                val append = code == 206 && offset > 0L
                t.live.incrementAndGet()
                try {
                    java.io.RandomAccessFile(destFile, "rw").use { raf ->
                        if (!append) raf.setLength(0L)
                        raf.seek(offset)
                        val buf = ByteArray(65536)
                        conn.inputStream.use { input ->
                            while (true) {
                                job.check()
                                val maxRead = if (Bandwidth.limit == 0L) buf.size else 8192
                                val n = input.read(buf, 0, maxRead)
                                if (n < 0) break
                                Bandwidth.acquire(n, job)
                                raf.write(buf, 0, n)
                                offset += n
                                t.meter?.received?.addAndGet(n.toLong())
                                onProgress(offset, totalLen)
                            }
                        }
                        if (totalLen > 0L && offset != totalLen) throw IOException("Track ended early")
                        raf.fd.sync()
                    }
                } finally {
                    t.live.decrementAndGet()
                }
                return
            } finally {
                job.close(conn)
            }
        }
    }

    private fun tryDirectFastPath(
        context: Context,
        db: History,
        t: Transfer,
        job: HttpJob,
        dest: Destination,
        dir: File,
        format: Format
    ): Boolean {
        val isSplit = format.key.startsWith("ytdlp:s:") && '+' in format.key
        val vUrl = format.probeUrl
        val aUrl = format.probeAudioUrl
        if (isSplit) {
            if (!isDirectMediaUrl(vUrl) || !isDirectMediaUrl(aUrl)) return false
            if (format.estimate > 0L) {
                t.estimatedTotal = format.estimate
                t.exactEstimate = format.exactSize
            }
            t.status = "Connecting…"
            val vFile = File(dir, "video.sdm")
            val aFile = File(dir, "audio.sdm")
            val vDone = java.util.concurrent.atomic.AtomicLong(if (vFile.isFile) vFile.length() else 0L)
            val aDone = java.util.concurrent.atomic.AtomicLong(if (aFile.isFile) aFile.length() else 0L)
            val vTot = java.util.concurrent.atomic.AtomicLong(-1L)
            val aTot = java.util.concurrent.atomic.AtomicLong(-1L)
            fun syncTotals() {
                t.bytes.set(vDone.get() + aDone.get())
                val vt = vTot.get()
                val at = aTot.get()
                if (vt > 0L && at > 0L) t.total = vt + at
            }
            val splitJob = HttpJob(t.referrer, job.network)
            job.attached(splitJob) {
                val exec = java.util.concurrent.Executors.newFixedThreadPool(2)
                try {
                    val vFuture = exec.submit(java.util.concurrent.Callable {
                        splitJob.guarded {
                            fetchDirectTrack(vUrl, format.probeHeaders, vFile, t, splitJob) { d, tot ->
                                vDone.set(d)
                                if (tot > 0L) vTot.set(tot)
                                syncTotals()
                            }
                        }
                    })
                    val aFuture = exec.submit(java.util.concurrent.Callable {
                        splitJob.guarded {
                            fetchDirectTrack(aUrl, format.probeHeaders, aFile, t, splitJob) { d, tot ->
                                aDone.set(d)
                                if (tot > 0L) aTot.set(tot)
                                syncTotals()
                            }
                        }
                    })
                    var err: Throwable? = null
                    for (f in listOf(vFuture, aFuture)) {
                        try { f.get() } catch (e: java.util.concurrent.ExecutionException) {
                            err = err ?: (e.cause ?: e)
                        }
                    }
                    err?.let { throw it }
                } finally {
                    exec.shutdownNow()
                }
            }
            job.check()
            t.merging = true
            t.status = "Merging audio and video…"
            try {
                muxTracks(vFile, aFile, dir, db, t, job, dest)
            } finally {
                t.merging = false
                t.status = ""
            }
            return true
        }
        val targetUrl = if (format.key == "ytdlp:audio") aUrl.ifBlank { vUrl } else vUrl
        if (!isDirectMediaUrl(targetUrl)) return false
        if (format.estimate > 0L) {
            t.estimatedTotal = format.estimate
            t.exactEstimate = format.exactSize
        }
        t.status = "Connecting…"
        Engine(context, db, t, job).directUrl(targetUrl, format.probeHeaders)
        return true
    }

    internal fun download(context: Context, db: History, t: Transfer, job: HttpJob, dest: Destination) {
        val dir = t.workDir(context)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create temporary folder")
        val isYtDlpFile: (File) -> Boolean = { f ->
            val n = f.name
            val ext = n.substringAfterLast('.', "")
            f.isFile && f.length() > 0L &&
                !n.endsWith(".ytdl") && !n.endsWith(".sdm") && !n.endsWith(".state") &&
                (ext == "part" || ext == "temp" ||
                    ((n.startsWith("output.") || n.startsWith("video.") || n.startsWith("audio.")) &&
                        ext.isNotEmpty() && !ext.all { it.isDigit() }))
        }
        val hasYtDlpPartial = dir.listFiles()?.any(isYtDlpFile) == true
        val hasNativeSplitPartial = dir.listFiles()?.any { it.isFile && it.name.endsWith(".sdm") && it.length() > 0L } == true

        // Fast path: reuse resolved direct CDN URLs from inspect cache (skips Python startup & re-scraping).
        if (t.stream.startsWith("ytdlp:") && !hasYtDlpPartial) {
            val cached = cachedVideo(t.url)
            val fmt = cached?.formats?.firstOrNull { it.key == t.stream }
                ?: if (t.recovery.isNotEmpty() || hasNativeSplitPartial) {
                    runCatching {
                        t.status = "Refreshing download link…"
                        inspect(context, t.url, job, forceRefresh = true)
                            .formats.firstOrNull { it.key == t.stream }
                    }.onFailure { job.check() }.getOrNull()
                } else null
            if (fmt != null) {
                try {
                    if (tryDirectFastPath(context, db, t, job, dest, dir, fmt)) return
                } catch (e: Exception) {
                    job.check()
                    val authOrGone = e is AuthRejected || (e is InvalidResponse && (e.message == "HTTP 404" || e.message == "HTTP 410" || e.message == "HTTP 403"))
                    val noCommittedProgress = t.bytes.get() == 0L && t.recovery.isEmpty() && !hasNativeSplitPartial
                    if (authOrGone && noCommittedProgress) {
                        evictVideo(t.url)
                        // Fall through cleanly to yt-dlp subprocess.
                    } else if (noCommittedProgress && !t.merging) {
                        evictVideo(t.url)
                    } else {
                        throw e
                    }
                }
            }
        }

        ensureInit(context) { t.status = it }
        var selector = fallbackSelector(t.stream, t.name)
        // Resolve height fallback by inspecting metadata once when coming from YouTube fast-path.
        if (selector.startsWith("h:")) {
            job.onStatus = { t.status = it }
            val info = inspect(context, t.url, job)
            val wanted = selector.removePrefix("h:").toIntOrNull()
            val pick = if (wanted != null && wanted > 0) {
                info.formats.filter { it.video != null && it.height in 1..wanted }.maxByOrNull { it.height }
                    ?: info.formats.firstOrNull { it.video != null }
            } else info.formats.firstOrNull { it.video != null }
            selector = pick?.key?.removePrefix("ytdlp:") ?: "best"
        }

        val hasPartial = dir.listFiles()?.any(isYtDlpFile) == true
        if (!hasPartial) {
            t.total = -1L
            t.estimatedTotal = -1L
            t.bytes.set(0)
            t.savedFraction = -1.0
        }
        db.save(t)

        if (selector.startsWith("s:") && '+' in selector) {
            val pair = selector.removePrefix("s:")
            val vidId = pair.substringBefore('+')
            val audId = pair.substringAfter('+')
            val existingVideo = dir.listFiles()?.firstOrNull {
                it.isFile && it.name.startsWith("video.") &&
                    !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") && !it.name.endsWith(".temp") && !it.name.endsWith(".sdm") && it.length() > 0L
            }
            val videoFile = if (existingVideo != null) {
                t.bytes.set(existingVideo.length())
                existingVideo
            } else {
                val vidPartial = dir.listFiles()?.any { it.isFile && it.name.startsWith("video.") && !it.name.endsWith(".ytdl") && !it.name.endsWith(".sdm") && it.length() > 0L } == true
                t.status = if (vidPartial) "Resuming video track…" else "Downloading video track…"
                runSingleDownload(context, dir, "video", t.url, vidId, t, job, 0.85, 0L, resumePartial = vidPartial)
            }
            val audPartial = dir.listFiles()?.any { it.isFile && it.name.startsWith("audio.") && !it.name.endsWith(".ytdl") && !it.name.endsWith(".sdm") && it.length() > 0L } == true
            t.status = if (audPartial) "Resuming audio track…" else "Downloading audio track…"
            val audioFile = runSingleDownload(context, dir, "audio", t.url, audId, t, job, 0.15, videoFile.length(), resumePartial = audPartial)
            t.merging = true
            t.status = "Merging audio and video…"
            try {
                muxTracks(videoFile, audioFile, dir, db, t, job, dest)
            } finally {
                t.merging = false
                t.status = ""
            }
            return
        }

        val formatExpr = when {
            selector == "audio" -> "bestaudio[ext=m4a]/bestaudio[ext=mp3]/bestaudio"
            selector.startsWith("m:") -> "${selector.removePrefix("m:")}/best[ext=mp4]/best"
            else -> "best[ext=mp4]/best"
        }
        t.status = when {
            hasPartial -> "Resuming download…"
            selector == "audio" -> "Downloading audio…"
            else -> "Connecting…"
        }
        val finished = runSingleDownload(context, dir, "output", t.url, formatExpr, t, job, 1.0, 0L, resumePartial = hasPartial)
        val ext = finished.extension.lowercase().ifBlank { if (selector == "audio") "m4a" else "mp4" }
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: if (selector == "audio") "audio/mp4" else "video/mp4"
        if (t.uri.isEmpty()) {
            val stem = safeName(t.name.substringBeforeLast('.')).ifBlank { "Video" }
            t.name = "$stem.$ext"
            t.mime = mime
        }
        t.merging = true
        t.status = "Saving file…"
        try {
            copyToDestination(finished, db, t, job, dest)
        } finally {
            t.merging = false
            t.status = ""
        }
    }

    private fun copyToDestination(file: File, db: History, t: Transfer, job: HttpJob, dest: Destination) {
        val totalBytes = file.length()
        if (totalBytes <= 0L) throw IOException("Downloaded file is empty")
        dest.open().use { pfd ->
            db.save(t)
            val fd = pfd.fileDescriptor
            Os.ftruncate(fd, 0)
            file.inputStream().use { input ->
                val buf = ByteArray(65536)
                var pos = 0L
                while (true) {
                    job.check()
                    val n = input.read(buf)
                    if (n < 0) break
                    writeAt(fd, buf, n, pos)
                    pos += n
                }
                if (pos != totalBytes) throw IOException("Copy incomplete")
            }
            Os.fsync(fd)
            t.total = totalBytes
            t.bytes.set(totalBytes)
        }
    }

    private fun muxTracks(videoFile: File, audioFile: File, dir: File, db: History, t: Transfer, job: HttpJob, dest: Destination) {
        class TrackIn(val reader: MediaExtractor, val format: MediaFormat, val mime: String, var start: Long = 0L) {
            var output = -1
            var count = 0
            val time get() = (reader.sampleTime - start).coerceAtLeast(0L)
        }
        val inputs = ArrayList<TrackIn>()
        try {
            var bufSize = 512 * 1024
            for ((file, prefix) in listOf(videoFile to "video/", audioFile to "audio/")) {
                val reader = MediaExtractor()
                try {
                    reader.setDataSource(file.path)
                    val track = (0 until reader.trackCount).firstOrNull {
                        reader.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true
                    } ?: throw IOException("No supported ${prefix.dropLast(1)} track")
                    val fmt = reader.getTrackFormat(track)
                    val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                    if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        bufSize = maxOf(bufSize, fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                    } else if (prefix == "video/") {
                        bufSize = maxOf(bufSize, 4 * 1024 * 1024)
                    }
                    reader.selectTrack(track)
                    if (reader.sampleTrackIndex < 0) throw IOException("Empty media track")
                    inputs.add(TrackIn(reader, fmt, mime, reader.sampleTime))
                } catch (e: Exception) {
                    reader.release()
                    throw e
                }
            }

            val vMime = inputs[0].mime
            val aMime = inputs[1].mime
            val webm = vMime in setOf("video/x-vnd.on2.vp8", "video/x-vnd.on2.vp9") &&
                aMime in setOf("audio/opus", "audio/vorbis")
            val containerFormat = if (webm) MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM else MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            val ext = if (webm) "webm" else "mp4"
            val outMime = if (webm) "video/webm" else "video/mp4"
            if (t.uri.isEmpty()) {
                val stem = safeName(t.name.substringBeforeLast('.')).ifBlank { "Video" }
                t.name = "$stem.$ext"
                t.mime = outMime
            }

            val buffer = ByteBuffer.allocateDirect(bufSize.coerceAtMost(16 * 1024 * 1024))
            val info = MediaCodec.BufferInfo()
            fun pump(muxer: MediaMuxer) {
                try {
                    for (inp in inputs) inp.output = muxer.addTrack(inp.format)
                    muxer.start()
                    while (true) {
                        job.check()
                        val next = inputs.filter { it.reader.sampleTrackIndex >= 0 }.minByOrNull { it.time } ?: break
                        val r = next.reader
                        if (r.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED != 0)
                            throw IOException("Encrypted samples cannot be muxed")
                        buffer.clear()
                        val n = r.readSampleData(buffer, 0)
                        if (n < 0 || n > buffer.capacity()) throw IOException("Unsupported sample size")
                        val flags = if (r.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        info.set(0, n, next.time, flags)
                        muxer.writeSampleData(next.output, buffer, info)
                        next.count++
                        r.advance()
                    }
                    if (inputs.any { it.count == 0 }) throw IOException("Missing media track")
                    muxer.stop()
                } finally {
                    muxer.release()
                }
            }

            if (Build.VERSION.SDK_INT >= 26) {
                dest.open().use { pfd ->
                    db.save(t)
                    val fd = pfd.fileDescriptor
                    Os.ftruncate(fd, 0)
                    pump(MediaMuxer(fd, containerFormat))
                    Os.fsync(fd)
                    t.total = pfd.statSize
                    t.bytes.set(t.total)
                }
            } else {
                val merged = File(dir, "merged.$ext")
                pump(MediaMuxer(merged.path, containerFormat))
                copyToDestination(merged, db, t, job, dest)
            }
        } finally {
            for (inp in inputs) inp.reader.release()
        }
    }
}
