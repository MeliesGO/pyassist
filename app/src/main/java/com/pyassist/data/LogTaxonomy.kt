package com.pyassist.data

/**
 * 日志分类学与错误归类（分类日志 P1 纯函数层，JVM 单测直测）。
 * category：script/agent/system/external/webapp（webapp 保留——scriptId=0 的容器运行暂时归 agent，
 * 无法与 skill 定时区分，待后续显式传 category 再细分）；errorKind：非失败终态一律空串。
 */
object LogTaxonomy {

    const val SCRIPT = "script"
    const val AGENT = "agent"
    const val TRIGGER = "trigger"
    const val SYSTEM = "system"
    const val EXTERNAL = "external"
    const val WEBAPP = "webapp"

    /** 终态不留痕的触发类型：高频内部状态机喂数通道（EventTriggerDispatcher 喂情境状态机等），
     *  不是给用户看的运行记录——刷事件会把日志页和 runs 观察空间灌爆。 */
    val NO_PERSIST_TRIGGER_TYPES: Set<String> = setOf("SITUATION")

    /** 本次 finishLog 是否落终态留痕：RUNNING（执行中簿记）与非常驻触发类型一律留；
     *  常驻喂数通道终态不留（LogRepository 连行带步骤流删除）。纯函数，JVM 单测直测。 */
    fun shouldPersist(triggerType: String, status: String): Boolean =
        status == LogRepository.STATUS_RUNNING || triggerType !in NO_PERSIST_TRIGGER_TYPES

    /** 从 (scriptId, triggerType) 推导分类（写入与迁移回填同一规则——同一契约两端执行）。 */
    fun categoryOf(scriptId: Long, triggerType: String): String = when {
        scriptId == -1L -> AGENT                       // 内置语音助手
        scriptId == -2L || scriptId == -3L -> SYSTEM   // vdbbench / 语义重建
        scriptId == 0L && triggerType == "manual" -> SYSTEM   // kbimport 等本体能力通道
        scriptId == 0L -> AGENT                        // run_task/反思/目标/实时任务/通知摘要
        triggerType == "mcp" || triggerType == "http" || triggerType == "device" -> EXTERNAL
        else -> SCRIPT
    }

    /** 终态错误归类：status + 输出尾部规则匹配（network > llm > permission > syntax > unknown）。 */
    fun errorKindOf(status: String, outputTail: String): String = when (status) {
        LogRepository.STATUS_SUCCESS, LogRepository.STATUS_RUNNING -> ""
        LogRepository.STATUS_TIMEOUT -> "timeout"
        LogRepository.STATUS_KILLED -> "killed"
        LogRepository.STATUS_CANCELED -> "canceled"
        else -> {
            val t = outputTail.takeLast(2000)
            when {
                t.contains("ConnectError") || t.contains("ReadTimeout") ||
                    t.contains("ConnectTimeout") || t.contains("Connection refused") ||
                    t.contains("URLError") || t.contains("HTTPError") ||
                    t.contains("Network is unreachable") -> "network"
                t.contains("401") || t.contains("402") || t.contains("403") ||
                    t.contains("api_key", true) || t.contains("API key", true) ||
                    t.contains("quota", true) || t.contains("rate limit", true) -> "llm"
                t.contains("Permission", true) || t.contains("权限") ||
                    t.contains("未授权") -> "permission"
                t.contains("SyntaxError") || t.contains("IndentationError") ||
                    t.contains("NameError") || t.contains("AttributeError") ||
                    t.contains("TypeError") || t.contains("ImportError") ||
                    t.contains("ModuleNotFoundError") -> "syntax"
                else -> "unknown"
            }
        }
    }
}
