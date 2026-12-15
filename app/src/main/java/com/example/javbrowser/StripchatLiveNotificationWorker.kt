package com.example.javbrowser

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import okhttp3.OkHttpClient
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 定期於背景檢查書籤內的 Stripchat 主播是否開播；
 * 僅在由「未開播 -> 公開開播」時發送系統通知（同一主播 8 小時冷卻避免重複打擾）。
 */
class StripchatLiveNotificationWorker(
    appContext: Context,
    params: WorkerParameters,
) : Worker(appContext, params) {

    override fun doWork(): Result {
        val settings = PrivacySettings(applicationContext)
        if (!settings.stripchatLiveNotifyEnabled) {
            return Result.success()
        }

        val favorites = FavoritesManager(applicationContext).getFavorites()
            .mapNotNull { item ->
                val username = extractStripchatUsername(item.url) ?: return@mapNotNull null
                val key = username.lowercase(Locale.US)
                StripchatBookmarkTarget(
                    key = key,
                    username = username,
                    displayName = cleanDisplayName(item.title, username),
                    url = normalizeModelUrl(item.url),
                )
            }
            .distinctBy { it.key }

        if (favorites.isEmpty()) {
            return Result.success()
        }

        val statePrefs = applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cookie = runCatching {
            android.webkit.CookieManager.getInstance().getCookie("https://stripchat.com/").orEmpty()
        }.getOrDefault("")
        val client = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

        val now = System.currentTimeMillis()
        val editor = statePrefs.edit()
        val newlyOnline = mutableListOf<StripchatBookmarkTarget>()

        for (target in favorites) {
            val knownModelId = statePrefs.getLong(KEY_MODEL_ID_PREFIX + target.key, 0L)
            val snapshot = StripchatStatusApi.fetchSnapshot(
                client = client,
                username = target.username,
                referer = target.url,
                cookie = cookie,
                knownModelId = knownModelId,
            ) ?: continue

            if (snapshot.modelId > 0L && snapshot.modelId != knownModelId) {
                editor.putLong(KEY_MODEL_ID_PREFIX + target.key, snapshot.modelId)
            }

            val isPublicLive = isPublicLive(snapshot.root) ?: continue
            val wasLive = statePrefs.getBoolean(KEY_WAS_LIVE_PREFIX + target.key, false)
            val lastNotifiedAt = statePrefs.getLong(KEY_LAST_NOTIFIED_PREFIX + target.key, 0L)

            editor.putBoolean(KEY_WAS_LIVE_PREFIX + target.key, isPublicLive)

            if (isPublicLive && !wasLive && (now - lastNotifiedAt) >= NOTIFY_COOLDOWN_MS) {
                newlyOnline += target
                editor.putLong(KEY_LAST_NOTIFIED_PREFIX + target.key, now)
            }
        }

        editor.apply()

        if (newlyOnline.isNotEmpty()) {
            sendLiveNotifications(applicationContext, newlyOnline)
        }
        return Result.success()
    }

    private fun isPublicLive(root: org.json.JSONObject): Boolean? {
        val user = root.optJSONObject("user")?.optJSONObject("user") ?: return null
        val roomStatus = user.optString("status").trim().lowercase(Locale.US)
        val showMode = root.optJSONObject("cam")
            ?.optJSONObject("show")
            ?.optString("mode")
            .orEmpty()
            .trim()
            .lowercase(Locale.US)
        return when {
            roomStatus in UNAVAILABLE_MODES -> false
            showMode in UNAVAILABLE_MODES -> false
            user.optBoolean("isLive", false) -> true
            user.has("isLive") -> false
            user.optBoolean("isOnline", false) -> true
            else -> null
        }
    }

    private fun sendLiveNotifications(context: Context, targets: List<StripchatBookmarkTarget>) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannel(manager)
        val settings = PrivacySettings(context)
        val smallIcon = settings.currentIconResourceId

        // 若一次超過 4 位同時開播，合併為一則通知避免洗版；否則每位發獨立通知可直接點開直播頁
        if (targets.size > 4) {
            val names = targets.take(4).joinToString("、") { it.displayName }
            val openFavorites = Intent(context, FavoritesActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                SUMMARY_NOTIFICATION_ID,
                openFavorites,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(smallIcon)
                .setContentTitle("${targets.size} 位收藏主播已開播")
                .setContentText("$names 等正在直播，點擊查看書籤")
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()
            manager.notify(SUMMARY_NOTIFICATION_ID, notification)
            return
        }

        targets.forEach { target ->
            val notificationId = NOTIFICATION_ID_BASE + (target.key.hashCode() and 0x0FFF)
            val openIntent = (context.packageManager.getLaunchIntentForPackage(context.packageName)
                ?: Intent(context, MainActivity::class.java)).apply {
                putExtra(MainActivity.EXTRA_URL, target.url)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                notificationId,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(smallIcon)
                .setContentTitle("${target.displayName} 已開播")
                .setContentText("目前正在公開直播中，點擊立即觀看")
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()
            manager.notify(notificationId, notification)
        }
    }

    private fun ensureChannel(manager: NotificationManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "收藏主播開播通知",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "當書籤內的 Stripchat 主播開始公開直播時提醒"
        }
        manager.createNotificationChannel(channel)
    }

    private data class StripchatBookmarkTarget(
        val key: String,
        val username: String,
        val displayName: String,
        val url: String,
    )

    companion object {
        private const val UNIQUE_PERIODIC_WORK = "stripchat_live_bookmark_notify"
        private const val UNIQUE_IMMEDIATE_WORK = "stripchat_live_bookmark_notify_now"
        private const val PREFS_NAME = "stripchat_live_notify_state"
        private const val KEY_WAS_LIVE_PREFIX = "was_live_"
        private const val KEY_LAST_NOTIFIED_PREFIX = "last_notified_"
        private const val KEY_MODEL_ID_PREFIX = "model_id_"
        private const val CHANNEL_ID = "stripchat_live_alerts"
        private const val NOTIFICATION_ID_BASE = 5200
        private const val SUMMARY_NOTIFICATION_ID = 5199
        private const val NOTIFY_COOLDOWN_MS = 8L * 60L * 60L * 1000L

        private val UNAVAILABLE_MODES = setOf(
            "off",
            "away",
            "p2p",
            "private",
            "privateshow",
            "group",
            "groupshow",
            "ticket",
            "ticketshow",
        )

        private val RESERVED_PATHS = setOf(
            "login",
            "signup",
            "favorites",
            "models",
            "search",
            "category",
            "tags",
            "live",
        )

        fun syncSchedule(context: Context) {
            val appContext = context.applicationContext
            val enabled = PrivacySettings(appContext).stripchatLiveNotifyEnabled
            val workManager = WorkManager.getInstance(appContext)
            if (!enabled) {
                workManager.cancelUniqueWork(UNIQUE_PERIODIC_WORK)
                workManager.cancelUniqueWork(UNIQUE_IMMEDIATE_WORK)
                appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .clear()
                    .apply()
                return
            }

            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = PeriodicWorkRequestBuilder<StripchatLiveNotificationWorker>(
                15L,
                TimeUnit.MINUTES,
            )
                .setConstraints(constraints)
                .build()
            workManager.enqueueUniquePeriodicWork(
                UNIQUE_PERIODIC_WORK,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }

        fun triggerImmediateCheck(context: Context) {
            val appContext = context.applicationContext
            if (!PrivacySettings(appContext).stripchatLiveNotifyEnabled) return
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = OneTimeWorkRequestBuilder<StripchatLiveNotificationWorker>()
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(appContext).enqueueUniqueWork(
                UNIQUE_IMMEDIATE_WORK,
                ExistingWorkPolicy.REPLACE,
                request,
            )
        }

        private fun extractStripchatUsername(url: String): String? {
            if (!url.contains("stripchat.com", ignoreCase = true)) return null
            val parsed = runCatching { Uri.parse(url) }.getOrNull() ?: return null
            val host = parsed.host.orEmpty()
            if (!host.equals("stripchat.com", ignoreCase = true) &&
                !host.endsWith(".stripchat.com", ignoreCase = true)
            ) return null
            val path = parsed.path.orEmpty().trim('/')
            if (path.isBlank() || path.contains('/')) return null
            if (path.lowercase(Locale.US) in RESERVED_PATHS) return null
            return Uri.decode(path)
        }

        private fun normalizeModelUrl(url: String): String {
            val parsed = runCatching { Uri.parse(url) }.getOrNull() ?: return url
            return parsed.buildUpon().clearQuery().fragment(null).build().toString().trimEnd('/')
        }

        private fun cleanDisplayName(title: String, fallbackUsername: String): String {
            val trimmed = title
                .replace(Regex("\\s*[-|–—]\\s*Stripchat.*$", RegexOption.IGNORE_CASE), "")
                .trim()
            return trimmed.ifBlank { fallbackUsername }
        }
    }
}
