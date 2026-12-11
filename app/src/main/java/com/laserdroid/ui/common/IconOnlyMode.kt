package com.laserdroid.ui.common

import android.content.Context
import android.graphics.Color
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.TextView
import androidx.core.content.edit
import com.laserdroid.R

/**
 * "Icons only" display option: every clickable button or tab that
 * has an icon hides its text (kept as content description), so the
 * buttons can be smaller. Buttons without icon keep their text.
 *
 * The text is not removed (code still updates it, e.g. START / PAUSE):
 * it is drawn transparent and almost zero-sized, so the icon is centred.
 */
object IconOnlyMode {

    private const val PREFERENCES = "laserdroid_ui"
    private const val KEY_ICONS_ONLY = "icons_only"

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .getBoolean(KEY_ICONS_ONLY, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit { putBoolean(KEY_ICONS_ONLY, enabled) }
    }

    /** Applies (or removes) icons-only on every eligible view under [root]. */
    fun apply(root: View, enabled: Boolean) {
        when (root) {
            is CompoundButton -> Unit // switches keep their label
            is TextView -> applyTo(root, enabled)
            is ViewGroup -> for (index in 0 until root.childCount) {
                apply(root.getChildAt(index), enabled)
            }
        }
    }

    private fun applyTo(view: TextView, enabled: Boolean) {
        if (!view.isClickable) return
        if (view.compoundDrawablesRelative.none { it != null } &&
            view.compoundDrawables.none { it != null }
        ) return

        val saved = view.getTag(R.id.tag_icon_only) as? Saved
        if (enabled && saved == null) {
            view.setTag(
                R.id.tag_icon_only,
                Saved(view.textSize, view.textColors, view.compoundDrawablePadding)
            )
            if (view.contentDescription.isNullOrEmpty()) {
                view.contentDescription = view.text
            }
            view.setTextSize(TypedValue.COMPLEX_UNIT_PX, 0.5f)
            view.setTextColor(Color.TRANSPARENT)
            view.compoundDrawablePadding = 0
        } else if (!enabled && saved != null) {
            view.setTag(R.id.tag_icon_only, null)
            view.setTextSize(TypedValue.COMPLEX_UNIT_PX, saved.textSize)
            view.setTextColor(saved.textColors)
            view.compoundDrawablePadding = saved.drawablePadding
        }
    }

    private class Saved(
        val textSize: Float,
        val textColors: android.content.res.ColorStateList,
        val drawablePadding: Int
    )
}
