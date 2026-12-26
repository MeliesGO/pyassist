package com.pyassist.api.vision

import kotlin.math.sqrt

/**
 * 纯 CPU 模板匹配：灰度 + 归一化互相关（NCC）滑窗，粗到细两级（1/4 降采样粗定位 → 全分辨率精修）。
 * 不引 OpenCV、不 import 任何 android 类（灰度数组进/出），app/src/test 的 JVM 单测可直接用合成图验证。
 */
object TemplateMatcher {

    /** 一次匹配结果：x/y = 匹配框左上角在搜索图中的像素坐标，score = NCC 相关系数（-1..1，越大越像）。 */
    data class Match(val x: Int, val y: Int, val score: Double)

    /** 灰度位图（行优先浮点像素，0..255）。 */
    class GrayImage(val width: Int, val height: Int, val pixels: FloatArray)

    /** Kotlin 内部（被 VisionApi 调用）：ARGB_8888 像素数组 → 灰度图（Rec.601 亮度）。 */
    fun grayFromArgb(pixels: IntArray, width: Int, height: Int): GrayImage {
        val gray = FloatArray(width * height)
        for (i in 0 until width * height) {
            val c = pixels[i]
            gray[i] = 0.299f * ((c shr 16) and 0xFF) +
                0.587f * ((c shr 8) and 0xFF) +
                0.114f * (c and 0xFF)
        }
        return GrayImage(width, height, gray)
    }

    /**
     * Kotlin 内部（被 VisionApi 调用）：粗到细找最佳匹配；模板比图大 / 模板无纹理（平坦）返回 null。
     * region = [left, top, right, bottom]（右下开区间）限定搜索范围（匹配框整体须落在区域内），null = 整图。
     */
    fun find(screen: GrayImage, template: GrayImage, region: IntArray? = null): Match? {
        val rl = (region?.get(0) ?: 0).coerceIn(0, screen.width)
        val rt = (region?.get(1) ?: 0).coerceIn(0, screen.height)
        val rr = (region?.get(2) ?: screen.width).coerceIn(0, screen.width)
        val rb = (region?.get(3) ?: screen.height).coerceIn(0, screen.height)
        // 匹配框左上角允许范围（含端点）
        val x0 = rl
        val y0 = rt
        val x1 = rr - template.width
        val y1 = rb - template.height
        if (x1 < x0 || y1 < y0) return null

        val useCoarse = screen.width * screen.height >= COARSE_MIN_PIXELS &&
            template.width >= COARSE_FACTOR * MIN_COARSE_TEMPLATE &&
            template.height >= COARSE_FACTOR * MIN_COARSE_TEMPLATE
        if (!useCoarse) {
            return nccBest(screen, template, x0, y0, x1, y1)
        }
        val coarseScreen = downscale(screen, COARSE_FACTOR)
        val coarseTpl = downscale(template, COARSE_FACTOR)
        val cx0 = x0 / COARSE_FACTOR
        val cy0 = y0 / COARSE_FACTOR
        val cx1 = minOf(x1 / COARSE_FACTOR, coarseScreen.width - coarseTpl.width)
        val cy1 = minOf(y1 / COARSE_FACTOR, coarseScreen.height - coarseTpl.height)
        if (cx1 < cx0 || cy1 < cy0) {
            return nccBest(screen, template, x0, y0, x1, y1)
        }
        // 粗扫必须逐像素（stride 1）：白噪声型模板（游戏画面/照片纹理）空间相关长度只有 1 像素，
        // 跳步会漏掉真峰（曾因此精修落入错误邻域）。最坏情况 1080p+200x200 模板 ≈3 亿次乘加，手机 CPU 可接受。
        val coarse = nccBest(coarseScreen, coarseTpl, cx0, cy0, cx1, cy1) ?: return null
        // 全分辨率精修：粗命中点 ±FINE_MARGIN 窗口（覆盖降采样取整误差）
        val fx0 = (coarse.x * COARSE_FACTOR - FINE_MARGIN).coerceAtLeast(x0)
        val fy0 = (coarse.y * COARSE_FACTOR - FINE_MARGIN).coerceAtLeast(y0)
        val fx1 = (coarse.x * COARSE_FACTOR + FINE_MARGIN).coerceAtMost(x1)
        val fy1 = (coarse.y * COARSE_FACTOR + FINE_MARGIN).coerceAtMost(y1)
        return nccBest(screen, template, fx0, fy0, fx1, fy1)
    }

    /** 盒式均值降采样（宽高不足一倍 factor 的余量边缘直接舍弃）。 */
    internal fun downscale(src: GrayImage, factor: Int): GrayImage {
        val w = src.width / factor
        val h = src.height / factor
        val out = FloatArray(w * h)
        val area = (factor * factor).toFloat()
        for (y in 0 until h) {
            for (x in 0 until w) {
                var s = 0f
                val baseX = x * factor
                for (dy in 0 until factor) {
                    var i = (y * factor + dy) * src.width + baseX
                    for (dx in 0 until factor) {
                        s += src.pixels[i]
                        i++
                    }
                }
                out[y * w + x] = s / area
            }
        }
        return GrayImage(w, h, out)
    }

    /**
     * 在左上角位置区间 [x0..x1]×[y0..y1]（含端点）内逐像素扫全部位置，返回 NCC 最高分。
     * 窗口均值/能量用行列滑窗 O(1) 摊销更新；分子 = Σ(s·(t-meanT))（模板零均值化后窗口均值项消失）。
     */
    internal fun nccBest(
        screen: GrayImage, template: GrayImage,
        x0: Int, y0: Int, x1: Int, y1: Int
    ): Match? {
        val sw = screen.width
        val tw = template.width
        val th = template.height
        val n = tw * th
        if (n <= 0 || x1 < x0 || y1 < y0) return null
        var sumT = 0.0
        for (v in template.pixels) sumT += v
        val meanT = (sumT / n).toFloat()
        val tPrime = FloatArray(n) { template.pixels[it] - meanT }
        var normT2 = 0.0
        for (v in tPrime) normT2 += v * v
        if (normT2 < FLAT_EPS) return null // 平坦模板无区分度，任何位置都是伪命中

        // colSum/colSq[x] = 当前行窗口（curY..curY+th-1）内第 x 列的和/平方和
        val colSum = DoubleArray(sw)
        val colSq = DoubleArray(sw)
        var curY = y0
        run {
            var i = y0 * sw
            for (r in 0 until th) {
                for (x in 0 until sw) {
                    val v = screen.pixels[i]
                    colSum[x] += v
                    colSq[x] += v * v
                    i++
                }
            }
        }
        var best: Match? = null
        var y = y0
        while (y <= y1) {
            while (curY < y) { // 垂直滑动：逐行减旧加新
                val rowOut = curY * sw
                val rowIn = (curY + th) * sw
                for (x in 0 until sw) {
                    val sub = screen.pixels[rowOut + x]
                    val add = screen.pixels[rowIn + x]
                    colSum[x] += add - sub
                    colSq[x] += add * add - sub * sub
                }
                curY++
            }
            var sumS = 0.0
            var sumS2 = 0.0
            for (x in x0 until x0 + tw) {
                sumS += colSum[x]
                sumS2 += colSq[x]
            }
            var x = x0
            while (x <= x1) {
                val meanS = sumS / n
                val varS = sumS2 - sumS * meanS
                if (varS > FLAT_EPS) { // 平坦窗口无分母，跳过（不可能匹配有纹理模板）
                    var corr = 0.0
                    var ti = 0
                    var base = y * sw + x
                    for (r in 0 until th) {
                        for (c in 0 until tw) {
                            corr += screen.pixels[base + c] * tPrime[ti]
                            ti++
                        }
                        base += sw
                    }
                    val score = corr / sqrt(varS * normT2)
                    val b = best
                    if (b == null || score > b.score) best = Match(x, y, score)
                }
                if (x < x1) { // 水平滑动：窗口和整体右移一列
                    sumS += colSum[x + tw] - colSum[x]
                    sumS2 += colSq[x + tw] - colSq[x]
                }
                x++
            }
            y++
        }
        return best
    }

    private const val COARSE_FACTOR = 4          // 粗定位降采样倍数（1/4 分辨率）
    private const val COARSE_MIN_PIXELS = 400_000   // 搜索图超过该像素数才走粗到细（约 640x640）
    private const val MIN_COARSE_TEMPLATE = 8    // 粗级模板最小边长（全分辨率模板 <32px 时直接全分辨率扫）
    private const val FINE_MARGIN = 10           // 精修窗口半宽（覆盖降采样取整误差）
    private const val FLAT_EPS = 1e-3            // 平坦判定阈值（方差/能量，灰度 0..255 尺度下足够小）
}
