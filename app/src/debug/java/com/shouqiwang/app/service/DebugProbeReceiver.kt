package com.shouqiwang.app.service

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * 调试探针：验证「展开通知栏 → 定位通知 → 点击」这条链路，
 * 以及查看当前前台窗口情况。
 *
 * 用法：
 *   adb shell am broadcast -n com.shouqiwang.app/.service.DebugProbeReceiver -e step focus
 *   adb shell am broadcast -n com.shouqiwang.app/.service.DebugProbeReceiver -e step shade
 *   adb shell am broadcast -n com.shouqiwang.app/.service.DebugProbeReceiver -e step click \
 *       --es title "微信红包"
 *
 * ── 保留理由 ──
 * 这条链路是整个 App 最核心也最脆弱的一环：
 * 微信会清空自己的无障碍节点树，但 SystemUI 不会；
 * 点击通知的执行者是通知创建者（微信自己），因此能绕开 MIUI 双开拦截
 * 与 Android 15+ 的 BAL 后台启动加固。
 * 一旦 MIUI 升级或微信改版导致通知栏结构变化，这个探针能第一时间定位问题。
 */
class DebugProbeReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "DebugProbe"
        private val handler = Handler(Looper.getMainLooper())
    }

    override fun onReceive(context: Context, intent: Intent) {
        val step = intent.getStringExtra("step") ?: "focus"
        Log.i(TAG, "===== 探针 step=$step =====")
        when (step) {
            "focus" -> dumpFocus()
            "shade" -> openShade()
            "fgcheck" -> checkForegroundUnderShade()
            "click" -> clickNotification(intent.getStringExtra("title"))
        }
    }

    /** 当前前台窗口 */
    private fun dumpFocus() {
        val svc = HongbaoAccessibilityService.instance ?: run {
            Log.w(TAG, "无障碍服务未连接")
            return
        }
        svc.windows.forEach { w ->
            val root = w.root
            Log.i(TAG, "  win id=${w.id} type=${w.type} layer=${w.layer} " +
                "active=${w.isActive} focused=${w.isFocused} pkg=${root?.packageName}")
        }
        val r = svc.rootInActiveWindow
        Log.i(TAG, "rootInActiveWindow pkg=${r?.packageName} class=${r?.className}")
        r?.recycle()
    }

    /**
     * 验证前台判据：展开通知栏后微信是否仍被判为「在前台」。
     *
     * 这正是之前反复下拉状态栏的根因所在 —— 通知栏展开时
     * rootInActiveWindow 变成 systemui，旧判据就说「微信没打开」。
     */
    private fun checkForegroundUnderShade() {
        val svc = HongbaoAccessibilityService.instance ?: run {
            Log.w(TAG, "无障碍服务未连接")
            return
        }
        Log.i(TAG, "展开通知栏前：微信在前台 = ${svc.isWeChatForegroundForDebug()}")
        val ok = svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
        Log.i(TAG, "展开通知栏 = $ok")
        handler.postDelayed({
            svc.windows.forEach { w ->
                val root = w.root
                Log.i(TAG, "  win id=${w.id} type=${w.type} active=${w.isActive} " +
                    "focused=${w.isFocused} pkg=${root?.packageName}")
            }
            Log.i(TAG, "展开通知栏后：微信在前台 = ${svc.isWeChatForegroundForDebug()}")
            Log.i(TAG, "  ↑ 必须为 true，否则状态机会误判「微信没打开」并反复下拉通知栏")
            svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        }, 1800)
    }

    /** 展开通知栏并打印可见节点 */
    private fun openShade() {
        val svc = HongbaoAccessibilityService.instance ?: run {
            Log.w(TAG, "无障碍服务未连接")
            return
        }
        val ok = svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
        Log.i(TAG, "展开通知栏 = $ok")
        handler.postDelayed({
            svc.windows.forEach { w ->
                val root = w.root ?: return@forEach
                Log.i(TAG, "--- window pkg=${root.packageName} type=${w.type} ---")
                dumpTree(root, 0)
            }
        }, 1800)
    }

    /** 定位并点击指定标题的通知 */
    private fun clickNotification(title: String?) {
        val svc = HongbaoAccessibilityService.instance ?: run {
            Log.w(TAG, "无障碍服务未连接")
            return
        }
        val ok = svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
        Log.i(TAG, "展开通知栏 = $ok")
        handler.postDelayed({
            val node = findNode(svc, title)
            if (node == null) {
                Log.w(TAG, "❌ 没找到标题含 '$title' 的通知")
                return@postDelayed
            }
            Log.i(TAG, "目标 text=${node.text} desc=${node.contentDescription} " +
                "class=${node.className} bounds=${boundsOf(node)}")

            var cur: AccessibilityNodeInfo? = node
            var depth = 0
            while (cur != null && !cur.isClickable && depth < 12) {
                cur = try {
                    cur.parent
                } catch (e: Exception) {
                    null
                }
                depth++
            }
            if (cur != null) {
                val r = cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                Log.i(TAG, "ACTION_CLICK(depth=$depth) = $r")
            } else {
                Log.w(TAG, "❌ 找不到可点击祖先")
            }
            handler.postDelayed({ dumpFocus() }, 2000)
        }, 1800)
    }

    /** 在 SystemUI 窗口里找标题匹配的节点 */
    private fun findNode(svc: AccessibilityService, title: String?): AccessibilityNodeInfo? {
        if (title.isNullOrBlank()) return null
        for (w in svc.windows) {
            val root = w.root ?: continue
            if (root.packageName != "com.android.systemui") continue
            val found = search(root, 0) { n ->
                val t = n.text?.toString().orEmpty()
                val d = n.contentDescription?.toString().orEmpty()
                (t.contains(title) || d.contains(title)) && !d.contains("手气王自动抢红包")
            }
            if (found != null) return found
        }
        return null
    }

    private fun search(
        node: AccessibilityNodeInfo,
        depth: Int,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        if (depth > 25) return null
        if (predicate(node)) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val r = search(child, depth + 1, predicate)
            if (r != null) return r
            child.recycle()
        }
        return null
    }

    private fun dumpTree(node: AccessibilityNodeInfo, depth: Int) {
        if (depth > 18) return
        val text = node.text?.toString().orEmpty()
        val desc = node.contentDescription?.toString().orEmpty()
        if (text.isNotEmpty() || desc.isNotEmpty()) {
            Log.i(TAG, "${"  ".repeat(depth)}[${node.className}] text='$text' desc='$desc' " +
                "clickable=${node.isClickable} bounds=${boundsOf(node)}")
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            dumpTree(child, depth + 1)
            child.recycle()
        }
    }

    /**
     * 取节点在屏幕上的矩形。
     *
     * 不能用 `node.boundsInScreen` 属性写法 —— SDK 里同时存在
     * `getBoundsInScreen()`（API 34 起返回 Rect）与 `getBoundsInScreen(Rect)`（旧版，出参），
     * Kotlin 无法为仅返回值不同的重载合成属性，会报 unresolved。
     */
    private fun boundsOf(node: AccessibilityNodeInfo): Rect {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        return rect
    }
}
