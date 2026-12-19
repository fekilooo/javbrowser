package com.example.javbrowser

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.appcompat.app.AlertDialog
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Detailed browsing context requires one explicit, revocable decision on this device. */
internal object AutomaticDiagnosticReporting {
    private var app: Context? = null
    private var prompted = false
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    internal var reportSink: (JSONObject, Boolean, Throwable?) -> Unit = AppTelemetry::reportAutomaticDiagnostic
    internal var contextSink: (JSONObject) -> Boolean = AppTelemetry::attachDetailedContext
    private val contextWorker by lazy { Executors.newSingleThreadScheduledExecutor() }
    private var contextJob: ScheduledFuture<*>? = null
    private var lastContext: String? = null
    private var consentGeneration = 0L
    internal data class ReportPermit(val generation: Long)

    fun install(context: Context) {
        app = context.applicationContext
        if (enabled()) startContextUpdates()
    }
    private fun prefs() = app?.getSharedPreferences("diagnostic_reporting", Context.MODE_PRIVATE)
    fun enabled(): Boolean = prefs()?.getString("decision", "unknown") == "allowed"

    fun decide(allow: Boolean) = synchronized(lock) {
        consentGeneration++
        prefs()?.edit()?.putString("decision", if (allow) "allowed" else "declined")?.commit()
        if (allow) startContextUpdates() else {
            contextJob?.cancel(false); contextJob = null; lastContext = null
            AppTelemetry.clearDetailedContext()
        }
    }

    private fun startContextUpdates() = synchronized(lock) {
        if (contextJob == null) contextJob = contextWorker.scheduleWithFixedDelay({
            runCatching {
                val context = LocalErrorDiagnostics.currentContext()
                synchronized(lock) {
                    val serialized = context.toString()
                    if (enabled() && serialized != lastContext && contextSink(context)) lastContext = serialized
                }
            }
        }, 2, 2, TimeUnit.SECONDS)
    }

    fun onResumed(activity: Activity) {
        if (prompted || prefs()?.contains("decision") != false || activity is LockActivity) return
        main.post {
            if (prompted || !LifecycleDialog.canShow(activity)) return@post
            prompted = true
            requestConsent(activity)
        }
    }

    fun requestConsent(activity: Activity, onResult: (() -> Unit)? = null) {
        if (!LifecycleDialog.canShow(activity)) return
        val dialog = AlertDialog.Builder(activity)
            .setTitle(LanguageManager.text(activity, "自動回報詳細錯誤診斷", "Automatic detailed error reports"))
            .setMessage(LanguageManager.text(activity,
                "是否允許 App 在錯誤、閃退或長時間無回應時，自動將當時的頁面網址、片名／標題、搜尋字、操作、錯誤堆疊、網路與裝置狀態傳送至 Firebase，供開發者排查？這可能包含私人瀏覽內容。\n\n同意後不必逐筆手動傳送，可隨時在設定中關閉。密碼、Cookie 及已辨識的授權參數會排除。",
                "Allow automatic reports to the developer through Firebase when errors, crashes or long UI stalls occur? Reports include the page URL, video/page title, search text, operation, stack trace, network and device state, and may reveal private browsing activity.\n\nAfter consent, no per-report action is needed. You can disable this in Settings. Passwords, cookies and recognized authorization parameters are excluded."))
            .setPositiveButton(LanguageManager.text(activity, "允許自動回報", "Allow automatic reports")) { _, _ ->
                decide(true); onResult?.invoke()
            }
            .setNegativeButton(LanguageManager.text(activity, "不啟用", "Keep disabled")) { _, _ ->
                decide(false); onResult?.invoke()
            }
            .setCancelable(false).create()
        LifecycleDialog(activity, dialog).show()
    }

    fun capturePermit(): ReportPermit? = synchronized(lock) {
        if (enabled()) ReportPermit(consentGeneration) else null
    }

    fun onError(report: JSONObject, fatal: Boolean, error: Throwable?, permit: ReportPermit?) = synchronized(lock) {
        if (enabled() && permit?.generation == consentGeneration) reportSink(report, fatal, error)
    }
}
