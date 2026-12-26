package com.pyassist.data

import java.security.MessageDigest
import kotlin.math.sqrt

/**
 * 哈希嵌入（pyext/memdb._embed 的 Kotlin 精确移植，HashEmbedTest 黄金向量对拍保证跨语言一致）：
 * 特征（CJK 单字半权 + CJK 二元组 + ASCII 词元）经 MD5 投影到 256 维（±1 符号随机投影），
 * TF 加权后 L2 归一化。确定性、离线、无模型文件。
 * 用途：Kotlin 侧调用方（WebApp JS 桥）免自带向量；Python 侧仍走 memdb._embed，
 * 两处产出同一向量空间，跨语言共享空间时检索可比。
 */
object HashEmbed {
    const val DIM = 256

    private val ASCII_WORD = Regex("[a-z0-9_]+")

    /** 特征提取（与 memdb._features 同语义）：无特征（null/空文本/纯标点）→ emptyMap。 */
    fun features(text: String?): Map<String, Double> {
        val t = (text ?: "").lowercase()
        if (t.isEmpty()) return emptyMap()
        val feats = LinkedHashMap<String, Double>()
        // CJK：单字半权 + 相邻二元组全权（"相邻"指 CJK 序列内相邻，与 Python findall 语义一致）
        val cjk = t.filter { it in '\u4e00'..'\u9fff' }
        for (ch in cjk) {
            val k = ch.toString()
            feats[k] = (feats[k] ?: 0.0) + 0.5
        }
        for (i in 0 until cjk.length - 1) {
            val g = cjk.substring(i, i + 2)
            feats[g] = (feats[g] ?: 0.0) + 1.0
        }
        for (m in ASCII_WORD.findAll(t)) {
            feats[m.value] = (feats[m.value] ?: 0.0) + 1.0
        }
        return feats
    }

    /**
     * 计算 256 维哈希嵌入；无特征返回 null（调用方应跳过稠密检索——
     * 与 memdb.ZvecMemoryDB.recall 的 `if not feats: return []` 守卫同语义）。
     */
    fun embed(text: String?): FloatArray? {
        val feats = features(text)
        if (feats.isEmpty()) return null
        val vec = DoubleArray(DIM)
        val md = MessageDigest.getInstance("MD5")
        for ((f, w) in feats) {
            val d = md.digest(f.toByteArray(Charsets.UTF_8))
            // Python: h = int.from_bytes(digest[:8], "little")（非负 int）。
            // Kotlin Long 有符号：h and 0xFF 与无符号 h % 256 等价（低 8 位两种解释一致）；
            // (h shr 62) and 1 算术右移后仍精确取到原 bit 62。
            var h = 0L
            for (i in 0 until 8) h = h or ((d[i].toLong() and 0xFF) shl (8 * i))
            val sign = if (((h shr 62) and 1L) == 1L) 1.0 else -1.0
            vec[(h and 0xFF).toInt()] += sign * w
        }
        var norm = 0.0
        for (v in vec) norm += v * v
        norm = if (norm > 0) sqrt(norm) else 1.0
        return FloatArray(DIM) { (vec[it] / norm).toFloat() }
    }
}
