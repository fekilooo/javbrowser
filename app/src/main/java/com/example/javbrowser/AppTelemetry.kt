package com.example.javbrowser

import android.content.Context
import android.os.Bundle
import com.google.firebase.analytics.FirebaseAnalytics
import com.google.firebase.crashlytics.FirebaseCrashlytics
import java.io.IOException

/** Basic analytics use closed identifiers. Detailed crash context requires separate consent. */
object AppTelemetry {
    enum class Feature { BROWSER, PLAYER, DOWNLOADS, HISTORY, SEARCH, SETTINGS }
    enum class DownloadOutcome { STARTED, COMPLETED, CANCELED, FAILED }
    enum class PlaybackPhase { STARTUP, PLAYBACK, AUTHORIZATION }

    private var analytics: FirebaseAnalytics? = null
    private var crashlytics: FirebaseCrashlytics? = null
    private var playerSite = TelemetrySite.OTHER

    /** Separate feature keys prevent background downloads from replacing the browser's site. */
    fun siteContext(feature: Feature, site: TelemetrySite) {
        runCatching {
            crashlytics?.setCustomKey("${feature.name.lowercase(java.util.Locale.ROOT)}_site", site.key)
        }
    }

    fun initialize(context: Context) {
        LocalErrorDiagnostics.install(context)
        analytics = FirebaseAnalytics.getInstance(context).apply {
            setAnalyticsCollectionEnabled(true)
            setConsent(mapOf(
                FirebaseAnalytics.ConsentType.ANALYTICS_STORAGE to FirebaseAnalytics.ConsentStatus.GRANTED,
                FirebaseAnalytics.ConsentType.AD_STORAGE to FirebaseAnalytics.ConsentStatus.DENIED,
                FirebaseAnalytics.ConsentType.AD_USER_DATA to FirebaseAnalytics.ConsentStatus.DENIED,
                FirebaseAnalytics.ConsentType.AD_PERSONALIZATION to FirebaseAnalytics.ConsentStatus.DENIED
            ))
        }
        crashlytics = FirebaseCrashlytics.getInstance().apply {
            setCrashlyticsCollectionEnabled(true)
            setCustomKey("distribution", "github_apk")
            setCustomKey("telemetry_schema", 3)
        }
        if (!AutomaticDiagnosticReporting.enabled()) clearDetailedContext()
        // Firebase's crash handler is installed before Application.onCreate. Pass it a
        // sanitized copy; exception messages can otherwise contain media URLs or tokens.
        val firebaseHandler = Thread.getDefaultUncaughtExceptionHandler()
        if (firebaseHandler != null) {
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                LocalErrorDiagnostics.fatal(error)
                firebaseHandler.uncaughtException(thread, TelemetryErrors.sanitized(error))
            }
        }
    }

    fun featureOpened(feature: Feature) = event("feature_open", Bundle().apply {
        putString("feature", feature.name.lowercase(java.util.Locale.ROOT))
    })

    fun playerAttempt(local: Boolean, site: TelemetrySite = TelemetrySite.OTHER) {
        playerSite = if (local) TelemetrySite.LOCAL else site
        siteContext(Feature.PLAYER, playerSite)
        event("player_attempt", playbackParams(local))
    }

    fun playerStarted(local: Boolean) = event("player_started", playbackParams(local))

    fun playerFailed(local: Boolean, phase: PlaybackPhase, code: Int) =
        event("player_error", playbackParams(local).apply {
            putString("phase", phase.name.lowercase(java.util.Locale.ROOT))
            // HTMLMediaElement error codes are 1..4; 0 represents a native setup failure.
            putLong("media_error_code", code.takeIf { it in 1..4 }?.toLong() ?: 0L)
        })

    fun download(outcome: DownloadOutcome, error: Throwable? = null, site: TelemetrySite = TelemetrySite.OTHER) {
        event("download_result", Bundle().apply {
            putString("outcome", outcome.name.lowercase(java.util.Locale.ROOT))
            putString("site", site.key)
            if (error != null) putString("error_category", when (error) {
                is SecurityException -> "permission"
                is IOException -> "io"
                else -> "other"
            })
        })
        if (outcome == DownloadOutcome.FAILED && error != null && !AutomaticDiagnosticReporting.enabled()) {
            runCatching {
                // This SDK has no per-event custom keys. Keep attribution in the exception
                // itself so concurrent failures cannot overwrite each other's site.
                crashlytics?.recordException(RuntimeException(
                    "operation=download;site=${site.key}", TelemetryErrors.sanitized(error)))
            }
        }
    }

    private fun playbackParams(local: Boolean) = Bundle().apply {
        putString("mode", if (local) "offline" else "online")
        putString("site", playerSite.key)
    }

    internal fun clearDetailedContext() {
        runCatching {
            for (key in listOf("diagnostic_page_url", "diagnostic_title", "diagnostic_search", "diagnostic_context"))
                crashlytics?.setCustomKey(key, "")
        }
    }

    /** Caller serializes consent checks and report submission; never logs detailed context. */
    internal fun reportAutomaticDiagnostic(report: org.json.JSONObject, fatal: Boolean, error: Throwable?) {
        runCatching {
            val sdk = crashlytics ?: return
            attachDetailedContext(report)
            // Fatal errors go through the existing crash handler with these keys attached.
            // For nonfatal errors, embed the snapshot in the event itself. This preserves
            // attribution when several concurrent downloads fail with different contexts.
            if (!fatal) sdk.recordException(RuntimeException(
                "Automatic diagnostic: " + report.toString().take(24000),
                error?.let(TelemetryErrors::sanitized)))
        }
    }

    internal fun attachDetailedContext(report: org.json.JSONObject): Boolean {
        return runCatching {
            val sdk = crashlytics ?: return false
            sdk.setCustomKey("diagnostic_page_url", report.optString("page_url").take(1024))
            sdk.setCustomKey("diagnostic_title", report.optString("title").take(512))
            sdk.setCustomKey("diagnostic_search", report.optString("search").take(256))
            val status = org.json.JSONObject(report.toString()).apply {
                remove("page_url"); remove("title"); remove("search"); remove("stack")
            }
            sdk.setCustomKey("diagnostic_context", status.toString().take(1024))
            true
        }.getOrDefault(false)
    }

    private fun event(name: String, params: Bundle) {
        // Telemetry failures must not interfere with browsing, playback, or downloads.
        runCatching { analytics?.logEvent(name, params) }
    }
}
