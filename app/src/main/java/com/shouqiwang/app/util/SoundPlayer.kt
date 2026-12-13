package com.shouqiwang.app.util

import android.content.Context
import android.media.MediaPlayer
import com.shouqiwang.app.R

/**
 * 抢红包提示音播放器。
 * 声音文件放在 res/raw/grab_sound.mp3（用户提供的抢红包提示音，已去除静音）。
 */
object SoundPlayer {

    private var mediaPlayer: MediaPlayer? = null

    /**
     * 播放抢红包提示音（若开启了声音开关）。
     * 若声音资源不存在则静默忽略。
     */
    fun playGrabSound(context: Context) {
        if (!AppSettings.isSoundEnabled(context)) return
        try {
            release()
            mediaPlayer = MediaPlayer.create(context, R.raw.grab_sound)
            mediaPlayer?.apply {
                setOnCompletionListener { release() }
                start()
            }
        } catch (_: Exception) {
            // 声音资源不存在或播放失败，静默忽略
            release()
        }
    }

    private fun release() {
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
    }
}
