package com.shouqiwang.app.util

import android.content.Context
import android.content.SharedPreferences

/**
 * 应用设置存储：抢红包延迟时间、是否自动抢等。
 */
object AppSettings {

    private const val PREF_NAME = "shouqiwang_settings"

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    /** 是否开启自动抢红包 */
    const val KEY_AUTO_GRAB = "auto_grab"
    /** 抢红包延迟时间（毫秒，固定值） */
    const val KEY_DELAY = "delay"
    /** 抢到红包时是否播放提示音 */
    const val KEY_SOUND = "sound_enabled"
    /** 是否开启后台保活服务 */
    const val KEY_KEEP_ALIVE = "keep_alive"
    /** 「开」按钮点击位置的 X 坐标比例（0~1，相对屏幕宽） */
    const val KEY_OPEN_BTN_X = "open_btn_x"
    /** 「开」按钮点击位置的 Y 坐标比例（0~1，相对屏幕高） */
    const val KEY_OPEN_BTN_Y = "open_btn_y"
    /** 是否不抢自己发的红包（默认开启） */
    const val KEY_SKIP_SELF = "skip_self"

    fun isAutoGrab(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_GRAB, true)

    fun setAutoGrab(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_GRAB, enabled).apply()
    }

    /** 是否开启抢红包提示音 */
    fun isSoundEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SOUND, true)

    fun setSoundEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_SOUND, enabled).apply()
    }

    /** 是否开启后台保活服务 */
    fun isKeepAliveEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_KEEP_ALIVE, false)

    fun setKeepAliveEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_KEEP_ALIVE, enabled).apply()
    }

    /** 抢红包延迟时间默认值（毫秒） */
    const val DEFAULT_DELAY_MS = 1500L

    /** 抢红包延迟时间（毫秒，固定值） */
    fun getDelay(context: Context): Long =
        prefs(context).getLong(KEY_DELAY, DEFAULT_DELAY_MS)

    fun setDelay(context: Context, delay: Long) {
        prefs(context).edit().putLong(KEY_DELAY, delay.coerceAtLeast(0)).apply()
    }

    /** 「开」按钮点击 X 坐标比例（0~1）；未设置时用 default */
    fun getOpenBtnXRatio(context: Context, default: Float): Float =
        prefs(context).getFloat(KEY_OPEN_BTN_X, default)

    fun setOpenBtnXRatio(context: Context, ratio: Float) {
        prefs(context).edit().putFloat(KEY_OPEN_BTN_X, ratio.coerceIn(0f, 1f)).apply()
    }

    /** 「开」按钮点击 Y 坐标比例（0~1）；未设置时用 default */
    fun getOpenBtnYRatio(context: Context, default: Float): Float =
        prefs(context).getFloat(KEY_OPEN_BTN_Y, default)

    fun setOpenBtnYRatio(context: Context, ratio: Float) {
        prefs(context).edit().putFloat(KEY_OPEN_BTN_Y, ratio.coerceIn(0f, 1f)).apply()
    }

    /** 是否跳过自己发的红包（默认开启） */
    fun isSkipSelfRedPacket(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SKIP_SELF, true)

    fun setSkipSelfRedPacket(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_SKIP_SELF, enabled).apply()
    }
}
