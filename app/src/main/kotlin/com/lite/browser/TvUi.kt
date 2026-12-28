package com.lite.browser

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.EditText

/** Keep existing click/long-click handlers while making native controls remote accessible. */
object TvUi {
    private fun controls(group: ViewGroup): List<View> =
        group.getFocusables(View.FOCUS_FORWARD).filter {
            it !== group && it.isEnabled && it.visibility == View.VISIBLE &&
                (it.hasOnClickListeners() || it is EditText || it is android.widget.SeekBar || it is android.widget.AdapterView<*>)
        }

    fun focusFirst(group: ViewGroup): Boolean = controls(group).firstOrNull()?.requestFocus() == true

    fun moveWithin(group: ViewGroup, event: android.view.KeyEvent): Boolean {
        if (event.action != android.view.KeyEvent.ACTION_DOWN) return false
        val direction = when (event.keyCode) {
            android.view.KeyEvent.KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT
            android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> View.FOCUS_RIGHT
            android.view.KeyEvent.KEYCODE_DPAD_UP -> View.FOCUS_UP
            android.view.KeyEvent.KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN
            else -> return false
        }
        val candidates = controls(group)
        val focused = group.findFocus()
        if (focused is android.widget.AdapterView<*>) return false // Native grid owns selection and scrolling.
        if (focused !in candidates) return focusFirst(group)
        if (focused is EditText && (direction == View.FOCUS_LEFT || direction == View.FOCUS_RIGHT)) return false
        if (focused is android.widget.SeekBar && (direction == View.FOCUS_LEFT || direction == View.FOCUS_RIGHT)) return false
        val spatial = android.view.FocusFinder.getInstance().findNextFocus(group, focused, direction)
        val next = spatial?.takeIf { it !== focused && it in candidates }
            ?: if (direction == View.FOCUS_DOWN || direction == View.FOCUS_UP) {
                candidates.getOrNull(candidates.indexOf(focused) + if (direction == View.FOCUS_DOWN) 1 else -1)
            } else null
        if (next == null) return false // Let Android handle scrolling; never swallow a failed focus move.
        if (!next.requestFocus()) return false
        next.requestRectangleOnScreen(android.graphics.Rect(0, 0, next.width, next.height), true)
        return true
    }

    fun prepare(view: View) {
        if (view is WebView) return
        if (view is android.widget.AdapterView<*>) {
            view.isFocusable = true
            view.isFocusableInTouchMode = true
            return
        }
        if (view.getTag(R.id.tv_focus_prepared) == null &&
            (view.hasOnClickListeners() || view is EditText || view is android.widget.SeekBar)) {
            view.setTag(R.id.tv_focus_prepared, true)
            view.isFocusable = true
            // WebView/pointer interaction can leave the window in touch mode.
            view.isFocusableInTouchMode = true
            view.defaultFocusHighlightEnabled = true
            val density = view.resources.displayMetrics.density
            view.minimumHeight = maxOf(view.minimumHeight, (48 * density).toInt())
            view.minimumWidth = maxOf(view.minimumWidth, (48 * density).toInt())
            view.layoutParams?.let { params ->
                val target = (48 * density).toInt()
                var changed = false
                if (params.width in 1 until target) { params.width = target; changed = true }
                if (params.height in 1 until target) { params.height = target; changed = true }
                if (changed) view.layoutParams = params
            }
            val border = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = 8 * density
                val config = view.resources.configuration
                val dark = (config.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                    android.content.res.Configuration.UI_MODE_NIGHT_YES
                setStroke((3 * density).toInt(), if (dark) Color.rgb(66, 211, 255) else Color.rgb(12, 66, 190))
            }
            view.foreground = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), border)
                addState(intArrayOf(), android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            }
        }
        if (view is ViewGroup) for (i in 0 until view.childCount) prepare(view.getChildAt(i))
    }
}
