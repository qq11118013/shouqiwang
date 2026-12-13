package com.shouqiwang.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.ScreenshotResult
import android.accessibilityservice.AccessibilityService.TakeScreenshotCallback
import android.accessibilityservice.GestureDescription
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import com.shouqiwang.app.util.AppSettings
import com.shouqiwang.app.util.ServiceStatus
import com.shouqiwang.app.util.SoundPlayer
import com.shouqiwang.app.vision.PixelFinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 无障碍服务：全自动抢微信红包。
 *
 * ── 真机实测结论（REDMI K80 / Android 17 / 微信 8.0.80）──
 * 1. 微信 8.0.80 对第三方无障碍服务**完全清空节点树**：
 *    uiautomator dump 只剩一个空节点，rootInActiveWindow 的 className 也是 null。
 *    所以不能「读节点 → 点击」，改为「无障碍截图 + 像素识别 + dispatchGesture 坐标点击」。
 * 2. `rootInActiveWindow.packageName` **仍然可靠**，可用于判断「是否在微信前台」。
 * 3. `AccessibilityEvent.className` 在窗口状态事件里能给出 Activity 名
 *    （com.tencent.mm.ui.LauncherUI 等），但只在 Activity 真正切换时派发，
 *    服务自己 startActivity 启动微信时不保证送达，因此只作辅助。
 * 4. MIUI 的应用双开会拦截 `getLaunchIntentForPackage()` 的 MAIN/LAUNCHER 隐式 Intent，
 *    弹出 XSpaceResolveActivity 让用户选「主微信/双开微信」→ 表现为「没打开主微信」。
 *    必须用**显式组件名** com.tencent.mm.ui.LauncherUI 启动。
 * 5. 微信 8.0.80 用同一个 LauncherUI 承载消息列表和聊天页，用像素特征区分。
 *
 * ── 完整链路 ──
 * 通知(红包) → 打开主微信 → 定位红包会话 → 进入聊天 → 定位可抢红包卡片
 * → 进入待拆详情页 → 点击「開」→ 识别到结果页 → 关闭结果页回到群聊（继续批量抢）
 */
class HongbaoAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "HongbaoService"

        /** 自动抢红包主循环最大尝试次数 */
        private const val MAX_ATTEMPTS = 24

        /**
         * 批量抢时，聊天页连续多少轮扫不到未领红包才判定「群里抢完了」。
         *
         * 取 3：结果页关闭、回群聊的动画会产生短暂空窗，
         * 连续 3 轮（约 3 秒）都扫不到，才认为真的没有了。
         */
        private const val MAX_EMPTY_ROUNDS = 3

        /**
         * 判定「微信未就绪」时，先空等多少轮再重新启动微信。
         *
         * 原因：微信 8.0.80 在页面切换动画期间 rootInActiveWindow 会返回 null，
         * 若此时立刻重新 startActivity，会把刚打开的微信顶掉，形成死循环。
         */
        private const val WAIT_ROUNDS_BEFORE_RELAUNCH = 4

        /**
         * 批量抢模式下，「微信不可见」需要连续这么多轮才判定为真正不可见。
         *
         * 单轮「不可见」常是误判（静止时微信不派发事件 + 截图重试 2500ms
         * 超过 WE_CHAT_EVENT_FRESH_MS=1500ms），连续多轮才算数，
         * 避免误放弃正在进行的批量抢。
         */
        private const val MAX_INVISIBLE_ROUNDS = 4

        /**
         * 「最近收到过微信事件」的有效期（毫秒）。
         *
         * 微信在前台时会持续派发无障碍事件（实测每 100ms~1s 一个），
         * 即使通知栏盖住它也一样 —— 事件不受窗口可见性影响。
         * 取 1500ms 是为了容忍偶尔的静默（页面切换动画期间可能短暂没事件）。
         */
        private const val WE_CHAT_EVENT_FRESH_MS = 1500L

        /**
         * 「微信事件新鲜度」的宽松上限（毫秒）。
         *
         * 仅作为 [isMainSpaceWeChatForeground] 判据 2 的兜底：
         * 当 rootInActiveWindow 为 null（页面切换动画中）时，
         * 事件稍微变旧但 currentClass 仍指向微信页面，仍认为微信在前台。
         *
         * ⚠️ 注意：真正的「是否切走桌面」现在由判据 0 的 rootInActiveWindow.packageName
         * 实时决定，不再依赖这里的时间上限。此阈值只在切换动画的短暂 null 窗口生效。
         */
        private const val WE_CHAT_STALE_MS = 30000L

        /**
         * 微信启动宽限期（毫秒）。
         *
         * 点开通知后，微信冷启动到聊天页真正出现，实测最长约 9 秒
         * （14:56:17 点通知 → 14:56:29 进入聊天页）。
         * 这段时间微信在无障碍层面完全「不可见」，
         * 所以必须无条件等待，不能去重新点通知。
         *
         * 取 12 秒留足余量；超过后如果还没检测到微信，才走重新点通知的兜底。
         */
        private const val WECHAT_START_GRACE_MS = 12000L

        /** 主空间（主微信）的 Android user id */
        private const val MAIN_USER_ID = 0

        /**
         * 「主动扫描当前群」的守望循环周期（毫秒）。
         *
         * App 会周期性截图，若当前停在某个聊天页、且屏幕上有未领红包卡片，
         * 就自动点开抢掉（不依赖红包通知）。周期取 600ms：快速轮询「是否该干活」。
         *
         * ⚠️ 但两次**截图**之间必须间隔 [MIN_SCREENSHOT_INTERVAL_MS]，
         * 由 lastActiveScanScreenshotTime 节流，否则撞无障碍截图 code=3。
         * 所以这里的周期只管「检查得勤快」，真正的截图频率受系统限制。
         */
        private const val ACTIVE_SCAN_INTERVAL_MS = 600L

        /**
         * 两次无障碍截图之间的最小间隔（毫秒）。
         *
         * 真机实测（REDMI K80 / HyperOS）：无障碍截图最小间隔 > 1.7s，
         * 1.7s 仍返回 code=3（ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT）。
         * 取 2500ms 是稳定不撞限制的安全值（与结果页读金额用的间隔一致）。
         */
        private const val MIN_SCREENSHOT_INTERVAL_MS = 2500L

        /** 当前服务实例（供通知服务静态调用） */
        @Volatile
        var instance: HongbaoAccessibilityService? = null
            private set

        /** 供通知服务调用：开始自动抢红包。
         *
         * ── 「快进群，慢点開」延迟语义 ──
         *
         * @param notifyTitle   通知标题关键字，用于在通知栏里精确定位那一条
         * @param notifyText    通知正文关键字
         * @param grabDelay     抢红包延迟（毫秒）。作用在「真正点開红包按钮」那一刻，
         *                      而不是读通知/进群之前。收到通知后读通知、打开微信、
         *                      进入聊天都**不延迟**，只有点「開」这个动作前才等这段延迟。
         */
        @JvmStatic
        @JvmOverloads
        fun startGrab(
            notifyTitle: String? = null,
            notifyText: String? = null,
            grabDelay: Long = 0L
        ) {
            val svc = instance ?: return
            // ── 单例守卫 + 「新通知抢占」 ──
            //
            // 场景一：没有任何任务在跑 → 直接开抢。
            //
            // 场景二：已有任务在跑，分两种情况：
            //   1) huntingForMore = true（批量抢，正在群聊里逐个扫未领红包）。
            //      ⚠️ 这是本次「状态栏收到红包 10 秒还不抢」的真正根因：
            //      用户在群里「主动扫描」进了批量抢，但批量抢进入「连续空窗
            //      → 上滑找红包」的空转循环，grabbingInProgress 一直占着锁。
            //      这时真正的**新红包通知**到达，却被 `return` 直接吞掉，
            //      而空转的批量抢又永远抢不到 → 用户眼看新红包进状态栏却没人抢。
            //      修复：新通知到来的优先级高于「空转的批量抢」——
            //      立刻打断批量抢，用新通知重新走 doStartGrab（点通知进群最快）。
            //   2) huntingForMore = false（正在处理一条通知驱动的抢红包）。
            //      这个阶段来的通知大概率是同一红包的重复推送，
            //      保持原样忽略，避免反复下拉状态栏。
            if (svc.grabbingInProgress) {
                if (svc.huntingForMore) {
                    Log.i(TAG, "检测到新红包通知，打断空转的批量抢，改用通知抢（title='$notifyTitle'）")
                    svc.huntingForMore = false
                    // 不 return，往下走，用新通知重新 startGrab
                } else {
                    Log.i(TAG, "已有抢红包任务在进行中，忽略本条重复通知（title='$notifyTitle'）")
                    return
                }
            }
            svc.grabbingInProgress = true
            svc.pendingNotifyTitle = notifyTitle
            svc.pendingNotifyText = notifyText
            svc.pendingGrabDelay = grabDelay
            svc.doStartGrab()
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 通知栏点击器：打开微信红包所在聊天 */
    private val notifClicker by lazy { NotificationClicker(this) }

    /** 最近一次窗口状态事件里的类名（辅助判据） */
    @Volatile
    private var currentClass: String? = null

    /** 本次要点击的通知的标题/正文关键字（用于在通知栏里精确定位） */
    @Volatile
    private var pendingNotifyTitle: String? = null
    @Volatile
    private var pendingNotifyText: String? = null

    /**
     * 本次任务的「抢红包延迟」（毫秒），作用在「点開红包按钮」那一刻。
     *
     * ── 「快进群，慢点開」语义 ──
     * 来自通知服务的 delay 参数不再拦在进群之前，而是存到这里，
     * 由 [autoGrabLoop] 在识别到「開」按钮、真正点開前等待。
     * 读取通知、打开微信、进入聊天都不受它影响，做到「进群快」；
     * 只有点「開」这个动作前才等它，做到「開」遵循用户设置的延迟。
     */
    @Volatile
    private var pendingGrabDelay: Long = 0L

    /**
     * 本轮抢红包任务是否正在进行中。
     *
     * ⚠️ 这是防止「反复下拉状态栏」的**全局单例守卫**。
     *
     * 真机症状：同一个群红包，微信会陆续推**多条通知**
     * （先推"XX 发了红包"，几秒后又合并成"[2条]XXX..."），
     * 每条通知的 sbn.key 都不同、间隔也可能超过 2 秒，
     * 于是每条通知都会触发一次 startGrab → 各自展开一次通知栏 → 反复下拉。
     *
     * 有了这把锁：任务进行期间（从点开通知到读金额、关页面结束），
     * 再来的新通知直接忽略，绝不再展开一次通知栏。
     */
    @Volatile
    private var grabbingInProgress = false

    /**
     * 任务代次号（generation）。
     *
     * 每次「真正开一轮新抢」时 +1：
     * - doStartGrab（通知驱动）
     * - scanAndGrabOnce 启动批量抢（主动扫描驱动）
     *
     * 作用：autoGrabLoop 内部通过 scheduleNext 用 postDelayed 排了下一轮回调。
     * 当一轮新抢「抢占」了旧批量抢时，旧批量抢已经排队的回调仍会触发，
     * 若不校验代次就会跟新任务打架。有了代次号，autoGrabLoop 每次进来先检查
     * 「自己发起时的代次」==「当前代次」，不相等说明已被抢占，立即退出。
     */
    @Volatile
    private var generation = 0

    /** 连续判定「微信未就绪」的轮数，用于避免过早重新启动把微信顶掉 */
    private var launchAttempts = 0

    /**
     * 是否正在「批量抢」：抢完当前红包后继续扫描聊天页里其它未领红包。
     *
     * 一次通知只触发一次抢红包任务，但一个群里可能同时有多个未领红包。
     * 抢完一个、关闭结果页回到群聊后，若群里还有未领红包（饱和橙红卡片），
     * 就继续找下一个点开领取，直到扫不到为止。
     */
    @Volatile
    private var huntingForMore = false

    /**
     * 聊天页连续「扫不到未领红包」的轮数。
     *
     * 用于判断批量抢何时真正结束：
     * 连续 [MAX_EMPTY_ROUNDS] 轮都找不到未领红包，
     * 才释放单例守卫、结束任务。中间偶尔一两次扫不到（动画/截图失败）不计入。
     */
    private var consecutiveEmptyRounds = 0

    /**
     * 主动扫描（scanAndGrabOnce）发现红包时缓存的「第一帧卡片坐标」。
     *
     * ── 为什么需要 ──
     * 主动扫描在 scanAndGrabOnce 里已经截过一张图、算出了卡片坐标，
     * 紧接着启动批量抢 autoGrabLoop(0)。但 autoGrabLoop 第一轮又要截图，
     * 而两次截图间隔 < 2500ms（MIN_SCREENSHOT_INTERVAL_MS），
     * 必然撞 code=3（ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT），
     * 导致「第 1 轮截图失败 → 等 2.5s 重试」，白白拖慢，还可能在这 2.5s 里
     * 被误判「微信不可见」放弃整轮。
     *
     * 所以：把第一帧已算好的卡片坐标缓存起来，让 autoGrabLoop 第一轮
     * 直接复用坐标点击第一个红包，完全跳过截图 —— 既快又稳。
     */
    private var preScannedCards: List<PixelFinder.RedPacketCard>? = null
    /** preScannedCards 的截图时刻（用于判断缓存是否已过期） */
    private var preScannedCardsTime = 0L

    /**
     * 批量抢过程中「连续判定微信不可见」的轮数。
     *
     * ── 为什么需要 ──
     * 真实场景：用户静止停在群里不动时，微信可能长时间不派发无障碍事件，
     * 而 isMainSpaceWeChatForeground 路径 1 依赖「最近 WE_CHAT_EVENT_FRESH_MS(1500ms)
     * 内收到过微信事件」。批量抢截图失败重试要等 2500ms > 1500ms，
     * 于是下一轮往往被误判「微信不可见」→ 放弃整轮批量抢（用户看到「没抢」）。
     *
     * 修复：批量抢模式下，「不可见」不能一票否决，要**连续多次**才算数。
     * 只有连续 [MAX_INVISIBLE_ROUNDS] 轮都判定不可见，才真正放弃。
     */
    private var consecutiveInvisibleRounds = 0

    /**
     * 本次任务已经展开过几次通知栏。
     *
     * ── 为什么需要这个护栏 ──
     * 微信冷启动可能要好几秒（真机实测从点通知到聊天页出现约 9 秒），
     * 这段时间里状态机会连续判定「微信未在前台」。
     * 如果每一轮都重新点一次通知，用户就会看到手机**反复下拉状态栏**。
     *
     * 规则：
     * - 点击**成功**过 → 通知已被消费，再点也找不到，**绝不再点**（见 shadeClickSucceeded）；
     * - 点击**失败** → 可能是动画没结束，最多再试 2 次。
     */
    private var shadeClickCount = 0

    /**
     * 本次任务是否已经成功点开过通知。
     *
     * ⚠️ 这是防止「反复下拉状态栏」的关键开关：
     * 通知一旦被点开消费掉，状态机再怎么重试也找不到它，
     * 每重试一次就白白下拉一次状态栏 —— 用户看到的正是这个现象。
     * 所以点成功过就**永远不再点通知**，只耐心等微信把页面渲染出来。
     */
    private var shadeClickSucceeded = false

    /**
     * 最近一次收到微信无障碍事件的时刻（elapsedRealtime 基准）。
     *
     * 这是判断「微信在前台」最可靠的信号 —— 见 isMainSpaceWeChatForeground()。
     */
    @Volatile
    private var lastWeChatEventTime = 0L

    /**
     * 「点开通知、微信开始启动」的时刻（elapsedRealtime 基准）。
     *
     * 在 [WECHAT_START_GRACE_MS] 宽限期内，状态机无条件等待，
     * 绝不重新点通知 —— 否则用户会看到手机反复下拉状态栏。
     * 真机实测这段窗口期长达 9 秒。
     */
    @Volatile
    private var weChatLaunchTime = 0L

    /**
     * 「主动扫描当前群」守望循环是否在运行。
     *
     * 当用户停留在某个聊天页时，App 周期性截图扫未领红包卡片，
     * 扫到就自动抢（不依赖红包通知）。这是与「通知驱动」并列的第二条触发路径。
     */
    @Volatile
    private var activeScanRunning = false

    /**
     * 上一次主动扫描截图的时刻（elapsedRealtime 基准）。
     *
     * 无障碍截图有系统最小间隔限制（这台 REDMI K80 实测 > 1.7s，稳在 2.5s）。
     * 用这个时间戳做节流：两次截图间隔不足 [MIN_SCREENSHOT_INTERVAL_MS] 就跳过，
     * 否则会返回 code=3（ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT）——截图白失败。
     */
    @Volatile
    private var lastActiveScanScreenshotTime = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "无障碍服务已连接")
        // 启动「主动扫描当前群」守望循环
        startActiveScanLoop()
    }

    override fun onDestroy() {
        activeScanRunning = false
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        activeScanRunning = false
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    // ═══════════════════════ 事件入口 ═══════════════════════

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName ?: return
        if (pkg != ServiceStatus.WECHAT_PACKAGE) return
        // 记录「最近一次收到微信事件」的时刻 —— 这是最可靠的前台判据，
        // 详见 isMainSpaceWeChatForeground() 的说明。
        lastWeChatEventTime = SystemClock.elapsedRealtime()

        // ── 事件驱动即时扫描（让「进群立刻抢」更快）──
        //
        // 用户点进群、切换页面时，微信会派发「窗口状态变化」事件。
        // 抓住这个时机立即补一次扫描，而不是干等守望循环的下一个轮询周期，
        // 把「进群 → 开抢」的感知延迟压到最短。
        // 截图节流由 scanAndGrabOnce 内部处理（safe）。
        if (event.eventType and AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED != 0) {
            scope.launch { scanAndGrabOnce() }
        }

        val cls = event.className?.toString()
        if (cls == null || cls == currentClass) return

        // ── 只认微信自己的 Activity 名 ──
        //
        // 微信 8.0.80 在页面里也会派发大量视图级事件（TextView / LinearLayout 等），
        // 它们会把 Activity 名冲掉，导致状态机认不出「在待拆页」还是「在结果页」。
        // 所以：Activity 名优先，一旦拿到就不再被视图类覆盖。
        //
        // 判据：类名以「com.tencent.mm」开头 + 含大写「UI」或「Activity」，
        // 排除 dialog 弹窗（u3 / k2 之类）—— 它们是遮罩弹窗，不是页面主体。
        val isActivity = cls.startsWith("com.tencent.mm") &&
                (cls.contains(".ui.") || cls.contains("Activity")) &&
                !cls.contains("dialog")
        if (isActivity) {
            if (cls != currentClass) {
                Log.i(TAG, "微信窗口 → $cls")
                currentClass = cls
            }
            return
        }
        // 视图类事件只记录日志，不覆盖 currentClass
        Log.i(TAG, "微信视图事件 → $cls")
    }

    override fun onInterrupt() {
        // 无需处理
    }

    /**
     * 判断当前前台是否是**主空间 u0** 的微信。
     *
     * ── 真机实测的关键发现 ──
     * 设备上同时存在主微信(u0_a305)和应用双开微信(u999_a305)，
     * 两者包名都是 com.tencent.mm，MIUI 把 u999 的界面也画在 u0 的 display 上。
     *
     * 实测对照：
     * - u0 主微信在前台 → 无障碍能看到 `win id=4085 pkg=com.tencent.mm`（focused=true）
     * - u999 双开微信在前台 → 无障碍**完全看不到微信窗口**（只看到 systemui + 桌面）
     *
     * 原因是无障碍服务运行在 u0，MIUI 的 XSpace 只把 u999 的窗口渲染到 display 上，
     * 但不把它注册进 u0 的无障碍窗口列表。
     *
     * 因此「微信事件来自 u0」这件事本身就是权威判据，不需要额外的 user 判定。
     * 这也解释了旧方案为什么会跑到 u999：
     * 那是 contentIntent 被 MIUI 的双开解析器路由到 u999 导致的，
     * 而「点击 u0 的通知」不会有这个问题 —— 点击的执行者就是 u0 的微信。
     *
     * ── ⚠️ 通知栏遮挡问题（本轮修复，两轮实测）──
     *
     * 真机症状：通知点击明明成功了，状态机却连续 5 轮报「微信尚未就绪」，
     * 然后触发兜底「重新点击通知」，用户看到手机**反复下拉状态栏**。
     *
     * 试过的判据都不行：
     * 1. `rootInActiveWindow.packageName` → 通知栏展开时返回 **systemui**，
     *    判据直接失效（15:32:36 fgcheck 实测）。
     * 2. 遍历 `windows` 找微信窗口 → 通知栏展开后**微信窗口整个从列表消失**，
     *    只剩 systemui 一个窗口（15:32:36 fgcheck 实测）。
     * 3. 「最近收到微信事件」→ 通知栏展开期间微信**停止派发事件**
     *    （实测最后一个事件在 15:39:33，探针 15:39:36 时已超时）。
     *
     * 根本原因：**通知栏展开 + 微信冷启动期间，微信本来就不该被判定为「在前台」**。
     * 正确做法是这段时间**耐心等待**，而不是反复点通知。
     * 所以真正的前台判据在 [autoGrabLoop] 里 —— 那里加了启动宽限期。
     *
     * 这里的判据只作为「微信确实已经起来了」的**肯定信号**，
     * 不再用来做「微信没起来」的否定判断。
     */
    private fun isMainSpaceWeChatForeground(): Boolean {
        // ── 判据 0（最权威）：实时查询当前焦点窗口的包名 ──
        //
        // 真机踩坑（12-13 19:18）：用户静静停在聊天页时，微信**不派发任何事件**，
        // 事件新鲜度（判据 1/2）会随时间流逝全部失效，导致时长一超（原先
        // WE_CHAT_STALE_MS=30s）就被误判「微信不在前台」→ 守望循环静默跳过不抢。
        //
        // 而 rootInActiveWindow.packageName 是**实时向系统查询**「当前焦点窗口
        // 属于哪个应用」，完全不依赖事件是否派发：
        // - 聊天页静止 1 小时 → packageName 仍是 com.tencent.mm → 正确判「在前台」；
        // - 切回桌面/别的 App → packageName 立刻变成 launcher / 其他包 → 正确判「切走」；
        // - 页面切换动画中 → 可能短暂为 null → 回退到下面的判据 1/2 兜底。
        //
        // 之前放弃它是因为「通知栏展开时返回 systemui」，但那属于微信冷启动期，
        // autoGrabLoop 已用 WECHAT_START_GRACE_MS 宽限期单独处理，无需前台判据兜底。
        val rootPkg = rootInActiveWindow?.packageName?.toString()
        if (rootPkg != null) {
            if (rootPkg == ServiceStatus.WECHAT_PACKAGE) return true
            // 明确是别的应用（桌面/第三方 App/systemui）→ 微信必不在前台
            return false
        }

        // ── 判据 1/2（兜底，仅在 rootInActiveWindow 为 null，即切换动画时生效）──
        val last = lastWeChatEventTime
        if (last > 0L) {
            val age = SystemClock.elapsedRealtime() - last
            // 判据 1：事件很新鲜 → 微信必在前台
            if (age <= WE_CHAT_EVENT_FRESH_MS) {
                return true
            }
            // 判据 2：事件稍久，但 currentClass 仍指向微信页面 → 微信静止仍在前台
            if (age <= WE_CHAT_STALE_MS && currentClassIsWeChatPage()) {
                return true
            }
        }
        return false
    }

    /**
     * 判断 currentClass 是否指向一个「微信聊天/红包相关页面」。
     *
     * 这些类名在聊天页、待拆红包页、结果页、消息列表页会出现，
     * 是「用户正停留在微信内部、抢红包链路所在的页面」的可靠信号。
     */
    private fun currentClassIsWeChatPage(): Boolean {
        val cls = currentClass ?: return false
        return cls.startsWith("com.tencent.mm") &&
            (cls.contains("Chatting") || cls.contains("chatting") ||
             cls.contains("LauncherUI") ||
             cls.contains("LuckyMoney"))
    }

    /**
     * 判断 currentClass 是否指向「红包详情/结果页」（待拆页、领取结果页等）。
     *
     * 这些页面是抢红包链路的终点：点開后进入的结果页，或还没点開的待拆页。
     * 当状态机在这些页面上「扫不到任何红包元素」（识别失效）时，
     * 应该主动按返回键退回群聊，而不是干等收工卡在原地。
     */
    private fun currentClassIsLuckyMoneyPage(): Boolean {
        val cls = currentClass ?: return false
        return cls.startsWith("com.tencent.mm") && cls.contains("LuckyMoney")
    }


    /** 供 debug 探针调用：验证「通知栏展开时微信是否仍被判为在前台」 */
    fun isWeChatForegroundForDebug(): Boolean = isMainSpaceWeChatForeground()

    // ═══════════════════════ 主流程 ═══════════════════════

    /**
     * 启动「主动扫描当前群」守望循环。
     *
     * ── 为什么需要这条路径 ──
     * 之前的抢红包是「通知驱动」的：只有收到微信红包通知才会触发。
     * 但如果用户**手动点进某个群**（没有新通知），群里明明还有未领红包，
     * App 就不会有任何动作。用户反馈「还有没领的红包也没自动领」就是这个场景。
     *
     * 这条路径让 App 在用户停留在聊天页时，周期性截图扫未领红包卡片，
     * 扫到就自动点开领取 —— 不依赖通知。
     */
    private fun startActiveScanLoop() {
        if (activeScanRunning) return
        activeScanRunning = true
        Log.i(TAG, "启动「主动扫描当前群」守望循环（周期 ${ACTIVE_SCAN_INTERVAL_MS}ms）")
        scope.launch { activeScanTick() }
    }

    /**
     * 主动扫描的一次心跳（在 IO 线程跑）。
     *
     * 逻辑：
     * 1. 若已有抢红包任务在进行（通知驱动或上一轮主动抢）→ 本周期跳过；
     * 2. 若自动抢开关没开 → 跳过；
     * 3. 若微信不在前台 → 跳过；
     * 4. 截图 → 扫未领红包卡片；
     * 5. 扫到了 → 说明正在聊天页且群里还有未领红包 → 启动一轮批量抢；
     * 6. 没扫到 → 回到睡眠，等下一周期。
     */
    private suspend fun activeScanTick() {
        while (activeScanRunning) {
            try {
                // ── 修复「屏幕乱滑」：空闲态不再主动截图 ──
                //
                // 之前这里在空闲时每 2500ms 截图扫一次未领红包，
                // 无障碍截图（takeScreenshot）在小米 HyperOS 上会引发屏幕闪烁，
                // 用户看到「屏幕自己乱动 / 乱滑」，体验很差。
                //
                // 「主动扫描」的触发点已改为**事件驱动**：
                // onAccessibilityEvent 收到 TYPE_WINDOW_STATE_CHANGED
                // （用户点进群、翻页、切页面）时，会立即调 scanAndGrabOnce 补扫一次，
                // 已经覆盖了「进群立刻抢」的需求，不必再靠空闲轮询截图。
                //
                // 所以这里只剩一个职责：批量抢进行中（huntingForMore）时，
                // 若上一轮已收工、但群里可能还有红包，本循环不再重复截图，
                // 交给 autoGrabLoop 自身的调度；空闲态就纯 sleep，等事件驱动。
                kotlinx.coroutines.delay(ACTIVE_SCAN_INTERVAL_MS)
            } catch (e: Exception) {
                Log.e(TAG, "主动扫描心跳异常", e)
                kotlinx.coroutines.delay(ACTIVE_SCAN_INTERVAL_MS)
            }
        }
    }

    /**
     * 主动扫描一次：截图 → 扫未领红包卡片 → 有就启动批量抢。
     *
     * 供守望循环和「窗口变化事件」两条路径共用。
     * 内部已做截图节流：距离上次截图不足 [MIN_SCREENSHOT_INTERVAL_MS] 时直接返回。
     */
    private fun scanAndGrabOnce() {
        // ── 守卫：已有抢红包任务、开关未开、微信不在前台，都不扫 ──
        if (grabbingInProgress) return
        if (!AppSettings.isAutoGrab(this)) return
        if (!isMainSpaceWeChatForeground()) return

        val now = SystemClock.elapsedRealtime()
        val sinceLast = now - lastActiveScanScreenshotTime
        if (lastActiveScanScreenshotTime != 0L && sinceLast < MIN_SCREENSHOT_INTERVAL_MS) {
            return
        }

        val bitmap = tryTakeScreenshot() ?: return
        lastActiveScanScreenshotTime = SystemClock.elapsedRealtime()
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val cards = PixelFinder.findRedPacketCards(
            pixels, bitmap.width, bitmap.height, onlyAvailable = true
        )
        bitmap.recycle()

        // 过滤自己发的红包（若开关开启）
        val grabCards = filterSelfCards(cards)
        if (grabCards.isEmpty()) {
            // 屏幕上只有自己发的红包（或没有红包）→ 继续守望
            return
        }

        // ── 扫到了未领红包：启动一轮批量抢 ──
        //
        // ⚠️ 关键：此时人已经在聊天页里了，**不能走 doStartGrab**
        // （它会去点通知、展开通知栏）。直接进入 autoGrabLoop，
        // 让状态机优先扫这些卡片 → 点开 → 领取 → 关页 → 继续扫。
        Log.i(TAG, "主动扫描：发现 ${grabCards.size} 个未领红包，启动批量抢")
        generation++  // 新一轮批量抢代次
        grabbingInProgress = true
        huntingForMore = true
        consecutiveEmptyRounds = 0
        consecutiveInvisibleRounds = 0
        // ── 缓存第一帧卡片坐标，供 autoGrabLoop 第一轮直接复用点击 ──
        // 避免第一轮又截图撞 code=3（间隔 < 2500ms）。
        preScannedCards = grabCards
        preScannedCardsTime = SystemClock.elapsedRealtime()
        // 复用 autoGrabLoop 抢这波红包。
        // autoGrabLoop 内部用 handler.postDelayed 异步调度后续轮次，
        // 直接调用它（当前已在 IO 线程）即可，不会阻塞守望心跳。
        autoGrabLoop(0)
    }

    /**
     * 收到红包通知后执行抢红包。
     *
     * ── 打开微信的方式：通知栏点击 ──
     *
     * 实测（REDMI K80 / Android 17 / MIUI V816 / 微信 8.0.80）：
     * App 内直接 startActivity 启动微信会被 MIUI 的 XSpace 双开解析器拦截，
     * 弹「选择主微信/双开微信」后消失 → 用户看到「没打开主微信」；
     * 发通知的 contentIntent 又会被 Android 15+ 的 BAL 加固拦成
     * 「只创建不带到前台」（transparent 跳板也被 BAL 拦，translucent Activity
     * 在后台启动时根本不会 onResume）；
     * startActivityAsUser 在 Android 17 上三个重载全部 NoSuchMethodException。
     *
     * 唯一可行且已实测通过的方式是：**展开通知栏 → 精确定位那条通知 → 点击它**。
     * 点击时执行者是通知的创建者（微信自己），所以天然锁定主空间 u0，
     * 既不被 XSpace 拦，也不受 BAL 限制。
     */
    private fun doStartGrab() {
        generation++  // 新任务代次，作废旧批量抢排队的回调
        currentClass = null
        launchAttempts = 0
        shadeClickCount = 0
        shadeClickSucceeded = false
        weChatLaunchTime = 0L
        // 重置「批量抢」状态：一次通知触发的新任务，从第一个红包开始
        huntingForMore = false
        consecutiveEmptyRounds = 0
        consecutiveInvisibleRounds = 0
        preScannedCards = null

        val title = pendingNotifyTitle
        val text = pendingNotifyText
        // 注意：**不清空** pendingNotifyTitle/pendingNotifyText ——
        // 状态机兜底重试（焦点跑错空间、微信没打开）时还要用它们重新定位通知。

        Log.i(TAG, "开始抢红包（通知标题='$title' 正文='$text'）")

        // ── 抢红包提示音：收到红包通知这一刻就播 ──
        //
        // 这是「检测到有红包」的最早点：通知一到，说明群里确实来红包了。
        // 放在这里（而不是点開按钮、更不是读金额）能让提示音几乎零延迟地响起，
        // 用户立刻知道「来红包了」，比之前「点開按钮才响」再提前一大截。
        // ⚠️ 单例守卫保证：同一个红包的多条重复通知只进第一次（后续被忽略），
        //    所以这里不会因为重复通知而反复播。
        playGrabSound()

        // ── 打开微信：通知栏点击 ──
        notifClicker.clickRedPacketNotification(title, text) { ok ->
            Log.i(TAG, if (ok) "通知点击成功，微信应已打开" else "通知点击失败")
            shadeClickCount++
            if (ok) {
                // 点成功了 = 通知已被消费，也 = 微信正在启动。
                // 两件事都记下来：不再重试通知 + 进入宽限期。
                shadeClickSucceeded = true
                weChatLaunchTime = SystemClock.elapsedRealtime()
                Log.i(TAG, "进入微信启动宽限期(${WECHAT_START_GRACE_MS}ms)，本次不再重试通知")
            }
            // ── 缩短「抢红包慢」：通知点击后不再死等 2200ms ──
            //
            // 之前固定 postDelayed 2200ms 才进入状态机，是「慢」的一大来源。
            // 现在改成轮询：每 200ms 检查一次微信是否就绪（前台 + 可见），
            // 一旦就绪立即进入 autoGrabLoop，把「点通知 → 开抢」的等待压到最短。
            // 兜底上限仍取 2200ms，避免极端情况下轮询无限等待。
            // 显式捕获本任务的代次：若这等待期里被新通知抢占，
            // 这里仍应沿用「本任务」的代次，让 autoGrabLoop 代次校验判它为过期。
            val gen = generation
            val baseDelay = if (ok) 2200L else 800L
            if (ok) {
                // 通知点击成功：轮询等微信就绪，最短可提前到 ~200ms
                scope.launch {
                    val start = SystemClock.elapsedRealtime()
                    var entered = false
                    while (!entered && (SystemClock.elapsedRealtime() - start) < baseDelay) {
                        if (isMainSpaceWeChatForeground()) {
                            Log.i(TAG, "微信已就绪（等待 ${SystemClock.elapsedRealtime() - start}ms），立即进入状态机")
                            entered = true
                            autoGrabLoop(0, gen)
                            break
                        }
                        kotlinx.coroutines.delay(200)
                    }
                    if (!entered) {
                        // 兜底：到上限仍未见就绪，仍进入状态机（由内部宽限期兜底）
                        autoGrabLoop(0, gen)
                    }
                }
            } else {
                // 通知点击失败：走原 800ms 兜底
                handler.postDelayed({ scope.launch { autoGrabLoop(0, gen) } }, baseDelay)
            }
        }
    }

            /**
     * 自动抢红包主循环：判断当前界面 → 截图 → 像素识别 → 坐标点击。
     *
     * 不依赖无障碍节点树，全部靠「看屏幕像素」判断界面与定位元素。
     *
     * ── 必须在后台线程执行 ──
     * 循环体里有耗时操作（无损截图 + 整图像素投影），
     * 放到 IO 线程跑，只有需要操作 UI 的部分才回主线程。
     */
    private fun autoGrabLoop(attempt: Int, gen: Int = generation) {
        // ── 代次校验：本轮回调是否已被新任务抢占 ──
        //
        // autoGrabLoop 通过 scheduleNext 的 postDelayed 排队下一轮。
        // 当新通知「抢占」了空转的批量抢时，旧批量抢排队中的回调仍会触发；
        // 这里一进来就检查自己的 gen 是否已过期，过期就立即退出、
        // 不再执行任何动作、也不再 scheduleNext，避免与新任务打架。
        if (gen != generation) {
            Log.i(TAG, "第 ${attempt + 1} 轮：本任务代次($gen)已过期(${generation})，丢弃")
            return
        }

        if (attempt >= MAX_ATTEMPTS) {
            Log.i(TAG, "达到最大尝试次数($MAX_ATTEMPTS)，停止自动抢")
            releaseGrab(gen)
            return
        }
        if (!AppSettings.isAutoGrab(this)) {
            releaseGrab(gen)
            return
        }

        // ── 前台检查：不在主空间微信就重新点通知 ──
        //
        // ── ⚠️ 启动宽限期（本轮核心修复）──
        //
        // 真机症状（用户可见）：通知点击成功了、聊天界面也打开了，
        // 但手机还在**反复下拉状态栏**。
        //
        // 根因：展开通知栏 + 微信冷启动这段窗口期里，
        // 微信在无障碍层面是「看不见」的 —— 实测三条判据全部失效：
        //   1. rootInActiveWindow 返回 systemui
        //   2. 微信窗口整个从 windows 列表消失
        //   3. 微信停止派发无障碍事件
        //
        // 而这段窗口期实测长达 **9 秒**（14:56:17 点通知 → 14:56:29 才进入聊天页）。
        // 9 秒里每 1.2 秒问一次「微信在前台吗」，答案都是「不在」，
        // 于是每 4 轮就重新点一次通知 → 用户看到反复下拉状态栏。
        //
        // 正确做法：**通知点击成功后，就知道微信正在启动，这段时间耐心等待。**
        // 只有在宽限期之外还判定不了，才考虑重新点通知。
        //
        // ⚠️ 顺序很重要：先问「微信已经可见了吗」，
        //    可见就直接往下走（别再等了）；
        //    不可见才看是不是还在宽限期内 —— 是就等，不是才重新点通知。
        val weChatVisible = isMainSpaceWeChatForeground()
        val now = SystemClock.elapsedRealtime()
        val graceAge = if (weChatLaunchTime > 0L) now - weChatLaunchTime else Long.MAX_VALUE
        val inGrace = !weChatVisible && graceAge < WECHAT_START_GRACE_MS
        if (inGrace) {
            Log.i(TAG, "第 ${attempt + 1} 轮：微信启动中（宽限期 ${graceAge}ms），等待中")
            scheduleNext(attempt, 1200)
            return
        }

        if (!weChatVisible) {
            // ── 批量抢模式下的保护 ──
            //
            // huntingForMore = true 意味着「人已经在群聊页里、正在逐个抢未领红包」。
            // 此时如果微信「不可见」，绝不走下面的「重新点通知」兜底：
            // 批量抢场景根本没有通知可点（pendingNotifyTitle/Text 都是 null，
            // 点通知只会展开通知栏 → 找不到 → 空转），
            // 而且点通知会让用户看到反复下拉状态栏。
            //
            // 正确做法：微信不可见说明页面被切走了/异常，直接放弃本轮批量抢，
            // 释放守卫，让「主动扫描」守望循环重新接管。
            if (huntingForMore) {
                // ── 批量抢模式下放宽「不可见」判定 ──
                //
                // 单轮「微信不可见」经常是误判：用户静止停在群里时微信
                // 不派发事件 + 截图重试 2500ms 超过 WE_CHAT_EVENT_FRESH_MS，
                // isMainSpaceWeChatForeground 会误报 false。
                // 只有连续 MAX_INVISIBLE_ROUNDS 轮都不可见，才真正放弃。
                consecutiveInvisibleRounds++
                if (consecutiveInvisibleRounds < MAX_INVISIBLE_ROUNDS) {
                    Log.i(TAG, "第 ${attempt + 1} 轮：批量抢中微信暂不可见（${consecutiveInvisibleRounds}/${MAX_INVISIBLE_ROUNDS}），继续等待")
                    scheduleNext(attempt, 1200)
                    return
                }
                Log.i(TAG, "第 ${attempt + 1} 轮：批量抢连续 ${consecutiveInvisibleRounds} 次不可见，放弃本轮批量抢")
                consecutiveInvisibleRounds = 0
                preScannedCards = null
                huntingForMore = false
                releaseGrab(gen)
                return
            }

            launchAttempts++
            if (launchAttempts <= WAIT_ROUNDS_BEFORE_RELAUNCH) {
                Log.i(TAG, "第 ${attempt + 1} 轮：微信尚未就绪($launchAttempts)，等待中")
                scheduleNext(attempt, 1200)
                return
            }

            // ── 兜底：重新点击通知 ──
            //
            // （重新启动微信会被 XSpace 拦截弹双开选择器，不能用；
            //   bringWeChatToFront 走隐藏 API IActivityTaskManager，
            //   在 Android 17 上三个入口全部不可用，必然失败，所以不再白跑一次。）
            //
            // ⚠️ 但通知**点成功过就绝不能再点**：
            //   通知已被消费掉了，再点也找不到，
            //   每重试一次就白白下拉一次状态栏 —— 用户看到的正是这个现象。
            //   这时唯一正确的做法是耐心等微信把页面渲染出来。
            if (shadeClickSucceeded) {
                Log.i(TAG, "第 ${attempt + 1} 轮：微信仍未就绪，但通知已点开过，继续等待（不再重试通知）")
                scheduleNext(attempt, 1500)
                return
            }
            // 点都没点成功（可能是动画没结束），最多再试 3 次
            if (shadeClickCount >= 3) {
                Log.i(TAG, "第 ${attempt + 1} 轮：微信仍未就绪，通知已点够次数，继续等待")
                scheduleNext(attempt, 1500)
                return
            }
            Log.i(TAG, "第 ${attempt + 1} 轮：微信未在前台，重新点击通知")
            launchAttempts = 0
            notifClicker.clickRedPacketNotification(pendingNotifyTitle, pendingNotifyText) { ok ->
                Log.i(TAG, "兜底重试通知点击 = $ok")
                shadeClickCount++
                if (ok) {
                    shadeClickSucceeded = true
                    weChatLaunchTime = SystemClock.elapsedRealtime()
                }
                scheduleNext(attempt, if (ok) 2200 else 1000)
            }
            return
        }
        // 主空间微信已在前台，重置重试计数
        launchAttempts = 0
        consecutiveInvisibleRounds = 0  // 微信可见，清零「不可见」计数

        // ── 快速路径：复用主动扫描的第一帧卡片坐标 ──
        //
        // 主动扫描（scanAndGrabOnce）发现红包后，已经把卡片坐标缓存进
        // preScannedCards。这里第一轮若缓存还新鲜（距今 < 2500ms），
        // 直接用它点击第一个未领红包，跳过截图 —— 避开 code=3 间隔限制，
        // 也让「发现红包 → 点开」几乎零延迟。
        val cachedCards = preScannedCards
        val cachedAge = SystemClock.elapsedRealtime() - preScannedCardsTime
        if (cachedCards != null && cachedCards.isNotEmpty() && cachedAge < MIN_SCREENSHOT_INTERVAL_MS) {
            // 取最下方的可抢红包（新红包通常在靠下位置），与主循环一致
            val card = cachedCards.maxBy { it.y }
            Log.i(TAG, "第 ${attempt + 1} 轮：复用主动扫描坐标，直接点击红包卡片 (${card.x}, ${card.y})")
            // 消费缓存：只点第一个，点完后清空，让后续轮次回到截图扫描
            preScannedCards = null
            gestureTap(card.x.toFloat(), card.y.toFloat())
            huntingForMore = true
            consecutiveEmptyRounds = 0
            scheduleNext(attempt, 1500)
            return
        }
        // 缓存过期/已消费，正常走截图流程
        preScannedCards = null

        // ── 截图 ──
        //
        // 从这一轮起，「当前在哪个页面」一律用**像素**判断，不再依赖 currentClass。
        //
        // 真机踩坑：第 8 轮时 currentClass 还是 90ms 前的 LuckyMoneyNewReceiveUI，
        // 实际上页面已经切到 LuckyMoneyNewDetailUI（领取结果页）了。
        // 类名滞后 → 走错分支 → 在结果页上点了「開」字 → 跳到 LuckyMoneyBeforeDetailUI，
        // 把已经领完的结果页弄没了。
        //
        // 像素特征稳定得多：
        // - 待拆红包页的「開」圆盘：280 x 284（宽高比 0.99，接近正方形）
        // - 领取结果页的「開」字样：  88 x 276（宽高比 0.32，明显偏窄）
        val bitmap = tryTakeScreenshot() ?: run {
            Log.w(TAG, "第 ${attempt + 1} 轮：截图失败，重试")
            scheduleNext(attempt, 2500)
            return
        }
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)

        // ── 优先级 1：中央浅金块（一次扫描，按形态互斥分派）──
        //
        // ⚠️ 关键设计：「開」圆盘与结果页的「開」字用的是**完全相同**的
        //    区域与颜色判据，只有宽高比不同。如果分成两次调用，
        //    两次扫描结果可能不一致（截图正好卡在动画中间），
        //    就会出现「既不是按钮、也不是结果页」的空档，
        //    状态机就会掉到「找红包卡片」分支，在结果页上多点一下。
        //
        //    真机踩过这个坑（15:56:32）：
        //      浅金块过小(20 x 216)，非「開」按钮
        //      找到红包卡片 1 个: 可抢(636,860) 376x132   ← 误判
        //      手势点击 (636.0, 860.0)                      ← 多点一次
        //      微信窗口 → LuckyMoneyBeforeDetailUI      ← 结果页被弄丢
        //
        //    现在一次扫描出 kind，三种形态互斥，不存在空档。
        val gold = PixelFinder.analyzeGold(pixels, bitmap.width, bitmap.height)
        when (gold.kind) {
            PixelFinder.GoldKind.OPEN_BUTTON -> {
                Log.i(TAG, "第 ${attempt + 1} 轮：识别到「開」按钮 (${gold.x}, ${gold.y})")
                bitmap.recycle()

                // ── 「快进群，慢点開」：点開前等待延迟 ──
                //
                // 用户设置的「抢红包延迟」在这里生效：
                // 读通知、进群都很快（不延迟），但真正点「開」这个动作
                // 要先等 pendingGrabDelay 毫秒，才 dispatchGesture 点下去。
                // ⚠️ 延迟只等一次：点完后就清空（pendingGrabDelay = 0），
                //    避免批量抢时每个红包都反复叠加等待。
                //    主动扫描（scanAndGrabOnce）路径不设置这个值 = 0 = 不延迟。
                val waitMs = pendingGrabDelay
                if (waitMs > 0L) {
                    pendingGrabDelay = 0L
                    Log.i(TAG, "第 ${attempt + 1} 轮：遵循延迟参数，点開前等待 ${waitMs}ms")
                    handler.postDelayed({
                        doOpenButtonTap(gold.x.toFloat(), gold.y.toFloat(), attempt)
                    }, waitMs)
                    return
                }

                doOpenButtonTap(gold.x.toFloat(), gold.y.toFloat(), attempt)
                return
            }

            PixelFinder.GoldKind.RESULT_MARK -> {
                // 已是领取结果页（看到「開」字）→ 红包已领完，直接关闭结果页返回群聊。
                //
                // ── 去掉金额统计后，这里不再读金额 ──
                // 以前要领到金额才算「抢到」，要等金额渲染、跑 OCR、写数据库，
                // 领完一个红包要好几次来回。现在只要像素确认已到结果页，
                // 就说明红包已经拆开领到手了，立刻关页返回，省掉整条
                // 「等金额 → OCR → 写库」的低效链路。
                Log.i(TAG, "第 ${attempt + 1} 轮：像素判定已到领取结果页，红包已领取，关闭结果页")
                bitmap.recycle()
                closeResultPageAndReturnToGroup(gen)
                return
            }

            PixelFinder.GoldKind.NONE -> {
                // 中央没有「開」元素，继续往下判断
                //
                // ── 兜底：卡在红包详情/结果页却没有「開」可识别时，主动返回群聊 ──
                //
                // 真机踩坑（12-13 19:25）：点开红包卡片后进入 LuckyMoney 系列页面，
                // 但 analyzeGold 在这个微信版本的页面上扫不到「開」按钮
                // （金色元素位置/颜色与预设不符，全在上半屏），于是状态机
                // 一路走到「批量抢收工」，却没有任何「关闭结果页」的动作，
                // 用户看到手机停在红包结果页不返回。
                //
                // 兜底办法：只要 currentClass 指向 LuckyMoney 详情/结果页，
                // 且这一轮确实没识别到「開」也没有红包卡片可点，
                // 就说明「人卡在红包页出不来了」——直接按返回键回到群聊。
                // 这里先「记一下」，实际按返回键放到本轮末尾统一判断，
                // 避免在「待拆页（还没点開）」时误按返回把红包弄丢。
            }
        }

        // ── 优先级 2：可抢的红包卡片（未领取 = 饱和橙红）──
        val cards = filterSelfCards(PixelFinder.findRedPacketCards(pixels, bitmap.width, bitmap.height, onlyAvailable = true))
        if (cards.isNotEmpty()) {
            // 取最下方的可抢红包：新发的红包通常在聊天记录靠下位置
            val card = cards.maxBy { it.y }
            Log.i(TAG, "第 ${attempt + 1} 轮：识别到可抢红包卡片 (${card.x}, ${card.y})，点击进入详情页")
            bitmap.recycle()
            gestureTap(card.x.toFloat(), card.y.toFloat())
            // ── 点开了未领红包：标记进入「批量抢」模式 ──
            // 领完这个红包、关闭结果页回到群聊后，会继续回来扫下一个未领红包。
            huntingForMore = true
            // 找到过红包，重置「连续空窗」计数
            consecutiveEmptyRounds = 0
            scheduleNext(attempt, 1500)
            return
        }

        // ── 优先级 3：列表页的红包会话 ──
        //
        // ⚠️ 批量抢（huntingForMore）时**跳过这一步**：
        // 批量抢意味着人已经在聊天页里了，抢完一个红包关闭结果页后
        // 回到的还是群聊页，直接继续扫卡片即可，根本不需要「从消息列表
        // 找红包会话再点进去」。
        //
        // 真机踩坑（18:08:53）：不加这个判断时，抢完红包回群聊后，
        // 群聊页里某个元素被误判成「消息列表的红包会话」，点了一下 →
        // 微信在无障碍视野里消失 → 状态机连续 20 多轮判定「微信未就绪」
        // → 反复展开通知栏 → 找不到通知（title=null）→ 死循环。
        if (!huntingForMore) {
            val conv = PixelFinder.findRedPacketConversation(pixels, bitmap.width, bitmap.height)
            if (conv != null) {
                Log.i(TAG, "第 ${attempt + 1} 轮：识别到红包会话 (${conv.first}, ${conv.second})，点击进入聊天")
                gestureTap(conv.first.toFloat(), conv.second.toFloat())
                scheduleNext(attempt, 1500)
                return
            }
        }

        Log.i(TAG, "第 ${attempt + 1} 轮：未识别到任何红包元素，继续尝试")

        // ── 兜底返回：卡在红包详情/结果页且扫不到任何东西时，主动退回群聊 ──
        //
        // 真机踩坑（12-13 19:25）：点开红包后进入 LuckyMoneyNewDetailUI /
        // LuckyMoneyBeforeDetailUI 等红包页面，但「開」按钮识别失败（analyzeGold
        // 在这个微信版本的页面上扫不到预设的中央浅金块），状态机误以为「没得抢了」，
        // 走到批量抢收工，却没有任何返回动作，人就被卡在红包结果页。
        //
        // 兜底办法：只要 currentClass 指向 LuckyMoney 页面、且这一轮确实没识别到
        // 「開」也没识别到可点红包卡片，就说明「人卡在红包页」。按一次返回键退回
        // 群聊，同时保留 huntingForMore 让守望循环继续扫别的红包。
        //
        // ⚠️ 只按一次返回（GLOBAL_ACTION_BACK），且按完立刻返回：
        // closeResultPageAndReturnToGroup 已实测「结果页是单层，一次返回即回群聊」。
        if (currentClassIsLuckyMoneyPage()) {
            Log.i(TAG, "第 ${attempt + 1} 轮：扫描不到红包元素，但当前停在红包结果页，主动返回群聊")
            bitmap.recycle()
            closeResultPageAndReturnToGroup(gen)
            return
        }

        // ── 批量抢：扫不到未领红包时即收工（绝不滚动屏幕）──
        //
        // ⚠️ 已移除「上滑翻找更多红包」逻辑：滚动会打断用户正常看微信，
        // 体验很差（用户反馈「你滚动我的微信屏幕干嘛」）。
        // 现在只抢「当前屏幕可见」的未领红包，屏幕外的等用户自己翻到再抢。
        //
        // 结束条件：
        //   1. 连续 [MAX_EMPTY_ROUNDS] 轮扫不到未领红包 → 收工；
        //   2. 根本不是批量抢模式（点通知直接进的场景）。
        if (huntingForMore) {
            val cards = filterSelfCards(PixelFinder.findRedPacketCards(pixels, bitmap.width, bitmap.height, onlyAvailable = true))
            if (cards.isNotEmpty()) {
                // 还有未领红包：优先点最下方那个，不清空 huntingForMore
                val card = cards.maxBy { it.y }
                Log.i(TAG, "批量抢：发现更多未领红包 (${card.x}, ${card.y})，点击领取")
                gestureTap(card.x.toFloat(), card.y.toFloat())
                consecutiveEmptyRounds = 0
                scheduleNext(attempt, 1500)
                return
            }

            // 这一屏没有未领红包了
            consecutiveEmptyRounds++
            Log.i(TAG, "批量抢：本屏无未领红包（连续空窗 $consecutiveEmptyRounds/${MAX_EMPTY_ROUNDS}）")

            if (consecutiveEmptyRounds >= MAX_EMPTY_ROUNDS) {
                // 连续多轮扫不到 → 群里（当前屏）确实抢完了，收工
                Log.i(TAG, "批量抢结束：当前屏幕已无未领红包，任务收工")
                huntingForMore = false
                releaseGrab(gen)
                return
            }
        }

        scheduleNext(attempt, 900)
    }

    /**
     * 真正执行「点開红包按钮」这个动作，并调度下一轮状态机。
     *
     * 单独抽出是为了「快进群，慢点開」语义：
     * autoGrabLoop 识别到「開」按钮后，若还有延迟要等，先 postDelayed，
     * 延迟到了再调本方法真正点下去；没有延迟则直接调。
     */
    private fun doOpenButtonTap(x: Float, y: Float, attempt: Int) {
        gestureTap(x, y)
        // 点「開」后，下一轮截图时红包已拆开、进入结果页，
        // autoGrabLoop 的 RESULT_MARK 分支会识别到结果页并关闭它。
        scheduleNext(attempt, 1500)
    }

    /**
     * 调度下一轮状态机。
     *
     * 循环体在后台线程跑，所以这里要把任务切回后台线程，
     * 避免在主线程上堆积耗时操作。
     */
    private fun scheduleNext(attempt: Int, delayMs: Long) {
        val gen = generation  // 捕获此刻的代次，下一轮据此判断是否已被抢占
        handler.postDelayed({ scope.launch { autoGrabLoop(attempt + 1, gen) } }, delayMs)
    }

    /**
     * 安全地释放「抢红包中」单例锁。
     *
     * ── 为什么不能直接 grabbingInProgress = false ──
     * 抢占机制引入后，旧批量抢可能还有些 postDelayed 延迟回调在跑
     * （如 closeResultPageAndReturnToGroup 里的 50ms 回调、MAX_ATTEMPTS 分支）。
     * 如果这些旧回调直接释放锁，会把「新任务」的锁也误释放，
     * 导致新任务在等待微信启动的 2200ms 里被判「没任务」，从而漏抢。
     *
     * 所以释放锁必须校验代次：只有「释放方仍是当前代次」才真正释放。
     * 过期代次（已被新任务抢占）不得动锁。
     */
    private fun releaseGrab(gen: Int) {
        if (gen == generation) {
            grabbingInProgress = false
        } else {
            Log.i(TAG, "释放锁被拒绝：代次($gen)已过期(${generation})，新任务占用中")
        }
    }

    /**
     * 按「不抢自己发的红包」设置，过滤掉自己发的红包卡片。
     *
     * 自己发的红包在聊天里靠右对齐（rightAligned=true），
     * 别人发的靠左。开关开启时把自己发的过滤掉。
     */
    private fun filterSelfCards(cards: List<PixelFinder.RedPacketCard>): List<PixelFinder.RedPacketCard> {
        if (!AppSettings.isSkipSelfRedPacket(this)) return cards
        val filtered = cards.filterNot { it.rightAligned }
        if (filtered.size != cards.size) {
            Log.i(TAG, "跳过自己发的红包 ${cards.size - filtered.size} 个（已开启「不抢自己发的红包」）")
        }
        return filtered
    }

    /**
     * 播放抢红包提示音（如有开启声音开关）。
     *
     * ⚠️ 时机：收到红包通知这一刻就播（doStartGrab 里），
     * 这是「检测到有红包」的最早点，比点開按钮、读金额都早得多，
     * 让用户几乎零延迟地知道「来红包了」。
     */
    private fun playGrabSound() {
        handler.post {
            if (AppSettings.isSoundEnabled(this)) {
                SoundPlayer.playGrabSound(this)
            }
        }
    }

    /**
     * 抢到红包后，关闭领取结果页，返回到发红包的群聊。
     *
     * ── 为什么需要这一步 ──
     * 抢完后如果停留在结果页（LuckyMoneyNewDetailUI / LuckyMoneyBeforeDetailUI），
     * 用户还得手动点返回。主动关闭结果页能让用户直接看到发红包的那个群聊。
     *
     * ── 返回键怎么按 ──
     * 结果页是微信弹出的一个 Activity，它下面就是发红包的那个聊天页。
     * 按一次返回键（BACK）即可关闭结果页、回到群聊。
     *
     * ⚠️ 只按一次：
     * 真机实测结果页是单层，按一次就已经回到群聊。
     * 之前为了「兜底叠层」多按了一次，结果第二次返回把群聊也退掉、
     * 回到微信消息列表主页了（用户反馈）。所以严格只按一次。
     */
    private fun closeResultPageAndReturnToGroup(gen: Int) {
        Log.i(TAG, "关闭结果页，返回发红包的群聊")
        // 像素已确认到结果页时页面早已稳定，几乎立即按返回键（50ms），
        // 让用户马上看到关页，不必再等原来的 300ms。
        handler.postDelayed({
            val ok = try {
                performGlobalAction(GLOBAL_ACTION_BACK)
            } catch (e: Exception) {
                Log.w(TAG, "返回键失败: ${e.message}")
                false
            }
            Log.i(TAG, "结果页返回 = $ok，已回到群聊")

            if (huntingForMore) {
                Log.i(TAG, "批量抢：继续扫描群里其它未领红包")
                // 延迟回到主循环继续扫下一个。
                //
                // ⚠️ 这里延迟要满足「无障碍截图最小间隔(≈2500ms)」：
                // 识别结果页那次截图 T，按返回用了 ~50ms，若这里只等 1500ms，
                // 下一轮 autoGrabLoop 截图就在 T+1550ms，必撞 code=3 → 截图失败重试，
                // 反而更慢（正是日志里反复「截图回调失败 code=3」的来源）。
                // 设为 2450ms，让下次截图落在 T+2500ms 之后，稳定不撞。
                handler.postDelayed({
                    scope.launch { autoGrabLoop(0, gen) }
                }, 2450)
                return@postDelayed
            }

            // 不是批量抢：正常结束（校验代次，防止旧任务释放新任务的锁）
            releaseGrab(gen)
        }, 50)
    }

    // ═══════════════════════ 截图与手势 ═══════════════════════

    /** 供 debug 组件调用：截取当前屏幕 */
    fun debugTakeScreenshot(): Bitmap? = tryTakeScreenshot()

    /**
     * 无障碍截图（API 30+）。异步回调，用 CountDownLatch 转成同步调用。
     */
    private fun tryTakeScreenshot(): Bitmap? {        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return try {
            val latch = java.util.concurrent.CountDownLatch(1)
            var out: Bitmap? = null
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                java.util.concurrent.Executors.newSingleThreadExecutor(),
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        try {
                            val hw = screenshot.hardwareBuffer
                            val wrapped = Bitmap.wrapHardwareBuffer(hw, screenshot.colorSpace)
                            out = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                        } catch (e: Exception) {
                            Log.e(TAG, "转换截图失败", e)
                        } finally {
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.e(TAG, "截图回调失败 code=$errorCode")
                        latch.countDown()
                    }
                }
            )
            latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
            out
        } catch (e: Exception) {
            Log.e(TAG, "takeScreenshot 失败", e)
            null
        }
    }

    /**
     * 用 dispatchGesture 在指定坐标点击一次（系统级手势，不受节点清空影响）。
     */
    private fun gestureTap(x: Float, y: Float): Boolean {
        return try {
            val path = Path().apply { moveTo(x, y) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 80))
                .build()
            val ok = dispatchGesture(gesture, null, null)
            Log.i(TAG, "手势点击 ($x, $y) dispatched=$ok")
            ok
        } catch (e: Exception) {
            Log.e(TAG, "手势点击失败", e)
            false
        }
    }
}
