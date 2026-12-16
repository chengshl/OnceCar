package io.github.shaonialife.cardeck.ui

import android.app.Activity
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import io.github.shaonialife.cardeck.R

/**
 * 统一纯黑 OLED 弹窗工具（单选列表 / 文本输入）：
 * 全部复用 bg_dialog_panel + bg_app_row + bg_ssid_sel + bg_cta_fill + PanelWindow，
 * 彻底消除浅色原生 AlertDialog 割裂感。
 */
object OledDialogs {
    fun showSingleChoice(
        activity: Activity,
        title: String,
        subtitle: String? = null,
        items: List<String>,
        selectedIndex: Int,
        onSelected: (Int) -> Unit,
    ): AlertDialog {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val fg = ContextCompat.getColor(activity, R.color.m3_on_surface)
        val muted = ContextCompat.getColor(activity, R.color.m3_on_var)

        val root =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = ContextCompat.getDrawable(activity, R.drawable.bg_dialog_panel)
                setPadding(dp(18), dp(18), dp(18), dp(14))
            }

        root.addView(
            TextView(activity).apply {
                text = title
                textSize = 17f
                setTextColor(0xFFDCE6E6.toInt())
                setTypeface(typeface, Typeface.BOLD)
            },
        )

        if (!subtitle.isNullOrBlank()) {
            root.addView(
                TextView(activity).apply {
                    text = subtitle
                    textSize = 11.5f
                    setTextColor(muted)
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(4)
                },
            )
        }

        val listContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll =
            ScrollView(activity).apply {
                isVerticalScrollBarEnabled = true
                addView(listContainer)
            }
        root.addView(
            scroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            },
        )

        val dialog = AlertDialog.Builder(activity).setView(root).create()

        items.forEachIndexed { index, label ->
            val selected = index == selectedIndex
            val row =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background =
                        ContextCompat.getDrawable(
                            activity,
                            if (selected) R.drawable.bg_bt_device_row_current else R.drawable.bg_app_row,
                        )
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        dialog.dismiss()
                        onSelected(index)
                    }
                }
            row.addView(
                TextView(activity).apply {
                    text = label
                    textSize = 14f
                    setTextColor(if (selected) ContextCompat.getColor(activity, R.color.m3_on_primary) else fg)
                    if (selected) setTypeface(typeface, Typeface.BOLD)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(10)
                },
            )
            row.addView(
                ImageView(activity).apply {
                    setImageResource(if (selected) R.drawable.bg_radio_on else R.drawable.bg_radio_off)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(dp(20), dp(20)),
            )
            listContainer.addView(
                row,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (index > 0) topMargin = dp(6)
                },
            )
        }

        val cancel =
            TextView(activity).apply {
                text = "取消"
                textSize = 13.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(muted)
                gravity = Gravity.CENTER
                background = ContextCompat.getDrawable(activity, R.drawable.bg_tbtn)
                isClickable = true
                isFocusable = true
                setOnClickListener { dialog.dismiss() }
            }
        root.addView(
            cancel,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)).apply {
                topMargin = dp(12)
            },
        )

        dialog.setOnShowListener {
            val clampHeight: (Activity) -> Unit = { ctx ->
                val maxH = (ctx.resources.displayMetrics.heightPixels * 0.56f).toInt()
                listContainer.post {
                    val target =
                        if (listContainer.height > maxH) maxH else ViewGroup.LayoutParams.WRAP_CONTENT
                    if (scroll.layoutParams.height != target) {
                        scroll.layoutParams = scroll.layoutParams.apply { height = target }
                    }
                }
            }
            PanelWindow.apply(dialog, activity, onResize = clampHeight)
            clampHeight(activity)
        }
        dialog.show()
        return dialog
    }

    fun showTextInput(
        activity: Activity,
        title: String,
        subtitle: String? = null,
        hint: String,
        initialValue: String,
        clearLabel: String? = null,
        onClear: (() -> Unit)? = null,
        onSave: (String) -> Unit,
    ): AlertDialog {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val fg = ContextCompat.getColor(activity, R.color.m3_on_surface)
        val muted = ContextCompat.getColor(activity, R.color.m3_on_var)

        val root =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = ContextCompat.getDrawable(activity, R.drawable.bg_dialog_panel)
                setPadding(dp(20), dp(20), dp(20), dp(16))
            }

        root.addView(
            TextView(activity).apply {
                text = title
                textSize = 17f
                setTextColor(0xFFDCE6E6.toInt())
                setTypeface(typeface, Typeface.BOLD)
            },
        )

        if (!subtitle.isNullOrBlank()) {
            root.addView(
                TextView(activity).apply {
                    text = subtitle
                    textSize = 12f
                    setTextColor(muted)
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(4)
                },
            )
        }

        val input =
            EditText(activity).apply {
                this.hint = hint
                setText(initialValue)
                setTextColor(fg)
                setHintTextColor(ContextCompat.getColor(activity, R.color.m3_outline))
                textSize = 13.5f
                isSingleLine = true
                background = ContextCompat.getDrawable(activity, R.drawable.bg_ssid_sel)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setSelection(text.length)
            }
        root.addView(
            input,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply {
                topMargin = dp(14)
            },
        )

        val dialog = AlertDialog.Builder(activity).setView(root).create()

        val actions =
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

        if (!clearLabel.isNullOrBlank() && onClear != null) {
            actions.addView(
                TextView(activity).apply {
                    text = clearLabel
                    textSize = 13f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(ContextCompat.getColor(activity, R.color.m3_error))
                    gravity = Gravity.CENTER
                    background = ContextCompat.getDrawable(activity, R.drawable.bg_tbtn)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        dialog.dismiss()
                        onClear()
                    }
                },
            )
        }

        actions.addView(
            View(activity),
            LinearLayout.LayoutParams(0, 1, 1f),
        )

        actions.addView(
            TextView(activity).apply {
                text = "取消"
                textSize = 13.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(muted)
                gravity = Gravity.CENTER
                background = ContextCompat.getDrawable(activity, R.drawable.bg_tbtn)
                setPadding(dp(16), dp(10), dp(16), dp(10))
                isClickable = true
                isFocusable = true
                setOnClickListener { dialog.dismiss() }
            },
        )

        actions.addView(
            TextView(activity).apply {
                text = "保存"
                textSize = 13.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(ContextCompat.getColor(activity, R.color.m3_on_primary))
                gravity = Gravity.CENTER
                background = ContextCompat.getDrawable(activity, R.drawable.bg_cta_fill)
                setPadding(dp(20), dp(10), dp(20), dp(10))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    dialog.dismiss()
                    onSave(input.text?.toString().orEmpty())
                }
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            },
        )

        root.addView(
            actions,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(18)
            },
        )

        dialog.setOnShowListener { PanelWindow.apply(dialog, activity) }
        dialog.show()
        return dialog
    }
}
