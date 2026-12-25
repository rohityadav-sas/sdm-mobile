package com.sdm.app

import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.Window
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView

internal fun Ui.modalBody() = stack().apply {
    background = bordered(bg, edge, 24)
    setPadding(dp(20), dp(20), dp(20), dp(18))
}

internal fun Ui.showModal(dialog: Dialog, content: View, cancelable: Boolean = true): Dialog {
    dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
    dialog.setContentView(content)
    dialog.setCancelable(cancelable)
    dialog.setCanceledOnTouchOutside(cancelable)
    dialog.window?.apply {
        setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        setGravity(Gravity.CENTER)
        setDimAmount(.46f)
        setWindowAnimations(R.style.Anim_Modal)
        setLayout(minOf(resources.displayMetrics.widthPixels - dp(40), dp(420)), wrap)
    }
    if (this is MainActivity) watch(dialog)
    dialog.show()
    return dialog
}

internal fun Ui.showBottomSheet(dialog: Dialog, content: View): Dialog {
    if (this is MainActivity) {
        showSheet(dialog, content)
    } else {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(content)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setDimAmount(.46f)
            setWindowAnimations(R.style.Anim_Sheet)
            setLayout(minOf(resources.displayMetrics.widthPixels, dp(560)), wrap)
        }
        dialog.show()
    }
    return dialog
}

private fun Ui.checkboxBadge(checked: Boolean, activeColor: Int): ImageView = ImageView(this).apply {
    setImageResource(R.drawable.ic_check)
    setColorFilter(if (checked) Color.WHITE else Color.TRANSPARENT)
    scaleType = ImageView.ScaleType.CENTER_INSIDE
    pad(3)
    background = if (checked) box(activeColor, 6)
    else bordered(Color.TRANSPARENT, dim, 6).apply { setStroke(dp(2), dim) }
}

private fun Ui.updateCheckboxBadge(view: ImageView, checked: Boolean, activeColor: Int) {
    view.setColorFilter(if (checked) Color.WHITE else Color.TRANSPARENT)
    view.background = if (checked) box(activeColor, 6)
    else bordered(Color.TRANSPARENT, dim, 6).apply { setStroke(dp(2), dim) }
}

internal fun Ui.modalButton(text: String, fillColor: Int, textColor: Int, action: () -> Unit): TextView =
    label(text, 14, textColor, true).apply {
        gravity = Gravity.CENTER
        background = ripple(fillColor, 14)
        pad(14, 0)
        setOnClickListener { action() }
    }

internal fun Ui.confirmDialog(
    title: String,
    message: String = "",
    confirmText: String = "Confirm",
    cancelText: String = "Cancel",
    destructive: Boolean = false,
    iconRes: Int = 0,
    neutralText: String? = null,
    onNeutral: (() -> Unit)? = null,
    onConfirm: () -> Unit
) {
    val d = Dialog(this)
    val body = modalBody().apply {
        if (iconRes != 0) {
            put(stack(true).apply {
                val ink = if (destructive) error else accent
                val surf = if (destructive) errorBg else tint
                put(badge(iconRes, ink, surf), 40, 40)
                put(label(title, 19, fg, true).apply {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }, 0, wrap, 1f, 12)
            })
        } else {
            put(label(title, 19, fg, true).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
        }
        if (message.isNotEmpty()) {
            put(label(message, 14, dim).apply {
                setLineSpacing(dp(3).toFloat(), 1f)
            }, gap = 10)
        }
        val primaryColor = if (destructive) danger else blue
        val buttons = stack(true).apply {
            if (neutralText != null && onNeutral != null) {
                put(modalButton(neutralText, errorBg, error) {
                    d.dismiss()
                    onNeutral()
                }, 0, 46, 1f)
                put(modalButton(confirmText, primaryColor, Color.WHITE) {
                    d.dismiss()
                    onConfirm()
                }, 0, 46, 1.15f, 10)
            } else {
                put(modalButton(cancelText, control, fg) { d.dismiss() }, 0, 46, 1f)
                put(modalButton(confirmText, primaryColor, Color.WHITE) {
                    d.dismiss()
                    onConfirm()
                }, 0, 46, 1.15f, 10)
            }
        }
        put(buttons, fill, wrap, gap = 20)
        if (neutralText != null && onNeutral != null) {
            put(modalButton(cancelText, control, fg) { d.dismiss() }, fill, 44, gap = 8)
        }
    }
    showModal(d, body)
}

// Mirrors desktop SDM's remove confirmation dialog with an explicit "Also delete file" checkbox.
internal fun Ui.removeDialog(
    fileName: String,
    checkboxLabel: String? = null,
    defaultChecked: Boolean = false,
    message: String = "",
    onConfirm: (deleteFile: Boolean) -> Unit
) {
    val d = Dialog(this)
    var checked = defaultChecked
    val body = modalBody().apply {
        put(stack(true).apply {
            put(badge(R.drawable.ic_delete, error, errorBg), 40, 40)
            put(label("Remove download?", 19, fg, true), 0, wrap, 1f, 12)
        })
        if (fileName.isNotEmpty()) {
            put(label(fileName, 14, dim).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setLineSpacing(dp(2).toFloat(), 1f)
            }, gap = 10)
        }
        if (message.isNotEmpty()) {
            put(label(message, 13, dim).apply {
                setLineSpacing(dp(2).toFloat(), 1f)
            }, gap = if (fileName.isNotEmpty()) 6 else 10)
        }
        val confirmBtn = modalButton(
            if (checkboxLabel != null && checked) "Delete" else "Remove",
            danger,
            Color.WHITE
        ) {
            d.dismiss()
            onConfirm(checkboxLabel != null && checked)
        }
        if (checkboxLabel != null) {
            val checkIcon = checkboxBadge(checked, danger)
            put(stack(true).apply {
                background = ripple(card, 14)
                setPadding(dp(12), dp(11), dp(12), dp(11))
                put(checkIcon, 20, 20)
                put(medium(checkboxLabel, 14, fg), 0, wrap, 1f, 12)
                setOnClickListener {
                    checked = !checked
                    updateCheckboxBadge(checkIcon, checked, danger)
                    confirmBtn.text = if (checked) "Delete" else "Remove"
                }
            }, fill, wrap, gap = 14)
        }
        put(stack(true).apply {
            put(modalButton("Cancel", control, fg) { d.dismiss() }, 0, 46, 1f)
            put(confirmBtn, 0, 46, 1.15f, 10)
        }, fill, wrap, gap = if (checkboxLabel != null) 16 else 20)
    }
    showModal(d, body)
}

internal fun Ui.singleChoiceSheet(
    title: String,
    labels: Array<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit
) {
    val d = Dialog(this)
    val rows = stack().apply {
        background = box(card, 20)
        clipToOutline = true
        labels.forEachIndexed { idx, text ->
            if (idx > 0) put(hairline(), fill, 1)
            val selected = idx == selectedIndex
            val radio = View(this@singleChoiceSheet).apply {
                background = if (selected) bordered(tint, accent, 10).apply { setStroke(dp(5), accent) }
                else bordered(Color.TRANSPARENT, edge, 10).apply { setStroke(dp(2), dim) }
            }
            put(stack(true).apply {
                background = ripple(if (selected) tint else 0, 0)
                pad(16, 14)
                put(radio, 18, 18)
                put(medium(text, 15, if (selected) accent else fg).apply {
                    setSingleLine()
                    ellipsize = TextUtils.TruncateAt.END
                }, 0, wrap, 1f, 14)
                setOnClickListener {
                    d.dismiss()
                    onSelect(idx)
                }
            }, fill, wrap)
        }
    }
    val maxHeight = (resources.displayMetrics.heightPixels * 0.58f).toInt()
    val scroller = object : ScrollView(this) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST))
        }
    }.apply {
        isVerticalScrollBarEnabled = false
        addView(rows)
    }
    val body = sheetBody().apply {
        put(stack(true).apply {
            put(label(title, 20, fg, true), 0, wrap, 1f, 4)
            put(icon(R.drawable.ic_close, "Close") { d.dismiss() }, 40, 40)
        }, gap = 12)
        put(scroller, fill, wrap, gap = 12)
    }
    showBottomSheet(d, body)
}

internal fun Ui.multiChoiceSheet(
    title: String,
    labels: List<String>,
    initialSelected: BooleanArray,
    confirmText: String,
    onConfirm: (BooleanArray) -> Unit
) {
    val d = Dialog(this)
    val state = initialSelected.copyOf()
    val rows = stack().apply {
        background = box(card, 20)
        clipToOutline = true
        labels.forEachIndexed { idx, text ->
            if (idx > 0) put(hairline(), fill, 1)
            val checkIcon = checkboxBadge(state[idx], blue)
            put(stack(true).apply {
                background = ripple(0, 0)
                pad(16, 13)
                put(checkIcon, 20, 20)
                put(medium(text, 14, fg).apply {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                }, 0, wrap, 1f, 14)
                setOnClickListener {
                    state[idx] = !state[idx]
                    updateCheckboxBadge(checkIcon, state[idx], blue)
                }
            }, fill, wrap)
        }
    }
    val maxHeight = (resources.displayMetrics.heightPixels * 0.55f).toInt()
    val scroller = object : ScrollView(this) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST))
        }
    }.apply {
        isVerticalScrollBarEnabled = false
        addView(rows)
    }
    val body = sheetBody().apply {
        put(stack(true).apply {
            put(label(title, 20, fg, true).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }, 0, wrap, 1f, 4)
            put(icon(R.drawable.ic_close, "Close") { d.dismiss() }, 40, 40)
        }, gap = 12)
        put(scroller, fill, wrap, gap = 12)
        put(stack(true).apply {
            put(modalButton("Cancel", control, fg) { d.dismiss() }, 0, 48, 1f)
            put(modalButton(confirmText, blue, Color.WHITE) {
                d.dismiss()
                onConfirm(state)
            }, 0, 48, 1.3f, 10)
        }, fill, wrap, gap = 16)
    }
    showBottomSheet(d, body)
}

internal fun Ui.actionSheet(
    title: String,
    items: List<Pair<Int, String>>,
    onSelect: (Int) -> Unit
) {
    val d = Dialog(this)
    val rows = stack().apply {
        background = box(card, 20)
        clipToOutline = true
        items.forEachIndexed { idx, (iconRes, text) ->
            if (idx > 0) put(hairline(), fill, 1)
            put(stack(true).apply {
                background = ripple(0, 0)
                pad(16, 14)
                if (iconRes != 0) put(symbol(iconRes, dim), 20, 20)
                put(medium(text, 15, fg), 0, wrap, 1f, if (iconRes != 0) 12 else 0)
                setOnClickListener {
                    d.dismiss()
                    onSelect(idx)
                }
            }, fill, wrap)
        }
    }
    val body = sheetBody().apply {
        put(stack(true).apply {
            put(label(title, 20, fg, true), 0, wrap, 1f, 4)
            put(icon(R.drawable.ic_close, "Close") { d.dismiss() }, 40, 40)
        }, gap = 12)
        put(rows, fill, wrap, gap = 12)
    }
    showBottomSheet(d, body)
}

internal fun Ui.progressModal(
    title: String,
    initialStatus: String,
    onCancel: (() -> Unit)? = null
): Pair<Dialog, TextView> {
    val d = Dialog(this)
    val statusView = label(initialStatus, 13, dim)
    val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
        isIndeterminate = true
    }
    val body = modalBody().apply {
        put(label(title, 19, fg, true))
        put(bar, fill, 6, gap = 16)
        put(statusView, fill, wrap, gap = 10)
        if (onCancel != null) {
            put(modalButton("Cancel", control, fg) {
                d.cancel()
            }, fill, 44, gap = 16)
        }
    }
    if (onCancel != null) d.setOnCancelListener { onCancel() }
    showModal(d, body, cancelable = onCancel != null)
    return d to statusView
}

internal fun Ui.showMenuPopup(
    anchor: View,
    items: List<Triple<Int, String, Boolean>>,
    onSelect: (Int) -> Unit
) {
    lateinit var popup: PopupWindow
    val cardView = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = bordered(card, edge, 16)
        elevation = dp(8).toFloat()
        clipToOutline = true
        setPadding(0, dp(4), 0, dp(4))
        items.forEachIndexed { idx, (iconRes, text, destructive) ->
            if (idx > 0) put(hairline(), fill, 1)
            val ink = if (destructive) error else fg
            put(stack(true).apply {
                background = ripple(0, 0)
                setPadding(dp(16), dp(13), dp(20), dp(13))
                if (iconRes != 0) put(symbol(iconRes, if (destructive) error else dim), 19, 19)
                put(medium(text, 14, ink).apply { setSingleLine() }, wrap, wrap, gap = if (iconRes != 0) 12 else 0)
                setOnClickListener {
                    popup.dismiss()
                    onSelect(idx)
                }
            }, fill, wrap)
        }
    }
    popup = PopupWindow(cardView, dp(200), wrap, true).apply {
        setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        elevation = dp(10).toFloat()
        isOutsideTouchable = true
        animationStyle = R.style.Anim_Menu
        showAsDropDown(anchor, -(dp(200) - anchor.width), dp(4))
    }
}
