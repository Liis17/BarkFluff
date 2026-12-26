package com.barkfluff.client.audio

import android.content.Context
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.barkfluff.client.R
import com.google.android.material.dialog.MaterialAlertDialogBuilder

internal fun pauseVoiceInBackground(enabled: Boolean, voice: Boolean, atEar: Boolean) =
    enabled && voice && !atEar

internal fun pauseVideoOnLeave(enabled: Boolean, appLocked: Boolean, inPip: Boolean) =
    appLocked || (enabled && !inPip)

internal fun videoSeekTarget(position: Long, duration: Long, seconds: Int, forward: Boolean) =
    (position + seconds * if (forward) 1000L else -1000L).coerceIn(0L, duration.coerceAtLeast(0L))

private const val PAUSE_VIDEO = "pause_video"
private const val PAUSE_VOICE = "pause_voice"
private const val SEEK_SECONDS = "seek_seconds"

internal class PlaybackPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("media_playback", Context.MODE_PRIVATE)
    val pauseVoice get() = prefs.getBoolean(PAUSE_VOICE, false)
    val pauseVideo get() = prefs.getBoolean(PAUSE_VIDEO, true)
    val seekSeconds get() = prefs.getInt(SEEK_SECONDS, 10)

    fun show(context: Context) {
        val choices = listOf(0, 5, 10, 15, 30)
        val labels = choices.map {
            if (it == 0) context.getString(R.string.media_seek_off) else context.getString(R.string.media_seconds, it)
        }
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val margin = (20 * resources.displayMetrics.density).toInt()
            setPadding(margin, 0, margin, 0)
        }
        fun option(label: Int, key: String, checked: Boolean) {
            column.addView(CheckBox(context).apply {
                setText(label)
                isChecked = checked
                setOnCheckedChangeListener { _, value -> prefs.edit().putBoolean(key, value).apply() }
            })
        }
        option(R.string.media_pause_video, PAUSE_VIDEO, pauseVideo)
        option(R.string.media_pause_voice, PAUSE_VOICE, pauseVoice)
        column.addView(TextView(context).apply {
            fun refresh() { text = context.getString(R.string.media_double_tap, labels[choices.indexOf(seekSeconds)]) }
            refresh()
            gravity = android.view.Gravity.CENTER_VERTICAL
            minHeight = (56 * resources.displayMetrics.density).toInt()
            setOnClickListener {
                MaterialAlertDialogBuilder(context).setTitle(R.string.media_seek_title)
                    .setSingleChoiceItems(labels.toTypedArray(), choices.indexOf(seekSeconds)) { dialog, index ->
                        prefs.edit().putInt(SEEK_SECONDS, choices[index]).apply()
                        refresh()
                        dialog.dismiss()
                    }.show()
            }
        })
        MaterialAlertDialogBuilder(context).setTitle(R.string.media_playback_settings)
            .setView(ScrollView(context).apply { addView(column) }).setPositiveButton(android.R.string.ok, null).show()
    }
}
