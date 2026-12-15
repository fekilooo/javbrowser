package com.example.javbrowser

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog

/**
 * 全 App 統一的「溫馨暖霧粉深色玻璃」操作選單、確認窗與輸入框樣式輔助工具。
 */
object RoseDialogHelper {

    data class RoseAction(
        val label: String,
        val isPrimary: Boolean = false,
        val isDestructive: Boolean = false,
        val onClick: () -> Unit,
    )

    private fun dpPx(context: Context, value: Float): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            context.resources.displayMetrics
        ).toInt()

    private fun createCardBackground(context: Context): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor("#251C23"))
            cornerRadius = 20f * context.resources.displayMetrics.density
            setStroke(dpPx(context, 1f).coerceAtLeast(1), Color.parseColor("#5A4052"))
        }

    private fun dialogWidthPx(context: Context): Int {
        val dm = context.resources.displayMetrics
        return (dm.widthPixels * 0.88f).toInt().coerceAtMost(dpPx(context, 420f))
    }

    /**
     * 顯示暖霧粉深色玻璃垂直膠囊選項選單（取代原生白底條列式選單）。
     */
    fun showActionMenu(
        context: Context,
        title: String,
        subtitle: String? = null,
        actions: List<RoseAction>,
        cancelText: String = LanguageManager.text(context, "關閉", "Close"),
    ): Dialog {
        fun dp(value: Float): Int = dpPx(context, value)
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(10f), dp(16f), dp(16f))
            background = createCardBackground(context)
        }

        // 頂部置中裝飾握把條
        val handle = View(context).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#66F48FB1"))
                cornerRadius = 2f * context.resources.displayMetrics.density
            }
            layoutParams = LinearLayout.LayoutParams(dp(36f), dp(4f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(10f)
            }
        }
        root.addView(handle)

        val tvTitle = TextView(context).apply {
            text = title
            setTextColor(Color.parseColor("#FFF5F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        root.addView(tvTitle)

        if (!subtitle.isNullOrBlank()) {
            val tvSub = TextView(context).apply {
                text = subtitle
                setTextColor(Color.parseColor("#D7BFC9"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(3f)
                }
            }
            root.addView(tvSub)
        }

        val listCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12f), 0, dp(4f))
        }

        actions.forEachIndexed { idx, action ->
            val (bgHex, strokeHex, textHex) = when {
                action.isDestructive -> Triple("#4D2330", "#E05A6D", "#FFB4C2")
                action.isPrimary -> Triple("#4D273B", "#F48FB1", "#FFE4EE")
                else -> Triple("#332631", "#5A4052", "#FFF5F8")
            }
            val btn = Button(context).apply {
                text = action.label
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setTextColor(Color.parseColor(textHex))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = if (action.isPrimary || action.isDestructive) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                isAllCaps = false
                minHeight = 0
                minimumHeight = 0
                backgroundTintList = null
                setPadding(dp(14f), 0, dp(14f), 0)
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(bgHex))
                    cornerRadius = 14f * context.resources.displayMetrics.density
                    setStroke(dp(1f).coerceAtLeast(1), Color.parseColor(strokeHex))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(44f)
                ).apply {
                    if (idx > 0) topMargin = dp(8f)
                }
                setOnClickListener {
                    dialog.dismiss()
                    action.onClick()
                }
            }
            listCol.addView(btn)
        }

        val maxScrollPx = (context.resources.displayMetrics.heightPixels * 0.56f).toInt()
        val scroll = object : ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(
                    widthMeasureSpec,
                    MeasureSpec.makeMeasureSpec(maxScrollPx, MeasureSpec.AT_MOST)
                )
            }
        }.apply {
            isVerticalScrollBarEnabled = false
            addView(listCol)
        }
        root.addView(scroll)

        val btnCancel = Button(context).apply {
            text = cancelText
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#D7BFC9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            minHeight = 0
            minimumHeight = 0
            backgroundTintList = null
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2D222B"))
                cornerRadius = 14f * context.resources.displayMetrics.density
                setStroke(dp(1f).coerceAtLeast(1), Color.parseColor("#5A4052"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(42f)
            ).apply {
                topMargin = dp(8f)
            }
            setOnClickListener { dialog.dismiss() }
        }
        root.addView(btnCancel)

        dialog.setContentView(root)
        dialog.window?.apply {
            setLayout(dialogWidthPx(context), ViewGroup.LayoutParams.WRAP_CONTENT)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
        dialog.show()
        return dialog
    }

    /**
     * 顯示暖霧粉圓角確認對話框（支援一般提醒與危險刪除實心珊瑚紅按鈕）。
     */
    fun showConfirm(
        context: Context,
        title: String,
        message: String,
        positiveText: String,
        negativeText: String = LanguageManager.text(context, "取消", "Cancel"),
        isDestructive: Boolean = false,
        onConfirm: () -> Unit,
    ): Dialog {
        fun dp(value: Float): Int = dpPx(context, value)
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18f), dp(14f), dp(18f), dp(16f))
            background = createCardBackground(context)
        }

        val handle = View(context).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor(if (isDestructive) "#88E05A6D" else "#66F48FB1"))
                cornerRadius = 2f * context.resources.displayMetrics.density
            }
            layoutParams = LinearLayout.LayoutParams(dp(36f), dp(4f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(10f)
            }
        }
        root.addView(handle)

        val tvTitle = TextView(context).apply {
            text = title
            setTextColor(Color.parseColor("#FFF5F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
        }
        root.addView(tvTitle)

        if (message.isNotBlank()) {
            val tvMsg = TextView(context).apply {
                text = message
                setTextColor(Color.parseColor("#D7BFC9"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setLineSpacing(0f, 1.25f)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(8f)
                }
            }
            root.addView(tvMsg)
        }

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(16f)
            }
        }

        val btnNeg = Button(context).apply {
            text = negativeText
            setTextColor(Color.parseColor("#D7BFC9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            minHeight = 0
            minimumHeight = 0
            backgroundTintList = null
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#332631"))
                cornerRadius = 14f * context.resources.displayMetrics.density
                setStroke(dp(1f).coerceAtLeast(1), Color.parseColor("#5A4052"))
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(42f), 1f).apply {
                marginEnd = dp(8f)
            }
            setOnClickListener { dialog.dismiss() }
        }

        val btnPos = Button(context).apply {
            text = positiveText
            setTextColor(Color.parseColor("#FFF5F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            minHeight = 0
            minimumHeight = 0
            backgroundTintList = null
            background = GradientDrawable().apply {
                setColor(Color.parseColor(if (isDestructive) "#E05A6D" else "#D85A87"))
                cornerRadius = 14f * context.resources.displayMetrics.density
                setStroke(
                    dp(1f).coerceAtLeast(1),
                    Color.parseColor(if (isDestructive) "#FF9EB5" else "#F8BBD0")
                )
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(42f), 1f)
            setOnClickListener {
                dialog.dismiss()
                onConfirm()
            }
        }

        btnRow.addView(btnNeg)
        btnRow.addView(btnPos)
        root.addView(btnRow)

        dialog.setContentView(root)
        dialog.window?.apply {
            setLayout(dialogWidthPx(context), ViewGroup.LayoutParams.WRAP_CONTENT)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
        dialog.show()
        return dialog
    }

    /**
     * 為對話框內輸入欄位套用暖霧粉深色圓角框與舒適內距。
     */
    fun styleEditText(editText: EditText) {
        val ctx = editText.context
        editText.setTextColor(Color.parseColor("#FFF5F8"))
        editText.setHintTextColor(Color.parseColor("#9F8691"))
        editText.background = GradientDrawable().apply {
            setColor(Color.parseColor("#1A1419"))
            cornerRadius = 12f * ctx.resources.displayMetrics.density
            setStroke(dpPx(ctx, 1f).coerceAtLeast(1), Color.parseColor("#5A4052"))
        }
        val ph = dpPx(ctx, 12f)
        val pv = dpPx(ctx, 10f)
        editText.setPadding(ph, pv, ph, pv)
    }

    /**
     * 為使用 AlertDialog.Builder 建立的自訂內容對話框（詳情／輸入／複選框）套用一致的暖霧粉深色玻璃外觀。
     */
    fun styleAlertDialog(dialog: AlertDialog, destructivePositive: Boolean = false) {
        val ctx = dialog.context
        dialog.window?.setBackgroundDrawable(createCardBackground(ctx))

        val titleView = dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)
        titleView?.setTextColor(Color.parseColor("#FFF5F8"))
        titleView?.typeface = Typeface.DEFAULT_BOLD

        val msgView = dialog.findViewById<TextView>(android.R.id.message)
        msgView?.setTextColor(Color.parseColor("#D7BFC9"))
        msgView?.setLineSpacing(0f, 1.25f)

        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
            isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FFF5F8"))
            backgroundTintList = null
            background = GradientDrawable().apply {
                setColor(Color.parseColor(if (destructivePositive) "#E05A6D" else "#D85A87"))
                cornerRadius = 12f * ctx.resources.displayMetrics.density
            }
            val ph = dpPx(ctx, 14f)
            setPadding(ph, dpPx(ctx, 4f), ph, dpPx(ctx, 4f))
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.apply {
            isAllCaps = false
            setTextColor(Color.parseColor("#D7BFC9"))
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.apply {
            isAllCaps = false
            setTextColor(Color.parseColor("#F8BBD0"))
        }
    }
}
