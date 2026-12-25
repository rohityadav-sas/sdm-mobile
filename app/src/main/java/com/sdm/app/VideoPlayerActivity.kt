package com.sdm.app

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.view.*
import android.widget.*
import kotlin.math.abs
import kotlin.math.roundToInt

// Ultralight built-in media player using platform MediaPlayer + VideoView.
// Zero extra dependencies (~0 KB library overhead), hardware-accelerated, supports
// double-tap seek, swipe brightness/volume/scrub, speed 0.5x-2x, aspect modes, lock, PiP, and resume.
class VideoPlayerActivity : Activity() {
    companion object {
        private const val PREF = "sdm_player"
        private const val MAX_SAVED = 50
        private val speeds = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)

        fun open(context: Context, uri: String, title: String, referrer: String = "", mime: String = "") {
            context.startActivity(Intent(context, VideoPlayerActivity::class.java).apply {
                putExtra("uri", uri)
                putExtra("title", title)
                putExtra("referrer", referrer)
                putExtra("mime", mime)
            })
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val density by lazy { resources.displayMetrics.density }
    private fun dp(n: Int) = (n * density).roundToInt()

    private lateinit var root: FrameLayout
    private lateinit var videoWrap: FrameLayout
    private lateinit var video: VideoView
    private lateinit var audioArt: View
    private lateinit var overlay: FrameLayout
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var centerControls: LinearLayout
    private lateinit var centerPlay: ImageView
    private lateinit var lockPill: LinearLayout
    private lateinit var seekBar: SeekBar
    private lateinit var timeNow: TextView
    private lateinit var timeEnd: TextView
    private lateinit var speedBtn: TextView
    private lateinit var aspectBtn: TextView
    private lateinit var feedback: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var errorBox: LinearLayout
    private lateinit var codecBanner: LinearLayout
    private lateinit var codecText: TextView

    private var player: MediaPlayer? = null
    private var uriString = ""
    private var titleText = ""
    private var mimeType = ""
    private var referrer = ""
    private var videoW = 0
    private var videoH = 0
    private var aspectMode = 0 // 0=Fit, 1=Fill/Crop, 2=Stretch
    private var speedIndex = 2 // 1x
    private var locked = false
    private var controlsVisible = true
    private var seeking = false
    private var prepared = false
    private var audioOnly = false
    private var restored = false
    private var lastPosition = 0
    private var videoRendered = false
    private var codecBannerDismissed = false
    private var startedPlayingAt = 0L

    private val audioManager by lazy { getSystemService(AudioManager::class.java) }
    private val maxVolume by lazy { audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1) }
    private val prefs by lazy { getSharedPreferences(PREF, MODE_PRIVATE) }
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if ((change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) && isPlaying()) {
            video.pause()
            updatePlayButtons(false)
            handler.removeCallbacks(hideTask)
            handler.removeCallbacks(tickTask)
        }
    }

    private val hideTask = Runnable { if (controlsVisible && !locked && isPlaying()) setControls(false) }
    private val tickTask = object : Runnable {
        override fun run() {
            if (prepared && !seeking) {
                val pos = video.currentPosition
                val dur = video.duration
                if (dur > 0) {
                    lastPosition = pos
                    seekBar.max = dur
                    seekBar.progress = pos
                    timeNow.text = formatTime(pos)
                    timeEnd.text = formatTime(dur)
                }
                if (!audioOnly && !videoRendered && !codecBannerDismissed && videoW > 0 && videoH > 0 &&
                    startedPlayingAt > 0L && android.os.SystemClock.elapsedRealtime() - startedPlayingAt > 2_500L &&
                    spinner.visibility != View.VISIBLE) {
                    showCodecWarning()
                }
            }
            if (isPlaying()) handler.postDelayed(this, 250)
        }
    }
    private val hideFeedback = Runnable { feedback.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        uriString = intent.getStringExtra("uri").orEmpty()
        titleText = intent.getStringExtra("title").orEmpty().ifBlank { "Video" }
        mimeType = intent.getStringExtra("mime").orEmpty()
        referrer = intent.getStringExtra("referrer").orEmpty()
        if (uriString.isBlank()) { finish(); return }
        val audioExts = setOf("mp3", "m4a", "aac", "ogg", "opus", "flac", "wav")
        audioOnly = mimeType.startsWith("audio/") ||
            uriString.substringAfterLast('.').substringBefore('?').lowercase() in audioExts ||
            titleText.substringAfterLast('.', "").lowercase() in audioExts
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        setImmersive()
        startPlayback()
    }

    private fun pillBg(color: Int = 0x88000000.toInt(), radius: Int = 18, strokeColor: Int = 0) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (strokeColor != 0) setStroke(dp(1).coerceAtLeast(1), strokeColor)
    }

    private fun glassRipple(fillColor: Int, radius: Int, strokeColor: Int = 0) = RippleDrawable(
        ColorStateList.valueOf(0x38ffffff),
        pillBg(fillColor, radius, strokeColor),
        pillBg(Color.WHITE, radius)
    )

    private fun customSeekTrack() = LayerDrawable(arrayOf(
        pillBg(0x4dffffff, 2),
        ClipDrawable(pillBg(Color.WHITE, 2), Gravity.START, ClipDrawable.HORIZONTAL)
    )).apply {
        setId(0, android.R.id.background)
        setId(1, android.R.id.progress)
        if (Build.VERSION.SDK_INT >= 23) {
            setLayerHeight(0, dp(3))
            setLayerHeight(1, dp(3))
            setLayerGravity(0, Gravity.CENTER_VERTICAL)
            setLayerGravity(1, Gravity.CENTER_VERTICAL)
        }
    }

    private fun customSeekThumb() = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(Color.WHITE)
        setSize(dp(14), dp(14))
    }

    private fun iconBtn(
        res: Int,
        desc: String,
        sizeDp: Int = 42,
        padDp: Int = 10,
        fillColor: Int = 0x00000000,
        strokeColor: Int = 0,
        click: () -> Unit
    ) = ImageView(this).apply {
        setImageResource(res)
        setColorFilter(Color.WHITE)
        contentDescription = desc
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        val p = dp(padDp); setPadding(p, p, p, p)
        background = glassRipple(fillColor, sizeDp / 2, strokeColor)
        setOnClickListener { click() }
    }

    private fun chipBtn(textLabel: String, click: () -> Unit) = TextView(this).apply {
        text = textLabel
        setTextColor(Color.WHITE)
        textSize = 12f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
        background = glassRipple(0x2effffff, 17, 0x24ffffff)
        setPadding(dp(14), 0, dp(14), 0)
        minimumHeight = dp(34)
        setOnClickListener { click() }
    }

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        videoWrap = FrameLayout(this)
        video = VideoView(this)
        videoWrap.addView(video, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        root.addView(videoWrap, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        audioArt = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = if (audioOnly) View.VISIBLE else View.GONE
            setPadding(0, 0, 0, dp(140))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xff1e2550.toInt(), 0xff101217.toInt(), Color.BLACK))
            addView(ImageView(this@VideoPlayerActivity).apply {
                setImageResource(R.drawable.ic_music)
                setColorFilter(Color.WHITE)
                val p = dp(24); setPadding(p, p, p, p)
                background = pulseSurface(dp(27))
            }, LinearLayout.LayoutParams(dp(96), dp(96)))
            addView(TextView(this@VideoPlayerActivity).apply {
                text = titleText
                setTextColor(Color.WHITE)
                textSize = 20f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(dp(24), dp(18), dp(24), 0)
            })
        }
        root.addView(audioArt, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        spinner = ProgressBar(this).apply { visibility = View.VISIBLE }
        root.addView(spinner, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER))

        feedback = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = pillBg(0xcc12141a.toInt(), 20, 0x26ffffff)
            setPadding(dp(18), dp(9), dp(18), dp(9))
            visibility = View.GONE
        }
        root.addView(feedback, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(92)
        })

        errorBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(26), dp(22), dp(26), dp(22))
            background = pillBg(0xe614171f.toInt(), 22, 0x24ffffff)
            val errTitle = TextView(this@VideoPlayerActivity).apply {
                text = "Can't play this format here"
                setTextColor(Color.WHITE)
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
            }
            val errHint = TextView(this@VideoPlayerActivity).apply {
                text = "Try opening with another player app."
                setTextColor(0xffadb6cb.toInt())
                textSize = 13f
                setPadding(0, dp(6), 0, dp(16))
            }
            val openExt = TextView(this@VideoPlayerActivity).apply {
                text = "Open in external player"
                setTextColor(Color.WHITE)
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                background = glassRipple(0xff4d67f6.toInt(), 14)
                setPadding(dp(20), dp(11), dp(20), dp(11))
                setOnClickListener { openExternal(); finish() }
            }
            addView(errTitle)
            addView(errHint)
            addView(openExt)
        }
        root.addView(errorBox, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        codecText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        codecBanner = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            background = pillBg(0xe614171f.toInt(), 18, 0x24ffffff)
            setPadding(dp(14), dp(10), dp(10), dp(10))
            addView(codecText, LinearLayout.LayoutParams(0, FrameLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(TextView(this@VideoPlayerActivity).apply {
                text = "Open external"
                setTextColor(Color.WHITE)
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                background = glassRipple(0xff4d67f6.toInt(), 12)
                setPadding(dp(12), dp(7), dp(12), dp(7))
                setOnClickListener { openExternal() }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(10) })
            addView(iconBtn(R.drawable.ic_close, "Dismiss", 32, 8) {
                codecBannerDismissed = true
                codecBanner.visibility = View.GONE
            }, LinearLayout.LayoutParams(dp(34), dp(34)).apply { leftMargin = dp(4) })
        }
        root.addView(codecBanner, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP).apply {
            topMargin = dp(76); leftMargin = dp(16); rightMargin = dp(16)
        })

        // Full-screen subtle scrim while controls are visible so white glyphs stay crisp over bright skies.
        overlay = FrameLayout(this).apply {
            setBackgroundColor(0x28000000)
        }
        topBar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xb3000000.toInt(), 0x45000000, Color.TRANSPARENT)
            )
            setPadding(dp(12), dp(14), dp(12), dp(34))
            addView(iconBtn(R.drawable.ic_back, "Back", 40, 10, 0x33000000, 0x1fffffff) { finish() },
                LinearLayout.LayoutParams(dp(40), dp(40)))
            addView(TextView(this@VideoPlayerActivity).apply {
                text = titleText
                setTextColor(Color.WHITE)
                textSize = 15.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setSingleLine()
                ellipsize = android.text.TextUtils.TruncateAt.END
                setShadowLayer(dp(4).toFloat(), 0f, dp(1).toFloat(), 0x80000000.toInt())
                setPadding(dp(12), 0, dp(10), 0)
            }, LinearLayout.LayoutParams(0, FrameLayout.LayoutParams.WRAP_CONTENT, 1f))
            if (Build.VERSION.SDK_INT >= 26 && !audioOnly) {
                addView(iconBtn(R.drawable.ic_pip, "Picture in picture", 40, 10, 0x33000000, 0x1fffffff) { enterPip() },
                    LinearLayout.LayoutParams(dp(40), dp(40)))
            }
            addView(iconBtn(R.drawable.ic_share, "Open with another app", 40, 10, 0x33000000, 0x1fffffff) { openExternal() },
                LinearLayout.LayoutParams(dp(40), dp(40)).apply { leftMargin = dp(8) })
        }
        overlay.addView(topBar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        centerPlay = iconBtn(R.drawable.ic_pause, "Play or pause", 68, 20, 0x72000000, 0x38ffffff) { togglePlay() }
        val rewBtn = iconBtn(R.drawable.ic_rew, "Back 10 seconds", 48, 13, 0x52000000, 0x26ffffff) { seekBy(-10_000) }
        val fwdBtn = iconBtn(R.drawable.ic_fwd, "Forward 10 seconds", 48, 13, 0x52000000, 0x26ffffff) { seekBy(10_000) }
        centerControls = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
            addView(rewBtn, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(centerPlay, LinearLayout.LayoutParams(dp(68), dp(68)).apply {
                leftMargin = dp(26)
                rightMargin = dp(26)
            })
            addView(fwdBtn, LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        overlay.addView(centerControls, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(0xcf000000.toInt(), 0x58000000, Color.TRANSPARENT)
            )
            setPadding(dp(16), dp(36), dp(16), dp(18))

            val seekRow = LinearLayout(this@VideoPlayerActivity).apply { gravity = Gravity.CENTER_VERTICAL }
            timeNow = TextView(this@VideoPlayerActivity).apply {
                text = "0:00"
                setTextColor(Color.WHITE)
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setShadowLayer(dp(3).toFloat(), 0f, dp(1).toFloat(), 0x66000000)
            }
            timeEnd = TextView(this@VideoPlayerActivity).apply {
                text = "0:00"
                setTextColor(0xd9ffffff.toInt())
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setShadowLayer(dp(3).toFloat(), 0f, dp(1).toFloat(), 0x66000000)
            }
            seekBar = SeekBar(this@VideoPlayerActivity).apply {
                progressDrawable = customSeekTrack()
                thumb = customSeekThumb()
                splitTrack = false
                setPadding(dp(10), dp(12), dp(10), dp(12))
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onStartTrackingTouch(sb: SeekBar) { seeking = true; handler.removeCallbacks(hideTask) }
                    override fun onProgressChanged(sb: SeekBar, prog: Int, fromUser: Boolean) {
                        if (fromUser) timeNow.text = formatTime(prog)
                    }
                    override fun onStopTrackingTouch(sb: SeekBar) {
                        seeking = false
                        if (prepared) video.seekTo(sb.progress)
                        scheduleHide()
                    }
                })
            }
            seekRow.addView(timeNow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(2) })
            seekRow.addView(seekBar, LinearLayout.LayoutParams(0, FrameLayout.LayoutParams.WRAP_CONTENT, 1f))
            seekRow.addView(timeEnd, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(2) })
            addView(seekRow)

            val ctrlRow = LinearLayout(this@VideoPlayerActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, 0)
            }
            ctrlRow.addView(iconBtn(R.drawable.ic_lock, "Lock controls", 38, 10, 0x2a000000, 0x24ffffff) {
                locked = true
                setControls(false)
                lockPill.visibility = View.VISIBLE
                showToast("Controls locked")
            }, LinearLayout.LayoutParams(dp(38), dp(38)))
            ctrlRow.addView(View(this@VideoPlayerActivity), LinearLayout.LayoutParams(0, 1, 1f))

            speedBtn = chipBtn("1×") { cycleSpeed() }
            ctrlRow.addView(speedBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)))

            if (!audioOnly) {
                aspectBtn = chipBtn("Fit") { cycleAspect() }
                ctrlRow.addView(aspectBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)).apply {
                    leftMargin = dp(8)
                })
                ctrlRow.addView(iconBtn(R.drawable.ic_fullscreen, "Rotate screen", 38, 10, 0x2effffff, 0x24ffffff) {
                    val isLand = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                    requestedOrientation = if (isLand) ActivityInfo.SCREEN_ORIENTATION_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    scheduleHide()
                }, LinearLayout.LayoutParams(dp(38), dp(38)).apply { leftMargin = dp(8) })
            }
            addView(ctrlRow)
        }
        overlay.addView(bottomBar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        if (Build.VERSION.SDK_INT >= 30) {
            overlay.setOnApplyWindowInsetsListener { _, insets ->
                val bars = insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                topBar.setPadding(dp(12) + bars.left, dp(12) + bars.top, dp(12) + bars.right, dp(34))
                bottomBar.setPadding(dp(16) + bars.left, dp(36), dp(16) + bars.right, dp(16) + bars.bottom)
                val blp = codecBanner.layoutParams as FrameLayout.LayoutParams
                blp.topMargin = dp(68) + bars.top
                codecBanner.layoutParams = blp
                val flp = feedback.layoutParams as FrameLayout.LayoutParams
                flp.topMargin = dp(80) + bars.top
                feedback.layoutParams = flp
                insets
            }
        }
        root.addView(overlay, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        lockPill = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = glassRipple(0x99000000.toInt(), 22, 0x33ffffff)
            setPadding(dp(14), dp(10), dp(18), dp(10))
            visibility = View.GONE
            addView(ImageView(this@VideoPlayerActivity).apply {
                setImageResource(R.drawable.ic_lock)
                setColorFilter(Color.WHITE)
            }, LinearLayout.LayoutParams(dp(18), dp(18)))
            addView(TextView(this@VideoPlayerActivity).apply {
                text = "Tap to unlock"
                setTextColor(Color.WHITE)
                textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setPadding(dp(8), 0, 0, 0)
            })
            setOnClickListener {
                locked = false
                lockPill.visibility = View.GONE
                setControls(true)
            }
        }
        root.addView(lockPill, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(32)
        })

        attachGestures()
        setContentView(root)
    }

    private fun attachGestures() {
        var mode = 0 // 0=none, 1=seek, 2=brightness, 3=volume
        var startX = 0f
        var startY = 0f
        var startVal = 0f
        var targetSeek = 0
        val gesture = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (locked) {
                    lockPill.visibility = if (lockPill.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                } else {
                    setControls(!controlsVisible)
                }
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (locked || !prepared) return true
                val delta = if (e.x < root.width / 2f) -10_000 else 10_000
                seekBy(delta)
                return true
            }
        })
        root.setOnTouchListener { _, ev ->
            gesture.onTouchEvent(ev)
            if (locked) return@setOnTouchListener true
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    mode = 0
                    startX = ev.x
                    startY = ev.y
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.x - startX
                    val dy = ev.y - startY
                    if (mode == 0 && (abs(dx) > dp(20) || abs(dy) > dp(20))) {
                        mode = when {
                            abs(dx) > abs(dy) && prepared -> {
                                targetSeek = video.currentPosition
                                1
                            }
                            startX < root.width / 2f -> {
                                val cur = window.attributes.screenBrightness
                                startVal = if (cur < 0f) 0.5f else cur
                                2
                            }
                            else -> {
                                startVal = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat()
                                3
                            }
                        }
                    }
                    when (mode) {
                        1 -> {
                            val dur = video.duration.coerceAtLeast(1)
                            val delta = ((dx / root.width.coerceAtLeast(1)) * 90_000f).toInt()
                            targetSeek = (video.currentPosition + delta).coerceIn(0, dur)
                            val sign = if (delta >= 0) "+" else "−"
                            showToast("${formatTime(targetSeek)}  ($sign${abs(delta) / 1000}s)")
                        }
                        2 -> {
                            val b = (startVal - dy / (root.height * 0.6f)).coerceIn(0.05f, 1f)
                            window.attributes = window.attributes.apply { screenBrightness = b }
                            showToast("Brightness ${(b * 100).roundToInt()}%")
                        }
                        3 -> {
                            val v = (startVal - (dy / (root.height * 0.6f)) * maxVolume).roundToInt().coerceIn(0, maxVolume)
                            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0)
                            showToast("Volume ${(v * 100f / maxVolume).roundToInt()}%")
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (mode == 1 && prepared) {
                        video.seekTo(targetSeek)
                        lastPosition = targetSeek
                    }
                    mode = 0
                }
            }
            true
        }
    }

    private fun startPlayback() {
        val uri = Uri.parse(uriString)
        val headers = if (referrer.isNotBlank()) mapOf("Referer" to referrer) else emptyMap()
        video.setOnPreparedListener { mp ->
            player = mp
            prepared = true
            spinner.visibility = View.GONE
            errorBox.visibility = View.GONE
            videoW = mp.videoWidth
            videoH = mp.videoHeight
            if (videoW == 0 || videoH == 0) {
                audioOnly = true
                audioArt.visibility = View.VISIBLE
            }
            centerControls.visibility = View.VISIBLE
            applyAspect()
            if (speedIndex != 2) applySpeed()
            if (!restored) {
                restored = true
                val saved = if (prefs.getBoolean("auto_resume", true)) prefs.getInt(posKey(), 0) else 0
                if (saved in 5_000..(mp.duration - 5_000)) {
                    mp.seekTo(saved)
                    showToast("Resumed at ${formatTime(saved)}")
                }
            }
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
            startedPlayingAt = android.os.SystemClock.elapsedRealtime()
            mp.start()
            updatePlayButtons(true)
            handler.post(tickTask)
            scheduleHide()
            updatePipParams()
        }
        video.setOnCompletionListener {
            prefs.edit().remove(posKey()).apply()
            updatePlayButtons(false)
            setControls(true)
        }
        video.setOnInfoListener { _, what, _ ->
            when (what) {
                MediaPlayer.MEDIA_INFO_BUFFERING_START -> spinner.visibility = View.VISIBLE
                MediaPlayer.MEDIA_INFO_BUFFERING_END -> spinner.visibility = View.GONE
                MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START -> {
                    videoRendered = true
                    spinner.visibility = View.GONE
                    codecBanner.visibility = View.GONE
                }
                805 -> showCodecWarning() // MEDIA_INFO_VIDEO_NOT_PLAYING
            }
            false
        }
        video.setOnErrorListener { _, _, _ ->
            spinner.visibility = View.GONE
            centerControls.visibility = View.GONE
            audioArt.visibility = View.GONE
            errorBox.visibility = View.VISIBLE
            setControls(true)
            true
        }
        if (headers.isNotEmpty()) video.setVideoURI(uri, headers)
        else video.setVideoURI(uri)
    }

    private fun showCodecWarning() {
        if (audioOnly || videoRendered || codecBannerDismissed) return
        val dims = if (videoW > 0 && videoH > 0) " (${videoW}×${videoH})" else ""
        codecText.text = "Device decoder can't render this video$dims"
        codecBanner.visibility = View.VISIBLE
    }

    private fun isPlaying() = runCatching { prepared && video.isPlaying }.getOrDefault(false)

    private fun togglePlay() {
        if (!prepared) return
        if (isPlaying()) {
            video.pause()
            updatePlayButtons(false)
            handler.removeCallbacks(hideTask)
            handler.removeCallbacks(tickTask)
        } else {
            video.start()
            updatePlayButtons(true)
            handler.post(tickTask)
            scheduleHide()
        }
    }

    private fun updatePlayButtons(playing: Boolean) {
        val res = if (playing) R.drawable.ic_pause else R.drawable.ic_play
        centerPlay.setImageResource(res)
        centerPlay.contentDescription = if (playing) "Pause" else "Play"
    }

    private fun seekBy(deltaMs: Int) {
        if (!prepared) return
        val target = (video.currentPosition + deltaMs).coerceIn(0, video.duration.coerceAtLeast(0))
        video.seekTo(target)
        lastPosition = target
        timeNow.text = formatTime(target)
        seekBar.progress = target
        showToast(if (deltaMs > 0) "+${deltaMs / 1000}s" else "${deltaMs / 1000}s")
        scheduleHide()
    }

    private fun cycleSpeed() {
        speedIndex = (speedIndex + 1) % speeds.size
        applySpeed()
        val s = speeds[speedIndex]
        val txt = if (s == s.toInt().toFloat()) "${s.toInt()}×" else "${s}×"
        speedBtn.text = txt
        showToast("Speed $txt")
        scheduleHide()
    }

    private fun applySpeed() {
        val mp = player ?: return
        runCatching {
            mp.playbackParams = PlaybackParams().setSpeed(speeds[speedIndex])
            if (!isPlaying()) mp.pause()
        }
    }

    private fun cycleAspect() {
        aspectMode = (aspectMode + 1) % 3
        val label = when (aspectMode) { 0 -> "Fit"; 1 -> "Fill"; else -> "Stretch" }
        aspectBtn.text = label
        applyAspect()
        showToast(label)
        scheduleHide()
    }

    private fun applyAspect() {
        if (audioOnly || videoW <= 0 || videoH <= 0) return
        videoWrap.post {
            val cw = videoWrap.width
            val ch = videoWrap.height
            if (cw <= 0 || ch <= 0) return@post
            val lp = video.layoutParams as FrameLayout.LayoutParams
            val vr = videoW.toFloat() / videoH.toFloat()
            val cr = cw.toFloat() / ch.toFloat()
            when (aspectMode) {
                0 -> { // Fit
                    if (vr > cr) { lp.width = cw; lp.height = (cw / vr).roundToInt() }
                    else { lp.height = ch; lp.width = (ch * vr).roundToInt() }
                }
                1 -> { // Fill / crop
                    if (vr > cr) { lp.height = ch; lp.width = (ch * vr).roundToInt() }
                    else { lp.width = cw; lp.height = (cw / vr).roundToInt() }
                }
                else -> { lp.width = cw; lp.height = ch } // Stretch
            }
            lp.gravity = Gravity.CENTER
            video.layoutParams = lp
        }
    }

    private fun setControls(visible: Boolean) {
        controlsVisible = visible
        overlay.animate().cancel()
        if (visible) {
            overlay.visibility = View.VISIBLE
            overlay.animate().alpha(1f).setDuration(180L).start()
            scheduleHide()
        } else {
            handler.removeCallbacks(hideTask)
            overlay.animate().alpha(0f).setDuration(180L).withEndAction {
                if (!controlsVisible) overlay.visibility = View.GONE
            }.start()
            setImmersive()
        }
    }

    private fun scheduleHide() {
        handler.removeCallbacks(hideTask)
        if (controlsVisible && !locked && isPlaying()) handler.postDelayed(hideTask, 3200)
    }

    private fun showToast(text: String) {
        feedback.text = text
        feedback.visibility = View.VISIBLE
        handler.removeCallbacks(hideFeedback)
        handler.postDelayed(hideFeedback, 900)
    }

    private fun setImmersive() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                )
        }
    }

    private fun enterPip() {
        if (Build.VERSION.SDK_INT >= 26) {
            runCatching { enterPictureInPictureMode(pipParams()) }
        }
    }

    private fun updatePipParams() {
        if (Build.VERSION.SDK_INT >= 26) {
            runCatching { setPictureInPictureParams(pipParams()) }
        }
    }

    @android.annotation.TargetApi(26)
    private fun pipParams(): PictureInPictureParams =
        PictureInPictureParams.Builder().apply {
            if (videoW > 0 && videoH > 0) {
                val r = (videoW.toFloat() / videoH.toFloat()).coerceIn(0.42f, 2.38f)
                setAspectRatio(Rational((r * 1000).roundToInt(), 1000))
            }
        }.build()

    override fun onPictureInPictureModeChanged(inPip: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(inPip, newConfig)
        overlay.visibility = if (inPip) View.GONE else if (controlsVisible) View.VISIBLE else View.GONE
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyAspect()
    }

    private fun openExternal() {
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(uriString), mimeType.ifBlank { if (audioOnly) "audio/*" else "video/*" })
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(intent) }.onFailure { Toast.makeText(this, "No compatible player found", Toast.LENGTH_SHORT).show() }
    }

    private fun posKey() = "pos_" + uriString.hashCode().toUInt().toString(16)

    private fun savePosition() {
        if (!prepared) return
        val dur = video.duration
        val pos = if (lastPosition > 0) lastPosition else video.currentPosition
        val editor = prefs.edit()
        if (dur > 10_000 && pos in 5_000..(dur * 95 / 100)) {
            editor.putInt(posKey(), pos)
            val all = prefs.all.keys.filter { it.startsWith("pos_") }
            if (all.size > MAX_SAVED) all.take(all.size - MAX_SAVED).forEach { editor.remove(it) }
        } else {
            editor.remove(posKey())
        }
        editor.apply()
    }

    override fun onPause() {
        savePosition()
        if (!isInPictureInPictureMode) {
            if (isPlaying()) { video.pause(); updatePlayButtons(false) }
        }
        handler.removeCallbacks(tickTask)
        handler.removeCallbacks(hideTask)
        super.onPause()
    }

    override fun onDestroy() {
        savePosition()
        @Suppress("DEPRECATION")
        audioManager.abandonAudioFocus(focusListener)
        handler.removeCallbacksAndMessages(null)
        runCatching { video.stopPlayback() }
        super.onDestroy()
    }

    private fun formatTime(ms: Int): String {
        val total = (ms / 1000).coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }
}
