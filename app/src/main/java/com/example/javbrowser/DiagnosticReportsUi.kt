package com.example.javbrowser

import android.app.Activity
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import org.json.JSONObject

internal object DiagnosticReportsUi {
    fun show(activity: Activity) {
        val reports = LocalErrorDiagnostics.list()
        if (reports.length() == 0) {
            AlertDialog.Builder(activity).setTitle("錯誤診斷記錄 / Error diagnostics")
                .setMessage("目前沒有本機記錄。首次同意自動回報後，新錯誤會自動交給 Firebase；本機保留最近 20 筆。\nNo local reports. After consent, new errors are sent automatically to Firebase. The latest 20 remain on this device.")
                .setPositiveButton(android.R.string.ok, null).show()
            return
        }
        val labels = Array(reports.length()) { index ->
            val entry = reports.getJSONObject(index)
            java.text.DateFormat.getDateTimeInstance().format(java.util.Date(entry.optLong("time"))) +
                "\n" + entry.optString("failure") + " · " + entry.optString("title").take(60)
        }
        AlertDialog.Builder(activity).setTitle("本機錯誤記錄 / Local error reports")
            .setItems(labels) { _, which -> preview(activity, reports.getJSONObject(which)) }
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton("清除 / Clear") { _, _ -> LocalErrorDiagnostics.clear() }.show()
    }

    private fun preview(activity: Activity, entry: JSONObject) {
        val text = TextView(activity).apply {
            setPadding(32, 24, 32, 24)
            this.text = entry.toString(2)
            setTextIsSelectable(true)
        }
        AlertDialog.Builder(activity).setTitle("診斷詳情 / Diagnostic details")
            .setView(ScrollView(activity).apply { addView(text) })
            .setPositiveButton(android.R.string.ok, null).show()
    }
}
