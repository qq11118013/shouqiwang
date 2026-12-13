package com.shouqiwang.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 调试用广播接收器：允许通过 adb 直接触发抢红包流程，便于端到端测试。
 *
 * 用法：
 *   # 不带参数：不传 contentIntent，也不传通知关键字
 *   adb shell am broadcast -a com.shouqiwang.app.DEBUG_GRAB
 *
 *   # 带通知关键字（模拟真实红包通知，用于验证「通知栏点击」路径）
 *   adb shell am broadcast -a com.shouqiwang.app.DEBUG_GRAB \
 *       --es title "微信红包" --es text "恭喜发财，大吉大利"
 *
 * 该组件仅在 debug 构建中启用（见 src/debug/AndroidManifest.xml），
 * 正式包不会包含，避免被第三方误触发。
 */
class DebugTriggerReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val title = intent.getStringExtra("title")
        val text = intent.getStringExtra("text")
        Log.i("DebugTrigger", "收到调试触发广播 title=$title text=$text")
        // 直接靠通知栏点击拉起微信（当前唯一主路径）
        HongbaoAccessibilityService.startGrab(
            notifyTitle = title,
            notifyText = text
        )
    }
}
