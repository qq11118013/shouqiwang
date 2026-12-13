package com.shouqiwang.app.vision

import android.util.Log
import kotlin.math.max
import kotlin.math.min

/**
 * 微信界面像素识别器。
 *
 * 背景：微信 8.0.80 对第三方无障碍服务清空节点树（uiautomator dump 只剩一个空节点），
 * 因此无法用「读节点 → 点击」。本类改为直接分析无障碍截图的像素来定位界面元素。
 *
 * 所有颜色特征均为真机（REDMI K80 / 1268x2756）实测值：
 * - 「開」按钮圆盘：浅金 RGB(229,206,165)，实测质心 (633,1800)
 * - 未领取红包卡片：饱和橙红 RGB≈(240,160,90)
 * - 已领取红包卡片：浅橙 RGB≈(247,205,155)
 * - 列表页红包预览文字：微信红 RGB(208,84,79)
 *
 * 性能：整图只调用一次 Bitmap.getPixels()（1 次 JNI 调用），之后全部在内存数组上做
 * 行投影 / 列投影，避免逐像素 getPixel 造成的 ANR 与 OOM。
 */
object PixelFinder {

    private const val TAG = "PixelFinder"

    /** 采样步长：4 像素取 1 点，兼顾精度与速度 */
    private const val STEP = 4

    // ─────────────────────────── 颜色判定 ───────────────────────────

    /** 浅金：「開」按钮圆盘（RGB 229,206,165） */
    private fun isOpenButtonGold(r: Int, g: Int, b: Int): Boolean =
        r > 215 && g > 185 && b < 205 && (r - b) > 40 && (g - b) > 15

    /** 饱和橙红：未领取的红包卡片主体 */
    private fun isVividRedPacket(r: Int, g: Int, b: Int): Boolean =
        r > 215 && g in 110..185 && b < 130 && (r - b) > 95 && (r - g) > 40

    /** 浅橙：已领取（已过期/已拆）的红包卡片主体 */
    private fun isFadedRedPacket(r: Int, g: Int, b: Int): Boolean =
        r > 225 && g in 175..225 && b in 120..195 && (r - b) > 45 && (g - b) > 15

    /** 微信红：列表页红包预览文字 */
    private fun isWechatRed(r: Int, g: Int, b: Int): Boolean =
        abs(r - 208) < 26 && abs(g - 84) < 30 && abs(b - 79) < 30

    private fun abs(v: Int) = if (v < 0) -v else v

    // ─────────────────────────── 投影工具 ───────────────────────────

    /**
     * 在指定区域做行投影，找出满足条件的像素最多的一段连续行。
     *
     * @return 行段起止（像素 y）与该段内命中像素的 x 列表；无命中返回 null
     */
    private class RowSegment(
        val yStart: Int,
        val yEnd: Int,
        val xs: List<Int>
    )

    private fun projectRows(
        pixels: IntArray,
        w: Int,
        h: Int,
        x0: Int,
        x1: Int,
        y0: Int,
        y1: Int,
        match: (Int, Int, Int) -> Boolean
    ): RowSegment? {
        val gyStart = (y0 / STEP).coerceAtLeast(0)
        val gyEnd = (y1 / STEP).coerceAtMost(h / STEP)
        val gxStart = (x0 / STEP).coerceAtLeast(0)
        val gxEnd = (x1 / STEP).coerceAtMost(w / STEP)

        val rowCount = IntArray(gyEnd - gyStart + 1)
        val rowXs = Array(rowCount.size) { ArrayList<Int>() }

        for (gy in gyStart..gyEnd) {
            val rowBase = (gy * STEP) * w
            val bucket = rowXs[gy - gyStart]
            for (gx in gxStart..gxEnd) {
                val color = pixels[rowBase + gx * STEP]
                val r = (color shr 16) and 0xFF
                val g = (color shr 8) and 0xFF
                val b = color and 0xFF
                if (match(r, g, b)) {
                    rowCount[gy - gyStart]++
                    bucket.add(gx * STEP)
                }
            }
        }

        var bestStart = -1
        var bestEnd = -1
        var bestSum = 0
        var curStart = -1
        var curSum = 0
        for (i in rowCount.indices) {
            if (rowCount[i] > 0) {
                if (curStart < 0) curStart = i
                curSum += rowCount[i]
            } else {
                if (curStart >= 0 && curSum > bestSum) {
                    bestSum = curSum; bestStart = curStart; bestEnd = i - 1
                }
                curStart = -1; curSum = 0
            }
        }
        if (curStart >= 0 && curSum > bestSum) {
            bestSum = curSum; bestStart = curStart; bestEnd = rowCount.size - 1
        }
        if (bestStart < 0 || bestSum == 0) return null

        val xs = ArrayList<Int>(bestSum)
        for (i in bestStart..bestEnd) xs.addAll(rowXs[i])
        return RowSegment(
            yStart = (gyStart + bestStart) * STEP,
            yEnd = (gyStart + bestEnd) * STEP,
            xs = xs
        )
    }

    /** 命中像素的质心 */
    private fun centroid(xs: List<Int>, yStart: Int, yEnd: Int): Pair<Int, Int> {
        if (xs.isEmpty()) return Pair(0, 0)
        var sum = 0L
        for (x in xs) sum += x
        return Pair((sum / xs.size).toInt(), (yStart + yEnd) / 2)
    }

    // ─────────────────────────── 「開」按钮 ───────────────────────────

    /**
     * 屏幕中央偏下的「浅金块」的形态判定结果。
     */
    enum class GoldKind {
        /** 待拆红包页的「開」圆盘（接近正方形） */
        OPEN_BUTTON,

        /** 领取结果页的「開」字（明显偏窄） */
        RESULT_MARK,

        /** 中央区域没有浅金块（不在红包详情页/结果页） */
        NONE
    }

    /** 浅金块分析结果 */
    data class GoldInfo(
        val kind: GoldKind,
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int
    )

    /**
     * 在屏幕中央偏下区域定位唯一的浅金块，并判定它是「開」圆盘还是结果页的「開」字。
     *
     * ── 为什么必须「一次扫描，两个判据」──
     * 「待拆页的開按钮」和「结果页的開字」用的是**完全相同**的区域与颜色判据，
     * 只有宽高比不同。如果上层分成两次调用（先找按钮、没找到再判结果页），
     * 两次扫描的结果可能不一致（例如截图正好在动画中间），
     * 就会出现「既不是按钮、也不是结果页」的空档，
     * 状态机就会掉到「找红包卡片」分支，在结果页上多点一下。
     *
     * 真机踩过这个坑：
     * ```
     * 15:56:32.339  浅金块过小(20 x 216)，非「開」按钮      ← 正确识别了结果页
     * 15:56:32.361  找到红包卡片 1 个: 可抢(636,860) 376x132  ← 却把结果页元素误判成卡片
     * 15:56:32.363  手势点击 (636.0, 860.0)                     ← 又点了一下
     * 15:56:32.433  微信窗口 → LuckyMoneyBeforeDetailUI     ← 跳走了
     * ```
     * 现在改成**一次扫描出形态**，结果页与按钮互斥，不可能再出现空档。
     *
     * 像素特征（真机实测）：
     * - 待拆红包页的「開」圆盘：280 x 284（宽高比 0.99，接近正方形）
     * - 领取结果页的「開」字样：  20 x 216 / 88 x 276（宽高比 0.09~0.32，明显偏窄）
     */
    fun analyzeGold(pixels: IntArray, w: Int, h: Int): GoldInfo {
        if (w == 0 || h == 0) {
            return GoldInfo(GoldKind.NONE, 0, 0, 0, 0)
        }
        // 「開」按钮固定在屏幕中央偏下
        val seg = projectRows(
            pixels, w, h,
            x0 = (w * 0.30).toInt(), x1 = (w * 0.70).toInt(),
            y0 = (h * 0.50).toInt(), y1 = (h * 0.80).toInt(),
            match = ::isOpenButtonGold
        ) ?: run {
            Log.i(TAG, "中央无浅金块")
            return GoldInfo(GoldKind.NONE, 0, 0, 0, 0)
        }

        val segWidth = seg.xs.max() - seg.xs.min() + STEP
        val segHeight = seg.yEnd - seg.yStart + STEP
        val (cx, cy) = centroid(seg.xs, seg.yStart, seg.yEnd)
        Log.i(TAG, "浅金块 Y[${seg.yStart}..${seg.yEnd}] 宽$segWidth 高$segHeight 质心($cx,$cy)")

        // ── 形态判定（互斥）──
        //
        // 1) 横向长条 → 是聊天页里的红包卡片，不是「開」，交给上层按卡片处理
        // 2) 偏窄（宽 < 高*0.80）→ 结果页的「開」字，绝不能点
        // 3) 太小 → 不是「開」的任何形态
        // 4) 其余（接近正方形）→ 待拆页的「開」圆盘
        if (segWidth > segHeight * 1.45) {
            Log.i(TAG, "浅金块是横向长条（红包卡片），非「開」")
            return GoldInfo(GoldKind.NONE, cx, cy, segWidth, segHeight)
        }
        if (segWidth < segHeight * 0.80f) {
            // 结果页的「開」字：必须够高（实测 216~276px）才算，
            // 否则可能是聊天页里「已领取」浅橙卡片的碎片。
            if (segHeight < 150) {
                Log.i(TAG, "浅金块偏窄且过小($segWidth x $segHeight)，忽略")
                return GoldInfo(GoldKind.NONE, cx, cy, segWidth, segHeight)
            }
            Log.i(TAG, "浅金块偏窄($segWidth x $segHeight) → 领取结果页的「開」字")
            return GoldInfo(GoldKind.RESULT_MARK, cx, cy, segWidth, segHeight)
        }
        if (segWidth < 120 || segHeight < 120) {
            Log.i(TAG, "浅金块过小($segWidth x $segHeight)，非「開」按钮")
            return GoldInfo(GoldKind.NONE, cx, cy, segWidth, segHeight)
        }
        // 「開」按钮在屏幕水平居中（实测质心 x=633 / 屏宽 1268 = 0.499），
        // 偏离太多说明不是按钮。
        //
        // ⚠️ 区间收紧到 0.42~0.58：聊天页里「已领取」的浅橙红包卡片
        //    （RGB 247,205,155，与浅金判据完全重叠，实测宽高比 1.85）
        //    虽然会被「横向长条」那条挡掉，但卡片若被聊天区边缘截断，
        //    宽高比可能落到 1.0~1.45 这个「像按钮」的区间。
        //    聊天页卡片右对齐，质心 x≈0.67，用严格的中轴判据即可排除。
        val centerRatio = cx.toFloat() / w
        if (centerRatio < 0.42f || centerRatio > 0.58f) {
            Log.i(TAG, "浅金块不在屏幕中轴附近(x比=${"%.2f".format(centerRatio)})，非「開」按钮")
            return GoldInfo(GoldKind.NONE, cx, cy, segWidth, segHeight)
        }
        Log.i(TAG, "✅ 定位「開」按钮 ($cx, $cy) ${segWidth}x$segHeight")
        return GoldInfo(GoldKind.OPEN_BUTTON, cx, cy, segWidth, segHeight)
    }

    // ─────────────────────────── 红包卡片 ───────────────────────────

    /** 一个红包卡片的定位结果 */
    data class RedPacketCard(
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        /** true = 未领取（可抢） */
        val available: Boolean,
        /** true = 卡片靠聊天区右对齐（通常是「自己」发的红包，气泡在右边） */
        val rightAligned: Boolean = false
    )

    /**
     * 在聊天页定位红包卡片。
     *
     * 未领取：饱和橙红 RGB≈(240,160,90)
     * 已领取：浅橙 RGB≈(247,205,155)
     *
     * 卡片横向长条（实测 504x272），在聊天区中右对齐。
     *
     * @param onlyAvailable true 时只返回未领取（可抢）的卡片
     * @return 候选列表，按 y 从上到下
     */
    fun findRedPacketCards(
        pixels: IntArray,
        w: Int,
        h: Int,
        onlyAvailable: Boolean
    ): List<RedPacketCard> {
        if (w == 0 || h == 0) return emptyList()
        // 聊天内容区：排除顶部标题栏与底部输入区
        val y0 = (h * 0.08).toInt()
        val y1 = (h * 0.88).toInt()

        val result = mutableListOf<RedPacketCard>()

        // 分别扫描「未领取(饱和)」与「已领取(浅色)」两类
        for (available in booleanArrayOf(true, false)) {
            if (onlyAvailable && !available) continue
            val match = if (available) ::isVividRedPacket else ::isFadedRedPacket
            // 逐行扫描并分段：聊天页可能有多个红包，必须各自独立成段，
            // 否则会把相邻红包合并成一个大段导致点错位置。
            for (seg in splitRowSegments(pixels, w, h, 0, w, y0, y1, match)) {
                val segWidth = seg.xs.max() - seg.xs.min() + STEP
                val segHeight = seg.yEnd - seg.yStart + STEP
                // 红包卡片横向长条且尺寸合理（实测单个卡片约 504x272，宽高比约 1.85）
                if (segWidth < 200 || segHeight < 120) continue
                if (segWidth < segHeight * 1.3) continue
                // ── 宽高比上限：排除「超宽超矮」的非红包横条 ──
                //
                // 真机事故（12-13 18:58:37）：桌面天气图标被识别成
                // 「可抢(206,354) 948x160」（宽高比 5.9），被误点。
                //
                // ⚠️ 阈值修正（12-13 19:23）：上一版把上限设成 2.6，误杀了
                // 当前微信版本的真实红包卡片——真机实测截图里未领取红包
                // 卡片的红色区域宽高比高达 2.91~3.58（宽 776~784px、高 220~272px），
                // 直接导致「屏幕上有未领红包却识别不到」。
                // 天气图标宽高比 5.9，与红包 3.6 之间留足空间，上限取 4.2：
                // 既放过真实红包（≤3.6），又挡住桌面 widget/通知/负一屏（≥5.9）。
                if (segWidth > segHeight * 4.2) continue
                // 高度过大说明把多个卡片合并了（单个卡片高约 272px）
                if (segHeight > 420) continue
                val (cx, cy) = centroid(seg.xs, seg.yStart, seg.yEnd)
                // 判断「自己发的」：红包卡片整体（含气泡/头像）靠右。
                //
                // 微信聊天里自己发的消息（含红包）靠右、别人发的靠左。
                // 实测（无障碍截图 = 物理分辨率 1268px 宽，STEP=4 采样）：
                //   别人发的红包卡片质心 x ≈ 608~649（约占屏宽 0.48~0.51）
                //   自己发的红包卡片质心 x ≈ 702~703（约占屏宽 0.55）
                // 且头像在卡片右侧（自己发）/左侧（别人发），卡片整体右移约 94px。
                // 用「质心 x 占屏宽比例」判断，分界 ≈ 0.52。
                //
                // ⚠️ 不能用「右边界比例」：红包卡片本身很宽（约 60% 屏宽）且
                //    居中偏右，别人发的右边界也会很高，会大量误判成自己发的。
                // ⚠️ 阈值必须基于真实分辨率：无障碍截图宽 = 物理宽(1268)，
                //    不是逻辑宽(1080)，之前误用 1080 导致 0.62 放反了方向。
                val rightAligned = cx > w * 0.52
                result.add(RedPacketCard(cx, cy, segWidth, segHeight, available, rightAligned))
            }
        }

        Log.i(TAG, "找到红包卡片 ${result.size} 个: " +
            result.joinToString { "${if (it.available) "可抢" else "已领"}(${it.x},${it.y}) ${it.width}x${it.height}${if (it.rightAligned) "[自]" else ""}" })
        return result.sortedBy { it.y }
    }

    /**
     * 逐行扫描并把连续命中的行切成多个独立段。
     *
     * 与 [projectRows] 的区别：后者只返回「命中最多的那一段」，
     * 这里返回所有段，用于识别聊天页里的多个红包。
     */
    private fun splitRowSegments(
        pixels: IntArray,
        w: Int,
        h: Int,
        x0: Int,
        x1: Int,
        y0: Int,
        y1: Int,
        match: (Int, Int, Int) -> Boolean
    ): List<RowSegment> {
        val gyStart = (y0 / STEP).coerceAtLeast(0)
        val gyEnd = (y1 / STEP).coerceAtMost(h / STEP)
        val gxStart = (x0 / STEP).coerceAtLeast(0)
        val gxEnd = (x1 / STEP).coerceAtMost(w / STEP)

        val segments = mutableListOf<RowSegment>()
        var curYs = mutableListOf<Int>()
        var curXs = mutableListOf<Int>()

        fun flush() {
            if (curYs.isNotEmpty()) {
                segments.add(RowSegment(curYs.first(), curYs.last(), curXs.toList()))
                curYs = mutableListOf()
                curXs = mutableListOf()
            }
        }

        for (gy in gyStart..gyEnd) {
            val rowBase = (gy * STEP) * w
            var hit = 0
            val rowXs = ArrayList<Int>()
            for (gx in gxStart..gxEnd) {
                val color = pixels[rowBase + gx * STEP]
                val r = (color shr 16) and 0xFF
                val g = (color shr 8) and 0xFF
                val b = color and 0xFF
                if (match(r, g, b)) {
                    hit++
                    rowXs.add(gx * STEP)
                }
            }
            if (hit == 0) {
                flush()
            } else {
                // 孤立噪声行（命中像素太少）不计入，避免把卡片切碎
                if (hit < 3) {
                    flush()
                } else {
                    curYs.add(gy * STEP)
                    curXs.addAll(rowXs)
                }
            }
        }
        flush()
        return segments
    }

    // ─────────────────────────── 列表页红包会话 ───────────────────────────

    /**
     * 在微信消息列表页定位「带红包的会话」。
     *
     * 特征：会话预览区出现微信红 RGB(208,84,79) 的「[红包…]」文字，
     * 位置在会话标题下方、预览行左侧（x >= 会话内容起始位置）。
     *
     * 排除：头像区域（x < 会话内容起点）与底部 Tab 栏（y > 屏高 92%）。
     *
     * @return (x, y) 点击坐标；未找到返回 null
     */
    fun findRedPacketConversation(pixels: IntArray, w: Int, h: Int): Pair<Int, Int>? {
        if (w == 0 || h == 0) return null
        // 排除底部 Tab 栏
        val y1 = (h * 0.92).toInt()
        // 会话内容从头像右侧开始（约屏宽 19%），排除头像
        val x0 = (w * 0.19).toInt()

        val seg = projectRows(pixels, w, h, x0, w, (h * 0.08).toInt(), y1, ::isWechatRed)
            ?: return null

        val segWidth = seg.xs.max() - seg.xs.min() + STEP
        val segHeight = seg.yEnd - seg.yStart + STEP
        // 红包预览文字是一小段（~150x40），且应横向展开
        if (segWidth < 60 || segHeight < 12) return null
        if (segWidth < segHeight) return null

        val (cx, cy) = centroid(seg.xs, seg.yStart, seg.yEnd)
        Log.i(TAG, "✅ 定位红包会话 ($cx, $cy) 宽$segWidth 高$segHeight")
        return Pair(cx, cy)
    }

}
