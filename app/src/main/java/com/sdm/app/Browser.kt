package com.sdm.app

import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.text.TextUtils
import android.view.*
import android.webkit.*
import android.widget.*
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicInteger

private val mediaExt = setOf("mp4", "m4v", "m4a", "webm", "mkv", "mov", "mp3", "ogg", "opus", "flac", "aac", "vtt", "srt", "wav")
fun isManifest(url: String): Boolean {
    val path = Uri.parse(url).path?.lowercase() ?: return false
    return path.endsWith(".m3u8") || path.endsWith(".mpd") || path.contains("/api/manifest/hls") || path.contains("/api/manifest/dash")
}

private val directDownloadExt = setOf(
    "mp4", "m4v", "m4a", "webm", "mkv", "mov", "mp3", "ogg", "opus", "flac", "aac", "wav",
    "zip", "rar", "7z", "tar", "gz", "xz", "bz2", "apk", "pdf", "iso", "jpg", "jpeg", "png", "gif", "webp"
)
fun isVideoPage(url: String): Boolean {
    val uri = Uri.parse(url)
    val host = uri.host?.lowercase() ?: return false
    if (isManifest(url)) return false
    val pathExt = uri.path?.substringAfterLast('/')?.substringAfterLast('.', "")?.lowercase().orEmpty()
    if (pathExt in directDownloadExt) return false
    val domains = listOf(
        "youtu.be", "youtube.com", "instagram.com", "facebook.com", "fb.watch", "fb.com",
        "tiktok.com", "dailymotion.com", "dai.ly", "vimeo.com", "x.com", "twitter.com",
        "reddit.com", "redd.it", "threads.net", "twitch.tv", "bilibili.com", "b23.tv",
        "pinterest.com", "pin.it", "soundcloud.com", "streamable.com",
        "rumble.com", "odysee.com", "bandcamp.com", "vk.com", "kick.com", "loom.com",
        "ted.com", "bsky.app", "tumblr.com", "imgur.com", "mixcloud.com", "nicovideo.jp",
        "ok.ru", "rutube.ru", "snapchat.com", "linkedin.com"
    )
    return domains.any { host == it || host.endsWith(".$it") }
}

// Created only on the first visit to Browser; the WebView itself is initialized on the
// next idle frame after the Start Page paints so switching to Browser is instant (0 ms jank).
// No JavaScript interface is exposed to pages.
private val genericStreamStems = setOf(
    "master", "index", "playlist", "video", "stream", "chunklist", "manifest", "media", "hls", "dash", "videoplayback"
)
private val spriteVttNames = setOf("thumbs.vtt", "thumb.vtt", "sprite.vtt", "sprites.vtt", "preview.vtt", "thumbnails.vtt", "storyboard.vtt")
private val nonContentReferrerHosts = listOf(
    "google.", "bing.", "duckduckgo.", "yahoo.", "yandex.", "baidu.", "brave.",
    "t.co", "x.com", "twitter.com", "facebook.com", "instagram.com", "reddit.com"
)
private val genericPageTitles = setOf(
    "player", "embed", "video", "video player", "watch", "watch online", "home",
    "loading", "untitled", "stream", "hls", "just a moment", "attention required"
)
private val htmlTitleRe = Regex("""<meta\s+[^>]*property=["']og:title["'][^>]*content=["']([^"']{3,160})["']|<meta\s+[^>]*content=["']([^"']{3,160})["'][^>]*property=["']og:title["']|<title[^>]*>([^<]{3,160})</title>""", RegexOption.IGNORE_CASE)
private val mediaProbePool = workerPool(3)

private fun hostOf(rawUrl: String?): String? {
    if (rawUrl.isNullOrBlank()) return null
    return runCatching { Uri.parse(rawUrl).host?.lowercase()?.removePrefix("www.") }.getOrNull()?.takeIf { it.isNotBlank() }
}

private fun isCrossOriginHost(a: String?, b: String?): Boolean {
    val h1 = hostOf(a) ?: return false
    val h2 = hostOf(b) ?: return false
    return h1 != h2 && !h1.endsWith(".$h2") && !h2.endsWith(".$h1")
}

private fun isGenericPageTitle(raw: String?): Boolean {
    val t = raw?.trim()?.lowercase().orEmpty()
    if (t.length < 3) return true
    if (t in genericPageTitles) return true
    return t.contains("cloudflare") || t.contains("attention required") || t.contains("just a moment")
}

private fun cleanPageTitle(raw: String?): String {
    if (raw.isNullOrBlank()) return ""
    return raw
        .replace("&amp;", "&")
        .replace("&#39;", "'")
        .replace("&quot;", "\"")
        .replace(Regex("""\s*[-–|•]\s*(Watch\s+Online|Full\s+Episode|ApneTV|HD|Free).*$""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s*\|.*$"""), "")
        .trim()
        .take(120)
}

private fun probeEmbedTitle(embedUrl: String, parentUrl: String, job: HttpJob): String? {
    val path = runCatching { Uri.parse(embedUrl).path.orEmpty() }.getOrDefault("")
    if (path.length <= 1) return null
    return runCatching {
        val conn = (java.net.URL(embedUrl).openConnection() as java.net.HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = 3000
            readTimeout = 3000
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36")
            if (parentUrl.isNotBlank()) setRequestProperty("Referer", parentUrl)
        }
        try {
            if (conn.responseCode !in 200..299) return@runCatching null
            val ct = conn.contentType?.lowercase().orEmpty()
            if (ct.isNotEmpty() && !ct.contains("html")) return@runCatching null
            val buf = ByteArray(32 * 1024)
            var total = 0
            conn.inputStream.use { ins ->
                while (total < buf.size) {
                    if (job.stopped) return@runCatching null
                    val n = ins.read(buf, total, buf.size - total)
                    if (n <= 0) break
                    total += n
                }
            }
            val html = String(buf, 0, total, Charsets.UTF_8)
            val m = htmlTitleRe.find(html) ?: return@runCatching null
            val raw = (m.groupValues[1].ifBlank { m.groupValues[2] }.ifBlank { m.groupValues[3] }).trim()
            val cleaned = cleanPageTitle(raw)
            cleaned.takeUnless { isGenericPageTitle(it) }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()
}

private fun friendlyMediaName(rawUrl: String, pageTitle: String?): String {
    val fromUrl = urlName(rawUrl)
    val stem = fromUrl.substringBeforeLast('.').lowercase()
    val ext = fromUrl.substringAfterLast('.', "").lowercase()
    val cleanedPage = safeName(cleanPageTitle(pageTitle))
    if (cleanedPage.length >= 3 && (stem.isBlank() || stem in genericStreamStems || fromUrl.startsWith("video/", true))) {
        val outExt = when {
            ext == "m3u8" || ext == "mpd" || isManifest(rawUrl) -> "ts"
            ext.isNotBlank() && ext.length <= 5 -> ext
            else -> "mp4"
        }
        return "$cleanedPage.$outExt"
    }
    if (isManifest(rawUrl) && (ext == "m3u8" || ext == "mpd")) {
        return "${fromUrl.substringBeforeLast('.')}.ts"
    }
    return fromUrl
}

class Browser(private val a: MainActivity) {
    private data class Capture(
        var title: String,
        val referrer: String,
        var sizeBytes: Long = -1L,
        var exactSize: Boolean = false,
        var resolvedEmbedTitle: Boolean = false
    )
    private val address = a.field("Search or enter website")
    private val webHost = FrameLayout(a)
    private var web: WebView? = null
    private var pendingUrl: String? = null
    private val captures = LinkedHashMap<String, Capture>()
    private val shieldIcon = ImageView(a)
    private val shieldCount = a.label("", 10, Color.WHITE, true)
    private val goIcon = a.icon(R.drawable.ic_forward, "Go", a.accent) { load(address.text.toString()) }
    private val backBtn = a.icon(R.drawable.ic_back, "Back", a.fg) { back() }
    private val mediaBtn = a.stack(true)
    private val mediaIcon = a.symbol(R.drawable.ic_download, a.accent)
    private val mediaCount = a.label("", 12, Color.WHITE, true)
    private var lastShieldKey = -1
    private var lastMediaKey = -1
    private val progress = ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal)
    private val browserTitle = a.label("Browser", 28, a.fg, true)
    private val protectionDot = a.symbol(R.drawable.ic_shield_check, a.ok)
    private val protectionLabel = a.medium("", 13, a.ok)
    private val protectionPill = a.stack(true)
    private val startPage = buildStartPage()
    private val blockedOnPage = AtomicInteger(0)
    @Volatile private var pageHost: String? = null
    @Volatile private var generation = 0
    @Volatile private var clearHistoryOnBlank = false
    private var destroyed = false
    val url get() = web?.url?.takeUnless { it == "about:blank" } ?: pendingUrl

    val root = with(a) {
        stack().apply {
            setBackgroundColor(bg)
            browserTitle.setPadding(dp(20), dp(14), dp(16), 0)
            put(browserTitle)
            // Single compact top toolbar: [ < ] [ shield  omnibar  go/reload ] [ ↓ N ]
            // Bottom browser toolbar removed for a cleaner, taller viewport.
            put(stack(true).apply {
                setPadding(dp(12), dp(10), dp(12), dp(10))
                backBtn.pad(9)
                backBtn.visibility = View.GONE
                put(backBtn, 40, 40)
                val omni = stack(true).apply {
                    background = bordered(card, edge, 16)
                    val shieldWrap = FrameLayout(a).apply {
                        background = ripple(0, 12)
                        contentDescription = "Ad blocking"
                        shieldIcon.pad(9)
                        addView(shieldIcon, FrameLayout.LayoutParams(dp(38), dp(38), Gravity.CENTER))
                        shieldCount.apply {
                            gravity = Gravity.CENTER
                            pad(4, 1)
                            visibility = View.GONE
                        }
                        addView(shieldCount, FrameLayout.LayoutParams(wrap, dp(15), Gravity.END or Gravity.TOP).apply {
                            topMargin = dp(3); marginEnd = dp(1)
                        })
                        setOnClickListener { showAdblockSheet() }
                    }
                    put(shieldWrap, 44, 44)
                    address.apply {
                        background = null
                        textSize = 14f
                        setPadding(dp(2), 0, dp(2), 0)
                        setSelectAllOnFocus(true)
                        setOnEditorActionListener { _, _, _ -> load(text.toString()); true }
                        setOnFocusChangeListener { _, focused ->
                            updateGoIcon(focused)
                        }
                    }
                    put(address, 0, 44, 1f)
                    goIcon.pad(10)
                    put(goIcon, 40, 44)
                }
                put(omni, 0, 46, 1f, 4)
                mediaBtn.apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(10), 0, dp(10), 0)
                    contentDescription = "Download media"
                    put(mediaIcon, 18, 18)
                    mediaCount.setSingleLine()
                    mediaCount.visibility = View.GONE
                    put(mediaCount, wrap, wrap, gap = 5)
                    visibility = View.GONE
                    setOnClickListener { showMedia() }
                }
                put(mediaBtn, wrap, 40, gap = 8)
            })
            put(progress, fill, 2)
            put(FrameLayout(a).apply {
                addView(webHost, FrameLayout.LayoutParams(fill, fill))
                addView(startPage, FrameLayout.LayoutParams(fill, fill))
            }, fill, 0, 1f)
        }
    }

    init {
        VideoEngine.browserUsed = true
        progress.visibility = View.INVISIBLE
        updateShield()
        updateMediaPill(0)
        updateNavButtons()
        // Paint the native Browser Start Page and tab ripple first, then warm up Chromium after it settles.
        webHost.postDelayed({
            if (!destroyed && web == null) ensureWebView()
        }, 650L)
    }

    private fun ensureWebView(): WebView {
        web?.let { return it }
        val wv = WebView(a)
        web = wv
        webHost.addView(wv, FrameLayout.LayoutParams(fill, fill))
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            javaScriptCanOpenWindowsAutomatically = false
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSupportMultipleWindows(false)
            mediaPlaybackRequiresUserGesture = true
        }
        wv.webChromeClient = object : WebChromeClient() {
            private var injectedEarlyGen = -1
            private var injectedMidGen = -1
            override fun onProgressChanged(view: WebView, value: Int) {
                progress.progress = value
                progress.visibility = if (value in 1..99) View.VISIBLE else View.INVISIBLE
                if (AdBlock.isEnabled(a) && !AdBlock.isAllowlisted(a, pageHost)) {
                    if (value >= 15 && injectedEarlyGen != generation) {
                        injectedEarlyGen = generation
                        view.evaluateJavascript(AdBlock.cosmeticJs, null)
                    } else if (value >= 55 && injectedMidGen != generation) {
                        injectedMidGen = generation
                        view.evaluateJavascript(AdBlock.cosmeticJs, null)
                    }
                }
            }
            override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?): Boolean {
                // Always deny popup ad tabs/windows.
                if (AdBlock.isEnabled(a) && !AdBlock.isAllowlisted(a, pageHost)) {
                    bumpBlocked()
                }
                return false
            }
        }
        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                if (u.scheme != "https" && u.scheme != "http") return true
                if (AdBlock.isEnabled(a) && !AdBlock.isAllowlisted(a, pageHost) && AdBlock.isAdNavigation(u)) {
                    bumpBlocked()
                    a.toast("Blocked popup ad")
                    return true
                }
                return false
            }
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                generation++
                captures.clear()
                blockedOnPage.set(0)
                pendingUrl = null
                pageHost = AdBlock.normalizeHost(Uri.parse(url).host)
                updateMediaPill(0, url)
                updateShield()
                if (url == "about:blank") {
                    address.setText("")
                    startPage.visibility = View.VISIBLE
                    browserTitle.visibility = View.VISIBLE
                    updateGoIcon(address.hasFocus())
                    updateMediaPill(0, null)
                    updateShield()
                    updateNavButtons()
                    return
                }
                clearHistoryOnBlank = false
                browserTitle.visibility = View.GONE
                address.setText(url)
                address.setSelection(0)
                startPage.visibility = View.GONE
                updateGoIcon(address.hasFocus())
                updateNavButtons()
                if (AdBlock.isEnabled(a) && !AdBlock.isAllowlisted(a, pageHost)) {
                    view.evaluateJavascript(AdBlock.cosmeticJs, null)
                }
            }
            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                if (url != "about:blank") {
                    if (!address.hasFocus()) {
                        address.setText(url)
                        address.setSelection(0)
                    }
                    pageHost = AdBlock.normalizeHost(Uri.parse(url).host)
                    updateMediaPill(captures.size, url)
                    updateNavButtons()
                }
            }
            override fun onPageFinished(view: WebView, url: String) {
                if (url == "about:blank" && clearHistoryOnBlank) {
                    clearHistoryOnBlank = false
                    view.clearHistory()
                }
                updateNavButtons()
                updateShield()
                updateMediaPill(captures.size, url)
                if (url != "about:blank" && AdBlock.isEnabled(a) && !AdBlock.isAllowlisted(a, pageHost)) {
                    view.evaluateJavascript(AdBlock.cosmeticJs, null)
                }
            }
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val u = request.url
                if (u.scheme != "http" && u.scheme != "https") return null
                // Block ads/trackers/popunders on subresources (never main frame, never media streams).
                if (!request.isForMainFrame && AdBlock.isEnabled(a) && !AdBlock.isAllowlisted(a, pageHost)) {
                    if (AdBlock.shouldBlockUrl(u, pageHost)) {
                        AdBlock.recordBlocked()
                        val n = blockedOnPage.incrementAndGet()
                        if (n <= 3 || n % 4 == 0) view.post { if (!destroyed) updateShield() }
                        return AdBlock.emptyResponse()
                    }
                }
                if (request.method != "GET" || request.isForMainFrame) return null
                val path = u.path?.lowercase() ?: return null
                if (path.substringAfterLast('.') in mediaExt || path.endsWith(".m3u8") || path.endsWith(".mpd") ||
                    path.contains("/api/manifest/hls") || path.contains("/api/manifest/dash") ||
                    (path.endsWith("/videoplayback") && u.getQueryParameter("range") == null)) {
                    val reqRef = request.requestHeaders?.entries
                        ?.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value
                        ?.takeIf { it.isNotBlank() }
                    val current = generation
                    view.post { if (!destroyed && current == generation) record(u.toString(), reqRef) }
                }
                return null
            }
        }
        wv.setDownloadListener { target, _, disposition, mime, _ ->
            if (runCatching { httpUrl(target) }.isFailure) a.toast("Only HTTP and HTTPS downloads are supported")
            else a.options(target, url.orEmpty(), if (disposition == null) "" else URLUtil.guessFileName(target, disposition, mime))
        }
        wv.setOnLongClickListener {
            val hit = wv.hitTestResult
            val link = hit.extra
            if (link != null && link.startsWith("http") && hit.type in arrayOf(WebView.HitTestResult.SRC_ANCHOR_TYPE,
                    WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE, WebView.HitTestResult.IMAGE_TYPE)) {
                a.options(link, url.orEmpty())
                true
            } else false
        }
        return wv
    }

    private fun buildStartPage(): View = with(a) {
        FrameLayout(a).apply {
            setBackgroundColor(bg)
            val hero = stack().apply {
                gravity = Gravity.CENTER_HORIZONTAL
                pad(32, 0)
                val emblem = symbol(R.drawable.ic_web, accent).apply {
                    background = box(tint, 22)
                    pad(16)
                }
                put(emblem, 64, 64)
                put(label("Browse & download", 23, fg, true).apply {
                    gravity = Gravity.CENTER
                }, wrap, wrap, gap = 20)
                put(label("Play a video on any site, then tap the download button in the top bar.", 14, dim).apply {
                    gravity = Gravity.CENTER
                    setLineSpacing(dp(4).toFloat(), 1f)
                }, fill, wrap, gap = 8)
                protectionPill.apply {
                    pad(14, 0)
                    gravity = Gravity.CENTER
                    put(protectionDot, 16, 16)
                    put(protectionLabel, wrap, wrap, gap = 7)
                    put(symbol(R.drawable.ic_forward, dim).apply { alpha = 0.5f }, 14, 14, gap = 6)
                    setOnClickListener { showAdblockSheet() }
                }
                put(protectionPill, wrap, 38, gap = 22)
            }
            addView(hero, FrameLayout.LayoutParams(fill, wrap, Gravity.CENTER).apply {
                bottomMargin = dp(28)
            })
        }
    }

    private fun updateGoIcon(focused: Boolean) {
        val showGo = focused || startPage.visibility == View.VISIBLE || url == null
        goIcon.setImageResource(if (showGo) R.drawable.ic_forward else R.drawable.ic_retry)
        goIcon.contentDescription = if (showGo) "Go" else "Reload"
        goIcon.setColorFilter(if (showGo) a.accent else a.dim)
        goIcon.setOnClickListener {
            if (showGo) load(address.text.toString()) else web?.reload()
        }
    }

    private fun showHome() {
        browserTitle.visibility = View.VISIBLE
        pendingUrl = null
        clearHistoryOnBlank = true
        web?.let {
            it.stopLoading()
            it.loadUrl("about:blank")
            it.clearHistory()
        }
        address.setText("")
        startPage.visibility = View.VISIBLE
        captures.clear()
        blockedOnPage.set(0)
        pageHost = null
        updateGoIcon(address.hasFocus())
        updateMediaPill(0)
        updateShield()
        updateNavButtons()
    }

    private fun bumpBlocked() {
        AdBlock.recordBlocked()
        blockedOnPage.incrementAndGet()
        webHost.post { if (!destroyed) updateShield() }
    }

    fun updateShield() {
        val enabled = AdBlock.isEnabled(a)
        val allowed = AdBlock.isAllowlisted(a, pageHost)
        val active = enabled && !allowed
        val count = blockedOnPage.get()
        val hasCount = active && count > 0
        val key = (if (enabled) 1 else 0) or (if (active) 2 else 0) or (if (hasCount) 4 else 0) or (if (startPage.visibility == View.VISIBLE) 8 else 0)
        if (key != lastShieldKey) {
            lastShieldKey = key
            if (startPage.visibility == View.VISIBLE) {
                protectionDot.setImageResource(if (enabled) R.drawable.ic_shield_check else R.drawable.ic_shield)
                protectionDot.setColorFilter(if (enabled) a.ok else a.dim)
                protectionLabel.text = if (enabled) "Ad & popup blocking on" else "Ad blocking off"
                protectionLabel.setTextColor(if (enabled) a.ok else a.dim)
                protectionPill.background = a.ripple(if (enabled) a.okBg else a.control, 19)
            }
            shieldIcon.setImageResource(if (active) R.drawable.ic_shield_check else R.drawable.ic_shield)
            shieldIcon.setColorFilter(if (active) a.ok else a.dim)
            shieldCount.visibility = if (hasCount) View.VISIBLE else View.GONE
            if (hasCount) shieldCount.background = a.box(a.ok, 8)
        }
        if (hasCount) {
            val txt = if (count > 99) "99+" else count.toString()
            if (shieldCount.text != txt) shieldCount.text = txt
        }
    }

    private fun isDownloadablePage(u: String?): Boolean {
        if (u.isNullOrBlank()) return false
        if (youtubeLink(u)) return true
        if (!isVideoPage(u)) return false
        val path = Uri.parse(u).path.orEmpty().trim('/')
        return path.isNotEmpty()
    }

    private fun updateMediaPill(count: Int, currentUrl: String? = url) {
        val onHome = startPage.visibility == View.VISIBLE
        if (onHome) {
            mediaBtn.visibility = View.GONE
            return
        }
        val videoPage = isDownloadablePage(currentUrl)
        val active = count > 0 || videoPage
        val key = (if (active) 1 else 0) or (if (count > 0) 2 else 0)
        mediaBtn.visibility = View.VISIBLE
        if (key != lastMediaKey) {
            lastMediaKey = key
            if (active) {
                mediaBtn.background = a.ripple(a.blue, 20)
                mediaIcon.setColorFilter(Color.WHITE)
                mediaCount.setTextColor(Color.WHITE)
            } else {
                mediaBtn.background = a.ripple(a.tint, 20)
                mediaIcon.setColorFilter(a.accent)
                mediaCount.setTextColor(a.accent)
            }
            mediaCount.visibility = if (count > 0) View.VISIBLE else View.GONE
        }
        if (count > 0) {
            val txt = if (count > 99) "99+" else count.toString()
            if (mediaCount.text != txt) mediaCount.text = txt
        }
    }

    private fun updateNavButtons() {
        val onHome = startPage.visibility == View.VISIBLE
        backBtn.visibility = if (onHome) View.GONE else View.VISIBLE
        mediaBtn.visibility = if (onHome) View.GONE else View.VISIBLE
        val lp = (backBtn.parent as? LinearLayout)?.getChildAt(1)?.layoutParams as? LinearLayout.LayoutParams
        lp?.leftMargin = if (onHome) a.dp(4) else a.dp(6)
    }

    private fun showAdblockSheet() {
        val d = Dialog(a)
        val host = pageHost
        val enabled = AdBlock.isEnabled(a)
        val allowed = AdBlock.isAllowlisted(a, host)
        val count = blockedOnPage.get()
        val total = AdBlock.totalBlockedCount(a)
        with(a) {
            val body = sheetBody().apply {
                put(stack(true).apply {
                    put(symbol(if (enabled && !allowed) R.drawable.ic_shield_check else R.drawable.ic_shield,
                        if (enabled && !allowed) ok else dim).apply {
                        background = box(if (enabled && !allowed) okBg else control, 12)
                        pad(8)
                    }, 40, 40)
                    put(stack().apply {
                        put(label("Ad blocking", 21, fg, true))
                        put(label(if (host != null) "$count blocked on $host · $total total" else "$total ads blocked total", 12, dim), gap = 3)
                    }, 0, wrap, 1f, 12)
                    put(icon(R.drawable.ic_close, "Close") { d.dismiss() }, 40, 40)
                }, gap = 12)

                val cardGroup = stack().apply {
                    background = box(card, 20)
                    val globalSwitch = Switch(a).apply {
                        text = "Block ads & popups"
                        textSize = 14f
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        setTextColor(fg)
                        isChecked = enabled
                        pad(16, 0)
                        setOnCheckedChangeListener { _, checked ->
                            AdBlock.setEnabled(a, checked)
                            updateShield()
                            if (url != null) web?.reload()
                            d.dismiss()
                        }
                    }
                    put(globalSwitch, fill, 52)
                    if (host != null && enabled) {
                        put(hairline(), fill, 1)
                        val siteSwitch = Switch(a).apply {
                            text = "Allow ads on $host"
                            textSize = 14f
                            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                            setTextColor(fg)
                            isChecked = allowed
                            pad(16, 0)
                            setOnCheckedChangeListener { _, _ ->
                                AdBlock.toggleAllowlist(a, host)
                                updateShield()
                                web?.reload()
                                d.dismiss()
                            }
                        }
                        put(siteSwitch, fill, 52)
                    }
                }
                put(cardGroup, fill, wrap, gap = 14)
            }
            showSheet(d, body)
        }
    }

    private fun previousPageTitle(currentUrl: String): String? {
        val hist = web?.copyBackForwardList() ?: return null
        val prevIdx = hist.currentIndex - 1
        if (prevIdx < 0) return null
        val prev = hist.getItemAtIndex(prevIdx) ?: return null
        val prevUrl = prev.url ?: return null
        if (!prevUrl.startsWith("http")) return null
        val prevHost = hostOf(prevUrl) ?: return null
        if (!isCrossOriginHost(prevUrl, currentUrl)) return null
        if (nonContentReferrerHosts.any { prevHost.contains(it) }) return null
        val t = cleanPageTitle(prev.title)
        return t.takeUnless { isGenericPageTitle(it) }
    }

    private fun record(raw: String, reqReferrer: String? = null) {
        if (captures.size >= 100 || raw.length > 16384 || runCatching { httpUrl(raw) }.isFailure) return
        val u = Uri.parse(raw)
        val rawName = urlName(raw).lowercase()
        // Ignore thumbnail/sprite VTT storyboards so they don't clutter Detected media.
        if (rawName in spriteVttNames || (rawName.endsWith(".vtt") && ("thumb" in rawName || "sprite" in rawName))) return
        val mime = u.getQueryParameter("mime")
        val currentUrl = url.orEmpty()
        val ref = reqReferrer ?: currentUrl
        val preferredTitle = if (isCrossOriginHost(ref, currentUrl)) {
            previousPageTitle(currentUrl) ?: web?.title
        } else {
            web?.title
        }
        val title = mime?.takeIf { !it.startsWith("video/", true) } ?: friendlyMediaName(raw, preferredTitle)
        if (raw !in captures) {
            captures[raw] = Capture(title.take(120), ref)
            updateMediaPill(captures.size)
        }
    }

    private fun streamFormatTag(link: String): String {
        val p = Uri.parse(link).path?.lowercase().orEmpty()
        return when {
            p.endsWith(".m3u8") || p.contains("/api/manifest/hls") -> "HLS"
            p.endsWith(".mpd") || p.contains("/api/manifest/dash") -> "DASH"
            p.endsWith(".mp4") || p.endsWith(".m4v") -> "MP4"
            p.endsWith(".webm") -> "WEBM"
            p.endsWith(".mp3") -> "MP3"
            p.endsWith(".m4a") || p.endsWith(".aac") -> "M4A"
            else -> p.substringAfterLast('.', "").uppercase().takeIf { it.length in 2..5 } ?: "MEDIA"
        }
    }

    private fun showMedia() {
        val currentUrl = url ?: return a.toast("Open a page first")
        fun showCaptured() {
            // Show video/manifest streams above subtitle tracks.
            val links = captures.keys.sortedBy { link ->
                val p = Uri.parse(link).path?.lowercase().orEmpty()
                when {
                    p.endsWith(".m3u8") || p.endsWith(".mpd") || p.contains("/api/manifest/") -> 0
                    p.endsWith(".vtt") || p.endsWith(".srt") -> 2
                    else -> 1
                }
            }
            if (links.isEmpty()) return a.toast("No media yet. Play the video and tap again.")
            val d = Dialog(a)
            val probeJob = HttpJob(currentUrl)
            val titleViews = HashMap<String, TextView>()
            val subtitleViews = HashMap<String, TextView>()
            val prevTitle = previousPageTitle(currentUrl)
            fun buildMeta(link: String, cap: Capture, probing: Boolean): String {
                val tag = streamFormatTag(link)
                val host = Uri.parse(link).host.orEmpty().removePrefix("www.")
                val sizePart = when {
                    cap.sizeBytes > 0L && cap.exactSize -> size(cap.sizeBytes, precise = true)
                    cap.sizeBytes > 0L -> "~${size(cap.sizeBytes, precise = true)}"
                    probing -> "Checking size…"
                    else -> ""
                }
                return listOf(tag, sizePart, host).filter { it.isNotEmpty() }.joinToString(" · ")
            }
            with(a) {
                val body = sheetBody().apply {
                    put(stack(true).apply {
                        put(badge(R.drawable.ic_video), 42, 42)
                        put(label("Detected media (${links.size})", 20, fg, true), 0, wrap, 1f, 10)
                        put(icon(R.drawable.ic_close, "Close") { d.dismiss() }, 40, 40)
                    }, gap = 8)
                    val list = stack().apply {
                        for (link in links) {
                            val cap = captures[link] ?: continue
                            val mediaRef = cap.referrer.ifBlank { currentUrl }
                            val crossOriginEmbed = isCrossOriginHost(mediaRef, currentUrl)
                            val initialPageTitle = when {
                                cap.resolvedEmbedTitle -> null
                                crossOriginEmbed && prevTitle != null -> prevTitle
                                else -> web?.title
                            }
                            val displayName = if (cap.resolvedEmbedTitle) cap.title
                                else friendlyMediaName(link, initialPageTitle).ifBlank { cap.title }
                            if (!cap.resolvedEmbedTitle && displayName.isNotBlank()) cap.title = displayName
                            val titleView = medium(displayName, 14, fg).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
                            titleViews[link] = titleView
                            val metaView = label(buildMeta(link, cap, cap.sizeBytes <= 0L), 12, dim).apply {
                                setSingleLine()
                                ellipsize = TextUtils.TruncateAt.END
                            }
                            subtitleViews[link] = metaView
                            put(stack(true).apply {
                                background = box(card, 18)
                                pad(14, 11)
                                put(stack().apply {
                                    put(titleView)
                                    put(metaView, gap = 3)
                                }, 0, wrap, 1f)
                                put(icon(R.drawable.ic_play, "Stream in player", accent) {
                                    d.dismiss()
                                    VideoPlayerActivity.open(a, link, cap.title.ifBlank { displayName }, mediaRef)
                                }, 40, 40, gap = 4)
                                put(icon(R.drawable.ic_download, "Download", Color.WHITE) {
                                    d.dismiss()
                                    // Direct 1-tap start — skips the redundant "Add link -> Choose tracks -> Download stream" popup chain.
                                    a.submit(android.os.Bundle().apply {
                                        putString("url", link)
                                        putString("referrer", mediaRef)
                                        putString("name", cap.title.ifBlank { displayName })
                                        putString("folder", a.prefs.getString("folder", "").orEmpty())
                                        putBoolean("wifi", a.prefs.getBoolean("wifi", false))
                                        putInt("connections", a.prefs.setting("connections", 16, 1, 32))
                                        if (cap.sizeBytes > 0L) {
                                            putLong("estimatedTotal", cap.sizeBytes)
                                            putBoolean("exactEstimate", cap.exactSize)
                                        }
                                    })
                                }.apply {
                                    background = ripple(blue, 12)
                                    pad(10)
                                }, 40, 40, gap = 4)
                            }, gap = 8)
                        }
                    }
                    val maxH = (resources.displayMetrics.heightPixels * 0.62f).toInt()
                    put(object : ScrollView(a) {
                        override fun onMeasure(wSpec: Int, hSpec: Int) {
                            super.onMeasure(wSpec, MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST))
                        }
                    }.apply {
                        isVerticalScrollBarEnabled = false
                        addView(list)
                    }, fill, wrap, gap = 6)
                }
                d.setOnDismissListener { probeJob.cancel(false) }
                showSheet(d, body)
            }
            // Probe live sizes (and real embed page titles when wrapped in a 3rd-party iframe) in background.
            for (link in links) {
                val cap = captures[link] ?: continue
                val mediaRef = cap.referrer.ifBlank { currentUrl }
                if (!cap.resolvedEmbedTitle && isCrossOriginHost(mediaRef, currentUrl) && prevTitle == null) {
                    mediaProbePool.execute {
                        val embedTitle = probeEmbedTitle(mediaRef, currentUrl, probeJob) ?: return@execute
                        val betterName = friendlyMediaName(link, embedTitle)
                        a.runOnUiThread {
                            if (destroyed || !d.isShowing || probeJob.stopped) return@runOnUiThread
                            cap.title = betterName
                            cap.resolvedEmbedTitle = true
                            titleViews[link]?.text = betterName
                        }
                    }
                }
                if (cap.sizeBytes > 0L) continue
                val headers = buildMap {
                    if (mediaRef.isNotBlank()) {
                        put("Referer", mediaRef)
                        runCatching {
                            val u = java.net.URL(mediaRef)
                            put("Origin", "${u.protocol}://${u.authority}")
                        }
                    }
                }
                mediaProbePool.execute {
                    val res = runCatching { VideoEngine.probeUrlSize(link, headers, probeJob) }.getOrNull()
                    a.runOnUiThread {
                        if (destroyed || !d.isShowing || probeJob.stopped) return@runOnUiThread
                        if (res != null && res.first > 0L) {
                            cap.sizeBytes = res.first
                            cap.exactSize = res.second
                        }
                        subtitleViews[link]?.text = buildMeta(link, cap, false)
                    }
                }
            }
        }
        if (youtubeLink(currentUrl) || isVideoPage(currentUrl)) a.options(currentUrl, fallback = ::showCaptured)
        else showCaptured()
    }

    fun load(raw: String) {
        val text = raw.trim()
        if (text.isEmpty()) return
        val link = when {
            "://" in text -> text
            ' ' in text || '.' !in text -> "https://www.google.com/search?q=" + URLEncoder.encode(text, "UTF-8")
            else -> "https://$text"
        }
        if (runCatching { httpUrl(link) }.isFailure) { a.toast("Enter a valid address"); return }
        a.dismissKeyboard()
        address.clearFocus()
        val wasOnHome = startPage.visibility == View.VISIBLE
        startPage.visibility = View.GONE
        browserTitle.visibility = View.GONE
        pendingUrl = link
        address.setText(link)
        address.setSelection(0)
        clearHistoryOnBlank = false
        val wv = ensureWebView()
        if (wasOnHome) {
            wv.stopLoading()
            wv.clearHistory()
        }
        updateGoIcon(false)
        updateNavButtons()
        updateMediaPill(captures.size, link)
        wv.loadUrl(link)
    }

    fun back(): Boolean {
        if (startPage.visibility == View.VISIBLE) return false
        val wv = web ?: run { showHome(); return true }
        val history = wv.copyBackForwardList()
        var target = history.currentIndex - 1
        while (target >= 0) {
            val entry = history.getItemAtIndex(target)?.url
            if (entry != null && entry != "about:blank") {
                wv.goBackOrForward(target - history.currentIndex)
                return true
            }
            target--
        }
        showHome()
        return true
    }

    fun pause() {
        AdBlock.flushStats(a)
        web?.onPause()
    }

    fun resume() {
        web?.onResume()
    }

    fun destroy() {
        destroyed = true
        AdBlock.flushStats(a)
        web?.let {
            webHost.removeView(it)
            it.destroy()
        }
        web = null
    }
}
