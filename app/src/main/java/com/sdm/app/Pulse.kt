package com.sdm.app

import android.graphics.*
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.shapes.Shape
import android.widget.ImageView

// Pre-rendered to an offscreen bitmap on resize so every frame is a single GPU blit
// instead of clipPath + 22 stroked cubic Beziers on the draw thread.
internal fun pulseSurface(radius: Int) = ShapeDrawable(object : Shape() {
    private val mask = Path()
    private val waves = Array(22) { i ->
        Path().apply {
            moveTo(-5f, 102 + i * 1.5f)
            cubicTo(100f, 55 + i * 4f, 120f, 177 - i * 3f, 210f, 76 + i * 1.8f)
            cubicTo(300f, -25 + i * 6.6f, 312f, -19 + i * 6.6f, 388f, 41 + i * 2f)
        }
    }
    private val sky = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(0f, 0f, 360f, 75f,
            intArrayOf(0xff273cbe.toInt(), 0xff445af8.toInt(), 0xff7661f9.toInt()), null, Shader.TileMode.CLAMP)
    }
    private val glow = Paint().apply {
        shader = RadialGradient(324f, 164f, 145f, 0xff5fe1ff.toInt(), 0x005fe1ff, Shader.TileMode.CLAMP)
    }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = .85f }
    private var cached: Bitmap? = null
    override fun onResize(width: Float, height: Float) {
        val w = width.toInt()
        val h = height.toInt()
        if (w <= 0 || h <= 0) return
        if (cached?.width == w && cached?.height == h) return
        cached?.recycle()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        mask.reset()
        mask.addRoundRect(0f, 0f, width, height, radius.toFloat(), radius.toFloat(), Path.Direction.CW)
        c.clipPath(mask)
        c.scale(width / 360f, height / 115f)
        c.drawPaint(sky)
        c.drawPaint(glow)
        waves.forEachIndexed { i, path ->
            stroke.color = Color.argb(23 + i * 2, 255, 255, 255)
            c.drawPath(path, stroke)
        }
        cached = bmp
    }
    override fun draw(canvas: Canvas, paint: Paint) {
        val bmp = cached ?: return
        canvas.drawBitmap(bmp, 0f, 0f, paint)
    }
})

private enum class Paper(val icon: Int, val light: Int, val shade: Int) {
    VIDEO(R.drawable.ic_play, 0x8e8bff, 0x6651e5),
    ARCHIVE(R.drawable.ic_archive, 0xffbc46, 0xe88b13),
    MUSIC(R.drawable.ic_music, 0xff7eb6, 0xd9397e),
    IMAGE(R.drawable.ic_image, 0x37ccb2, 0x0d9886),
    PDF(R.drawable.ic_doc, 0xff8572, 0xe64d48),
    FILE(R.drawable.ic_doc, 0x669bff, 0x335be0);

    val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(6f, 0f, 32f, 44f, light or Color.BLACK, shade or Color.BLACK, Shader.TileMode.CLAMP)
    }
}

private class FoldedPage(val paper: Paper) : Shape() {
    companion object {
        val page = Path().apply {
            moveTo(3f, 8f); quadTo(3f, 2f, 9f, 2f); lineTo(24f, 2f); lineTo(37f, 15f)
            lineTo(37f, 38f); quadTo(37f, 44f, 31f, 44f); lineTo(9f, 44f)
            quadTo(3f, 44f, 3f, 38f); close()
        }
        val corner = Path().apply {
            moveTo(24f, 2f); lineTo(24f, 10f); quadTo(24f, 15f, 29f, 15f); lineTo(37f, 15f); close()
        }
        val fold = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x77ffffff }
    }
    override fun draw(canvas: Canvas, paint: Paint) {
        canvas.save()
        canvas.scale(width / 40f, height / 46f)
        canvas.drawPath(page, paper.fill)
        canvas.drawPath(corner, fold)
        canvas.restore()
    }
}

internal fun Ui.fileMark(view: ImageView, t: Transfer, selected: Boolean = false) {
    val paper = when (t.name.substringAfterLast('.').lowercase()) {
        "mp4","webm","mov","mkv","ts","avi","m4v","3gp" -> Paper.VIDEO
        "zip","apk","iso","tar","gz","rar","7z","xz","exe" -> Paper.ARCHIVE
        "mp3","ogg","flac","wav","aac","m4a","opus" -> Paper.MUSIC
        "jpg","jpeg","png","webp","gif" -> Paper.IMAGE
        "pdf" -> Paper.PDF
        else -> Paper.FILE
    }
    view.apply {
        background = if (selected) box(blue, 18) else ShapeDrawable(FoldedPage(paper))
        setPadding(dp(9), dp(if (selected) 12 else 15), dp(9), dp(if (selected) 12 else 9))
        setImageResource(when {
            selected -> R.drawable.ic_check
            t.state == State.WAITING -> R.drawable.ic_wifi
            else -> paper.icon
        })
        setColorFilter(Color.WHITE)
    }
}
