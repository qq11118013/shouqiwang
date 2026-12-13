package com.shouqiwang.app.util

import android.provider.Settings
import android.text.TextUtils
import android.content.Context

/**
 * 权限/状态检测工具。
 */
object ServiceStatus {

    /** 应用包的微信包名 */
    const val WECHAT_PACKAGE = "com.tencent.mm"

    /**
     * 判断当前应用是否已被授予「通知使用权」。
     */
    fun isNotificationListenerEnabled(context: Context): Boolean {
        val flat = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners"
        )
        if (flat == null) return false
        val pkg = context.packageName
        return flat.split(":").any { TextUtils.equals(it.split("/")[0], pkg) }
    }

    /**
     * 判断当前应用是否已开启「无障碍服务」。
     */
    fun isAccessibilityEnabled(context: Context): Boolean {
        // 系统存储的是完整类名：com.shouqiwang.app/com.shouqiwang.app.service.HongbaoAccessibilityService
        val expected = "${context.packageName}/${context.packageName}.service.HongbaoAccessibilityService"
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(":").any { TextUtils.equals(it.trim(), expected) }
    }
}
