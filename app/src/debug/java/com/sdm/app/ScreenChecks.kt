package com.sdm.app

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.TextView
import java.io.File

/** Smoke test on a fresh debug install. Fixtures are never queued, persisted or downloaded. */
class ScreenChecks : Instrumentation() {
    private lateinit var screen: MainActivity
    private var capture = false
    private val fixtures = ArrayList<Transfer>()

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        capture = arguments?.getString("capture") == "yes"
        start()
    }

    override fun onStart() {
        val prefs = targetContext.getSharedPreferences("sdm", Context.MODE_PRIVATE)
        val theme = prefs.getInt("theme", 0)
        val result = runCatching {
            check(Build.VERSION.SDK_INT >= 29)
            for (mode in 1..2) {
                prefs.edit().putInt("theme", mode).apply()
                screen = startActivitySync(Intent(targetContext, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
                for (n in 0..50) {
                    var ready = false
                    onUi { ready = Downloads.ready }
                    if (ready) break
                    SystemClock.sleep(100)
                }
                onUi {
                    check(Downloads.ready && Downloads.items.isEmpty()) { "Expected an empty debug history" }
                }
                exercise()
                cleanup()
            }
        }
        cleanup()
        prefs.edit().putInt("theme", theme).apply()
        finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
            putString("stream", result.exceptionOrNull()?.stackTraceToString() ?: "OK: light and dark screens")
        })
    }

    private fun onUi(block: () -> Unit) {
        var failure: Throwable? = null
        runOnMainSync { failure = runCatching(block).exceptionOrNull() }
        failure?.let { throw it }
    }

    private fun cleanup() {
        if (!::screen.isInitialized) return
        onUi {
            Downloads.items.removeAll(fixtures.toSet())
            fixtures.clear()
            if (!screen.isFinishing) screen.finish()
        }
        waitForIdleSync()
    }

    private fun fixture(name: String, mb: Int, percent: Int, state: State, speed: Double = 0.0) {
        fixtures.add(Transfer(-fixtures.size - 1L, "https://example.invalid/file", name, "", 4).apply {
            total = mb * 1048576L
            bytes.set(total * percent / 100)
            this.state = state
            this.speed = (speed * 1048576).toLong()
            if (name.endsWith(".mp4")) mime = "video/mp4"
            if (complete) finished = System.currentTimeMillis() - fixtures.size * 90000L
        })
    }

    private fun exercise() {
        verify("empty", "No downloads yet")
        fixture("Kyoto in spring.mp4", 600, 64, State.RUNNING, 6.0)
        fixture("Studio assets.zip", 240, 35, State.RUNNING, 2.4)
        fixture("Field notes.pdf", 25, 48, State.PAUSED)
        fixture("Amalfi coast.mp4", 84, 100, State.COMPLETE)
        fixture("After hours.m4a", 8, 100, State.COMPLETE)
        fixture("Alpine lakes.jpg", 4, 100, State.COMPLETE)
        onUi {
            Downloads.items.addAll(fixtures)
            Downloads.changed?.invoke()
        }
        verify("home", "Pause all")
        click("Paused 1")
        verify("paused", "Field notes.pdf")
        click("Completed 3")
        verify("done", "Amalfi coast.mp4")
        click("More options")
        verify("actions", "Share file")
        click("Close")
        click("All 6")
        click("Add link")
        verify("link", "More options")
        click("More options")
        verify("advanced", "Connections per file")
        click("Close")
        click("Settings")
        verify("settings", "Save folder")
        click("Back to downloads")
        click("Browser")
        verify("browser", "Quick sites")
        click("Ad blocking")
        verify("protection", "Block ads & popups")
        click("Close")
        click("Downloads")
        verify("back", "Pause all")
    }

    private fun View.lookup(value: String): View? {
        if (visibility != View.VISIBLE) return null
        if (contentDescription == value || (this is TextView && text.toString() == value)) return this
        if (this is ViewGroup) for (i in 0 until childCount) getChildAt(i).lookup(value)?.let { return it }
        return null
    }

    @android.annotation.TargetApi(29)
    private fun inspect(value: String, block: (View, View) -> Unit) {
        waitForIdleSync()
        SystemClock.sleep(180)
        onUi {
            val root = WindowInspector.getGlobalWindowViews().last { it.isShown && it.lookup(value) != null }
            val found = checkNotNull(root.lookup(value)) { "Could not find $value" }
            block(root, found)
        }
    }

    private fun click(value: String) = inspect(value) { _, view ->
        var button = view
        while (!button.isClickable) button = button.parent as View
        check(button.performClick())
    }

    private fun verify(name: String, value: String) {
        var image: Bitmap? = null
        inspect(value) { root, _ ->
            if (capture) {
                image = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888).also {
                    root.draw(Canvas(it))
                }
            }
        }
        image?.let {
            val mode = if (screen.dark) "dark" else "light"
            File(targetContext.cacheDir, "$mode-$name.png").outputStream().use { out ->
                it.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            it.recycle()
        }
    }
}
