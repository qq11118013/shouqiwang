package com.shouqiwang.app.service

import android.app.Notification
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.shouqiwang.app.App
import com.shouqiwang.app.data.Message
import com.shouqiwang.app.util.AppSettings
import com.shouqiwang.app.util.ServiceStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 微信消息状态栏监听服务。
 *
 * 「通知 + 坐标」抢红包方案：
 * 1. 监听微信红包通知 → 提取 contentIntent
 * 2. 若开启自动抢，发送 contentIntent 打开红包（微信会跳到红包详情/聊天列表）
 * 3. 通知 HongbaoAccessibilityService 按屏幕坐标点击「开」按钮（不依赖被清空的无障碍节点）
 */
class WeChatNotificationService : NotificationListenerService() {

    companion object {
        private const val TAG = "NotifService"
        // 防止同一红包通知短时间内被重复处理
        private var lastRedPacketKey = ""
        private var lastRedPacketTime = 0L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val dao get() = App.instance.database.messageDao()
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        // 只处理微信
        if (sbn.packageName != ServiceStatus.WECHAT_PACKAGE) return

        // ── 双开空间（u999）过滤：必须在一切判断之前 ──
        //
        // 双开微信（XSpace u999）与主微信**同包名** com.tencent.mm，
        // 只有 user id 不同。若这里不先拦掉，遇到「分身里来红包」，
        // 下面的 `[微信红包]`、自动抢等判断会把它当主空间红包处理。
        // 主空间 = user 0，双开 = 999（以 parseUserId 实际解析为准）。
        val userId = parseUserId(sbn)
        Log.i(TAG, "微信通知标题='${sbn.notification?.extras?.getCharSequence(Notification.EXTRA_TITLE)}' key='${sbn.key}' → 解析 user=$userId")
        if (userId != 0) {
            Log.i(TAG, "忽略双开(u$userId)空间的微信通知（不进抢红包流程）")
            return
        }

        val notification = sbn.notification ?: return
        val extras = notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()

        val content = bigText?.takeIf { it.isNotBlank() } ?: text
        val fullText = listOfNotNull(title, content)
            .joinToString(" ")
            .trim()

        if (fullText.isBlank()) return

        // 判断是否为红包通知。
        //
        // ── 为什么不能用「含『红包』二字」来判断（真机踩坑 12-13 19:29）──
        // 群友发纯文字消息「今晚发红包吗」时，微信通知正文就是「木子强: 今晚发红包吗」，
        // 因为含了「红包」两个字，被旧判断 `fullText.contains("红包")` 误判成真红包，
        // 触发了抢红包（用户反馈「纯文字『红包』也会提示」）。
        //
        // 真正的红包通知，微信会强制加一个**专属方括号标签** `[微信红包]`
        // （实测正文：`[微信红包] 恭喜发财，大吉大利` / `木子强: [微信红包] 恭喜发财，大吉大利`），
        // 纯文字消息**绝不会**带这个带方括号的标签。
        //
        // 所以这里只认这个硬标签：通知栏出现「[微信红包]」才触发抢红包，
        // 其余（含纯文字「红包」、「领取红包」等）一律不触发。
        val isRedPacket = fullText.contains("[微信红包]")

        val message = Message(
            title = title,
            content = content ?: "",
            fullText = fullText,
            packageName = sbn.packageName,
            timestamp = System.currentTimeMillis(),
            isRedPacket = isRedPacket
        )

        scope.launch {
            try {
                dao.insert(message)
            } catch (_: Exception) {
                // 忽略插入失败，保证服务不崩溃
            }
        }

        // 红包通知：触发自动抢
        if (isRedPacket && AppSettings.isAutoGrab(this)) {
            handleRedPacket(sbn, title, content)
        }
    }

    /**
     * 检测到红包通知后，交给无障碍服务执行抢红包。
     *
     * ── 打开微信的方式 ──
     * 传的是**通知的标题/正文关键字**，让无障碍服务去「展开通知栏 + 精确点击那一条」。
     *
     * 为什么不直接发 contentIntent：
     * - contentIntent 由微信创建，身份是 com.tencent.mm，不会被 MIUI 的 XSpace 拦；
     *   但 Android 15+ 的 BAL 加固下，调用方没有可见 Activity 时，
     *   系统只创建页面、不把任务栈带到前台（visible=false），
     *   表现为「微信页面在栈里但没打开」，状态机误判后兜底重启 → 反被 XSpace 拦。
     * - 透明 Activity 跳板也被 BAL 拦（translucent Activity 后台启动根本不 onResume）。
     *
     * 点击通知则完全不同：**执行者是通知的创建者（微信自己）**，
     * 天然锁定主空间 u0，既不被 XSpace 拦，也不受 BAL 限制。真机已验证 ACTION_CLICK 返回 true。
     *
     * 另外这里已过滤掉双开(u999)的通知，保证只有主空间的红包会触发抢红包。
     */
    private fun handleRedPacket(sbn: StatusBarNotification, title: String?, text: String?) {
        val key = sbn.key ?: ""
        val now = System.currentTimeMillis()
        // 2 秒内同一条通知不重复处理
        if (key == lastRedPacketKey && now - lastRedPacketTime < 2000) return
        lastRedPacketKey = key
        lastRedPacketTime = now

        // 只处理主空间(u0)的微信通知，忽略双开微信(u999)的通知。
        //
        // 用户 ID 解析：
        // - 首选 sbn.key 的前缀，格式为 "<userId>|<pkg>|<id>|..."，最可靠
        // - 兜底用 UserHandle.hashCode()（AOSP 中该实现确实返回 user identifier）
        val userId = parseUserId(sbn)
        if (userId != 0) {
            Log.i(TAG, "忽略双开(u$userId)空间的红包通知")
            return
        }
        Log.i(TAG, "红包通知来自主空间(u0)")

        Log.i(TAG, "检测到微信红包通知，交给无障碍服务处理（title='$title'）")

        // ── 「快进群，慢点開」延迟语义（用户确认）──
        //
        // 之前的做法是把 delay 作用在「收到通知 → startGrab」整个流程之前：
        // 收到红包后要先干等 delay 秒才开始读通知、进群聊，
        // 用户体感是「红包明明来了，App 却卡着不动」。
        //
        // 现在的语义：收到红包通知后**立刻**读通知、打开微信、进入聊天，
        // 把「抢红包延迟」的等待挪到「真正点開红包按钮」那一刻
        // （见 HongbaoAccessibilityService 的 pendingGrabDelay）。
        // 这样进群最快，而「打开红包」仍严格遵循用户设置的延迟参数。
        val delay = AppSettings.getDelay(this)
        Log.i(TAG, "抢红包延迟参数 = ${delay}ms（作用在「点開」动作前，读通知进群不延迟）")
        // 传入标题/正文关键字，供无障碍服务在通知栏里精确定位这一条
        HongbaoAccessibilityService.startGrab(
            notifyTitle = title,
            notifyText = text,
            grabDelay = delay
        )
    }

    /**
     * 解析通知所属的 Android 用户 ID。
     *
     * StatusBarNotification.key 格式为 "<userId>|<package>|<id>|<tag>|<uid>..."，
     * 首段即真实 user id（主空间=0，双开=999）。
     */
    private fun parseUserId(sbn: StatusBarNotification): Int {
        sbn.key?.substringBefore('|')?.toIntOrNull()?.let { return it }
        return try {
            sbn.user.hashCode()
        } catch (_: Exception) {
            0
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        // 通知被移除时无需处理
    }

    override fun onDestroy() {
        super.onDestroy()
    }
}
