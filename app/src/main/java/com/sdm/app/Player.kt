package com.sdm.app

import android.content.SharedPreferences
import android.net.Uri
import android.os.SystemClock
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.*
import kotlin.math.roundToInt

// Keep these parameters together with the corresponding public HLS clients in desktop SDM.
internal const val PLAYER_AGENT = "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.5 Safari/605.1.15"
internal const val IOS_PRODUCER_AGENT = "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"
@Volatile internal var activePlayerAgent: String = PLAYER_AGENT
@Volatile internal var playerPrefs: SharedPreferences? = null

private const val HOME = "https://www.youtube.com"
private const val BROWSER_AGENT = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36"
private val pages = Executors.newCachedThreadPool()
private val idPattern = Regex("[a-zA-Z0-9_-]{11}")
private val visitorPattern = Regex(""""(?:VISITOR_DATA|visitorData)"\s*:\s*"([^"]+)"""")

private data class InnertubeClient(
    val clientName: String,
    val clientVersion: String,
    val clientId: String,
    val userAgent: String,
    val deviceMake: String? = null,
    val deviceModel: String? = null,
    val osName: String? = null,
    val osVersion: String? = null
)

private val INNERTUBE_CLIENTS = listOf(
    InnertubeClient("VISIONOS", "1.02", "101", PLAYER_AGENT),
    InnertubeClient(
        "IOS_PRODUCER", "0.147.945", "5", IOS_PRODUCER_AGENT,
        deviceMake = "Apple", deviceModel = "iPhone16,2",
        osName = "iPhone", osVersion = "18.3.2.22D82"
    )
)

internal fun Uri.mediaParam(key: String): String {
    val path = pathSegments
    val index = path.indexOf(key)
    return (if (index >= 0) path.getOrNull(index + 1) else null) ?: getQueryParameter(key).orEmpty()
}

private val clenPattern = Regex("""(?:clen(?:=|%3[dD])|/clen/)(\d+)""")
internal fun youtubeClen(url: String): Long? = runCatching {
    val host = Uri.parse(url).host?.lowercase().orEmpty()
    if (!host.endsWith(".googlevideo.com")) return null
    val params = when {
        "/sgovp/" in url -> url.substringAfter("/sgovp/")
        "/sgoap/" in url -> url.substringAfter("/sgoap/")
        else -> url
    }
    clenPattern.find(params)?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it > 0L }
}.getOrNull()

private fun embeddedMediaParams(uri: Uri): Map<String, String> {
    val out = HashMap<String, String>()
    for (segKey in listOf("sgovp", "sgoap")) {
        val raw = uri.mediaParam(segKey)
        if (raw.isBlank()) continue
        for (pair in raw.split(';')) {
            val k = pair.substringBefore('=')
            val v = pair.substringAfter('=', "")
            if (k.isNotEmpty() && v.isNotEmpty()) out.putIfAbsent(k, v)
        }
    }
    return out
}

internal fun mediaRevision(link: String): String {
    val uri = Uri.parse(link)
    val embedded = embeddedMediaParams(uri)
    val itag = uri.mediaParam("itag").ifBlank { embedded["itag"].orEmpty() }
    val modified = uri.mediaParam("lmt").ifBlank { embedded["lmt"].orEmpty() }
    val length = uri.mediaParam("clen").ifBlank { embedded["clen"].orEmpty() }
    val xtags = uri.mediaParam("xtags").ifBlank { embedded["xtags"].orEmpty() }
    if (itag.isBlank() || (modified.isBlank() && length.isBlank())) return ""
    return listOf(itag, modified, length, xtags).joinToString("|") { Uri.encode(it.take(256)) }
}

private val now get() = SystemClock.elapsedRealtime()

fun youtubeId(url: String): String? {
    val u = Uri.parse(url)
    val host = u.host?.lowercase() ?: return null
    val path = u.pathSegments
    val id = when {
        host == "youtu.be" -> path.firstOrNull()
        host != "youtube.com" && !host.endsWith(".youtube.com") -> null
        u.path == "/watch" -> u.getQueryParameter("v")
        path.firstOrNull() in listOf("shorts", "embed", "live") -> path.getOrNull(1)
        else -> null
    }
    return id?.takeIf { idPattern.matches(it) }
}

fun youtubeLink(url: String) = youtubeId(url) != null

internal fun codecFamily(codec: String): String {
    val c = codec.lowercase()
    return when {
        c.startsWith("avc") || "h264" in c -> "avc"
        c.startsWith("vp09") || c.startsWith("vp9") -> "vp9"
        c.startsWith("av01") || c.startsWith("av1") -> "av1"
        c.startsWith("hvc1") || c.startsWith("hev1") || "h265" in c -> "hevc"
        else -> ""
    }
}

internal fun parseNoteTier(note: String): Int? {
    for (tok in note.split(' ', ',', '\t')) {
        if (tok.length < 4) continue
        var digits = 0
        while (digits < tok.length && tok[digits].isDigit()) digits++
        if (digits < 3 || digits >= tok.length) continue
        if (tok[digits] != 'p' && tok[digits] != 'P') continue
        val after = tok.substring(digits + 1)
        val validSuffix = after.isEmpty() || !after[0].isLetterOrDigit() || after.all { it.isDigit() }
        if (!validSuffix) continue
        val tier = tok.substring(0, digits).toIntOrNull() ?: continue
        if (tier in 144..8640) return tier
    }
    return null
}

private data class Visitor(val cookie: String, val token: String, val createdWallMs: Long)
@Volatile private var visitor: Visitor? = null
private const val SESSION_TTL_MS = 24 * 60 * 60 * 1000L

private fun loadPersistedSession(): Visitor? {
    val p = playerPrefs ?: return null
    val token = p.getString("yt_visitor", null).orEmpty()
    val cookie = p.getString("yt_cookie", null).orEmpty()
    val savedAt = p.getLong("yt_saved_at", 0L)
    if (token.isEmpty() || cookie.isEmpty()) return null
    if (savedAt > 0L && System.currentTimeMillis() - savedAt > SESSION_TTL_MS) return null
    return Visitor(cookie, token, savedAt)
}

private fun savePersistedSession(s: Visitor) {
    if (s.token.isEmpty() || s.cookie.isEmpty()) return
    playerPrefs?.edit()
        ?.putString("yt_visitor", s.token)
        ?.putString("yt_cookie", s.cookie)
        ?.putLong("yt_saved_at", s.createdWallMs)
        ?.apply()
}

private fun clearPersistedSession() {
    visitor = null
    playerPrefs?.edit()?.remove("yt_visitor")?.remove("yt_cookie")?.remove("yt_saved_at")?.apply()
}

// A fresh anonymous session, independent of the browser's login and cookies.
// Read just the configuration prefix instead of parsing a complete watch page.
private fun HttpJob.session(forceRefresh: Boolean = false): Visitor {
    if (!forceRefresh) {
        visitor?.takeIf { System.currentTimeMillis() - it.createdWallMs < SESSION_TTL_MS }?.let { return it }
        loadPersistedSession()?.let { visitor = it; return it }
    }
    status("Opening anonymous YouTube session…")
    return playerRequest("$HOME/", {
        it.setRequestProperty("User-Agent", BROWSER_AGENT)
        it.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
    }) { c ->
        val cookie = c.headerFields.entries.filter { it.key.equals("Set-Cookie", true) }
            .flatMap { it.value }.joinToString("; ") { it.substringBefore(';') }
        val reader = c.inputStream.bufferedReader()
        val prefix = StringBuilder()
        val buf = CharArray(8192)
        var token = ""
        while (prefix.length < 256 * 1024) {
            check()
            val n = reader.read(buf)
            if (n < 0) break
            val from = (prefix.length - 1024).coerceAtLeast(0)
            prefix.append(buf, 0, n)
            val match = visitorPattern.find(prefix, from) ?: continue
            token = match.groupValues[1]
            break
        }
        Visitor(cookie, token, System.currentTimeMillis()).also {
            if (token.isNotEmpty()) {
                visitor = it
                savePersistedSession(it)
            }
        }
    }
}

private fun isAuthBlocked(status: String, reason: String): Boolean {
    val low = reason.lowercase()
    if (status == "LOGIN_REQUIRED" && ("age" in low || "private" in low || "member" in low)) return true
    return status == "UNPLAYABLE" && ("member" in low || "private" in low || "payment" in low || "purchase" in low)
}

private fun HttpJob.playerData(id: String): Pair<String, JSONObject> {
    var lastReason = "YouTube playback unavailable"
    for (attempt in 0..1) {
        val session = session(forceRefresh = attempt > 0)
        status("Reading YouTube video metadata…")
        var hadTransient = false
        for (c in INNERTUBE_CLIENTS) {
            check()
            val client = JSONObject()
                .put("clientName", c.clientName)
                .put("clientVersion", c.clientVersion)
                .put("hl", "en")
                .put("gl", "US")
            c.deviceMake?.let { client.put("deviceMake", it) }
            c.deviceModel?.let { client.put("deviceModel", it) }
            c.osName?.let { client.put("osName", it) }
            c.osVersion?.let { client.put("osVersion", it) }
            if (session.token.isNotEmpty()) client.put("visitorData", session.token)
            val body = JSONObject()
                .put("context", JSONObject()
                    .put("client", client)
                    .put("user", JSONObject().put("lockedSafetyMode", false)))
                .put("videoId", id)
                .put("contentCheckOk", true)
                .put("racyCheckOk", true)
                .toString().toByteArray()
            val data = try {
                playerRequest("$HOME/youtubei/v1/player?prettyPrint=false", { conn ->
                    conn.requestMethod = "POST"
                    conn.doOutput = true
                    conn.setFixedLengthStreamingMode(body.size)
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.setRequestProperty("User-Agent", c.userAgent)
                    conn.setRequestProperty("Origin", HOME)
                    conn.setRequestProperty("Referer", "$HOME/watch?v=$id")
                    conn.setRequestProperty("X-YouTube-Client-Name", c.clientId)
                    conn.setRequestProperty("X-YouTube-Client-Version", c.clientVersion)
                    if (session.cookie.isNotEmpty()) conn.setRequestProperty("Cookie", session.cookie)
                    if (session.token.isNotEmpty()) conn.setRequestProperty("X-Goog-Visitor-Id", session.token)
                    conn.outputStream.use { it.write(body) }
                }) { conn ->
                    JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                }
            } catch (e: IOException) {
                if (stopped) throw e
                hadTransient = true
                continue
            }
            val ps = data.optJSONObject("playabilityStatus")
            val status = ps?.optString("status").orEmpty()
            val reason = ps?.optString("reason").orEmpty()
            if (isAuthBlocked(status, reason)) {
                throw InvalidResponse(reason.ifEmpty { "Sign-in or age verification required" })
            }
            if (status != "OK") {
                if (reason.isNotEmpty()) lastReason = reason
                continue
            }
            if (data.optJSONObject("videoDetails")?.optBoolean("isLive") == true) {
                throw InvalidResponse("Live streams are unsupported")
            }
            val master = data.optJSONObject("streamingData")?.optString("hlsManifestUrl").orEmpty()
            if (master.startsWith("https://")) {
                activePlayerAgent = c.userAgent
                return c.userAgent to data
            }
        }
        if (attempt == 0) {
            clearPersistedSession()
            if (!hadTransient && lastReason.isEmpty()) break
        }
    }
    throw InvalidResponse(lastReason)
}

internal data class Format(
    val key: String, val label: String, val height: Int, val video: String?, val audio: String,
    val width: Int = 0, val codec: String = "", var estimate: Long = 0L,
    val probeUrl: String = "", val probeHeaders: Map<String, String> = emptyMap(),
    var exactSize: Boolean = false,
    val fps: Int = 0,
    val probeAudioUrl: String = "",
    val ext: String = if (video == null) "m4a" else "mp4",
    val audioSummary: String = if (video == null) "AAC" else "AAC"
) {
    fun containerExt() = ext.ifBlank { if (video == null) "m4a" else "mp4" }
    fun subtitle(): String {
        val parts = ArrayList<String>(4)
        if (width > 0 && height > 0) parts.add("${width}×${height}")
        if (fps > 0) parts.add("${fps}fps")
        val container = containerExt().uppercase()
        if (video != null && audioSummary.isNotEmpty()) parts.add("$container + $audioSummary")
        else parts.add(container)
        return parts.joinToString(" · ")
    }
    fun needsSizeProbe(): Boolean = !exactSize && (probeUrl.isNotEmpty() || probeAudioUrl.isNotEmpty())
}

internal data class AdaptiveHints(
    val labelsByDims: Map<Pair<Int, Int>, String> = emptyMap(),
    val labelsByHeight: Map<Int, String> = emptyMap(),
    val videoSizes: Map<Triple<Int, String, Boolean>, Long> = emptyMap(),
    val videoFps: Map<Pair<Int, String>, Int> = emptyMap(),
    val audioLowBytes: Long = 0L,
    val audioHighBytes: Long = 0L,
    val audioExact: Boolean = false
)

internal fun extractAdaptiveHints(streams: JSONObject, seconds: Long): AdaptiveHints {
    val labelsByDims = HashMap<Pair<Int, Int>, String>()
    val labelsByHeight = HashMap<Int, String>()
    val videoSizes = HashMap<Triple<Int, String, Boolean>, Long>()
    val videoFps = HashMap<Pair<Int, String>, Int>()
    var audioLowClen = 0L
    var audioHighClen = 0L
    var audioLowEst = 0L
    var audioHighEst = 0L

    streams.optJSONArray("adaptiveFormats")?.let { arr ->
        for (i in 0 until arr.length()) {
            val f = arr.optJSONObject(i) ?: continue
            val mime = f.optString("mimeType").lowercase()
            val codecsRaw = mime.substringAfter("codecs=\"", "").substringBefore('"').trim()
            val w = f.optInt("width", 0)
            val h = f.optInt("height", 0)
            val label = f.optString("qualityLabel").trim()
            val fps = f.optDouble("fps", 0.0).takeIf { it.isFinite() && it > 0.0 }?.roundToInt() ?: 0
            val clen = f.optString("contentLength").toLongOrNull()
                ?: f.optLong("contentLength", 0L).takeIf { it > 0L } ?: 0L
            val br = f.optLong("averageBitrate", 0L).takeIf { it > 0L } ?: f.optLong("bitrate", 0L)

            if (mime.startsWith("video/")) {
                if (label.isNotBlank() && h > 0) {
                    val canonical = parseNoteTier(label)?.let { "${it}p" } ?: label
                    if (w > 0) labelsByDims.putIfAbsent(w to h, canonical)
                    labelsByHeight.putIfAbsent(h, canonical)
                }
                val fam = codecFamily(codecsRaw)
                if (h > 0 && fam.isNotEmpty()) {
                    if (fps > 0) videoFps[h to fam] = maxOf(videoFps[h to fam] ?: 0, fps)
                    if (clen > 0L) {
                        val hfr = fps >= 48
                        val k = Triple(h, fam, hfr)
                        videoSizes[k] = maxOf(videoSizes[k] ?: 0L, clen)
                    }
                }
            } else if (mime.startsWith("audio/mp4")) {
                val low = br in 1L until 80_000L
                if (clen > 0L) {
                    if (low) audioLowClen = maxOf(audioLowClen, clen)
                    else audioHighClen = maxOf(audioHighClen, clen)
                } else if (seconds > 0L && br > 0L) {
                    val est = br * seconds / 8L
                    if (low) audioLowEst = maxOf(audioLowEst, est)
                    else audioHighEst = maxOf(audioHighEst, est)
                }
            }
        }
    }
    val hasExactAudio = audioHighClen > 0L || audioLowClen > 0L
    return AdaptiveHints(
        labelsByDims = labelsByDims,
        labelsByHeight = labelsByHeight,
        videoSizes = videoSizes,
        videoFps = videoFps,
        audioLowBytes = if (audioLowClen > 0L) audioLowClen else audioLowEst,
        audioHighBytes = if (audioHighClen > 0L) audioHighClen else audioHighEst,
        audioExact = hasExactAudio
    )
}

internal data class Video(
    val id: String,
    val title: String,
    val formats: List<Format>,
    val created: Long,
    val thumbnail: String = "",
    val durationMs: Long = 0L
) {
    // Read only manifest text while the quality picker is open. No media requests
    // are made until the user confirms. Bound the cache to one audio/video pair.
    private class Preparation(link: String) {
        val job = HttpJob()
        val task = pages.submit(Callable { job.parts(link) })
        fun cancel() {
            job.cancel(false)
            task.cancel(false)
        }
    }
    private val pending = HashMap<String, Preparation>()
    @Synchronized fun prepare(format: Format) {
        if (format.key.startsWith("ytdlp:")) return
        val urls = listOfNotNull(format.video, format.audio)
        val iterator = pending.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key !in urls) {
                entry.value.cancel()
                iterator.remove()
            }
        }
        for (url in urls) pending.getOrPut(url) { Preparation(url) }
    }
    @Synchronized fun cancelPreparation() {
        pending.values.forEach { it.cancel() }
        pending.clear()
    }
    fun playlist(job: HttpJob, link: String): List<Part> {
        val prepared = synchronized(this) { pending.remove(link) }
        if (prepared != null) {
            try { return job.attached(prepared.job) { prepared.task.get() } }
            catch (_: ExecutionException) { job.check() }
        }
        return job.parts(link)
    }
}

private fun HttpJob.parts(url: String) = inspect(url).singleOrNull()?.parts
    ?.takeIf { it.isNotEmpty() } ?: throw InvalidResponse("Missing stream segments")

internal fun videoFormats(
    tracks: List<Track>,
    labels: Map<Pair<Int, Int>, String>,
    seconds: Long = 0,
    audioFallbackBytes: Long = 0L,
    hints: AdaptiveHints = AdaptiveHints(),
    clientAgent: String = PLAYER_AGENT
): List<Format> {
    val audio = tracks.filter { it.info["TYPE"] == "AUDIO" }.maxByOrNull {
        val name = it.info["NAME"].orEmpty().lowercase()
        (if ("original" in name) 20 else 0) +
            (if (it.info["DEFAULT"] == "YES") 10 else 0) +
            (if (it.info["GROUP-ID"] == "234") 4 else 0) +
            (if (it.info["AUTOSELECT"] == "YES") 2 else 0)
    } ?: throw InvalidResponse("No playable audio track")

    val audioItag = Uri.parse(audio.url).mediaParam("itag").toIntOrNull()
    val isLowAudio = audioItag == 233 || audio.info["GROUP-ID"] == "233"
    val hintAudio = if (isLowAudio) {
        hints.audioLowBytes.takeIf { it > 0L } ?: hints.audioHighBytes
    } else {
        hints.audioHighBytes.takeIf { it > 0L } ?: hints.audioLowBytes
    }
    val audioBw = (audio.info["AVERAGE-BANDWIDTH"] ?: audio.info["BANDWIDTH"])?.toLongOrNull() ?: 0L
    val audioEst = when {
        hintAudio > 0L -> hintAudio
        seconds > 0L && audioBw > 0L -> audioBw * seconds / 8L
        audioFallbackBytes > 0L -> audioFallbackBytes
        seconds > 0L -> ((if (isLowAudio) 48_000L else 128_000L) * seconds) / 8L
        else -> 0L
    }
    val headers = mapOf("User-Agent" to clientAgent)

    val formats = ArrayList<Format>()
    val sorted = tracks.sortedByDescending { it.info["BANDWIDTH"]?.toLongOrNull() ?: 0 }
    for (t in sorted) {
        val info = t.info
        val resolution = info["RESOLUTION"] ?: continue
        val width = resolution.substringBefore('x').toIntOrNull() ?: continue
        val height = resolution.substringAfter('x').toIntOrNull() ?: continue
        val rawCodec = info["CODECS"]?.substringBefore(',')?.trim().orEmpty()
        val codec = when (rawCodec.substringBefore('.').lowercase()) {
            "avc1" -> "H.264"
            "vp09", "vp9" -> "VP9"
            else -> continue
        }
        val itag = Uri.parse(t.url).mediaParam("itag").toIntOrNull() ?: continue
        val tier = labels[width to height]
            ?: hints.labelsByDims[width to height]
            ?: hints.labelsByHeight[height]
            ?: "${minOf(width, height)}p"
        if (formats.any { it.label == "$tier · $codec" }) continue

        val fam = codecFamily(rawCodec)
        val parsedFps = info["FRAME-RATE"]?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }?.roundToInt() ?: 0
        val fps = if (parsedFps > 0) parsedFps else (hints.videoFps[height to fam] ?: 0)
        val hfr = fps >= 48
        val hintVideo = hints.videoSizes[Triple(height, fam, hfr)]
            ?: hints.videoSizes[Triple(height, fam, !hfr)]
            ?: 0L
        val bandwidth = (info["AVERAGE-BANDWIDTH"] ?: info["BANDWIDTH"])?.toLongOrNull() ?: 0L
        val videoEst = when {
            hintVideo > 0L -> hintVideo
            seconds > 0L && bandwidth > 0L -> bandwidth * seconds / 8L
            else -> 0L
        }
        val est = if (videoEst > 0L) videoEst + audioEst else 0L
        formats.add(Format(
            key = "yt:$itag",
            label = "$tier · $codec",
            height = height,
            video = t.url,
            audio = audio.url,
            width = width,
            codec = rawCodec,
            estimate = est,
            probeUrl = t.url,
            probeHeaders = headers,
            exactSize = false,
            fps = fps,
            probeAudioUrl = audio.url,
            ext = "mp4",
            audioSummary = "AAC"
        ))
    }
    formats.sortWith(compareByDescending<Format> { it.height }.thenBy { it.label })
    formats.add(Format(
        key = "yt:audio",
        label = "Audio only · AAC",
        height = 0,
        video = null,
        audio = audio.url,
        estimate = audioEst,
        probeUrl = audio.url,
        probeHeaders = headers,
        exactSize = false,
        ext = "m4a",
        audioSummary = "AAC"
    ))
    return formats
}

@Volatile private var lastVideo: Video? = null
internal fun HttpJob.lookupVideo(url: String, refresh: Boolean = false): Video {
    val id = youtubeId(url) ?: throw InvalidResponse("Invalid YouTube link")
    if (!refresh) lastVideo?.takeIf { it.id == id && now - it.created < 5 * 60_000 }?.let { return it }
    val (clientUa, data) = retry(2) { playerData(id) }
    val streams = data.optJSONObject("streamingData") ?: throw InvalidResponse("No streams available")
    val title = data.optJSONObject("videoDetails")?.optString("title").orEmpty().ifEmpty { "Video" }
    val seconds = data.optJSONObject("videoDetails")?.optLong("lengthSeconds") ?: 0L
    val thumbArr = data.optJSONObject("videoDetails")?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
    val thumb = if (thumbArr != null && thumbArr.length() > 0) {
        var picked = ""
        for (i in 0 until thumbArr.length()) {
            val item = thumbArr.optJSONObject(i) ?: continue
            val u = item.optString("url")
            if (u.startsWith("http")) {
                picked = u
                if (item.optInt("width") >= 320) break
            }
        }
        picked
    } else "https://i.ytimg.com/vi/$id/mqdefault.jpg"
    val hints = extractAdaptiveHints(streams, seconds)
    val master = streams.optString("hlsManifestUrl")
    if (!master.startsWith("https://")) throw InvalidResponse("This video has no supported playlist")
    status("Loading YouTube quality list…")
    val options = videoFormats(inspect(master), hints.labelsByDims, seconds, hints.audioHighBytes, hints, clientUa)
    return Video(id, title, options, now, thumb, seconds * 1000L).also { lastVideo = it }
}
