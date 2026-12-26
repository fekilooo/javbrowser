package com.example.javbrowser

import android.content.Context
import android.content.Intent
import android.app.Activity
import android.widget.Toast

/** 統一從結果頁回到可切換圖示的主瀏覽器入口。 */
object BrowserNavigator {
    const val EXTRA_RETURN_TO_SEARCH = "return_to_unified_search"
    const val EXTRA_RETURN_TO_HISTORY = "return_to_playback_history"
    const val EXTRA_RETURN_TO_JAVDB = "return_to_javdb_browse"

    fun openFromJavDb(context: Context, url: String): Boolean {
        val cleanUrl = url.trim()
        if (!cleanUrl.startsWith("http://", true) && !cleanUrl.startsWith("https://", true)) {
            Toast.makeText(context, "網址無效", Toast.LENGTH_SHORT).show()
            return false
        }
        val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: Intent(context, MainActivity::class.java)
        // 保留下方 JavDB 榜單／女優頁，使用目前啟用的 launcher alias 建立獨立瀏覽頁
        launchIntent.flags = 0
        launchIntent.putExtra(MainActivity.EXTRA_URL, cleanUrl)
            .putExtra(EXTRA_RETURN_TO_JAVDB, true)
            .putExtra(MainActivity.EXTRA_CLEAR_HISTORY, true)
        if (context !is Activity) launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(launchIntent)
            true
        }.getOrElse {
            Toast.makeText(context, "無法開啟 JavDB 官網", Toast.LENGTH_SHORT).show()
            false
        }
    }

    fun open(context: Context, url: String, returnToHistory: Boolean = false): Boolean {
        val cleanUrl = url.trim()
        if (!cleanUrl.startsWith("http://", true) && !cleanUrl.startsWith("https://", true)) {
            Toast.makeText(context, "結果網址無效", Toast.LENGTH_SHORT).show()
            return false
        }
        val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
        if (launchIntent == null) {
            Toast.makeText(context, "找不到 APP 主頁入口", Toast.LENGTH_SHORT).show()
            return false
        }
        // Keep the search Activity below a fresh browser instance, including with launcher aliases.
        launchIntent.flags = 0
        launchIntent.putExtra(MainActivity.EXTRA_URL, cleanUrl)
            .putExtra(EXTRA_RETURN_TO_SEARCH, !returnToHistory)
            .putExtra(EXTRA_RETURN_TO_HISTORY, returnToHistory)
        if (context !is Activity) launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(launchIntent)
            true
        }.getOrElse {
            Toast.makeText(context, "無法開啟結果頁", Toast.LENGTH_SHORT).show()
            false
        }
    }
}
