package com.laserdroid.ui.common

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.TextView
import androidx.core.content.edit
import com.laserdroid.R

/**
 * "Icons only" display option: every clickable button or tab that
 * has an icon hides its text (kept as content description) and shows
 * its icon centred and larger, so the buttons can be smaller.
 * Buttons without icon, switches and the [keep] subtrees keep their text.
 *
 * The text is not removed (code still updates it, e.g. START / PAUSE):
 * it is drawn transparent and almost zero-sized. The icon moves from
 * the compound drawables to a centred foreground; call [refresh] after
 * changing a button's compound drawable.
 */
object IconOnlyMode {

    private const val PREFERENCES = "laserdroid_ui"
    private const val KEY_ICONS_ONLY = "icons_only"
    private const val ICON_SIZE_DP = 32f

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .getBoolean(KEY_ICONS_ONLY, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit { putBoolean(KEY_ICONS_ONLY, enabled) }
    }

    /** Applies (or removes) icons-only on every eligible view under [root]. */
    fun apply(root: View, enabled: Boolean, keep: Set<View> = emptySet()) {
        if (root in keep) return
        when (root) {
            is CompoundButton -> Unit // switches keep their label
            is TextView -> applyTo(root, enabled)
            is ViewGroup -> for (index in 0 until root.childCount) {
                apply(root.getChildAt(index), enabled, keep)
            }
        }
    }

    /** After code changed the compound drawable of an icons-only button. */
    fun refresh(view: TextView) {
        val saved = view.getTag(R.id.tag_icon_only) as? Saved ?: return
        val icon = firstIcon(view) ?: return
        saved.drawables = view.compoundDrawablesRelative.copyOf()
        view.setCompoundDrawablesRelative(null, null, null, null)
        view.foreground = centred(view, icon)
    }

    private fun firstIcon(view: TextView): Drawable? =
        view.compoundDrawablesRelative.firstOrNull { it != null }

    private fun applyTo(view: TextView, enabled: Boolean) {
        if (!view.isClickable) return
        val saved = view.getTag(R.id.tag_icon_only) as? Saved

        if (enabled && saved == null) {
            val icon = firstIcon(view) ?: return
            view.setTag(
                R.id.tag_icon_only,
                Saved(
                    view.textSize,
                    view.textColors,
                    view.compoundDrawablePadding,
                    view.compoundDrawablesRelative.copyOf(),
                    view.foreground
                )
            )
            if (view.contentDescription.isNullOrEmpty()) {
                view.contentDescription = view.text
            }
            view.setTextSize(TypedValue.COMPLEX_UNIT_PX, 0.5f)
            view.setTextColor(Color.TRANSPARENT)
            view.compoundDrawablePadding = 0
            view.setCompoundDrawablesRelative(null, null, null, null)
            view.foreground = centred(view, icon)
        } else if (!enabled && saved != null) {
            view.setTag(R.id.tag_icon_only, null)
            view.foreground = saved.foreground
            val d = saved.drawables
            view.setCompoundDrawablesRelative(d[0], d[1], d[2], d[3])
            view.setTextSize(TypedValue.COMPLEX_UNIT_PX, saved.textSize)
            view.setTextColor(saved.textColors)
            view.compoundDrawablePadding = saved.drawablePadding
        }
    }

    /* Icon centred in the view, ICON_SIZE_DP, same tint as the text icon. */
    private fun centred(view: TextView, icon: Drawable): Drawable {
        val size = (ICON_SIZE_DP * view.resources.displayMetrics.density).toInt()
        val copy = (icon.constantState?.newDrawable(view.resources) ?: icon).mutate()
        view.compoundDrawableTintList?.let { copy.setTintList(it) }
        return LayerDrawable(arrayOf(copy)).apply {
            setLayerGravity(0, Gravity.CENTER)
            setLayerSize(0, size, size)
        }
    }

    private class Saved(
        val textSize: Float,
        val textColors: ColorStateList,
        val drawablePadding: Int,
        var drawables: Array<Drawable?>,
        val foreground: Drawable?
    )
}
