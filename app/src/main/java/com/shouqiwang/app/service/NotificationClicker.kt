package com.shouqiwang.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * 通知栏点击器 —— 用「展开通知栏 + 点击通知」的方式打开微信红包所在聊天。
 *
 * ── 为什么这是唯一可行的打开方式 ──
 * 设备：REDMI K80 / Android 17 / MIUI V816 / 微信 8.0.80。
 * 微信与应用双开（XSpace, user 999）共存，目标是**主空间 u0 的微信**。
 *
 * 实测被否定的三条路：
 *
 * 1. **App 内 startActivity 启动微信** → MIUI 的 XSpaceManagerServiceImpl 拦截，
 *    弹出「选择主微信/双开微信」的 ResolverActivity 后消失，用户看到「没打开主微信」。
 *    用显式组件名 com.tencent.mm.ui.LauncherUI 也一样被拦（实测确认）。
 * 2. **发送通知的 contentIntent** → 由微信创建，身份是 com.tencent.mm，不会被 XSpace 拦，
 *    但 Android 15+ 的 BAL 加固下，调用方没有可见 Activity 时系统只创建页面不带任务栈到前台：
 *        Abort TransitionRecord{...} of invisible launch
 *        balDontBringExistingBackgroundTaskStackToFg: true
 *        realCallingUidHasVisibleActivity: false
 *    试过用透明 Activity 跳板先让 App 进入前台 —— 透明 Activity 同样被 BAL 拦，
 *    而且 translucent Activity 在后台启动时根本不会 onResume。
 * 3. **startActivityAsUser(intent, 0)** → Android 17 上三个重载全部 NoSuchMethodException。
 *
 * ── 本方案为什么可行（真机实测通过）──
 * * `performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)` 返回 true，能展开通知栏；
 * * **SystemUI 的节点树完全可读**（微信会清空自己的节点树，但 SystemUI 不会），
 *   每条通知的标题、正文都能拿到 text 与 boundsInScreen；
 * * 从文本节点向上回溯能拿到可点击祖先（实测 depth=5 的 FrameLayout），
 *   `performAction(ACTION_CLICK)` 返回 true，通知被点击、通知栏收起；
 * * **点击通知时执行者是通知的创建者（微信自己）**，所以：
 *   - 天然锁定 u0 主微信，不会跳到 u999 双开；
 *   - 由系统 UI 代发，不受 BAL 后台启动限制。
 */
class NotificationClicker(private val service: AccessibilityService) {

    private val handler = Handler(Looper.getMainLooper())

    /**
     * 展开通知栏并点击指定的微信通知。
     *
     * @param matchTitle 通知标题的关键字（用于在通知栏里定位到那一条）
     * @param matchText  通知正文的关键字（辅助匹配）
     * @param onDone      点击完成后的回调（参数为是否成功）
     */
    fun clickRedPacketNotification(
        matchTitle: String?,
        matchText: String?,
        onDone: (Boolean) -> Unit
    ) {
        val opened = try {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
        } catch (e: Exception) {
            Log.e(TAG, "展开通知栏异常", e)
            false
        }
        Log.i(TAG, "展开通知栏 = $opened")
        if (!opened) {
            onDone(false)
            return
        }

        // 等通知栏动画完成
        handler.postDelayed({
            val node = findNotificationNode(matchTitle, matchText)
            if (node == null) {
                Log.w(TAG, "❌ 通知栏里没找到目标通知（title=$matchTitle text=$matchText）")
                // ⚠️ 找不到通知时**不按返回键**。
                //
                // 真机踩坑：这里原来会 collapseShade()（按 BACK 收通知栏），
                // 但 BACK 是「盲按返回」——如果通知栏没真正展开、或已自动收起，
                // 这一下返回就作用到底下的微信页面上，把群聊退到消息列表、
                // 甚至退到系统桌面。用户看到的就是「返回无穷无尽」。
                //
                // 正确做法：点通知成功时系统会**自动收起通知栏**，不需要手动 BACK；
                // 找不到通知时更不该乱按返回。直接结束本轮、让通知栏自然处理即可。
                onDone(false)
                return@postDelayed
            }

            val label = node.text?.toString() ?: node.contentDescription?.toString().orEmpty()
            Log.i(TAG, "找到通知节点: '$label'")

            // 向上回溯到可点击祖先
            val clickNode = findClickableAncestor(node)
            var clicked = false
            if (clickNode != null) {
                clicked = try {
                    clickNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                } catch (e: Exception) {
                    Log.w(TAG, "ACTION_CLICK 异常", e)
                    false
                }
                Log.i(TAG, "ACTION_CLICK(可点击祖先) = $clicked")
            } else {
                Log.w(TAG, "找不到可点击祖先，退化为坐标点击")
            }

            if (!clicked) {
                // 退化：坐标点击（真实微信通知没有 contentIntent 时也会走这条路）
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val cx = (rect.left + rect.right) / 2f
                val cy = (rect.top + rect.bottom) / 2f
                clicked = tapAt(cx, cy)
                Log.i(TAG, "坐标点击 ($cx, $cy) = $clicked")
            }

            onDone(clicked)
        }, 1500)
    }

    // ─────────────────────────── 内部实现 ───────────────────────────

    /**
     * 从文本节点向上回溯，找到第一个可点击的祖先。
     *
     * SystemUI 的通知条目结构大致是：
     *     ViewGroup(通知分组, desc="微信")
     *       └ FrameLayout(通知容器, clickable=true)   ← 这个才是能点的
     *           └ FrameLayout(行)
     *               └ TextView(标题, "微信红包")     ← 起点
     *
     * 实测 depth=5 就能拿到可点击祖先，但不同 MIUI 版本深度不同，
     * 所以这里放宽到 12 层，并且每层都检查 clickable。
     */
    private fun findClickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 12) {
            if (current.isClickable) {
                Log.i(TAG, "找到可点击祖先 depth=$depth class=${current.className}")
                return current
            }
            current = try {
                current.parent
            } catch (e: Exception) {
                null
            }
            depth++
        }
        return null
    }

    /**
     * 在通知栏的所有窗口里找目标通知的文本节点。
     *
     * 匹配策略（从强到弱）：
     * 1. 标题文本同时命中 title 与 text 关键字
     * 2. 只命中 title 关键字
     * 3. 只命中 text 关键字
     *
     * 排除无障碍服务自身的浮层（它的 contentDescription 含 App 名）。
     */
    private fun findNotificationNode(matchTitle: String?, matchText: String?): AccessibilityNodeInfo? {
        val windows: List<AccessibilityWindowInfo> = service.windows
        var titleHit: AccessibilityNodeInfo? = null
        var textHit: AccessibilityNodeInfo? = null

        for (w in windows) {
            val root = w.root ?: continue
            // 只在通知栏（SystemUI）里找
            if (root.packageName != SYSTEM_UI_PACKAGE) continue

            // 广度优先遍历所有节点
            val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
            queue.addLast(Pair(root, 0))
            while (queue.isNotEmpty()) {
                val (node, depth) = queue.removeFirst()
                if (depth > 25) {
                    node.recycle()
                    continue
                }
                val text = node.text?.toString().orEmpty()
                val desc = node.contentDescription?.toString().orEmpty()

                // 排除自身浮层
                if (desc.contains(SELF_FLOATING_DESC)) {
                    node.recycle()
                    continue
                }

                val titleMatch = !matchTitle.isNullOrBlank() &&
                        (text.contains(matchTitle) || desc.contains(matchTitle))
                val textMatch = !matchText.isNullOrBlank() &&
                        (text.contains(matchText) || desc.contains(matchText))

                if (titleMatch && textMatch && titleHit == null) {
                    titleHit = node
                    break
                }
                if (titleMatch && titleHit == null) titleHit = node
                if (textMatch && textHit == null) textHit = node

                for (i in 0 until node.childCount) {
                    val child = node.getChild(i) ?: continue
                    queue.addLast(Pair(child, depth + 1))
                }
            }
            if (titleHit != null) break
        }

        return titleHit ?: textHit
    }

    /** 坐标点击 */
    private fun tapAt(x: Float, y: Float): Boolean {
        return try {
            val path = Path().apply { moveTo(x, y) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 80))
                .build()
            service.dispatchGesture(gesture, null, null)
        } catch (e: Exception) {
            Log.e(TAG, "坐标点击失败", e)
            false
        }
    }

    companion object {
        private const val TAG = "NotifClicker"

        /** 系统 UI 包名（通知栏宿主） */
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"

        /** 自身无障碍浮层的 contentDescription 关键字（用于排除） */
        private const val SELF_FLOATING_DESC = "手气王自动抢红包"
    }
}
