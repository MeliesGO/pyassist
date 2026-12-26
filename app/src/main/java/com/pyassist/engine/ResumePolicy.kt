package com.pyassist.engine

import com.pyassist.data.LogRepository

/**
 * 长任务超时续跑判定（纯逻辑，无 Android 依赖，app/src/test 直测）。
 * 协议见 docs/核心链路加固方案.md「长任务 checkpoint/续跑协议」，向量 tools/tests/vectors/resume_chain.json。
 *
 * 生命周期：脚本 pyassist.checkpoint(state) 落盘 → 超时 TIMEOUT 终止时主进程判定本对象 →
 * 同脚本同触发源重跑并注入 resume=1/resume_seg=N/resume_chain=<链id> →
 * 全部完成时脚本调 checkpoint_done()（或 checkpoint(None)）清除，后续超时不再续跑。
 */
object ResumePolicy {
    /** 续跑链段数上限（含首段）：防 checkpoint 永远不清除导致的死循环。 */
    const val MAX_SEGMENTS = 20

    /** extras 键：本段为续跑段时 = "1"（首段不带此键）。 */
    const val EXTRA_RESUME = "resume"

    /** extras 键：段序号，0=首段，续跑段递增。 */
    const val EXTRA_RESUME_SEG = "resume_seg"

    /** extras 键：续跑链 id（首段生成 UUID，后续段继承，run_logs.chainId 同值）。 */
    const val EXTRA_RESUME_CHAIN = "resume_chain"

    /** 从 extras 解析段序号（缺省/非法 = 0 首段）。 */
    fun segOf(extras: Map<String, String>): Int =
        extras[EXTRA_RESUME_SEG]?.toIntOrNull()?.coerceAtLeast(0) ?: 0

    /**
     * 该不该续：超时终止 且 有未完成 checkpoint 且 非手动停止 且 下一段不超上限。
     * @param seg 当前段序号（0=首段）；续跑产生第 seg+1 段，故要求 seg+1 < MAX_SEGMENTS。
     */
    fun shouldResume(status: String, hasCheckpoint: Boolean, manualStop: Boolean, seg: Int): Boolean =
        status == LogRepository.STATUS_TIMEOUT && hasCheckpoint && !manualStop && seg + 1 < MAX_SEGMENTS

    /**
     * 构造续跑段的 extras（⚠️ 文档外决策：继承原触发器全部 extras，再覆盖续跑三键——
     * 脚本在各段看到与首次触发一致的上下文，只需要 checkpoint 里的进度）。
     */
    fun resumeExtras(original: Map<String, String>, chainId: String, seg: Int): Map<String, String> =
        original + mapOf(
            EXTRA_RESUME to "1",
            EXTRA_RESUME_SEG to (seg + 1).toString(),
            EXTRA_RESUME_CHAIN to chainId
        )
}
