package com.sdm.app

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.*
import android.widget.*
import kotlin.math.roundToInt

const val fill = -1
const val wrap = -2
private val units = arrayOf("B", "KB", "MB", "GB", "TB", "PB")
fun size(bytes: Long, precise: Boolean = false): String {
    var u = 0
    var n = bytes.toDouble()
    while (n >= 1024 && u < units.lastIndex) { n /= 1024; u++ }
    if (u == 0) return "$bytes B"
    if (precise) {
        val v = (n * 100).roundToInt()
        return "${v / 100}.${v / 10 % 10}${v % 10} ${units[u]}"
    }
    val tenths = (n * 10).roundToInt()
    val value = if (tenths % 10 == 0 || n >= 100) n.roundToInt().toString() else "${tenths / 10}.${tenths % 10}"
    return "$value ${units[u]}"
}
fun rate(bytes: Long) = size(bytes, precise = true) + "/s"
fun duration(seconds: Long) = when {
    seconds >= 3600 -> "${seconds / 3600}h ${seconds / 60 % 60}m"
    seconds >= 60 -> "${seconds / 60}m ${seconds % 60}s"
    else -> "${seconds}s"
}

fun Transfer.eta(): Long? {
    val target = if (total > 0) total else estimatedTotal
    val done = if (active && total < 0) parts?.bytes?.get() ?: bytes.get() else bytes.get()
    val left = target - done
    return if (target > 0 && left > 0 && speed > 0) 1 + (left - 1) / speed else null
}

fun Transfer.amount(): String {
    val current = bytes.get()
    val done = size(current)
    if (complete) return done
    if (total > 0) {
        val end = size(total)
        val start = if (done.substringAfter(' ') == end.substringAfter(' ')) done.substringBefore(' ') else done
        return "$start / $end"
    }
    if (estimatedTotal > 0 && current <= estimatedTotal) {
        val end = size(estimatedTotal)
        val prefix = if (exactEstimate) "" else "~"
        val start = if (done.substringAfter(' ') == end.substringAfter(' ')) done.substringBefore(' ') else done
        return "$start / $prefix$end"
    }
    return done
}

fun Transfer.isPlayable(): Boolean {
    val ext = name.substringAfterLast('.').lowercase()
    return mime.startsWith("video/") || mime.startsWith("audio/") ||
        ext in setOf("mp4", "m4v", "webm", "mkv", "mov", "avi", "ts", "3gp", "mp3", "m4a", "aac", "ogg", "opus", "flac", "wav")
}

open class Ui : Activity() {
    val prefs by lazy { getSharedPreferences("sdm", MODE_PRIVATE) }
    var dark = false
    private val density by lazy { resources.displayMetrics.density }
    private val mediumFace by lazy { Typeface.create("sans-serif-medium", Typeface.NORMAL) }

    // Modern high-contrast design tokens (light & dark).
    val bg get() = if (dark) 0xff101217.toInt() else 0xfff6f7fb.toInt()
    val card get() = if (dark) 0xff1c1f28.toInt() else Color.WHITE
    val fg get() = if (dark) 0xfff3f5fc.toInt() else 0xff131b2d.toInt()
    val dim get() = if (dark) 0xffadb6cb.toInt() else 0xff606b81.toInt()
    val control get() = if (dark) 0xff232733.toInt() else 0xffeff1f7.toInt()
    val edge get() = if (dark) 0xff2a2e39.toInt() else 0xffe6e9f0.toInt()
    val accent get() = if (dark) 0xff91a8ff.toInt() else 0xff3555e9.toInt()
    val blue get() = if (dark) 0xff4d67f6.toInt() else 0xff334fe7.toInt()
    val nav get() = card
    val tint get() = if (dark) 0xff263355.toInt() else 0xffe9eeff.toInt()
    val ok get() = if (dark) 0xff34d399.toInt() else 0xff059669.toInt()
    val okBg get() = if (dark) 0xff0f2e24.toInt() else 0xffecfdf5.toInt()
    val warn get() = if (dark) 0xfffbbf24.toInt() else 0xffd97706.toInt()
    val error get() = if (dark) 0xfff87171.toInt() else 0xffdc2626.toInt()
    val danger get() = if (dark) 0xffdc3b3b.toInt() else 0xffdc2626.toInt()
    val errorBg get() = if (dark) 0xff2d161b.toInt() else 0xfffef2f2.toInt()
    val errorEdge get() = if (dark) 0xff5c232d.toInt() else 0xfffecaca.toInt()

    fun dp(n: Int) = (n * density).roundToInt()
    fun Int.px() = if (this < 0) this else dp(this)
    fun LinearLayout.put(v: View, w: Int = fill, h: Int = wrap, weight: Float = 0f, gap: Int = 0) {
        addView(v, LinearLayout.LayoutParams(w.px(), h.px(), weight).apply {
            if (orientation == LinearLayout.HORIZONTAL) leftMargin = dp(gap) else topMargin = dp(gap)
        })
    }
    fun View.pad(x: Int, y: Int = x) = setPadding(dp(x), dp(y), dp(x), dp(y))
    fun stack(horizontal: Boolean = false) = LinearLayout(this).apply {
        if (horizontal) gravity = Gravity.CENTER_VERTICAL else orientation = LinearLayout.VERTICAL
    }
    fun box(color: Int, radius: Int = 12, stroke: Boolean = false) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(color)
        if (stroke) setStroke(dp(1).coerceAtLeast(1), edge)
    }
    fun bordered(fillColor: Int, strokeColor: Int, radius: Int = 14) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(fillColor)
        setStroke(dp(1).coerceAtLeast(1), strokeColor)
    }
    fun ripple(color: Int = 0, radius: Int = 12) =
        RippleDrawable(ColorStateList.valueOf(if (dark) 0x3391a8ff else 0x263555e9), box(color, radius), box(Color.WHITE, radius))
    fun borderedRipple(fillColor: Int, strokeColor: Int, radius: Int = 14) =
        RippleDrawable(ColorStateList.valueOf(if (dark) 0x3391a8ff else 0x263555e9), bordered(fillColor, strokeColor, radius), box(Color.WHITE, radius))
    fun hairline() = View(this).apply { setBackgroundColor(edge) }

    fun label(value: String, sp: Int = 14, color: Int = fg, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = sp.toFloat()
        setTextColor(color)
        typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        if (bold) letterSpacing = if (sp >= 22) -.035f else -.014f
        gravity = Gravity.CENTER_VERTICAL
        includeFontPadding = false
    }
    fun medium(value: String, sp: Int = 14, color: Int = fg) = label(value, sp, color).apply {
        typeface = mediumFace
    }
    fun badge(id: Int, ink: Int = accent, surface: Int = tint) = symbol(id, ink).apply {
        background = box(surface, 14)
        pad(10)
    }

    fun sheetBody() = stack().apply {
        background = rounded(bg, true, false, 28)
        setPadding(dp(18), dp(10), dp(18), dp(22))
        gravity = Gravity.CENTER_HORIZONTAL
        put(View(context).apply { background = box(edge, 3) }, 38, 4)
    }

    fun button(value: String, action: () -> Unit) = label(value, 14, Color.WHITE, true).apply {
        gravity = Gravity.CENTER
        background = ripple(blue, 14)
        pad(14, 0)
        setOnClickListener { action() }
    }
    fun icon(id: Int, desc: String, color: Int = dim, click: () -> Unit) = ImageView(this).apply {
        setImageResource(id)
        setColorFilter(color)
        contentDescription = desc
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        pad(11)
        background = ripple(0, 22)
        setOnClickListener { click() }
    }
    fun field(hintText: String) = EditText(this).apply {
        textSize = 15f
        setTextColor(fg)
        setHintTextColor(dim)
        setSingleLine()
        hint = hintText
        background = bordered(card, edge, 14)
        pad(14, 10)
        inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
        imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_GO
    }
    fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    fun symbol(id: Int, color: Int = dim) = ImageView(this).apply {
        setImageResource(id)
        setColorFilter(color)
        scaleType = ImageView.ScaleType.FIT_CENTER
    }

    fun rounded(color: Int, top: Boolean, bottom: Boolean, radius: Int = 18) = GradientDrawable().apply {
        val a = if (top) dp(radius).toFloat() else 0f
        val b = if (bottom) dp(radius).toFloat() else 0f
        cornerRadii = floatArrayOf(a,a,a,a,b,b,b,b)
        setColor(color)
    }

    fun roundedCard(color: Int, top: Boolean, bottom: Boolean, radius: Int = 18) = GradientDrawable().apply {
        val a = if (top) dp(radius).toFloat() else 0f
        val b = if (bottom) dp(radius).toFloat() else 0f
        cornerRadii = floatArrayOf(a,a,a,a,b,b,b,b)
        setColor(color)
        setStroke(1, edge)
    }

    inner class Row(
        click: (Transfer) -> Unit, select: (Transfer) -> Unit, details: (Transfer) -> Unit
    ) : LinearLayout(this@Ui) {
        private val heading = label("", 15, dim, true).apply { letterSpacing = .01f }
        private val sectionCount = medium("", 12, dim)
        private val sectionBar = stack(true).apply {
            setPadding(dp(4), dp(14), dp(4), dp(8))
            put(heading, wrap)
            put(sectionCount, wrap, gap = 6)
        }
        private val body = stack(true)
        private val cardWrap = FrameLayout(this@Ui)
        private val thumbFrame = FrameLayout(this@Ui)
        private val thumbImg = ImageView(this@Ui).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
        }
        private val fallbackIcon = ImageView(this@Ui)
        private val durBadge = label("", 10, Color.WHITE, true).apply {
            pad(5, 2)
            gravity = Gravity.CENTER
            visibility = GONE
        }
        private val checkBadge = FrameLayout(this@Ui).apply {
            background = box(blue, 14)
            addView(symbol(R.drawable.ic_check, Color.WHITE).apply { pad(6) }, FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER))
            visibility = GONE
        }
        private val title = medium("", 14, fg).apply {
            letterSpacing = -.01f
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        private val extTag = label("", 10, accent, true).apply {
            pad(5, 2)
            gravity = Gravity.CENTER
        }
        private val meta = label("", 12, dim)
        private val pct = label("", 11, accent, true)
        private val track = View(this@Ui)
        private val line = stack(true)
        private lateinit var item: Transfer
        private val action = icon(R.drawable.ic_more, "Options") {
            if (item.complete) details(item) else Downloads.toggle(item)
        }
        private var lastName = ""
        private var lastExt = ""
        private var lastState: State? = null
        private var lastPercent = -1
        private var lastItemId = Long.MIN_VALUE
        private var lastBgKey = -1
        private var targetScale = -1f
        private var checked = false
        private var thumbShownId = Long.MIN_VALUE
        private var thumbShownDone = false
        private val barInterp = android.view.animation.DecelerateInterpolator(1.6f)

        init {
            orientation = VERTICAL
            put(sectionBar)
            thumbFrame.apply {
                clipToOutline = true
                background = box(control, 12)
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, dp(12).toFloat())
                    }
                }
                addView(fallbackIcon, FrameLayout.LayoutParams(dp(38), dp(44), Gravity.CENTER))
                addView(thumbImg, FrameLayout.LayoutParams(fill, fill))
                addView(durBadge, FrameLayout.LayoutParams(wrap, wrap, Gravity.BOTTOM or Gravity.END).apply {
                    marginEnd = dp(5); bottomMargin = dp(5)
                })
                addView(checkBadge, FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER))
                durBadge.background = box(0xb8101217.toInt(), 6)
            }
            body.apply {
                setPadding(dp(11), dp(11), dp(6), dp(11))
                gravity = Gravity.CENTER_VERTICAL
                put(thumbFrame, 78, 52)
                meta.setSingleLine()
                meta.ellipsize = TextUtils.TruncateAt.END
                track.pivotX = 0f
                pct.gravity = Gravity.END
                line.apply {
                    gravity = Gravity.CENTER_VERTICAL
                    put(FrameLayout(this@Ui).apply {
                        background = box(edge, 4)
                        addView(track, FrameLayout.LayoutParams(fill, fill))
                    }, 0, 6, 1f)
                    put(pct, wrap, gap = 7)
                }

                put(stack().apply {
                    put(title, fill, wrap)
                    put(line, fill, wrap, gap = 7)
                    put(stack(true).apply {
                        put(extTag, wrap, wrap)
                        put(meta, 0, wrap, 1f, gap = 6)
                    }, fill, wrap, gap = 6)
                }, 0, wrap, 1f, 12)
                put(action, 44, 44, gap = 2)
                setOnClickListener { click(item) }
                setOnLongClickListener { select(item); true }
            }
            cardWrap.addView(body, FrameLayout.LayoutParams(fill, wrap))
            put(cardWrap, fill, wrap)
        }

        private fun displayTitle(t: Transfer): String {
            val ext = t.name.substringAfterLast('.', "").lowercase()
            return if (ext.isNotEmpty() && ext.length <= 5 && t.name.contains('.')) t.name.substringBeforeLast('.') else t.name
        }

        private fun applyThumb(entry: ThumbEntry) {
            thumbImg.setImageBitmap(entry.bitmap)
            thumbImg.visibility = VISIBLE
            fallbackIcon.visibility = GONE
            val dur = Thumbs.formatDuration(entry.durationMs)
            if (dur.isNotEmpty() && !checked) {
                durBadge.text = dur
                durBadge.visibility = VISIBLE
            } else {
                durBadge.visibility = GONE
            }
        }

        private fun clearThumb(t: Transfer) {
            thumbImg.setImageDrawable(null)
            thumbImg.visibility = GONE
            durBadge.visibility = GONE
            fallbackIcon.visibility = VISIBLE
            fileMark(fallbackIcon, t, false)
        }

        fun bind(t: Transfer, section: String?, count: Int, first: Boolean, last: Boolean, selected: Boolean, selecting: Boolean) {
            sectionBar.visibility = if (section == null) GONE else VISIBLE
            heading.text = section
            if (section != null) sectionCount.text = "($count)"
            (cardWrap.layoutParams as? LayoutParams)?.bottomMargin = dp(if (last) 2 else 9)
            body.minimumHeight = dp(80)
            val bgKey = (if (selected) 4 else 0) or (if (dark) 8 else 0)
            if (lastBgKey != bgKey) {
                lastBgKey = bgKey
                body.background = RippleDrawable(
                    ColorStateList.valueOf(if (dark) 0x3391a8ff else 0x263555e9),
                    bordered(if (selected) tint else card, if (selected) accent else edge, 16), null
                )
            }
            body.isSelected = selected
            if (checked != selected) {
                lastName = ""
                thumbShownId = Long.MIN_VALUE
            }
            checked = selected
            action.visibility = if (selecting) GONE else VISIBLE
            checkBadge.visibility = if (selected) VISIBLE else GONE
            thumbImg.alpha = if (selected) 0.45f else 1f
            fallbackIcon.alpha = if (selected) 0.35f else 1f
            update(t)
        }

        fun update(t: Transfer) {
            item = t
            val ext = t.name.substringAfterLast('.', "").uppercase().takeIf { it.length in 2..5 && t.name.contains('.') }.orEmpty()
            if (lastName != t.name || lastExt != ext || (lastState == State.WAITING) != (t.state == State.WAITING)) {
                lastName = t.name
                lastExt = ext
                title.text = displayTitle(t)
                if (ext.isNotEmpty()) {
                    extTag.text = ext
                    extTag.background = box(tint, 5)
                    extTag.setTextColor(accent)
                }
                val showExt = ext.isNotEmpty() && t.state != State.RUNNING
                extTag.visibility = if (showExt) VISIBLE else GONE
                (meta.layoutParams as? LayoutParams)?.leftMargin = if (showExt) dp(6) else 0
                if (thumbShownId != t.id) {
                    val cached = Thumbs.peek(t)
                    if (cached != null) {
                        thumbShownId = t.id
                        applyThumb(cached)
                    } else {
                        clearThumb(t)
                    }
                }
            }
            if (thumbShownId != t.id || (t.complete && !thumbShownDone)) {
                if (t.complete || t.thumbUrl.isNotBlank() || t.bytes.get() >= 512 * 1024L) {
                    val isDone = t.complete
                    val bound = Thumbs.bind(context, t, thumbImg) { entry ->
                        if (::item.isInitialized && item.id == t.id) {
                            thumbShownId = t.id
                            thumbShownDone = isDone
                            applyThumb(entry)
                        }
                    }
                    if (bound) {
                        thumbShownId = t.id
                        thumbShownDone = isDone
                    }
                }
            }
            if (lastState != t.state) {
                lastState = t.state
                val showExt = ext.isNotEmpty() && t.state != State.RUNNING
                extTag.visibility = if (showExt) VISIBLE else GONE
                (meta.layoutParams as? LayoutParams)?.leftMargin = if (showExt) dp(6) else 0
                val (id, desc, tintCol) = when (t.state) {
                    State.COMPLETE -> Triple(R.drawable.ic_more, "More options", dim)
                    State.FAILED -> Triple(R.drawable.ic_retry, "Retry", error)
                    State.PAUSED -> Triple(R.drawable.ic_play, "Resume", dim)
                    else -> Triple(R.drawable.ic_pause, "Pause", accent)
                }
                val circle = when (t.state) {
                    State.FAILED -> errorBg
                    State.PAUSED -> control
                    else -> tint
                }
                action.background = if (t.complete) ripple(0, 22) else
                    android.graphics.drawable.InsetDrawable(ripple(circle, 18), dp(4))
                action.pad(if (t.complete) 12 else 13)
                action.setImageResource(id)
                action.setColorFilter(tintCol)
                action.contentDescription = desc
                action.isEnabled = t.state != State.PAUSING
                action.alpha = if (t.state == State.PAUSING) 0.38f else 1f
                val barColor = when (t.state) {
                    State.PAUSED, State.WAITING -> dim
                    else -> accent
                }
                track.background = box(barColor, 4)
                pct.setTextColor(barColor)
                meta.setTextColor(if (t.state == State.FAILED) error else dim)
            }
            val fraction = if (t.complete || t.state == State.FAILED) -1.0 else t.fraction()
            line.visibility = if (fraction >= 0) VISIBLE else GONE
            if (fraction >= 0) {
                val progress = (fraction * 100).toInt()
                if (progress != lastPercent) {
                    pct.text = getString(R.string.percentage, progress)
                    lastPercent = progress
                }
                val f = fraction.toFloat().coerceIn(0f, 1f)
                val sameItem = lastItemId == t.id
                lastItemId = t.id
                if (!sameItem || targetScale < 0f || f < targetScale - 0.02f) {
                    track.animate().cancel()
                    track.scaleX = f
                    targetScale = f
                } else if (kotlin.math.abs(f - targetScale) > 0.002f) {
                    targetScale = f
                    track.animate()
                        .scaleX(f)
                        .setDuration(220L)
                        .setInterpolator(barInterp)
                        .start()
                }
            } else {
                track.animate().cancel()
                targetScale = -1f
                lastItemId = t.id
            }
            val text = when (t.state) {
                State.COMPLETE -> t.amount() + " · " + if (System.currentTimeMillis() - t.finished < 60000) "Just now"
                    else android.text.format.DateUtils.getRelativeTimeSpanString(t.finished)
                State.QUEUED -> "Queued"
                State.WAITING -> "Waiting for Wi-Fi"
                State.PAUSING -> "Pausing…"
                State.PAUSED -> t.amount() + " · Paused"
                State.FAILED -> t.error.ifBlank { "Download failed" }
                State.RUNNING -> when {
                    t.merging -> t.status.ifBlank { "Merging audio and video…" }
                    t.exporting -> t.amount() + " · " + t.status.ifBlank { "Exporting…" }
                    t.speed == 0L && t.meter?.received?.get() == 0L -> if (t.total > 0) t.amount() + " · " + t.status.ifBlank { "Connecting…" } else t.status.ifBlank { "Connecting…" }
                    else -> t.amount() + " · " + rate(t.speed) + (t.eta()?.let { " · ${duration(it)}" } ?: "")
                }
            }
            if (meta.text != text) meta.text = text
        }
    }
}
