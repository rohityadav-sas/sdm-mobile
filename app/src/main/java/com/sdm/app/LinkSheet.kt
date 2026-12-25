package com.sdm.app

import android.app.Dialog
import android.content.ClipboardManager
import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.*
import android.widget.*

private val previews = workerPool(3)
private val sizePool = workerPool(4)
private val sharedLink = Regex("""https?://[^\s<>"]+""", RegexOption.IGNORE_CASE)

internal fun firstLink(text: CharSequence?): String? = text?.let { sharedLink.find(it)?.value }
    ?.takeIf { runCatching { httpUrl(it) }.isSuccess }

// Reusable in-window overlay attached once to MainActivity's root FrameLayout.
// Eliminates Dialog/WindowManager IPC, Surface allocation, and view re-inflation so "+" opens instantaneously.
internal class LinkSheet(private val a: MainActivity) {
    val root: FrameLayout
    private val body: LinearLayout
    private val address = a.field("Enter link")
    private val pastePill = a.stack(true)
    private val pasteHost = a.medium("", 13, a.accent)
    private lateinit var clearBtn: ImageView
    private lateinit var goBtn: ImageView

    private val statusCard = a.stack()
    private val statusBar = ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal)
    private val status = a.label("", 13, a.dim)

    private val previewCard = a.stack()
    private val titleView = a.medium("", 14, a.fg)
    private val fileMeta = a.label("", 13, a.accent)
    private lateinit var titleDivider: View
    private lateinit var qualityRow: View
    private val qualityLabel = a.medium("", 14, a.fg)
    private val qualitySize = a.medium("", 13, a.accent)

    private val capturedBtn = a.label("Captured", 14, a.accent, true)
    private val confirm = a.button("Download") { confirm() }

    private var args = Bundle()
    private var fallback: (() -> Unit)? = null
    private var original = ""
    private var clipboardLink: String? = null
    private var suppressWatch = false
    private var lookup: HttpJob? = null
    private var sizeProbe: HttpJob? = null
    private var sizeProbing = false
    private val pickerSizes = HashMap<Format, TextView>()
    private var pickerDialog: Dialog? = null
    private var video: Video? = null
    private var chosen: Format? = null
    private var fileName = ""
    private var generated = ""
    private var lastError = false
    private var submitted = false
    private var isInspected = false
    private var openGen = 0

    val isOpen get() = root.visibility == View.VISIBLE
    private val url get() = address.text.toString().trim()
    private val referrer get() = if (url == original) args.getString("referrer").orEmpty() else ""

    init {
        with(a) {
            body = modalBody().apply {
                put(stack(true).apply {
                    put(badge(R.drawable.ic_link), 38, 38)
                    put(label("Add link", 21, fg, true), 0, wrap, 1f, 12)
                    put(icon(R.drawable.ic_close, "Close") { close() }, 40, 40)
                }, gap = 0)

                address.apply {
                    setSelectAllOnFocus(true)
                    background = null
                    pad(14, 0)
                    setOnEditorActionListener { _, _, _ -> inspect(); true }
                }

                pasteHost.apply {
                    setSingleLine()
                    ellipsize = TextUtils.TruncateAt.END
                    maxWidth = dp(142)
                }
                pastePill.apply {
                    background = ripple(tint, 12)
                    setPadding(dp(10), 0, dp(11), 0)
                    put(symbol(R.drawable.ic_paste, accent), 15, 15)
                    put(pasteHost, wrap, wrap, gap = 5)
                    visibility = View.GONE
                    setOnClickListener {
                        val link = clipboardLink ?: return@setOnClickListener
                        suppressWatch = true
                        address.setText(link)
                        address.setSelection(0)
                        suppressWatch = false
                        dismissKeyboard()
                        inspect()
                    }
                }

                clearBtn = icon(R.drawable.ic_close, "Clear", dim) {
                    address.setText("")
                    address.requestFocus()
                }.apply {
                    pad(9)
                    visibility = View.GONE
                }

                goBtn = icon(R.drawable.ic_forward, "Check link", accent) { inspect() }.apply {
                    background = ripple(tint, 12)
                    pad(8)
                }

                put(stack(true).apply {
                    background = bordered(card, edge, 18)
                    put(address, 0, 52, 1f)
                    put(pastePill, wrap, 34, gap = 4)
                    put(clearBtn, 34, 34, gap = 2)
                    put(goBtn, 36, 36, gap = 2)
                    put(View(a), 8, 1)
                }, gap = 16)

                statusBar.isIndeterminate = true
                statusBar.visibility = View.GONE
                status.setLineSpacing(dp(2).toFloat(), 1f)
                statusCard.apply {
                    pad(14, 11)
                    put(status)
                    put(statusBar, fill, 4, gap = 8)
                    visibility = View.GONE
                }
                put(statusCard, fill, wrap, gap = 10)

                titleView.apply {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }
                fileMeta.apply {
                    setSingleLine()
                    ellipsize = TextUtils.TruncateAt.END
                }
                titleDivider = hairline()
                qualityLabel.apply {
                    setSingleLine()
                    ellipsize = TextUtils.TruncateAt.END
                }
                qualitySize.apply {
                    setSingleLine()
                    gravity = Gravity.END or Gravity.CENTER_VERTICAL
                }
                qualityRow = stack(true).apply {
                    background = ripple(0, 14)
                    pad(14, 0)
                    put(symbol(R.drawable.ic_video, accent), 19, 19)
                    put(qualityLabel, 0, wrap, 1f, 10)
                    put(qualitySize, wrap, wrap, gap = 8)
                    put(symbol(R.drawable.ic_down, dim), 17, 17, gap = 4)
                    setOnClickListener { chooseFormat() }
                }
                previewCard.apply {
                    background = bordered(card, edge, 18)
                    clipToOutline = true
                    put(stack().apply {
                        pad(14, 12)
                        put(titleView)
                        put(fileMeta, gap = 3)
                    })
                    put(titleDivider, fill, 1)
                    put(qualityRow, fill, 50)
                    visibility = View.GONE
                }
                put(previewCard, fill, wrap, gap = 10)

                capturedBtn.apply {
                    gravity = Gravity.CENTER
                    background = ripple(tint, 16)
                    visibility = View.GONE
                    setOnClickListener {
                        val cb = fallback
                        close()
                        cb?.invoke()
                    }
                }
                confirm.background = ripple(blue, 16)
                confirm.textSize = 15f
                put(stack(true).apply {
                    put(capturedBtn, 0, 50, 1f)
                    put(confirm, 0, 50, 1.8f, 0)
                }, gap = 14)
            }

            val scroll = ScrollView(a).apply {
                addView(body)
                isVerticalScrollBarEnabled = false
                isClickable = true
            }

            root = FrameLayout(a).apply {
                setBackgroundColor(0x75000000)
                // Keep INVISIBLE (not GONE) after idle attach so measure/layout completes before first tap.
                visibility = View.INVISIBLE
                isClickable = false
                isFocusable = false
                setOnClickListener { close() }
                val maxW = minOf(resources.displayMetrics.widthPixels - dp(40), dp(420))
                addView(scroll, FrameLayout.LayoutParams(maxW, wrap, Gravity.CENTER))
            }
        }

        address.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun afterTextChanged(s: Editable?) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (suppressWatch) return
                reset()
                updateInputControls()
                if (count > 1 && firstLink(s) == url) inspect()
            }
        })
    }

    fun open(newArgs: Bundle, newFallback: (() -> Unit)? = null) {
        val gen = ++openGen
        args = Bundle(newArgs)
        fallback = newFallback
        original = args.getString("url").orEmpty()
        fileName = args.getString("name").orEmpty()
        generated = args.getString("generated").orEmpty()
        clipboardLink = null
        submitted = false
        reset()

        val hasFallback = fallback != null
        capturedBtn.visibility = if (hasFallback) View.VISIBLE else View.GONE
        (confirm.layoutParams as LinearLayout.LayoutParams).leftMargin = if (hasFallback) a.dp(10) else 0
        address.error = null
        suppressWatch = true
        address.setText(original)
        address.setSelection(0)
        suppressWatch = false
        updateInputControls()

        val ease = android.view.animation.PathInterpolator(0.25f, 0.1f, 0.25f, 1f)
        root.animate().cancel()
        body.animate().cancel()
        root.isClickable = true
        root.isFocusable = true
        root.alpha = 0f
        root.visibility = View.VISIBLE
        root.bringToFront()
        body.scaleX = 0.94f
        body.scaleY = 0.94f
        root.animate().alpha(1f).setDuration(170L).setInterpolator(ease).start()
        body.animate().scaleX(1f).scaleY(1f).setDuration(190L).setInterpolator(ease).start()

        if (original.isNotEmpty()) {
            inspect()
        } else {
            // Read system clipboard off the main thread so "+" opens in a single frame.
            val appCtx = a.applicationContext
            previews.execute {
                val link = runCatching {
                    val clip = appCtx.getSystemService(ClipboardManager::class.java)?.primaryClip
                    val item = if (clip != null && clip.itemCount > 0) clip.getItemAt(0) else null
                    firstLink(item?.text ?: item?.uri?.toString())
                }.getOrNull() ?: return@execute
                val host = runCatching { httpUrl(link).host.removePrefix("www.") }.getOrNull() ?: return@execute
                a.runOnUiThread {
                    if (gen == openGen && isOpen && !a.isDestroyed && !a.isFinishing && original.isBlank() && url.isEmpty()) {
                        clipboardLink = link
                        pasteHost.text = host
                        updateInputControls()
                    }
                }
                if (!youtubeLink(link) && isVideoPage(link)) {
                    runCatching { Thread.sleep(250) }
                    if (gen == openGen && isOpen) runCatching { VideoEngine.ensureInit(appCtx) }
                }
            }
        }
    }

    fun close() {
        if (!isOpen) return
        openGen++
        lookup?.cancel()
        lookup = null
        sizeProbe?.cancel()
        sizeProbe = null
        sizeProbing = false
        pickerDialog?.dismiss()
        pickerDialog = null
        pickerSizes.clear()
        if (!submitted) video?.cancelPreparation()
        video = null
        chosen = null
        a.dismissKeyboard()
        root.isClickable = false
        root.isFocusable = false
        root.animate().cancel()
        body.animate().cancel()
        val myGen = openGen
        body.animate().scaleX(0.95f).scaleY(0.95f).setDuration(120L).start()
        root.animate().alpha(0f).setDuration(130L).withEndAction {
            if (openGen == myGen) {
                root.visibility = View.INVISIBLE
                root.alpha = 1f
                body.scaleX = 1f
                body.scaleY = 1f
            }
        }.start()
    }

    fun save(): Bundle? = if (!isOpen) null else Bundle(args).apply {
        putString("url", url)
        putString("referrer", referrer)
        putString("name", fileName)
        putString("generated", generated)
        putString("stream", chosen?.key)
    }

    private fun updateInputControls() {
        val empty = url.isEmpty()
        val showPaste = empty && clipboardLink != null
        pastePill.visibility = if (showPaste) View.VISIBLE else View.GONE
        clearBtn.visibility = if (!empty) View.VISIBLE else View.GONE
        goBtn.visibility = if (showPaste || isInspected || lookup != null) View.GONE else View.VISIBLE
        goBtn.alpha = if (empty) 0.45f else 1f
    }

    private fun showIdle() {
        statusBar.visibility = View.GONE
        statusCard.visibility = View.GONE
        previewCard.visibility = View.GONE
        lastError = false
    }

    private fun showBusy(text: String) {
        lastError = false
        previewCard.visibility = View.GONE
        statusCard.visibility = View.VISIBLE
        statusCard.background = a.box(a.tint, 16)
        statusBar.visibility = View.VISIBLE
        status.setTextColor(a.fg)
        status.text = text
    }

    private fun showReadyPill(text: String) {
        lastError = false
        statusCard.visibility = View.VISIBLE
        statusCard.background = a.box(a.tint, 16)
        statusBar.visibility = View.GONE
        status.setTextColor(a.accent)
        status.text = text
    }

    private fun showError(text: String) {
        lastError = true
        previewCard.visibility = View.GONE
        statusCard.visibility = View.VISIBLE
        statusCard.background = a.box(a.errorBg, 16)
        statusBar.visibility = View.GONE
        status.setTextColor(a.error)
        status.text = text
    }

    private fun reset() {
        lookup?.cancel()
        lookup = null
        sizeProbe?.cancel()
        sizeProbe = null
        sizeProbing = false
        pickerDialog?.dismiss()
        pickerDialog = null
        pickerSizes.clear()
        video?.cancelPreparation()
        video = null
        chosen = null
        isInspected = false
        if (generated == fileName) fileName = ""
        generated = ""
        showIdle()
        confirm.setText(R.string.download)
        confirm.isEnabled = true
        confirm.alpha = 1f
        updateInputControls()
    }

    private fun suggest(file: String) {
        if (fileName.isEmpty() || fileName == generated) {
            generated = file
            fileName = file
        }
    }

    private fun normalizeInputUrl(): String {
        val raw = url
        if (runCatching { httpUrl(raw) }.isSuccess) return raw
        val extracted = firstLink(raw) ?: return raw
        suppressWatch = true
        address.setText(extracted)
        address.setSelection(0)
        suppressWatch = false
        return extracted
    }

    private fun friendlyProbeError(e: Throwable?): String {
        val msg = e?.message.orEmpty()
        return when {
            "HTTP 404" in msg -> "File not found (404)"
            "HTTP 403" in msg -> "Server refused access (403)"
            "HTTP 410" in msg -> "Link expired or removed (410)"
            "HTTP 401" in msg -> "Sign-in required (401)"
            "HTTP 429" in msg || "Server busy" in msg -> "Server is busy — try again in a moment"
            e is java.net.UnknownHostException -> "Can't find that server"
            e is java.net.SocketTimeoutException -> "Connection timed out"
            e is java.net.ConnectException -> "Couldn't connect to the server"
            msg.isNotBlank() -> msg
            else -> "Could not reach server"
        }
    }

    private fun inspect(forceRefresh: Boolean = false) {
        val target = normalizeInputUrl()
        if (runCatching { httpUrl(target) }.isFailure) { address.error = "Enter an HTTP or HTTPS link"; return }
        reset()
        val yt = youtubeLink(target)
        val site = !yt && isVideoPage(target)
        if (isManifest(target)) {
            isInspected = true
            showReadyPill("HLS/DASH stream ready")
            confirm.setText(R.string.download)
            updateInputControls()
            return
        }
        val videoLookup = yt || site
        if (videoLookup) {
            confirm.isEnabled = false
            confirm.alpha = .55f
            confirm.text = "Checking…"
        }
        val host = runCatching { httpUrl(target).host.removePrefix("www.") }.getOrDefault("server")
        showBusy(if (videoLookup) "Connecting to $host…" else "Checking file on $host…")
        val job = HttpJob(referrer)
        job.onStatus = { text ->
            a.runOnUiThread {
                if (job === lookup && isOpen && !job.stopped) showBusy(text)
            }
        }
        lookup = job
        updateInputControls()
        previews.execute {
            var detectedName = ""
            var length = -1L
            var triedHtmlVideo = false
            val result = runCatching {
                when {
                    yt -> try {
                        job.lookupVideo(target, forceRefresh)
                    } catch (e: Exception) {
                        if (job.stopped) throw e
                        job.status("Trying yt-dlp fallback…")
                        VideoEngine.inspect(a, target, job, forceRefresh)
                    }
                    site -> VideoEngine.inspect(a, target, job, forceRefresh)
                    else -> {
                        job.status("Checking file headers on $host…")
                        val c = job.get(target, "0-0")
                        var htmlPage = false
                        try {
                            val mime = c.contentType.orEmpty().substringBefore(';').trim().lowercase()
                            val disp = c.getHeaderField("Content-Disposition").orEmpty()
                            val path = c.url.path.orEmpty()
                            htmlPage = mime == "text/html" &&
                                !disp.startsWith("attachment", true) &&
                                !path.endsWith(".html", true) && !path.endsWith(".htm", true)
                            if (!htmlPage) {
                                detectedName = c.fileName()
                                length = when (c.responseCode) {
                                    206 -> c.range().size
                                    200 -> c.contentLengthLong
                                    416 -> if (c.emptyRange()) 0 else -1
                                    else -> -1
                                }
                            }
                        } finally { job.close(c) }
                        if (htmlPage) {
                            triedHtmlVideo = true
                            a.runOnUiThread {
                                if (job === lookup && isOpen && !job.stopped) {
                                    confirm.isEnabled = false
                                    confirm.alpha = .55f
                                    confirm.text = "Checking…"
                                }
                            }
                            job.status("Checking $host for video…")
                            VideoEngine.inspect(a, target, job, forceRefresh)
                        } else null
                    }
                }
            }
            a.runOnUiThread {
                if (job !== lookup || !isOpen || job.stopped) return@runOnUiThread
                lookup = null
                confirm.isEnabled = true
                confirm.alpha = 1f
                confirm.setText(R.string.download)
                if (videoLookup || triedHtmlVideo) {
                    val info = result.getOrNull()
                    if (info == null) {
                        val msg = if (triedHtmlVideo) "No video found on this page. Open it in Browser to find media."
                        else VideoEngine.friendlyError(result.exceptionOrNull()?.message)
                        showError(msg)
                        confirm.setText(R.string.retry)
                    } else {
                        isInspected = true
                        video = info
                        val initial = info.formats.firstOrNull { it.key == args.getString("stream") } ?: info.formats.first()
                        choose(initial)
                        probeAllSizes(info, initial)
                    }
                } else {
                    val err = result.exceptionOrNull()
                    if (err != null) {
                        showError(friendlyProbeError(err))
                        confirm.setText(R.string.retry)
                    } else {
                        isInspected = true
                        if (detectedName.isNotEmpty()) suggest(detectedName)
                        statusCard.visibility = View.GONE
                        previewCard.visibility = View.VISIBLE
                        titleView.text = detectedName.ifEmpty { urlName(target) }
                        fileMeta.visibility = View.VISIBLE
                        fileMeta.text = if (length >= 0) size(length, precise = true) else "Size unknown"
                        titleDivider.visibility = View.GONE
                        qualityRow.visibility = View.GONE
                    }
                }
                updateInputControls()
            }
        }
    }

    private fun formatSizeText(f: Format): String = when {
        f.estimate > 0L && f.exactSize -> size(f.estimate, precise = true)
        f.estimate > 0L -> "~${size(f.estimate, precise = true)}"
        sizeProbing && f.needsSizeProbe() -> "Checking…"
        else -> "Size unknown"
    }

    private fun updateSelectedSize() {
        val f = chosen ?: return
        val txt = when {
            f.estimate > 0L && f.exactSize -> size(f.estimate, precise = true)
            f.estimate > 0L -> "~${size(f.estimate, precise = true)}"
            sizeProbing && f.needsSizeProbe() -> "Checking…"
            else -> f.containerExt().uppercase()
        }
        qualitySize.text = txt
    }

    private fun probeAllSizes(info: Video, primary: Format) {
        sizeProbe?.cancel()
        val targets = ArrayList<Format>()
        if (primary.needsSizeProbe()) targets.add(primary)
        for (f in info.formats) if (f !== primary && f.needsSizeProbe()) targets.add(f)
        if (targets.isEmpty()) {
            sizeProbing = false
            return
        }
        val job = HttpJob(referrer)
        sizeProbe = job
        sizeProbing = true
        updateSelectedSize()

        val remaining = java.util.concurrent.atomic.AtomicInteger(targets.size)
        fun onDone(f: Format, res: Pair<Long, Boolean>?) {
            val left = remaining.decrementAndGet()
            a.runOnUiThread {
                if (job !== sizeProbe || !isOpen || job.stopped) return@runOnUiThread
                if (res != null && res.first > 0L) {
                    if (!f.exactSize || res.second) {
                        f.estimate = res.first
                        f.exactSize = res.second
                    }
                }
                if (left <= 0) {
                    sizeProbe = null
                    sizeProbing = false
                    for ((fmt, tv) in pickerSizes) tv.text = formatSizeText(fmt)
                } else {
                    pickerSizes[f]?.text = formatSizeText(f)
                }
                if (chosen === f || left <= 0) updateSelectedSize()
            }
        }

        sizePool.execute {
            val first = targets.first()
            val firstRes = runCatching { VideoEngine.probeFormatSize(first, job) }.getOrNull()
            onDone(first, firstRes)
            if (job.stopped || targets.size <= 1) return@execute
            for (i in 1 until targets.size) {
                val f = targets[i]
                sizePool.execute {
                    val res = if (job.stopped) null else runCatching { VideoEngine.probeFormatSize(f, job) }.getOrNull()
                    onDone(f, res)
                }
            }
        }
    }

    private fun chooseFormat() {
        val formats = video?.formats ?: return
        pickerDialog?.dismiss()
        pickerSizes.clear()
        val d = Dialog(a)
        pickerDialog = d
        with(a) {
            val rows = stack().apply {
                background = box(card, 20)
                clipToOutline = true
                formats.forEachIndexed { idx, f ->
                    if (idx > 0) put(hairline(), fill, 1)
                    val selected = f === chosen
                    val sizeView = medium(formatSizeText(f), 13, if (selected) accent else dim).apply {
                        gravity = Gravity.END or Gravity.CENTER_VERTICAL
                    }
                    pickerSizes[f] = sizeView
                    val radio = View(a).apply {
                        background = if (selected) bordered(tint, accent, 10).apply { setStroke(dp(5), accent) }
                        else bordered(Color.TRANSPARENT, edge, 10).apply { setStroke(dp(2), dim) }
                    }
                    put(stack(true).apply {
                        background = ripple(if (selected) tint else 0, 14)
                        pad(16, 12)
                        put(radio, 18, 18)
                        put(stack().apply {
                            put(medium(f.label, 15, if (selected) accent else fg).apply {
                                setSingleLine()
                                ellipsize = TextUtils.TruncateAt.END
                            })
                            val sub = f.subtitle()
                            if (sub.isNotEmpty()) {
                                put(label(sub, 12, dim).apply {
                                    setSingleLine()
                                    ellipsize = TextUtils.TruncateAt.END
                                }, gap = 2)
                            }
                        }, 0, wrap, 1f, 12)
                        put(sizeView, wrap, wrap, gap = 10)
                        setOnClickListener {
                            choose(f)
                            d.dismiss()
                        }
                    }, fill, wrap)
                }
            }
            val maxHeight = (resources.displayMetrics.heightPixels * 0.62f).toInt()
            val scroller = object : ScrollView(a) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val capped = MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST)
                    super.onMeasure(widthMeasureSpec, capped)
                }
            }.apply {
                isVerticalScrollBarEnabled = false
                addView(rows)
            }
            val body = sheetBody().apply {
                put(stack(true).apply {
                    put(badge(R.drawable.ic_video), 38, 38)
                    put(label("Quality and format", 20, fg, true), 0, wrap, 1f, 12)
                    put(icon(R.drawable.ic_close, "Close") { d.dismiss() }, 40, 40)
                }, gap = 14)
                put(scroller, fill, wrap, gap = 14)
            }
            d.setOnDismissListener {
                if (pickerDialog === d) {
                    pickerDialog = null
                    pickerSizes.clear()
                }
            }
            showSheet(d, body)
        }
    }

    private fun choose(f: Format) {
        val info = video ?: return
        chosen = f
        info.prepare(f)
        statusCard.visibility = View.GONE
        previewCard.visibility = View.VISIBLE
        titleView.text = info.title
        fileMeta.visibility = View.GONE
        titleDivider.visibility = View.VISIBLE
        qualityRow.visibility = View.VISIBLE
        qualityLabel.text = if (f.video == null || f.key.startsWith("ytdlp:")) f.label else "${f.label} + AAC"
        updateSelectedSize()
        val ext = f.containerExt()
        val stem = safeName(info.title.replace('/', '-').replace('\\', '-')).ifEmpty { "Video" }
        val current = fileName
        if (current.isNotEmpty() && current != generated) {
            val swapped = current.replace(Regex("""\.(mp4|m4a|webm|mkv|mp3|opus)$""", RegexOption.IGNORE_CASE), "") + ".$ext"
            if (swapped != current) fileName = swapped
        } else {
            suggest("$stem.$ext")
        }
    }

    private fun confirm() {
        val target = normalizeInputUrl()
        if (runCatching { httpUrl(target) }.isFailure) { address.error = "Enter an HTTP or HTTPS link"; return }
        if (lastError) { inspect(forceRefresh = true); return }
        if ((youtubeLink(target) || isVideoPage(target)) && chosen == null) { inspect(); return }
        val request = save() ?: return
        var file = safeName(fileName)
        chosen?.let {
            val ext = it.containerExt()
            val stripped = file.replace(Regex("""\.(mp4|m4a|webm|mkv|mp3|opus)$""", RegexOption.IGNORE_CASE), "")
            file = stripped.ifBlank { "Video" } + ".$ext"
        }
        request.putString("name", file)
        video?.let { v ->
            if (v.thumbnail.isNotBlank()) request.putString("thumbUrl", v.thumbnail)
            if (v.durationMs > 0L) request.putLong("durationMs", v.durationMs)
        }
        chosen?.let { f ->
            if (f.estimate > 0L) {
                request.putLong("estimatedTotal", f.estimate)
                request.putBoolean("exactEstimate", f.exactSize)
            }
        }
        submitted = true
        close()
        a.submit(request)
    }
}
