package com.example.javbrowser

import android.content.Intent
import android.os.SystemClock
import android.webkit.WebView
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StripchatHistorySmoke {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val context = ins.targetContext

    private fun Any.field(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }
    private fun open(intent: Intent): android.app.Activity {
        val monitor = ins.addMonitor(intent.component!!.className, null, false)
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return checkNotNull(ins.waitForMonitorWithTimeout(monitor, 30000))
    }

    @Test fun webPlayerRecordsAdvancingLiveStream() {
        val url = "https://stripchat.com/HistoryWebSmoke"
        PlaybackHistoryRepository.remove(context, url)
        PrivacySettings(context).isLockEnabled = false
        val activity = open(Intent(context, MainActivity::class.java))
        SystemClock.sleep(4000)
        try {
            ins.runOnMainSync {
                val web = activity.field("webView").get(activity) as WebView
                web.loadDataWithBaseURL(url, """
                    <html><title>History Web Smoke</title><video class="video-element" width="320" height="180"></video>
                    <script>
                      var video = document.querySelector('video');
                      var started = performance.now();
                      Object.defineProperties(video, {
                        videoWidth: {value:1280}, videoHeight:{value:720}, paused:{value:false},
                        readyState:{value:4}, duration:{value:Infinity}, currentSrc:{value:'blob:fixture'},
                        currentTime:{get:function(){return (performance.now()-started)/1000;}}
                      });
                    </script></html>
                """.trimIndent(), "text/html", "UTF-8", url)
            }
            val deadline = SystemClock.elapsedRealtime() + 13000
            while (SystemClock.elapsedRealtime() < deadline &&
                PlaybackHistoryRepository.list(context).none { it.url == url }) SystemClock.sleep(300)
            ins.runOnMainSync {
                val web = activity.field("webView").get(activity) as WebView
                web.evaluateJavascript("JSON.stringify({href:location.href,time:document.querySelector('video')?.currentTime,probe:!!window.__javStripchatPlaybackProbe})") {
                    android.util.Log.i("HistorySmoke", "web=${web.url} state=$it active=${activity.field("stripchatHistoryActive").get(activity)}")
                }
            }
            SystemClock.sleep(300)
            assertTrue(PlaybackHistoryRepository.list(context).any { it.url == url })
        } finally {
            ins.runOnMainSync { activity.finish() }
            PlaybackHistoryRepository.remove(context, url)
        }
    }

    @Test fun multiTileRecordsOnceOnlyAfterTheSelectedRoomPlays() {
        val url = "https://stripchat.com/HistoryMultiSmoke"
        PlaybackHistoryRepository.remove(context, url)
        val activity = open(Intent(context, StripchatMultiMonitorActivity::class.java)
            .putStringArrayListExtra("extra_urls", arrayListOf(url)))
        try {
            ins.runOnMainSync {
                val slot = (activity.field("slots").get(activity) as List<*>).first()!!
                slot.field("videoWidth").setInt(slot, 1280)
                slot.field("videoHeight").setInt(slot, 720)
                val record = activity.javaClass.getDeclaredMethod(
                    "recordSlotPlaybackIfStarted", slot.javaClass, JSONObject::class.java, Boolean::class.javaPrimitiveType
                ).apply { isAccessible = true }
                fun sample(time: Double, page: String = url) = record.invoke(
                    activity, slot, JSONObject().put("playbackTime", time).put("readyState", 4)
                        .put("paused", false).put("pageUrl", page), false
                )
                fun entries() = PlaybackHistoryRepository.list(context).filter { it.url == url }
                sample(1.0)
                sample(1.0)
                sample(2.0, "https://stripchat.com/PreviousRoom")
                assertFalse(entries().isNotEmpty())
                sample(3.0)
                sample(4.0)
                val time = entries().single().playedAt
                sample(5.0)
                assertEquals(time, entries().single().playedAt)
            }
        } finally {
            ins.runOnMainSync { activity.finish() }
            PlaybackHistoryRepository.remove(context, url)
        }
    }
}
