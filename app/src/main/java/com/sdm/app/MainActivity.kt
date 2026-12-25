package com.sdm.app

import android.app.*
import android.content.*
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.*
import android.provider.DocumentsContract
import android.text.TextUtils
import android.view.*
import android.view.inputmethod.InputMethodManager
import android.widget.*

class MainActivity : Ui() {
    private lateinit var pages: FrameLayout
    private lateinit var home: View
    private var settingsView: View? = null
    private val filters = ArrayList<LinearLayout>()
    private lateinit var tabs: LinearLayout
    private lateinit var tabsDivider: View
    private lateinit var list: ListView
    private lateinit var header: View
    private lateinit var selectionBar: View
    private lateinit var selectedCount: TextView
    private val shortScreen get() = resources.configuration.screenHeightDp < 500
    private lateinit var empty: View
    private lateinit var emptyTitle: TextView
    private lateinit var emptyHint: TextView
    private var browser: Browser? = null
    private var tab = 0
    private var lastRenderedTab = -1
    private var filter = 0
    private val filterSelectedState = BooleanArray(5)
    private val visible = ArrayList<Transfer>()
    private val captions = arrayOf("All", "Active", "Completed", "Paused", "Failed")
    private val selection = HashSet<Long>()
    private val groups = Array(captions.size) { ArrayList<Transfer>() }
    private fun Transfer.section() = when (state) {
        State.COMPLETE -> 2
        State.PAUSED -> 3
        State.FAILED -> 4
        else -> 1
    }
    private var pending: Bundle? = null
    private lateinit var windowRoot: FrameLayout
    private lateinit var mainShell: LinearLayout
    private var sheet: LinkSheet? = null
    private var liveDetails: (() -> Unit)? = null
    private val dialogs = ArrayList<Dialog>()
    private val adapter = object : BaseAdapter() {
        override fun getCount() = visible.size
        override fun getItem(position: Int) = visible[position]
        override fun getItemId(position: Int) = visible[position].id
        override fun hasStableIds() = true
        override fun getView(position: Int, convertView: View?, parent: ViewGroup) =
            (convertView as? Row ?: Row(::click, ::select, ::details)).apply {
                val t = visible[position]
                val group = t.section()
                // Active, failed and paused transfers share a single queue card.
                val first = position == 0 || visible[position - 1].complete != t.complete
                val last = position == visible.lastIndex || visible[position + 1].complete != t.complete
                bind(t, if (filter == 0 && first && t.complete) captions[group] else null, groups[group].size, first, last,
                    t.id in selection, selection.isNotEmpty())
            }
    }

    override fun onCreate(state: Bundle?) {
        dark = when (prefs.setting("theme", 0, 0, 2)) {
            1 -> false
            2 -> true
            else -> resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        }
        setTheme(if (dark) R.style.Theme_Dark else R.style.Theme_App)
        super.onCreate(state)
        if (Build.VERSION.SDK_INT >= 33) onBackInvokedDispatcher.registerOnBackInvokedCallback(
            android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) { handleBack() }
        Downloads.init(this)
        filter = state?.getInt("filter") ?: 0
        pending = state?.getBundle("pending")
        val root = stack()
        root.setBackgroundColor(bg)
        mainShell = root
        windowRoot = FrameLayout(this).apply {
            setBackgroundColor(bg)
            addView(root, FrameLayout.LayoutParams(fill, fill))
        }
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            windowRoot.setOnApplyWindowInsetsListener { v, insets ->
                val edges = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime() or WindowInsets.Type.displayCutout())
                v.setPadding(edges.left, edges.top, edges.right, edges.bottom)
                insets
            }
        }
        if (Build.VERSION.SDK_INT >= 26) {
            window.navigationBarColor = nav
            window.statusBarColor = bg
            if (Build.VERSION.SDK_INT < 30) {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = if (dark) 0 else
                    View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            }
        }
        pages = FrameLayout(this)
        home = downloads()
        pages.addView(home, FrameLayout.LayoutParams(fill, fill))
        root.put(pages, fill, 0, 1f)
        tabsDivider = hairline()
        root.put(tabsDivider, fill, 1)
        tabs = stack(true).apply {
            setBackgroundColor(nav)
            pad(12, 0)
            fun destination(i: Int, title: String, id: Int) {
                put(stack().apply {
                    gravity = Gravity.CENTER
                    background = ripple(0, 18)
                    put(symbol(id), 23, 23)
                    put(medium(title, 12, dim), wrap, wrap, gap = 5)
                    setOnClickListener { page(i) }
                }, 0, if (shortScreen) 56 else 74, 1f)
            }
            destination(0, "Downloads", R.drawable.ic_download)
            val diameter = if (shortScreen) 48 else 58
            put(icon(R.drawable.ic_add, "Add link", Color.WHITE) {
                if (selection.isNotEmpty()) clearSelection()
                options("")
            }.apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                pad((diameter - 30) / 2)
                background = ripple(blue, diameter / 2)
                elevation = dp(4).toFloat()
            }, diameter, diameter)
            destination(1, "Browser", R.drawable.ic_web)
        }
        root.put(tabs)
        setContentView(windowRoot)
        if (Build.VERSION.SDK_INT >= 30) {
            val lights = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (dark) 0 else lights, lights)
        }
        state?.getLongArray("selection")?.forEach { selection.add(it) }
        page(state?.getInt("tab") ?: 0)
        if (state == null && intent.action != Intent.ACTION_MAIN) receive(intent)
        else if (tab == 1) state?.getString("web")?.let { browser?.load(it) }
        val draft = state?.getBundle("draft")
        if (draft != null) ensureSheet().open(draft)
        else windowRoot.post {
            if (!isDestroyed && !isFinishing) {
                ensureSheet()
                windowRoot.postDelayed({
                    if (!isDestroyed && !isFinishing && settingsView == null) {
                        settingsView = settings().apply {
                            visibility = View.INVISIBLE
                            windowRoot.addView(this, FrameLayout.LayoutParams(fill, fill))
                        }
                    }
                }, 350L)
            }
        }
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        if (selection.isNotEmpty()) out.putLongArray("selection", selection.toLongArray())
        out.putInt("filter", filter)
        out.putInt("tab", tab)
        out.putString("web", browser?.url)
        out.putBundle("pending", pending)
        sheet?.save()?.let { out.putBundle("draft", it) }
    }

    private val refreshListener: () -> Unit = ::refresh

    override fun onStart() {
        super.onStart()
        Downloads.changed = refreshListener
        Downloads.progress = if (tab == 0) ::progress else null
        if (Downloads.ready && Downloads.wifi != null) Downloads.pump() else refresh()
    }

    override fun onStop() {
        // A replacement activity can start before this instance finishes stopping.
        if (Downloads.changed === refreshListener) {
            Downloads.changed = null
            Downloads.progress = null
            Downloads.hidden()
        }
        super.onStop()
    }

    override fun onResume() { super.onResume(); if (tab == 1) browser?.resume() }
    override fun onPause() { browser?.pause(); super.onPause() }
    internal fun watch(dialog: Dialog) {
        dialogs.add(dialog)
        dialog.setOnDismissListener { dialogs.remove(dialog) }
    }

    internal fun showSheet(dialog: Dialog, content: View) {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(content)
        dialog.window!!.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setDimAmount(.46f)
            setWindowAnimations(R.style.Anim_Sheet)
            setLayout(minOf(resources.displayMetrics.widthPixels, dp(560)), wrap)
        }
        watch(dialog)
        dialog.show()
    }

    override fun onDestroy() {
        for (dialog in dialogs.toList()) if (dialog.isShowing) dialog.cancel()
        sheet?.close()
        browser?.destroy()
        super.onDestroy()
    }

    // API 33+ registers the platform OnBackInvokedCallback in onCreate.
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Deprecated("Legacy back handling for API 24+")
    override fun onBackPressed() = handleBack()

    private fun handleBack() {
        if (sheet?.isOpen == true) { sheet?.close(); return }
        if (tab == 1 && browser?.back() == true) return
        if (tab != 0) page(0)
        else if (selection.isNotEmpty()) clearSelection()
        else if (filter != 0) { filter = 0; refresh() }
        else finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receive(intent)
    }

    private fun receive(intent: Intent) {
        val value = when (intent.action) {
            Intent.ACTION_VIEW -> intent.dataString
            Intent.ACTION_SEND -> firstLink(intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
                ?: intent.clipData?.let { if (it.itemCount > 0) it.getItemAt(0).text else null })
            else -> { page(0); return }
        }
        if (value == null || runCatching { httpUrl(value) }.isFailure) { toast("No download link found"); return }
        page(0)
        if (selection.isNotEmpty()) clearSelection()
        options(value)
    }

    fun dismissKeyboard() {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(pages.windowToken, 0)
        currentFocus?.clearFocus()
    }

    private fun page(index: Int, rebuildSettings: Boolean = false) {
        if (currentFocus != null) dismissKeyboard()
        tab = index
        if (index != 1) browser?.pause()
        val activeView: View = when (index) {
            1 -> {
                val b = browser ?: Browser(this).also {
                    browser = it
                    pages.addView(it.root, FrameLayout.LayoutParams(fill, fill))
                }
                b.resume()
                b.updateShield()
                b.root
            }
            2 -> settingsView ?: home
            else -> home
        }
        val prevTab = lastRenderedTab
        val pushSettings = prevTab != -1 && prevTab != 2 && index == 2 && !rebuildSettings
        val popSettings = prevTab == 2 && index != 2 && !rebuildSettings
        lastRenderedTab = index
        val iosCurve = android.view.animation.PathInterpolator(0.25f, 0.1f, 0.25f, 1f)
        val widthPx = windowRoot.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels

        // Place Settings as a full-height sibling of mainShell inside windowRoot so
        // the bottom tab bar slides off smoothly together with the page (zero height snap / bottom gap).
        if (index == 2) {
            if (rebuildSettings && settingsView != null) {
                windowRoot.removeView(settingsView)
                settingsView = null
            }
            val s = settingsView ?: settings().also {
                settingsView = it
                windowRoot.addView(it, FrameLayout.LayoutParams(fill, fill))
            }
            mainShell.animate().cancel()
            s.animate().cancel()
            if (pushSettings) {
                s.bringToFront()
                s.visibility = View.VISIBLE
                s.translationX = widthPx.toFloat()
                mainShell.visibility = View.VISIBLE
                mainShell.translationX = 0f
                s.post {
                    if (tab != 2) return@post
                    s.animate().translationX(0f).setDuration(260L).setInterpolator(iosCurve).start()
                    mainShell.animate().translationX(-widthPx * 0.25f).setDuration(260L).setInterpolator(iosCurve)
                        .withEndAction {
                            if (tab == 2) {
                                mainShell.visibility = View.GONE
                                mainShell.translationX = 0f
                            }
                        }.start()
                }
            } else {
                s.translationX = 0f
                s.visibility = View.VISIBLE
                s.bringToFront()
                mainShell.visibility = View.GONE
                mainShell.translationX = 0f
            }
            sheet?.root?.takeIf { it.isShown }?.bringToFront()
        } else {
            // Instant tab switch between Downloads and Browser (zero alpha layer on WebView).
            for (i in 0 until pages.childCount) {
                val child = pages.getChildAt(i)
                child.visibility = if (child === activeView) View.VISIBLE else View.GONE
            }
            tabs.visibility = View.VISIBLE
            tabsDivider.visibility = View.VISIBLE
            mainShell.animate().cancel()
            val s = settingsView
            s?.animate()?.cancel()
            if (popSettings && s != null) {
                mainShell.visibility = View.VISIBLE
                mainShell.translationX = -widthPx * 0.25f
                s.bringToFront()
                s.visibility = View.VISIBLE
                s.translationX = 0f
                s.animate().translationX(widthPx.toFloat()).setDuration(240L).setInterpolator(iosCurve)
                    .withEndAction {
                        if (tab != 2) {
                            s.visibility = View.GONE
                            s.translationX = 0f
                        }
                    }.start()
                mainShell.animate().translationX(0f).setDuration(240L).setInterpolator(iosCurve).start()
            } else {
                mainShell.visibility = View.VISIBLE
                mainShell.translationX = 0f
                s?.visibility = View.GONE
                s?.translationX = 0f
            }
            sheet?.root?.takeIf { it.isShown }?.bringToFront()
        }
        repeat(2) {
            val cell = tabs.getChildAt(2 * it) as LinearLayout
            val color = if (it == index) accent else dim
            (cell.getChildAt(0) as ImageView).setColorFilter(color)
            (cell.getChildAt(1) as TextView).setTextColor(color)
            cell.isSelected = it == index
        }
        if (Downloads.changed === refreshListener) {
            Downloads.progress = if (tab == 0) ::progress else null
            if (tab == 0) refresh()
        }
    }

    private fun downloads(): View = stack().apply {
        header = stack(true).apply {
            setPadding(dp(20), dp(6), dp(8), dp(2))
            put(label("Downloads", if (resources.configuration.screenWidthDp < 350) 23 else 28, fg, true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                if (Build.VERSION.SDK_INT >= 26) setAutoSizeTextTypeUniformWithConfiguration(
                    dp(16), textSize.toInt().coerceAtLeast(dp(17)), 1, android.util.TypedValue.COMPLEX_UNIT_PX)
            }, 0, fill, 1f)
            put(icon(R.drawable.ic_settings, "Settings", fg) { page(2) }, 44, 44)
            val menu = icon(R.drawable.ic_options, "More actions", fg) {}
            menu.setOnClickListener {
                showMenuPopup(
                    menu,
                    listOf(
                        Triple(R.drawable.ic_pause, "Pause all", false),
                        Triple(R.drawable.ic_play, "Resume all", false),
                        Triple(R.drawable.ic_delete, "Clear completed", false)
                    )
                ) { i ->
                    when (i) {
                        0 -> Downloads.pauseAll()
                        1 -> Downloads.resumeAll()
                        2 -> {
                            val count = groups[2].size
                            if (count == 0) toast("No completed downloads")
                            else confirmDialog(
                                title = "Clear completed?",
                                message = "Removes $count completed ${if (count == 1) "entry" else "entries"} from history. Downloaded files stay on disk.",
                                confirmText = "Clear",
                                destructive = true,
                                iconRes = R.drawable.ic_delete
                            ) {
                                Downloads.clearCompleted()
                            }
                        }
                    }
                }
            }
            put(menu, 44, 44)
        }
        put(header, fill, if (shortScreen) 52 else 62)

        selectedCount = label("", 19, fg, true)
        selectionBar = stack(true).apply {
            pad(8, 0)
            put(icon(R.drawable.ic_close, "Cancel selection") { clearSelection() }, 44, 44)
            put(selectedCount, 0, wrap, 1f, 6)
            put(icon(R.drawable.ic_share, "Share selected files", accent) { shareSelection() }, 44, 44)
            put(icon(R.drawable.ic_delete, "Delete selected files", error) { deleteSelection() }, 44, 44)
            visibility = View.GONE
        }
        put(selectionBar, fill, 64)

        val strip = stack(true)
        captions.forEachIndexed { i, title ->
            filters.add(stack().apply {
                gravity = Gravity.CENTER
                background = ripple(0, 10)
                put(stack(true).apply {
                    gravity = Gravity.CENTER
                    pad(6, 0)
                    put(medium(if (i == 2) "Done" else title, 14), wrap)
                    put(label("", 11, dim, true).apply {
                        pad(5, 0)
                        gravity = Gravity.CENTER
                        minimumWidth = dp(18)
                    }, wrap, 19, gap = 5)
                }, fill, 0, 1f)
                put(View(context), fill, 3)
                setOnClickListener {
                    filter = i
                    clearSelection()
                    list.setSelection(0)
                }
            })
        }
        for (index in intArrayOf(0, 1, 4, 3, 2)) strip.put(filters[index], wrap, 50, 1f)
        put(stack().apply {
            pad(16, 0)
            put(HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                isFillViewport = true
                addView(strip)
            })
            put(hairline(), fill, 1)
        })

        emptyTitle = label("", 20, fg, true).apply { gravity = Gravity.CENTER }
        emptyHint = label("", 14, dim).apply { gravity = Gravity.CENTER; setLineSpacing(dp(4).toFloat(), 1f) }
        empty = stack().apply {
            gravity = Gravity.CENTER
            setPadding(dp(26), 0, dp(26), if (shortScreen) 0 else dp(72))
            put(symbol(R.drawable.ic_inbox, accent).apply {
                background = box(tint, 40)
                pad(20)
                if (shortScreen) visibility = View.GONE
            }, 80, 80)
            put(emptyTitle, gap = 18)
            put(emptyHint, gap = 8)
        }

        list = ListView(context).apply {
            adapter = this@MainActivity.adapter
            divider = null
            dividerHeight = 0
            selector = ColorDrawable(Color.TRANSPARENT)
            setPadding(dp(16), dp(12), dp(16), dp(16))
            clipToPadding = false
            isVerticalScrollBarEnabled = false
            emptyView = empty
        }
        put(FrameLayout(context).apply {
            addView(empty, FrameLayout.LayoutParams(fill, fill))
            addView(list, FrameLayout.LayoutParams(fill, fill))
        }, fill, 0, 1f)
    }

    private fun refresh() {
        if (Downloads.ready && pending?.getBoolean("ready") == true) resumePending()
        if (tab != 0) return
        visible.clear()
        for (group in groups) group.clear()
        for (t in Downloads.items) groups[t.section()].add(t)
        if (filter == 4 && groups[4].isEmpty()) filter = 0
        if (filter == 0) {
            visible.addAll(groups[1])
            visible.addAll(groups[4])
            visible.addAll(groups[3])
            visible.addAll(groups[2])
        } else visible.addAll(groups[filter])
        if (selection.isNotEmpty() && Downloads.ready) selection.retainAll(groups[2].mapTo(HashSet()) { it.id })
        val selecting = selection.isNotEmpty()
        header.visibility = if (selecting) View.GONE else View.VISIBLE
        selectionBar.visibility = if (selecting) View.VISIBLE else View.GONE
        if (selecting) selectedCount.text = resources.getQuantityString(R.plurals.selected_count, selection.size, selection.size)
        for (i in captions.indices) {
            val v = filters[i]
            val count = if (i == 0) Downloads.items.size else groups[i].size
            v.visibility = if (i == 4 && count == 0) View.GONE else View.VISIBLE
            val selected = filter == i
            val content = v.getChildAt(0) as LinearLayout
            val ink = if (selected) accent else dim
            val changedSel = filterSelectedState[i] != selected || v.tag == null
            v.tag = true
            filterSelectedState[i] = selected
            val countView = content.getChildAt(1) as TextView
            countView.visibility = if (count > 0) View.VISIBLE else View.GONE
            if (count > 0) {
                val labelTxt = count.toString()
                if (countView.text != labelTxt) countView.text = labelTxt
            }
            if (changedSel) {
                (content.getChildAt(0) as TextView).setTextColor(ink)
                countView.background = box(if (selected) tint else edge, 7)
                countView.setTextColor(ink)
                v.getChildAt(1).background = if (selected) box(accent, 2) else null
                v.isSelected = selected
            }
            v.contentDescription = getString(R.string.filter_count, captions[i], count)
        }
        if (visible.isEmpty() && Downloads.ready) {
            emptyTitle.text = arrayOf("No downloads yet", "Nothing active", "No completed downloads", "Nothing paused")[filter]
            emptyHint.text = when (filter) {
                0 -> "Tap + to add a link or open Browser to find a file."
                1 -> "Downloads in progress will appear here."
                2 -> "Finished files can be played right inside SDM."
                else -> "Pause a download to resume it later."
            }
        }
        adapter.notifyDataSetChanged()
        progress()
    }

    private fun progress() {
        if (tab != 0) return
        for (i in 0 until list.childCount) {
            val t = visible.getOrNull(i + list.firstVisiblePosition) ?: break
            if (t.active) (list.getChildAt(i) as? Row)?.update(t)
        }
        liveDetails?.invoke()
    }

    private fun click(t: Transfer) {
        when {
            selection.isNotEmpty() -> select(t)
            t.complete -> openFile(t, false)
            else -> details(t)
        }
    }

    private fun select(t: Transfer) {
        if (!t.complete) {
            if (selection.isEmpty()) details(t) else toast("Select completed files to share or delete")
            return
        }
        if (!selection.add(t.id)) selection.remove(t.id)
        refresh()
    }

    private fun clearSelection() {
        selection.clear()
        refresh()
    }

    private fun selectedFiles() = groups[2].filter { it.id in selection }

    private fun shareSelection() {
        val files = selectedFiles()
        if (files.size == 1) { viewFile(files.first(), true); return }
        val uris = files.mapTo(ArrayList()) { Uri.parse(it.uri) }
        val share = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = files.first().mime.takeIf { m -> m.isNotEmpty() && files.all { it.mime == m } } ?: "*/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            clipData = ClipData.newRawUri("Downloads", uris.first()).apply {
                for (i in 1 until uris.size) addItem(ClipData.Item(uris[i]))
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(Intent.createChooser(share, "Share files")) }.onFailure { toast("Cannot share files") }
    }

    private fun deleteSelection() {
        val files = selectedFiles()
        confirmDialog(
            title = "Delete ${files.size} selected file${if (files.size == 1) "" else "s"}?",
            message = "The selected files will be removed from storage and download history.",
            confirmText = "Delete",
            destructive = true,
            iconRes = R.drawable.ic_delete
        ) {
            clearSelection()
            files.forEach { Downloads.remove(it, true) }
        }
    }

    private fun ensureSheet(): LinkSheet = sheet ?: LinkSheet(this).also {
        sheet = it
        windowRoot.addView(it.root, FrameLayout.LayoutParams(fill, fill))
    }

    fun options(initial: String, referrer: String = "", suggested: String = "", fallback: (() -> Unit)? = null) {
        ensureSheet().open(Bundle().apply {
            putString("url", initial)
            putString("referrer", referrer)
            putString("name", suggested)
            putString("folder", folder())
            putBoolean("wifi", prefs.getBoolean("wifi", false))
            putInt("connections", prefs.setting("connections", 16, 1, 32))
        }, fallback)
    }
    internal fun browse(url: String) {
        page(1)
        if (url.isNotBlank()) browser?.load(url)
    }

    internal fun submit(args: Bundle) {
        pending = args
        if (Build.VERSION.SDK_INT < 29 && args.getString("folder").isNullOrEmpty()) {
            chooseFolder()
            return
        }
        if (Build.VERSION.SDK_INT >= 33 && !prefs.getBoolean("asked", false)) {
            prefs.edit().putBoolean("asked", true).apply()
            requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 22)
            return
        }
        if (!Downloads.ready) {
            args.putBoolean("ready", true)
            return
        }
        pending = null
        val url = args.getString("url").orEmpty()
        val name = args.getString("name").orEmpty()
        val referrer = args.getString("referrer").orEmpty()
        val estBytes = args.getLong("estimatedTotal", -1L)
        val estExact = args.getBoolean("exactEstimate", false)
        val thumbUrl = args.getString("thumbUrl").orEmpty()
        val durationMs = args.getLong("durationMs", 0L)
        fun enqueue(target: String, file: String, stream: String) {
            if (Downloads.add(target, file, args.getString("folder").orEmpty(), args.getInt("connections"), stream,
                    if (stream.startsWith("yt:") || stream.startsWith("ytdlp:")) "" else referrer, args.getBoolean("wifi"),
                    estimatedTotal = estBytes, exactEstimate = estExact,
                    thumbUrl = thumbUrl, durationMs = durationMs)) {
                filter = 0
                selection.clear()
                page(0)
                list.setSelection(0)
            }
        }
        if (isManifest(url)) inspectStream(url, name, referrer, ::enqueue)
        else enqueue(url, name, args.getString("stream").orEmpty())
    }

    private fun resumePending() { pending?.let { submit(it) } }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == 22) resumePending()
    }

    // Polished bottom action sheet for any download item.
    private fun details(t: Transfer) {
        val d = Dialog(this)
        val actions = ArrayList<Triple<Int, String, Pair<Int, () -> Unit>>>()
        fun add(iconRes: Int, title: String, color: Int = fg, click: () -> Unit) {
            actions.add(Triple(iconRes, title, color to { d.dismiss(); click() }))
        }
        if (t.complete) {
            add(R.drawable.ic_video, "Open with another app") { viewFile(t, false) }
            add(R.drawable.ic_share, "Share file") { viewFile(t, true) }
        } else {
            val active = t.active || t.scheduled
            add(if (active) R.drawable.ic_pause else R.drawable.ic_play, if (active) "Pause" else "Resume", accent) {
                Downloads.toggle(t)
            }
            if (t.url.isNotBlank()) {
                add(R.drawable.ic_link, "Copy link") {
                    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("SDM", t.url))
                    toast("Link copied")
                }
                add(R.drawable.ic_web, "Open in browser") { page(1); browser?.load(t.url) }
            }
            if (!t.active) add(R.drawable.ic_retry, "Restart from zero", warn) {
                confirmDialog(
                    title = "Restart from zero?",
                    message = "Partial progress for ${t.name} will be discarded.",
                    confirmText = "Restart",
                    destructive = true,
                    iconRes = R.drawable.ic_retry
                ) {
                    Downloads.restart(t)
                }
            }
        }
        add(R.drawable.ic_delete, "Remove", error) {
            when {
                t.complete -> removeDialog(
                    fileName = t.name,
                    checkboxLabel = "Also delete file from disk",
                    defaultChecked = false
                ) { deleteFile ->
                    Downloads.remove(t, deleteFile)
                }
                !t.active && t.folder.isNotEmpty() && t.uri.isNotEmpty() -> removeDialog(
                    fileName = t.name,
                    checkboxLabel = "Also delete partial file",
                    defaultChecked = true
                ) { deleteFile ->
                    Downloads.remove(t, deleteFile)
                }
                else -> removeDialog(
                    fileName = t.name,
                    message = "Partial data will be deleted."
                ) {
                    Downloads.remove(t, true)
                }
            }
        }

        val body = sheetBody().apply {
            put(stack(true).apply {
                val thumbBox = FrameLayout(context).apply {
                    background = box(control, 12)
                    clipToOutline = true
                    outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: Outline) {
                            outline.setRoundRect(0, 0, view.width, view.height, dp(12).toFloat())
                        }
                    }
                    val fb = ImageView(context).apply { fileMark(this, t) }
                    addView(fb, FrameLayout.LayoutParams(dp(34), dp(40), Gravity.CENTER))
                    val iv = ImageView(context).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        visibility = View.GONE
                    }
                    addView(iv, FrameLayout.LayoutParams(fill, fill))
                    val cached = Thumbs.peek(t)
                    if (cached != null) {
                        iv.setImageBitmap(cached.bitmap)
                        iv.visibility = View.VISIBLE
                        fb.visibility = View.GONE
                    } else {
                        Thumbs.bind(context, t, iv) { entry ->
                            iv.setImageBitmap(entry.bitmap)
                            iv.visibility = View.VISIBLE
                            fb.visibility = View.GONE
                        }
                    }
                }
                put(thumbBox, 72, 48)
                fun formatSub(): String {
                    val cap = if (t.connectionCap > 0) t.connectionCap else t.connections
                    return when {
                        t.complete -> "${t.amount()} · Completed"
                        t.state == State.FAILED -> t.error.ifBlank { "Download failed" }
                        else -> "${t.amount()} · ${t.live.get().coerceAtMost(cap)}/$cap connections" + (if (t.wifiOnly) " · Wi-Fi only" else "")
                    }
                }
                val subView = label(formatSub(), 13, if (t.state == State.FAILED) error else dim).apply {
                    maxLines = 3
                    ellipsize = TextUtils.TruncateAt.END
                }
                put(stack().apply {
                    put(label(t.name, 16, fg, true).apply {
                        maxLines = 3
                        ellipsize = TextUtils.TruncateAt.END
                        setLineSpacing(dp(2).toFloat(), 1f)
                    })
                    put(subView, gap = 4)
                }, 0, wrap, 1f, 12)
                if (!t.complete) {
                    val updater = {
                        if (t.complete) {
                            liveDetails = null
                            if (d.isShowing) d.dismiss()
                        } else {
                            subView.text = formatSub()
                            subView.setTextColor(if (t.state == State.FAILED) error else dim)
                        }
                    }
                    liveDetails = updater
                    d.setOnDismissListener { if (liveDetails === updater) liveDetails = null }
                }
                put(icon(R.drawable.ic_close, "Close") { d.dismiss() }, 44, 44)
            }, gap = 18)
            val cardList = stack().apply {
                background = box(card, 20)
                clipToOutline = true
                actions.forEachIndexed { idx, (iconRes, title, pair) ->
                    if (idx > 0) put(hairline(), fill, 1)
                    put(stack(true).apply {
                        background = ripple(0, 16)
                        pad(16, 0)
                        put(symbol(iconRes, if (pair.first == fg) dim else pair.first), 21, 21)
                        put(medium(title, 15, pair.first), 0, wrap, 1f, 14)
                        setOnClickListener { pair.second() }
                    }, fill, 48)
                }
            }
            put(ScrollView(this@MainActivity).apply {
                isVerticalScrollBarEnabled = false
                addView(cardList)
            }, fill, wrap, gap = 18)
        }
        showSheet(d, body)
    }

    private fun fileExists(t: Transfer): Boolean {
        if (t.uri.isBlank()) return false
        return runCatching {
            contentResolver.openAssetFileDescriptor(Uri.parse(t.uri), "r")?.use { true } == true
        }.getOrDefault(false)
    }

    private fun handleMissingFile(t: Transfer) {
        if (t.url.isBlank()) {
            confirmDialog(
                title = "File not found",
                message = "This file was moved or deleted outside SDM.",
                confirmText = "Remove",
                destructive = true,
                iconRes = R.drawable.ic_folder
            ) {
                Downloads.remove(t, false)
            }
            return
        }
        confirmDialog(
            title = "File not found",
            message = "This file was moved or deleted outside SDM.",
            confirmText = "Redownload",
            neutralText = "Remove",
            iconRes = R.drawable.ic_folder,
            onNeutral = { Downloads.remove(t, false) }
        ) {
            Downloads.remove(t, false)
            options(t.url, t.referrer, t.name)
        }
    }

    private fun openFile(t: Transfer, share: Boolean) {
        if (!fileExists(t)) { handleMissingFile(t); return }
        if (!share && t.isPlayable() && prefs.getBoolean("builtin_player", true)) {
            VideoPlayerActivity.open(this, t.uri, t.name, "", t.mime)
            return
        }
        viewFile(t, share)
    }

    private fun viewFile(t: Transfer, share: Boolean) {
        if (!fileExists(t)) { handleMissingFile(t); return }
        val uri = Uri.parse(t.uri)
        val intent = if (share) Intent(Intent.ACTION_SEND).setType(t.mime).putExtra(Intent.EXTRA_STREAM, uri)
            else Intent(Intent.ACTION_VIEW).setDataAndType(uri, t.mime)
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(if (share) Intent.createChooser(intent, t.name) else intent) }
            .onFailure { toast("Cannot open this file") }
    }

    private fun folder() = prefs.getString("folder", "").orEmpty()
    internal fun folderName(path: String = folder()) = if (path.isEmpty()) "Downloads" else
        treeId(Uri.parse(path))?.substringAfterLast(':')?.ifEmpty { "Storage" } ?: "Choose folder"
    internal fun chooseFolder(code: Int = 11) { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), code) }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 11) return
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null || treeId(uri) == null) {
            if (resultCode == RESULT_OK) toast("Choose a valid folder")
            pending = null
            return
        }
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            pending?.putString("folder", uri.toString())
            prefs.edit().putString("folder", uri.toString()).apply()
            if (tab == 2) page(2, rebuildSettings = true)
            resumePending()
        } catch (_: SecurityException) {
            pending = null
            toast("Choose a writable folder")
        }
    }

    private fun settings(): View {
        val body = stack().apply {
            setPadding(dp(16), dp(2), dp(16), dp(28))
        }

        // Calm, minimalist grouped list: flat borderless cards, subtle inset dividers,
        // soft tonal left icons, concise labels, and muted values + chevrons.
        fun section(title: String, builder: LinearLayout.() -> Unit) {
            body.put(medium(title, 12, dim).apply {
                setPadding(dp(14), 0, 0, 0)
            }, gap = if (body.childCount == 0) 6 else 20)
            body.put(stack().apply {
                background = box(card, 18)
                clipToOutline = true
                builder()
            }, gap = 6)
        }

        fun LinearLayout.insetDivider() {
            if (childCount > 0) addView(View(this@MainActivity).apply {
                setBackgroundColor(edge)
            }, LinearLayout.LayoutParams(fill, 1).apply {
                marginStart = dp(58)
            })
        }

        fun rowIcon(res: Int, tintCol: Int = dim, bgCol: Int = control) = symbol(res, tintCol).apply {
            background = box(bgCol, 10)
            pad(7)
        }

        fun LinearLayout.item(
            iconRes: Int, title: String, value: String = "", destructive: Boolean = false,
            iconTint: Int = if (destructive) error else dim,
            iconBg: Int = if (destructive) errorBg else control,
            action: () -> Unit
        ) {
            insetDivider()
            put(stack(true).apply {
                background = ripple(0, 0)
                minimumHeight = dp(54)
                setPadding(dp(14), dp(12), dp(12), dp(12))
                put(rowIcon(iconRes, iconTint, iconBg), 32, 32)
                put(medium(title, 15, if (destructive) error else fg).apply {
                    setSingleLine()
                    ellipsize = TextUtils.TruncateAt.END
                }, 0, wrap, 1f, 12)
                if (value.isNotEmpty()) {
                    put(label(value, 14, dim).apply {
                        maxWidth = dp(128)
                        setSingleLine()
                        ellipsize = TextUtils.TruncateAt.END
                    }, wrap, wrap, gap = 8)
                }
                if (!destructive) {
                    put(symbol(R.drawable.ic_forward, dim).apply { alpha = 0.5f }, 16, 16, gap = 4)
                }
                setOnClickListener { action() }
            }, fill, wrap)
        }

        fun LinearLayout.toggle(
            iconRes: Int, title: String, checked: Boolean,
            iconTint: Int = dim, iconBg: Int = control,
            subtitle: String = "", onChange: (Boolean) -> Unit
        ) {
            insetDivider()
            val sw = Switch(this@MainActivity).apply { isChecked = checked }
            sw.setOnCheckedChangeListener { _, v -> onChange(v) }
            put(stack(true).apply {
                background = ripple(0, 0)
                minimumHeight = dp(54)
                setPadding(dp(14), dp(10), dp(12), dp(10))
                put(rowIcon(iconRes, iconTint, iconBg), 32, 32)
                put(stack().apply {
                    put(medium(title, 15, fg))
                    if (subtitle.isNotEmpty()) put(label(subtitle, 12, dim), gap = 2)
                }, 0, wrap, 1f, 12)
                put(sw, wrap, wrap, gap = 8)
                setOnClickListener { sw.toggle() }
            }, fill, wrap)
        }

        fun LinearLayout.choice(iconRes: Int, title: String, key: String, labels: Array<String>, base: Int = 0, default: Int = 0) {
            val index = prefs.setting(key, default, base, base + labels.lastIndex) - base
            item(iconRes, title, labels[index]) {
                singleChoiceSheet(title, labels, index) { i ->
                    prefs.edit().putInt(key, i + base).apply()
                    when (key) {
                        "theme" -> recreate()
                        "limit" -> Bandwidth.reset(limits[i] * 1024)
                        "parallel" -> Downloads.pump()
                    }
                    if (key != "theme") page(2, rebuildSettings = true)
                }
            }
        }

        section("Downloads") {
            item(R.drawable.ic_folder, "Save folder", folderName()) {
                if (Build.VERSION.SDK_INT < 29) chooseFolder()
                else actionSheet(
                    "Save folder",
                    listOf(
                        R.drawable.ic_download to "Downloads",
                        R.drawable.ic_folder to "Choose folder…"
                    )
                ) { i ->
                    if (i == 1) chooseFolder() else { prefs.edit().remove("folder").apply(); page(2, rebuildSettings = true) }
                }
            }
            toggle(R.drawable.ic_wifi, "Wi-Fi only", prefs.getBoolean("wifi", false)) {
                prefs.edit().putBoolean("wifi", it).apply()
            }
            choice(R.drawable.ic_download, "Connections per file", "connections", Array(32) { (it + 1).toString() }, 1, 16)
            choice(R.drawable.ic_inbox, "Simultaneous", "parallel", Array(8) { (it + 1).toString() }, 1, 4)
            choice(R.drawable.ic_fwd, "Speed limit", "limit", Array(limits.size) { if (it == 0) "Unlimited" else rate(limits[it] * 1024) })
            item(R.drawable.ic_retry, "Video engine", VideoEngine.cachedVersion(this@MainActivity), iconTint = accent, iconBg = tint) {
                val (wait, stateLabel) = progressModal("Updating yt-dlp", "Preparing video runtime…")
                val appCtx = applicationContext
                val exec = java.util.concurrent.Executors.newSingleThreadExecutor()
                exec.execute {
                    val msg = try {
                        VideoEngine.update(appCtx) { text ->
                            runOnUiThread { if (!isDestroyed && !isFinishing) stateLabel.text = text }
                        }
                    } catch (e: Exception) {
                        "Update failed · ${VideoEngine.friendlyError(e.message)}"
                    } finally {
                        exec.shutdown()
                    }
                    runOnUiThread {
                        if (!isDestroyed && !isFinishing) {
                            wait.dismiss()
                            toast(msg)
                            if (tab == 2) page(2, rebuildSettings = true)
                        }
                    }
                }
            }
        }

        section("Playback") {
            toggle(R.drawable.ic_video, "Built-in player", prefs.getBoolean("builtin_player", true)) {
                prefs.edit().putBoolean("builtin_player", it).apply()
            }
            val playerPrefs = getSharedPreferences("sdm_player", MODE_PRIVATE)
            toggle(R.drawable.ic_play, "Resume position", playerPrefs.getBoolean("auto_resume", true)) {
                playerPrefs.edit().putBoolean("auto_resume", it).apply()
            }
        }

        section("Browser") {
            val blocked = AdBlock.totalBlockedCount(this@MainActivity)
            toggle(
                R.drawable.ic_shield_check, "AdBlocker", AdBlock.isEnabled(this@MainActivity),
                iconTint = ok, iconBg = okBg,
                subtitle = if (blocked > 0) "$blocked blocked" else ""
            ) {
                AdBlock.setEnabled(this@MainActivity, it)
                browser?.updateShield()
            }
            val allowedCount = AdBlock.allowlist(this@MainActivity).size
            if (allowedCount > 0) {
                item(R.drawable.ic_shield, "Allowed sites", "$allowedCount") {
                    confirmDialog(
                        title = "Clear allowed sites?",
                        message = "Ad blocking will turn back on for all $allowedCount allowed ${if (allowedCount == 1) "site" else "sites"}.",
                        confirmText = "Clear",
                        destructive = true,
                        iconRes = R.drawable.ic_shield
                    ) {
                        AdBlock.clearAllowlist(this@MainActivity)
                        browser?.updateShield()
                        toast("Allowlist cleared")
                        page(2, rebuildSettings = true)
                    }
                }
            }
            item(R.drawable.ic_delete, "Clear browser data", destructive = true) {
                confirmDialog(
                    title = "Clear browser data?",
                    message = "Removes cookies, site data, and cached pages from the built-in browser.",
                    confirmText = "Clear",
                    destructive = true,
                    iconRes = R.drawable.ic_delete
                ) {
                    browser?.let {
                        pages.removeView(it.root)
                        it.destroy()
                    }
                    browser = null
                    android.webkit.CookieManager.getInstance().removeAllCookies(null)
                    android.webkit.WebStorage.getInstance().deleteAllData()
                    android.webkit.WebView(this@MainActivity).apply { clearCache(true); destroy() }
                    toast("Browser data cleared")
                }
            }
        }

        section("Appearance") {
            choice(R.drawable.ic_settings, "Theme", "theme", arrayOf("System", "Light", "Dark"))
            toggle(R.drawable.ic_check, "Notifications", prefs.getBoolean("notify", true)) {
                prefs.edit().putBoolean("notify", it).apply()
            }
        }

        body.put(label("SDM · 1.0  ·  yt-dlp ${VideoEngine.cachedVersion(this)}", 12, dim).apply {
            gravity = Gravity.CENTER
            alpha = 0.7f
            setPadding(0, dp(10), 0, dp(4))
        }, fill, wrap, gap = 12)
        return FrameLayout(this).apply {
            setBackgroundColor(bg)
            addView(hairline(), FrameLayout.LayoutParams(1, fill, Gravity.START))
            addView(stack().apply {
                put(stack(true).apply {
                    pad(8, 0)
                    put(icon(R.drawable.ic_back, "Back to downloads", fg) { page(0) }, 44, 44)
                    put(label("Settings", 24, fg, true), 0, wrap, 1f, 4)
                }, fill, if (shortScreen) 52 else 62)
                put(hairline(), fill, 1)
                put(ScrollView(this@MainActivity).apply {
                    isVerticalScrollBarEnabled = false
                    addView(body)
                }, fill, 0, 1f)
            }, FrameLayout.LayoutParams(fill, fill))
        }
    }
}
