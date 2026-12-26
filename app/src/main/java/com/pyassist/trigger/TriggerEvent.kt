package com.pyassist.trigger

/** 一次触发的描述：目标脚本、触发器类型、附加上下文（extras 必须含 trigger 字段，见 TriggerManager）。 */
data class TriggerEvent(
    val scriptId: Long,
    val triggerType: String,
    val extras: Map<String, String> = emptyMap()
)
