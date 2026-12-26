package com.pyassist.trigger.voice

import com.pyassist.data.db.SkillEntity

/**
 * 技能触发词匹配的纯函数核心（B3/B4 评审修复；JVM 单测直调，VoiceCommandDispatcher 委托这里）。
 *
 * - B3 否定/疑问过滤：指令含「不要/别/不用/取消/为什么/怎么」标记时整单跳过技能拦截——
 *   「我不要打卡了」含触发词「打卡」但语义是放弃，绝不能命中技能。
 * - 中文触发词保留子串匹配（中文无可靠词边界，整词/首尾锚定误伤正常指令），最长触发词优先防短词抢跑。
 * - B4 调用点在本地快速意图之前（dispatchInternal 内）：用户显式建的技能优先于内置快速意图
 *   （电量/几点/停止…），触发词恰好等于本地词的技能因此改变既有行为（有意为之，测试钉死）。
 */
object SkillTriggerMatch {

    /**
     * 否定/疑问标记（子串命中即整单跳过技能拦截）。
     * 「别」按单子串处理——会误伤「别人/别的」等说法（技能不触发、回落 LLM，代价可接受），
     * 换来否定句绝不误触发技能；本地停止词（别跑了/别说了…）也因此天然不被技能遮蔽。
     */
    val BLOCK_MARKERS = listOf("不要", "别", "不用", "取消", "为什么", "怎么")

    /** 指令是否被否定/疑问过滤拦下（跳过技能拦截）。 */
    fun isBlocked(command: String): Boolean = BLOCK_MARKERS.any { command.contains(it) }

    /** 启用技能里选触发词命中者（子串匹配，最长优先）；被过滤/无命中返回 null。 */
    fun pick(skills: List<SkillEntity>, command: String): SkillEntity? {
        if (isBlocked(command)) return null
        return skills
            .filter { it.triggerPhrase.isNotBlank() && command.contains(it.triggerPhrase) }
            .maxByOrNull { it.triggerPhrase.length }
    }
}
