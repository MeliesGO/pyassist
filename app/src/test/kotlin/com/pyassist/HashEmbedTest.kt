package com.pyassist

import com.pyassist.data.HashEmbed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * HashEmbed 黄金向量对拍：期望值由 pyext/memdb._embed 实跑产出（Python 3.12），
 * 保证 Kotlin 移植与 Python 原版产出同一向量空间（跨语言共享检索的前提）。
 * 稀疏表示（下标→值），未列维度必须为 0；容差 1e-5（黄金值 6 位小数截断 + float32 转换）。
 */
class HashEmbedTest {

    private fun assertVec(text: String, expected: Map<Int, Float>) {
        val v = HashEmbed.embed(text) ?: throw AssertionError("「$text」应提取出特征")
        assertEquals(HashEmbed.DIM, v.size)
        for (i in v.indices) {
            assertEquals("「$text」维度 $i", expected[i] ?: 0.0f, v[i], 1e-5f)
        }
        assertEquals("「$text」非零维数", expected.size, v.count { it != 0.0f })
    }

    @Test
    fun `中文短文本对拍`() = assertVec(
        "明天早上八点提醒我带伞出门",
        mapOf(
            1 to -0.274721f, 15 to 0.274721f, 19 to 0.274721f, 22 to 0.137361f,
            36 to 0.137361f, 37 to -0.274721f, 59 to 0.274721f, 75 to -0.274721f,
            88 to -0.137361f, 90 to 0.137361f, 102 to -0.137361f, 126 to 0.274721f,
            164 to 0.137361f, 175 to 0.137361f, 181 to -0.274721f, 186 to -0.137361f,
            190 to -0.137361f, 200 to 0.274721f, 214 to -0.137361f, 227 to 0.137361f,
            230 to -0.137361f, 237 to 0.137361f, 254 to -0.274721f
        )
    )

    @Test
    fun `纯 ASCII 词元对拍`() = assertVec(
        "user prefers coffee_99",
        mapOf(43 to 0.577350f, 211 to 0.577350f, 238 to -0.577350f)
    )

    @Test
    fun `中英混排对拍`() = assertVec(
        "Kimi 发布 k2 模型, API 上线！",
        mapOf(
            3 to 0.324443f, 97 to -0.324443f, 128 to -0.324443f, 131 to -0.324443f,
            135 to -0.324443f, 138 to 0.324443f, 146 to -0.162221f, 151 to 0.324443f,
            161 to -0.162221f, 169 to -0.162221f, 170 to -0.324443f, 175 to 0.162221f,
            187 to 0.162221f, 207 to -0.162221f
        )
    )

    @Test
    fun `无特征输入返回 null`() {
        assertNull(HashEmbed.embed(null))
        assertNull(HashEmbed.embed(""))
        assertNull(HashEmbed.embed("！！！，。"))   // 纯标点：无 CJK 无 ASCII 词元
        assertNotNull(HashEmbed.embed("a"))
    }

    @Test
    fun `确定性——同输入两算一致`() {
        val a = HashEmbed.embed("出门别淋雨记得看天气预报")
        val b = HashEmbed.embed("出门别淋雨记得看天气预报")
        assertNotNull(a)
        assertNotNull(b)
        assertTrueFloatArrayEquals(a!!, b!!)
    }

    private fun assertTrueFloatArrayEquals(a: FloatArray, b: FloatArray) {
        assertEquals(a.size, b.size)
        for (i in a.indices) assertEquals("维度 $i", a[i], b[i], 0.0f)
    }
}
