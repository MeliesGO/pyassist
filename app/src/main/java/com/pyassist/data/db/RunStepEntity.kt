package com.pyassist.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** agent 运行的结构化步骤（分类日志 P1）：__PA__ 事件在产生处（ExecutionBus）解析入库，
 *  详情页按 logId 拉步骤时间线，不再从 100KB 文本里考古。普通脚本无步骤。 */
@Entity(tableName = "run_steps", indices = [Index(value = ["logId"])])
data class RunStepEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** 所属运行（run_logs.id，级联随日志清理）。 */
    val logId: Long,
    /** 步骤序号（单次运行内递增）。 */
    val seq: Int,
    /** tool_call=工具调用（带参数）/tool_done=工具完成（带成败）/thought=思考/plan=计划/stage=阶段/say=回复。 */
    val kind: String,
    /** 工具名或阶段名（thought/plan/say 为空）。 */
    val name: String = "",
    /** 参数或内容摘要（截断）。 */
    val argsBrief: String = "",
    /** -1=无成败语义，0=失败，1=成功（tool_done 专用）。 */
    val ok: Int = -1,
    /** 步骤时间 epoch 毫秒（步骤耗时 = 与下一步的 ts 差，展示层算）。 */
    val ts: Long = 0
)
