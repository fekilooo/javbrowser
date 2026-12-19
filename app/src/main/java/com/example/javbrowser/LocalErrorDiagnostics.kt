package com.example.javbrowser

import android.app.Activity
import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Local snapshots and consent-gated automatic Firebase error reporting. */
internal object LocalErrorDiagnostics {
    private var app: Context? = null
    private val lock = Any()
    private var state = JSONObject()
    private val worker = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(16), ThreadPoolExecutor.DiscardOldestPolicy())
    private val foreground = AtomicBoolean(false)
    private val lastBeat = AtomicLong(SystemClock.elapsedRealtime())
    private val pendingBeat = AtomicBoolean(false)
    @Volatile private var screen = ""

    fun install(context: Context) {
        if (app != null) return
        app = context.applicationContext
        AutomaticDiagnosticReporting.install(context)
        (app as? Application)?.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                screen = activity.javaClass.simpleName.take(80)
                lastBeat.set(SystemClock.elapsedRealtime())
                foreground.set(true)
                AutomaticDiagnosticReporting.onResumed(activity)
            }
            override fun onActivityPaused(activity: Activity) { foreground.set(false) }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        val main = Handler(Looper.getMainLooper())
        var reported = false
        Executors.newSingleThreadScheduledExecutor().scheduleAtFixedRate({
            runCatching {
                if (!foreground.get() || android.os.Debug.isDebuggerConnected()) {
                    lastBeat.set(SystemClock.elapsedRealtime()); reported = false
                } else {
                    val delay = SystemClock.elapsedRealtime() - lastBeat.get()
                    if (delay >= 8000 && !reported) {
                        reported = true
                        save(snapshot("main_thread_stall", null).put("stall_ms", delay)
                            .put("stack", Looper.getMainLooper().thread.stackTrace.take(40).joinToString("\n")))
                    }
                    if (pendingBeat.compareAndSet(false, true)) main.post {
                        lastBeat.set(SystemClock.elapsedRealtime()); pendingBeat.set(false)
                    }
                    if (delay < 4000) reported = false
                }
            }
        }, 4, 4, TimeUnit.SECONDS)
    }

    fun page(url: String?, title: String = "", operation: String = "browse") {
        val safe = DiagnosticPage.url(url.orEmpty())
        synchronized(lock) {
            state = JSONObject().put("operation", operation).put("page_url", safe)
                .put("title", title.take(512)).put("search", DiagnosticPage.search(safe))
        }
    }

    fun title(url: String?, title: String?) = synchronized(lock) {
        if (state.optString("page_url") == DiagnosticPage.url(url.orEmpty()))
            state.put("title", title.orEmpty().take(512))
    }

    fun search(query: String) = synchronized(lock) {
        state = JSONObject().put("operation", "search").put("search", query.take(256))
    }

    fun temporaryPage(url: String, title: String, operation: String): () -> Unit = synchronized(lock) {
        val previous = state
        val temporary = JSONObject(previous.toString()).put("operation", operation)
            .put("page_url", DiagnosticPage.url(url)).put("title", title.take(512))
        state = temporary
        val restore: () -> Unit = { synchronized(lock) { if (state === temporary) state = previous } }
        restore
    }

    fun record(operation: String, error: Throwable? = null, page: String? = null, title: String? = null,
        progress: Int? = null, errorCode: Int? = null) {
        val permit = AutomaticDiagnosticReporting.capturePermit()
        val entry = snapshot(operation, error)
        entry.put("operation", operation)
        if (page != null) entry.put("page_url", DiagnosticPage.url(page)).put("search", DiagnosticPage.search(page))
        if (title != null) entry.put("title", title.take(512))
        if (progress != null) entry.put("download_progress", progress.coerceIn(0, 100))
        if (errorCode != null) entry.put("error_code", errorCode)
        worker.execute { runCatching { save(entry, error = error, permit = permit) } }
    }

    fun fatal(error: Throwable) { runCatching { save(snapshot("fatal", error), fatal = true, error = error) } }

    private fun snapshot(operation: String, error: Throwable?): JSONObject = synchronized(lock) {
        JSONObject(state.toString()).put("failure", operation).put("time", System.currentTimeMillis())
            .put("screen", screen).put("foreground", foreground.get())
            .put("heap_used_bytes", Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory())
            .put("error_class", error?.javaClass?.name.orEmpty())
            .put("stack", error?.stackTrace?.take(40)?.joinToString("\n").orEmpty())
    }

    internal fun currentContext(): JSONObject = synchronized(lock) {
        JSONObject(state.toString()).put("screen", screen).put("foreground", foreground.get())
    }

    private fun prefs() = app?.getSharedPreferences("local_error_diagnostics", Context.MODE_PRIVATE)

    private fun save(entry: JSONObject, fatal: Boolean = false, error: Throwable? = null,
        permit: AutomaticDiagnosticReporting.ReportPermit? = AutomaticDiagnosticReporting.capturePermit()) {
        val context = app ?: return
        entry.put("android", android.os.Build.VERSION.SDK_INT).put("device", android.os.Build.MODEL)
        entry.put("app_version", context.packageManager.getPackageInfo(context.packageName, 0).versionName)
        entry.put("network", runCatching {
            val manager = context.getSystemService(ConnectivityManager::class.java)
            val capabilities = manager.getNetworkCapabilities(manager.activeNetwork)
            when {
                capabilities == null -> "offline"
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                else -> "other"
            }
        }.getOrDefault("unknown"))
        synchronized(lock) {
            val old = list()
            val all = JSONArray().put(entry)
            for (i in 0 until minOf(old.length(), 19)) all.put(old.getJSONObject(i))
            prefs()?.edit()?.putString("reports", all.toString())?.commit()
        }
        AutomaticDiagnosticReporting.onError(entry, fatal, error, permit)
    }

    fun list(): JSONArray = synchronized(lock) {
        runCatching { JSONArray(prefs()?.getString("reports", "[]") ?: "[]") }.getOrDefault(JSONArray())
    }

    fun clear() = synchronized(lock) { prefs()?.edit()?.remove("reports")?.apply(); Unit }
}
