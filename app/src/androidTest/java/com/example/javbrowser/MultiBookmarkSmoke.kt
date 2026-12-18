package com.example.javbrowser

import android.content.Intent
import android.view.View
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test

class MultiBookmarkSmoke {
    @Test fun addBookmarkFromTileAndPreventDuplicate() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val context = ins.targetContext
        val manager = FavoritesManager(context)
        val existing = "https://stripchat.com/BookmarkSmokeExisting/"
        val variant = "https://zt.stripchat.com/bookmarksmokeexisting"
        val new = "https://stripchat.com/BookmarkSmokeNew"
        manager.addFavorite("Existing smoke fixture", existing)
        val cls = StripchatMultiMonitorActivity::class.java
        val monitor = ins.addMonitor(cls.name, null, false)
        context.startActivity(Intent(context, cls).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putStringArrayListExtra("extra_urls", arrayListOf(variant, new)))
        val activity = checkNotNull(ins.waitForMonitorWithTimeout(monitor, 12000))
        fun Any.field(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
        try {
            ins.runOnMainSync {
                val slots = activity.field("slots") as List<*>
                val show = cls.getDeclaredMethod("showTransientControls", Int::class.javaPrimitiveType)
                    .apply { isAccessible = true }
                show.invoke(activity, 0)
                val first = slots[0]!!.field("btnBookmark") as TextView
                assertEquals(View.VISIBLE, first.visibility)
                assertEquals("♥", first.text.toString())
                first.performClick()
                assertEquals(0, manager.getFavorites().count { it.url == variant })
                show.invoke(activity, 1)
                assertEquals(View.GONE, first.visibility)
                val next = slots[1]!!.field("btnBookmark") as TextView
                assertEquals(View.VISIBLE, next.visibility)
                assertEquals("♡", next.text.toString())
                next.performClick()
                next.performClick()
                assertEquals("♥", next.text.toString())
                assertEquals(1, manager.getFavorites().count { it.url == new })
            }
        } finally {
            ins.runOnMainSync { activity.finish() }
            manager.removeFavorite(existing)
            manager.removeFavorite(new)
        }
    }
}
