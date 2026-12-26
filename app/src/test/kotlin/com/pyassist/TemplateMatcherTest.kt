package com.pyassist

import com.pyassist.api.vision.TemplateMatcher
import com.pyassist.api.vision.TemplateMatcher.GrayImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

/** TemplateMatcher 合成图单测：纯 JVM 灰度数组（不碰 android.graphics），验证命中坐标/阈值负例/region/粗细两级。 */
class TemplateMatcherTest {

    private fun noise(w: Int, h: Int, seed: Int): GrayImage {
        val rnd = Random(seed)
        return GrayImage(w, h, FloatArray(w * h) { rnd.nextFloat() * 255f })
    }

    private fun paste(dst: GrayImage, src: GrayImage, x0: Int, y0: Int) {
        for (y in 0 until src.height) {
            for (x in 0 until src.width) {
                dst.pixels[(y0 + y) * dst.width + (x0 + x)] = src.pixels[y * src.width + x]
            }
        }
    }

    @Test
    fun `grayFromArgb uses Rec601 luma`() {
        val px = intArrayOf(0xFFFFFFFF.toInt(), 0xFFFF0000.toInt(), 0xFF000000.toInt())
        val g = TemplateMatcher.grayFromArgb(px, 3, 1)
        assertEquals(255f, g.pixels[0], 0.5f)
        assertEquals(0.299f * 255f, g.pixels[1], 0.5f)
        assertEquals(0f, g.pixels[2], 0.5f)
    }

    @Test
    fun `find exact pasted pattern in small image`() {
        val screen = noise(320, 240, 1) // 小图：直接全分辨率扫
        val tpl = noise(48, 36, 7)
        paste(screen, tpl, 137, 88)
        val m = TemplateMatcher.find(screen, tpl)
        assertNotNull(m)
        m!!
        assertEquals(137, m.x) // Match.x/y = 匹配框左上角
        assertEquals(88, m.y)
        assertTrue(m.score > 0.99)
    }

    @Test
    fun `find on 1080p goes coarse to fine`() {
        val screen = noise(1080, 1920, 2) // 大图：触发 1/4 粗定位 + 全分辨率精修
        val tpl = noise(120, 120, 8)
        paste(screen, tpl, 433, 987)
        val m = TemplateMatcher.find(screen, tpl)
        assertNotNull(m)
        m!!
        assertTrue("x=${m.x}", abs(m.x - 433) <= 1)
        assertTrue("y=${m.y}", abs(m.y - 987) <= 1)
        assertTrue(m.score > 0.9)
    }

    @Test
    fun `worst case 200x200 template on 1080p screen`() {
        // 验收上限场景：模板 200x200、屏幕 1080x2400，JVM 上验证正确性（真机 <1.5s 由上级验证）
        val screen = noise(1080, 2400, 3)
        val tpl = noise(200, 200, 9)
        paste(screen, tpl, 700, 1500)
        val m = TemplateMatcher.find(screen, tpl)
        assertNotNull(m)
        m!!
        assertTrue("x=${m.x}", abs(m.x - 700) <= 1)
        assertTrue("y=${m.y}", abs(m.y - 1500) <= 1)
    }

    @Test
    fun `absent template scores below threshold`() {
        val screen = noise(300, 300, 4)
        val tpl = noise(32, 32, 99) // 未贴入屏幕
        val m = TemplateMatcher.find(screen, tpl)
        assertTrue("score=${m?.score}", m == null || m.score < 0.85)
    }

    @Test
    fun `region limits search area`() {
        val screen = noise(500, 500, 5)
        val tpl = noise(40, 40, 11)
        paste(screen, tpl, 50, 50)
        paste(screen, tpl, 300, 400)
        val m = TemplateMatcher.find(screen, tpl, intArrayOf(200, 300, 500, 500))
        assertNotNull(m)
        m!!
        assertEquals(300, m.x) // region 外的那份拷贝不得命中
        assertEquals(400, m.y)
    }

    @Test
    fun `region smaller than template returns null`() {
        val screen = noise(300, 300, 4)
        val tpl = noise(40, 40, 11)
        paste(screen, tpl, 50, 50)
        assertNull(TemplateMatcher.find(screen, tpl, intArrayOf(0, 0, 30, 30)))
    }

    @Test
    fun `flat template rejected`() {
        val screen = noise(200, 200, 6)
        val flat = GrayImage(20, 20, FloatArray(400) { 128f })
        assertNull(TemplateMatcher.find(screen, flat))
    }

    @Test
    fun `template larger than screen returns null`() {
        val screen = noise(100, 100, 6)
        val tpl = noise(200, 200, 12)
        assertNull(TemplateMatcher.find(screen, tpl))
    }
}
