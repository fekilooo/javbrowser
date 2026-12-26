package com.example.javbrowser

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.widget.Toast
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.view.View
import androidx.appcompat.app.AlertDialog

object LocalVideoPlayback {
    private const val DOWNLOAD_PREFS = "download_playback"
    private const val PLAYER_CHOICE = "player_choice"

    fun showPlayerSettings(activity: Activity) {
        val prefs = activity.getSharedPreferences(DOWNLOAD_PREFS, Activity.MODE_PRIVATE)
        val choices = listOf(DownloadPlayerChoice.ASK, DownloadPlayerChoice.INTERNAL, DownloadPlayerChoice.EXTERNAL)
        val labels = listOf(
            LanguageManager.text(activity, "每次詢問", "Ask every time"),
            LanguageManager.text(activity, "內建播放器", "Internal player"),
            LanguageManager.text(activity, "其他 App（系統選擇器）", "Other apps (system chooser)")
        )
        val selected = choices.indexOf(DownloadPlayerChoice.fromStored(prefs.getString(PLAYER_CHOICE, null)))
        val actions = choices.mapIndexed { idx, choice ->
            val isCurrent = idx == selected
            RoseDialogHelper.RoseAction(
                label = if (isCurrent) "✓ ${labels[idx]}" else "    ${labels[idx]}",
                isPrimary = isCurrent
            ) {
                prefs.edit().putString(PLAYER_CHOICE, choice.name).apply()
                Toast.makeText(
                    activity,
                    LanguageManager.text(activity, "已設定：${labels[idx]}", "Saved: ${labels[idx]}"),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        RoseDialogHelper.showActionMenu(
            context = activity,
            title = LanguageManager.text(activity, "播放器設定", "Player settings"),
            subtitle = LanguageManager.text(activity, "套用至下載管理與本機全部影片", "Applied to downloads and local videos"),
            actions = actions,
            cancelText = LanguageManager.text(activity, "取消", "Cancel")
        )
    }

    fun openDownload(activity: Activity, uri: Uri, title: String, chooseAgain: Boolean = false) {
        if (uri.scheme !in setOf("content", "file")) {
            Toast.makeText(activity, LanguageManager.text(activity, "無法讀取本機影片網址", "Invalid local video address"), Toast.LENGTH_LONG).show()
            return
        }
        val prefs = activity.getSharedPreferences(DOWNLOAD_PREFS, Activity.MODE_PRIVATE)
        val rawStored = prefs.getString(PLAYER_CHOICE, null)
        val saved = DownloadPlayerChoice.fromStored(rawStored)
        val effectiveChoice = if (!chooseAgain && rawStored == null && PrivacySettings(activity).alwaysUseInternalPlayer) {
            DownloadPlayerChoice.INTERNAL
        } else {
            saved.forPlayback(chooseAgain)
        }
        when (effectiveChoice) {
            DownloadPlayerChoice.INTERNAL -> launchInternal(activity, uri, title)
            DownloadPlayerChoice.EXTERNAL -> launchExternal(activity, uri)
            DownloadPlayerChoice.ASK -> {
                val padding = (20 * activity.resources.displayMetrics.density).toInt()
                val roseTint = ColorStateList.valueOf(Color.parseColor("#F48FB1"))
                val group = RadioGroup(activity)
                val internal = RadioButton(activity).apply {
                    id = View.generateViewId()
                    text = LanguageManager.text(activity, "內建播放器", "Internal player")
                    setTextColor(Color.parseColor("#FFF5F8"))
                    buttonTintList = roseTint
                }
                val external = RadioButton(activity).apply {
                    id = View.generateViewId()
                    text = LanguageManager.text(activity, "其他 App（系統選擇器）", "Other apps (system chooser)")
                    setTextColor(Color.parseColor("#FFF5F8"))
                    buttonTintList = roseTint
                }
                group.addView(internal)
                group.addView(external)
                group.check(if (saved == DownloadPlayerChoice.EXTERNAL) external.id else internal.id)
                val remember = CheckBox(activity).apply {
                    text = LanguageManager.text(activity, "記住我的選擇（下載管理）", "Remember my choice (downloads)")
                    setTextColor(Color.parseColor("#FFF5F8"))
                    buttonTintList = roseTint
                }
                val content = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(padding, 0, padding, 0)
                    addView(group)
                    addView(remember)
                    addView(TextView(activity).apply {
                        text = LanguageManager.text(activity,
                            "內建播放器若不支援影片格式，可在下載頁右上角的播放器設定改用其他 App。",
                            "If the internal player cannot play this format, choose another app in Player settings at the top right of Downloads.")
                        textSize = 12f
                        setTextColor(Color.parseColor("#D7BFC9"))
                        setPadding(0, padding / 2, 0, 0)
                    })
                }
                val dialog = AlertDialog.Builder(activity)
                    .setTitle(LanguageManager.text(activity, "選擇播放器", "Choose player"))
                    .setView(content)
                    .setPositiveButton(LanguageManager.text(activity, "播放", "Play")) { _, _ ->
                        val choice = if (group.checkedRadioButtonId == internal.id) DownloadPlayerChoice.INTERNAL else DownloadPlayerChoice.EXTERNAL
                        prefs.edit().putString(PLAYER_CHOICE, choice.remembered(remember.isChecked).name).apply()
                        if (choice == DownloadPlayerChoice.INTERNAL) launchInternal(activity, uri, title)
                        else launchExternal(activity, uri)
                    }
                    .setNeutralButton(LanguageManager.text(activity, "恢復每次詢問", "Always ask")) { _, _ ->
                        prefs.edit().remove(PLAYER_CHOICE).apply()
                        Toast.makeText(activity, LanguageManager.text(activity, "已恢復每次詢問播放器", "Player selection will appear each time"), Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton(LanguageManager.text(activity, "取消", "Cancel"), null)
                    .create()
                dialog.show()
                RoseDialogHelper.styleAlertDialog(dialog)
            }
        }
    }

    private fun launchInternal(activity: Activity, uri: Uri, title: String) {
        val intent = Intent(activity, FullscreenInternalPlayerActivity::class.java).apply {
            putExtra(FullscreenInternalPlayerActivity.EXTRA_VIDEO_URL, uri.toString())
            putExtra(FullscreenInternalPlayerActivity.EXTRA_LOCAL_PLAYBACK, true)
            putExtra(FullscreenInternalPlayerActivity.EXTRA_DOWNLOAD_NAME, title)
            clipData = ClipData.newRawUri("video", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { activity.startActivity(intent) }.onFailure {
            Toast.makeText(activity, LanguageManager.text(activity, "無法啟動內建播放器，請改選其他 App", "Unable to start the internal player; choose another app"), Toast.LENGTH_LONG).show()
        }
    }

    fun openExternal(activity: Activity, uri: Uri) {
        launchExternal(activity, uri)
    }

    private fun launchExternal(activity: Activity, uri: Uri) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "video/*")
            clipData = ClipData.newRawUri("video", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            activity.startActivity(Intent.createChooser(intent, LanguageManager.text(activity, "選擇播放器", "Choose player")))
        }.onFailure {
            Toast.makeText(activity, LanguageManager.text(activity, "找不到可播放此檔案的應用程式", "No app can play this file"), Toast.LENGTH_LONG).show()
        }
    }
}
