package com.example.javbrowser

import android.app.Activity
import android.app.Dialog
import android.view.WindowManager
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner

/** Main-thread, single-use dialog ownership. Delayed callbacks must check isClosed. */
internal class LifecycleDialog(
    private val activity: Activity,
    private val dialog: Dialog,
    private val dispose: () -> Unit = {},
    private val complete: () -> Unit = {}
) : DefaultLifecycleObserver {
    var isClosed = false
        private set

    fun show(): Boolean {
        if (isClosed) return false
        if (!canShow(activity)) { close(false); return false }
        (activity as? LifecycleOwner)?.lifecycle?.addObserver(this)
        dialog.setOnDismissListener { close(true) }
        return try {
            dialog.show()
            true
        } catch (_: WindowManager.BadTokenException) {
            close(false); false
        } catch (_: IllegalArgumentException) {
            close(false); false
        }
    }

    fun close(notify: Boolean = true) {
        if (isClosed) return
        isClosed = true
        (activity as? LifecycleOwner)?.lifecycle?.removeObserver(this)
        dialog.setOnDismissListener(null)
        try {
            if (dialog.isShowing) dialog.dismiss()
        } catch (_: IllegalArgumentException) {
            // The framework may have already removed this window during teardown.
        } finally {
            dispose()
        }
        if (notify && canShow(activity)) complete()
    }

    override fun onStop(owner: LifecycleOwner) = close(false)
    override fun onDestroy(owner: LifecycleOwner) = close(false)

    companion object {
        fun canShow(activity: Activity): Boolean = !activity.isFinishing && !activity.isDestroyed &&
            activity.window?.decorView?.isAttachedToWindow == true &&
            ((activity as? LifecycleOwner)?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED)
                ?: activity.hasWindowFocus())
    }
}
