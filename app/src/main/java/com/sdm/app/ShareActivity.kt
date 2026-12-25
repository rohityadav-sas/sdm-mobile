package com.sdm.app

import android.app.Dialog
import android.content.Intent
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.view.*
import android.widget.*
import java.net.HttpURLConnection
import java.net.URL

// Ultra-lightweight translucent floating share popup.
// Lives in its own taskAffinity="" so sharing from YouTube/Instagram/Chrome NEVER
// opens or pulls the main SDM app to the foreground. Zero ListView, zero WebView,
// zero Settings inflation — renders in ~10 ms right over the current app.
class ShareActivity : Ui() {
    private val pool = workerPool(3)
    private val sizePool = workerPool(3)
    private lateinit var root: FrameLayout
    private lateinit var cardWrap: LinearLayout
    private lateinit var statusCard: LinearLayout
    private lateinit var statusBar: ProgressBar
    private lateinit var statusText: TextView
    private lateinit var previewCard: LinearLayout
    private lateinit var thumbFrame: FrameLayout
    private lateinit var thumbImg: ImageView
    private lateinit var thumbFallback: ImageView
    private lateinit var durBadge: TextView
    private lateinit var titleView: TextView
    private lateinit var fileMeta: TextView
    private lateinit var titleDivider: View
    private lateinit var qualityRow: View
    private lateinit var qualityLabel: TextView
    private lateinit var qualitySize: TextView
    private lateinit var confirmBtn: TextView

    private var url = ""
    private var fileName = ""
    private var estBytes = -1L
    private var estExact = false
    private var video: Video? = null
    private var chosen: Format? = null
    private var lookup: HttpJob? = null
    private var sizeProbe: HttpJob? = null
    private var sizeProbing = false
    private var lastError = false
    private var closing = false
    private var pendingEnqueue: (() -> Unit)? = null
    private var pickerDialog: Dialog? = null
    private val pickerSizes = HashMap<Format, TextView>()
    private var gen = 0

    override fun onCreate(state: Bundle?) {
        dark = when (prefs.setting("theme", 0, 0, 2)) {
            1 -> false
            2 -> true
            else -> resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        }
        setTheme(if (dark) R.style.Theme_Share_Dark else R.style.Theme_Share)
        super.onCreate(state)
        Downloads.init(applicationContext)
        buildUi()
        setContentView(root)
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT
            ) { closePopup() }
        }
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    @Deprecated("Legacy back handling for API 24+")
    @android.annotation.SuppressLint("GestureBackNavigation")
    override fun onBackPressed() = closePopup()

    override fun onDestroy() {
        lookup?.cancel(false)
        sizeProbe?.cancel(false)
        pickerDialog?.dismiss()
        super.onDestroy()
    }

    private fun buildUi() {
        cardWrap = modalBody().apply {
            // Header row
            put(stack(true).apply {
                put(badge(R.drawable.ic_download), 36, 36)
                put(label("Download", 19, fg, true), 0, wrap, 1f, 11)
                put(icon(R.drawable.ic_close, "Close") { closePopup() }, 38, 38)
            })

            // Progressive status card
            statusBar = ProgressBar(this@ShareActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
                isIndeterminate = true
                indeterminateTintList = android.content.res.ColorStateList.valueOf(accent)
            }
            statusText = label("Checking link…", 13, dim).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            statusCard = stack().apply {
                background = box(card, 16)
                pad(14, 12)
                put(statusText)
                put(statusBar, fill, 4, gap = 8)
            }
            put(statusCard, fill, wrap, gap = 12)

            // Preview card: [thumbnail] + [title / meta] + optional quality row
            thumbFallback = ImageView(this@ShareActivity).apply {
                setImageResource(R.drawable.ic_video)
                setColorFilter(accent)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                pad(12)
            }
            thumbImg = ImageView(this@ShareActivity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                visibility = View.GONE
            }
            durBadge = label("", 10, Color.WHITE, true).apply {
                pad(5, 2)
                background = box(0xb8101217.toInt(), 6)
                visibility = View.GONE
            }
            thumbFrame = FrameLayout(this@ShareActivity).apply {
                background = box(tint, 12)
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, dp(12).toFloat())
                    }
                }
                addView(thumbFallback, FrameLayout.LayoutParams(fill, fill))
                addView(thumbImg, FrameLayout.LayoutParams(fill, fill))
                addView(durBadge, FrameLayout.LayoutParams(wrap, wrap, Gravity.BOTTOM or Gravity.END).apply {
                    marginEnd = dp(4); bottomMargin = dp(4)
                })
            }
            titleView = medium("", 14, fg).apply {
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(dp(2).toFloat(), 1f)
            }
            fileMeta = label("", 12, accent).apply {
                setSingleLine()
                ellipsize = TextUtils.TruncateAt.END
            }
            titleDivider = hairline()
            qualityLabel = medium("", 14, fg).apply {
                setSingleLine()
                ellipsize = TextUtils.TruncateAt.END
            }
            qualitySize = medium("", 13, accent)
            qualityRow = stack(true).apply {
                background = ripple(0, 14)
                pad(14, 0)
                put(symbol(R.drawable.ic_video, accent), 18, 18)
                put(qualityLabel, 0, wrap, 1f, 10)
                put(qualitySize, wrap, wrap, gap = 8)
                put(symbol(R.drawable.ic_down, dim), 16, 16, gap = 4)
                setOnClickListener { openQualityPicker() }
            }
            previewCard = stack().apply {
                background = box(card, 18)
                clipToOutline = true
                put(stack(true).apply {
                    pad(12, 12)
                    put(thumbFrame, 78, 52)
                    put(stack().apply {
                        put(titleView)
                        put(fileMeta, gap = 3)
                    }, 0, wrap, 1f, 11)
                })
                put(titleDivider, fill, 1)
                put(qualityRow, fill, 48)
                visibility = View.GONE
            }
            put(previewCard, fill, wrap, gap = 12)

            confirmBtn = button("Download") { onConfirm() }.apply {
                textSize = 15f
                background = ripple(blue, 16)
            }
            put(confirmBtn, fill, 48, gap = 14)
        }

        root = FrameLayout(this).apply {
            setBackgroundColor(0x75000000)
            setOnClickListener { closePopup() }
            val maxW = minOf(resources.displayMetrics.widthPixels - dp(36), dp(420))
            cardWrap.isClickable = true
            addView(cardWrap, FrameLayout.LayoutParams(maxW, wrap, Gravity.CENTER))
            alpha = 0f
        }
        val ease = android.view.animation.PathInterpolator(0.25f, 0.1f, 0.25f, 1f)
        cardWrap.scaleX = 0.94f
        cardWrap.scaleY = 0.94f
        root.animate().alpha(1f).setDuration(150L).setInterpolator(ease).start()
        cardWrap.animate().scaleX(1f).scaleY(1f).setDuration(170L).setInterpolator(ease).start()
    }

    private fun closePopup() {
        if (closing) return
        closing = true
        lookup?.cancel(false)
        sizeProbe?.cancel(false)
        val ease = android.view.animation.PathInterpolator(0.4f, 0f, 1f, 1f)
        root.animate().alpha(0f).setDuration(110L).setInterpolator(ease)
            .withEndAction { finish(); overridePendingTransition(0, 0) }
            .start()
        cardWrap.animate().scaleX(0.95f).scaleY(0.95f).setDuration(110L).setInterpolator(ease).start()
    }

    private fun handleIntent(intent: Intent) {
        val raw = when (intent.action) {
            Intent.ACTION_VIEW -> intent.dataString
            Intent.ACTION_SEND -> firstLink(
                intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
                    ?: intent.clipData?.let { if (it.itemCount > 0) it.getItemAt(0).text else null }
            )
            else -> null
        }
        if (raw == null || runCatching { httpUrl(raw) }.isFailure) {
            toast("No download link found")
            finish()
            overridePendingTransition(0, 0)
            return
        }
        url = raw
        inspectLink()
    }

    private fun resetView() {
        lookup?.cancel(false)
        sizeProbe?.cancel(false)
        pickerDialog?.dismiss()
        video = null
        chosen = null
        lastError = false
        estBytes = -1L
        estExact = false
        thumbImg.setImageDrawable(null)
        thumbImg.visibility = View.GONE
        thumbFallback.visibility = View.VISIBLE
        durBadge.visibility = View.GONE
        statusCard.visibility = View.VISIBLE
        statusBar.visibility = View.VISIBLE
        statusText.setTextColor(dim)
        previewCard.visibility = View.GONE
        confirmBtn.text = "Download"
        confirmBtn.isEnabled = true
        confirmBtn.alpha = 1f
    }

    private fun showError(msg: String) {
        lastError = true
        statusCard.visibility = View.VISIBLE
        statusBar.visibility = View.GONE
        statusText.setTextColor(error)
        statusText.text = msg
        confirmBtn.text = "Retry"
    }

    private fun inspectLink() {
        val curGen = ++gen
        resetView()
        val target = url
        val host = runCatching { Uri.parse(target).host?.removePrefix("www.").orEmpty() }.getOrDefault("")
        if (isManifest(target)) {
            fileName = urlName(target)
            statusCard.visibility = View.GONE
            previewCard.visibility = View.VISIBLE
            titleDivider.visibility = View.GONE
            qualityRow.visibility = View.GONE
            titleView.text = fileName
            fileMeta.text = if (host.isNotEmpty()) "Stream · $host" else "Stream ready"
            fileMeta.visibility = View.VISIBLE
            return
        }

        val isYt = youtubeLink(target)
        val isPage = isYt || isVideoPage(target)
        statusText.text = when {
            isYt -> "Connecting to YouTube…"
            isPage -> "Starting video extractor…"
            else -> "Checking file…"
        }
        val job = HttpJob()
        lookup = job
        job.onStatus = { text ->
            runOnUiThread {
                if (curGen == gen && !job.stopped && !isDestroyed && !isFinishing) {
                    statusText.text = text
                }
            }
        }

        pool.execute {
            if (isPage) {
                val res = runCatching {
                    if (isYt) try {
                        job.lookupVideo(target)
                    } catch (e: Exception) {
                        if (job.stopped) throw e
                        job.status("Trying yt-dlp fallback…")
                        VideoEngine.inspect(applicationContext, target, job)
                    }
                    else VideoEngine.inspect(applicationContext, target, job)
                }
                runOnUiThread {
                    if (curGen != gen || job.stopped || isDestroyed || isFinishing) return@runOnUiThread
                    res.onFailure {
                        showError(it.message?.takeIf { m -> m.isNotBlank() } ?: "Could not load video details")
                    }.onSuccess { info ->
                        video = info
                        val pick = info.formats.firstOrNull { it.height in 1..1080 } ?: info.formats.firstOrNull()
                        if (pick == null) {
                            showError("No downloadable formats found")
                            return@onSuccess
                        }
                        if (info.thumbnail.startsWith("http")) loadThumb(info.thumbnail, info.durationMs, curGen)
                        applyFormat(info, pick)
                        probeFormatSizes(info, curGen)
                    }
                }
            } else {
                val res = runCatching {
                    val conn = (URL(target).openConnection() as HttpURLConnection).apply {
                        requestMethod = "HEAD"
                        instanceFollowRedirects = true
                        connectTimeout = 5000
                        readTimeout = 5000
                    }
                    try {
                        val len = conn.contentLengthLong
                        val name = conn.fileName().ifBlank { urlName(target) }
                        name to len
                    } finally {
                        conn.disconnect()
                    }
                }
                runOnUiThread {
                    if (curGen != gen || job.stopped || isDestroyed || isFinishing) return@runOnUiThread
                    val (name, len) = res.getOrElse { urlName(target) to -1L }
                    fileName = name
                    estBytes = len
                    estExact = len > 0L
                    statusCard.visibility = View.GONE
                    previewCard.visibility = View.VISIBLE
                    titleDivider.visibility = View.GONE
                    qualityRow.visibility = View.GONE
                    titleView.text = name
                    fileMeta.text = listOf(if (len > 0L) size(len, precise = true) else "Size unknown", host)
                        .filter { it.isNotEmpty() }.joinToString(" · ")
                    fileMeta.visibility = View.VISIBLE
                    val ext = name.substringAfterLast('.', "").lowercase()
                    thumbFallback.setImageResource(
                        when (ext) {
                            "zip", "rar", "7z", "tar", "gz" -> R.drawable.ic_archive
                            "mp3", "m4a", "aac", "ogg", "opus", "flac", "wav" -> R.drawable.ic_music
                            "jpg", "jpeg", "png", "webp", "gif" -> R.drawable.ic_image
                            "mp4", "mkv", "webm", "mov", "ts" -> R.drawable.ic_video
                            else -> R.drawable.ic_doc
                        }
                    )
                }
            }
        }
    }

    private fun loadThumb(thumbUrl: String, durationMs: Long, curGen: Int) {
        pool.execute {
            val bmp = runCatching {
                val conn = (URL(thumbUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 4000
                    readTimeout = 4000
                    instanceFollowRedirects = true
                }
                try {
                    if (conn.responseCode !in 200..299) return@runCatching null
                    val bytes = conn.inputStream.use { it.readBytes() }
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                    var sample = 1
                    while (opts.outWidth / sample > 640 || opts.outHeight / sample > 640) sample *= 2
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
                } finally {
                    conn.disconnect()
                }
            }.getOrNull() ?: return@execute
            runOnUiThread {
                if (curGen != gen || isDestroyed || isFinishing) return@runOnUiThread
                thumbImg.setImageBitmap(bmp)
                thumbImg.visibility = View.VISIBLE
                thumbFallback.visibility = View.GONE
                val dur = Thumbs.formatDuration(durationMs)
                if (dur.isNotEmpty()) {
                    durBadge.text = dur
                    durBadge.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun formatSizeText(f: Format): String = when {
        f.estimate > 0L && f.exactSize -> size(f.estimate, precise = true)
        f.estimate > 0L -> "~${size(f.estimate, precise = true)}"
        sizeProbing -> "Checking…"
        else -> "Unknown"
    }

    private fun applyFormat(info: Video, f: Format) {
        chosen = f
        info.prepare(f)
        statusCard.visibility = View.GONE
        previewCard.visibility = View.VISIBLE
        titleView.text = info.title
        fileMeta.visibility = View.GONE
        titleDivider.visibility = View.VISIBLE
        qualityRow.visibility = View.VISIBLE
        qualityLabel.text = if (f.video == null || f.key.startsWith("ytdlp:")) f.label else "${f.label} + AAC"
        qualitySize.text = formatSizeText(f)
        val stem = safeName(info.title.replace('/', '-').replace('\\', '-')).ifEmpty { "Video" }
        fileName = "$stem.${f.containerExt()}"
    }

    private fun probeFormatSizes(info: Video, curGen: Int) {
        val targets = info.formats.filter { !it.exactSize && (it.probeUrl.isNotBlank() || it.probeAudioUrl.isNotBlank()) }
        if (targets.isEmpty()) return
        sizeProbe?.cancel(false)
        val job = HttpJob()
        sizeProbe = job
        sizeProbing = true
        val cur = chosen
        if (cur != null) qualitySize.text = formatSizeText(cur)
        sizePool.execute {
            for (f in targets) {
                if (job.stopped) break
                val res = runCatching { VideoEngine.probeFormatSize(f, job) }.getOrNull()
                if (res != null && res.first > 0L) {
                    runOnUiThread {
                        if (curGen != gen || job.stopped || isDestroyed || isFinishing) return@runOnUiThread
                        f.estimate = res.first
                        f.exactSize = res.second
                        if (chosen === f) qualitySize.text = formatSizeText(f)
                        pickerSizes[f]?.text = formatSizeText(f)
                    }
                }
            }
            runOnUiThread {
                if (curGen != gen || job.stopped || isDestroyed || isFinishing) return@runOnUiThread
                sizeProbing = false
                chosen?.let { qualitySize.text = formatSizeText(it) }
                for ((f, tv) in pickerSizes) tv.text = formatSizeText(f)
            }
        }
    }

    private fun openQualityPicker() {
        val info = video ?: return
        val d = Dialog(this)
        pickerDialog = d
        pickerSizes.clear()
        val rows = stack().apply {
            background = box(card, 20)
            clipToOutline = true
            info.formats.forEachIndexed { idx, f ->
                if (idx > 0) put(hairline(), fill, 1)
                val selected = f === chosen
                val sizeView = medium(formatSizeText(f), 13, if (selected) accent else dim).apply {
                    gravity = Gravity.END or Gravity.CENTER_VERTICAL
                }
                pickerSizes[f] = sizeView
                val radio = View(this@ShareActivity).apply {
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
                        applyFormat(info, f)
                        d.dismiss()
                    }
                }, fill, wrap)
            }
        }
        val maxH = (resources.displayMetrics.heightPixels * 0.56f).toInt()
        val scroller = object : ScrollView(this) {
            override fun onMeasure(wSpec: Int, hSpec: Int) {
                super.onMeasure(wSpec, MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST))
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
        showBottomSheet(d, body)
    }

    private fun onConfirm() {
        if (lastError) {
            inspectLink()
            return
        }
        val target = url
        if ((youtubeLink(target) || isVideoPage(target)) && chosen == null) {
            toast("Still loading formats…")
            return
        }
        val folder = prefs.getString("folder", "").orEmpty()
        val wifi = prefs.getBoolean("wifi", false)
        val conns = prefs.setting("connections", 16, 1, 32)
        val f = chosen
        val v = video
        val finalName = safeName(fileName).ifBlank { urlName(target) }
        val finalStream = f?.key.orEmpty()
        val finalEst = f?.estimate?.takeIf { it > 0L } ?: estBytes
        val finalExact = if (f != null && f.estimate > 0L) f.exactSize else estExact
        val thumbUrl = v?.thumbnail.orEmpty()
        val durMs = v?.durationMs ?: 0L

        val doStart = {
            if (isManifest(target)) {
                inspectStream(target, finalName, "") { resolved, outName, streamKey ->
                    enqueueWhenReady(resolved, outName, folder, conns, streamKey, wifi, finalEst, finalExact, thumbUrl, durMs)
                }
            } else {
                enqueueWhenReady(target, finalName, folder, conns, finalStream, wifi, finalEst, finalExact, thumbUrl, durMs)
            }
        }

        if (Build.VERSION.SDK_INT >= 33 && !prefs.getBoolean("asked", false)) {
            prefs.edit().putBoolean("asked", true).apply()
            pendingEnqueue = doStart
            requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 23)
            return
        }
        doStart()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == 23) {
            val fn = pendingEnqueue
            pendingEnqueue = null
            fn?.invoke()
        }
    }

    private fun enqueueWhenReady(
        target: String,
        name: String,
        folder: String,
        conns: Int,
        stream: String,
        wifi: Boolean,
        estTotal: Long,
        estExact: Boolean,
        thumbUrl: String,
        durMs: Long
    ) {
        fun addNow() {
            if (Downloads.add(
                    target, name, folder, conns, stream,
                    referrer = "", wifiOnly = wifi,
                    estimatedTotal = estTotal, exactEstimate = estExact,
                    thumbUrl = thumbUrl, durationMs = durMs
                )
            ) {
                toast("Downloading $name")
            }
            closePopup()
        }
        if (Downloads.ready) {
            addNow()
        } else {
            // Cold-started straight from Share before SQLite finished loading (~5–15 ms).
            val prev = Downloads.changed
            Downloads.changed = {
                prev?.invoke()
                if (Downloads.ready) {
                    Downloads.changed = prev
                    addNow()
                }
            }
        }
    }
}
