package com.pyassist.trigger.schedule

import com.pyassist.engine.CronEval
import com.pyassist.engine.ExecutionBus
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 下次触发时间计算器：Kotlin→Python，把 cron 表达式经 ExecutionBus 送到 :py 进程的
 * cron_helper（croniter）计算。ExecutionBus 内部先绑定/启动 PythonService 再补发消息，
 * 服务未启动的时序由此处理（Chaquopy 调用全部发生在服务侧单线程，遵守线程纪律）。
 */
@Singleton
class NextRunCalculator @Inject constructor(
    private val executionBus: ExecutionBus
) {

    /**
     * 校验 cron 表达式并计算下次触发时间。
     * @param fromTsSec 计算基准（秒级 epoch），<=0 表示从当前时间算
     * @return CronEval(valid, nextAt)；表达式非法或服务不可用时 valid=false、nextAt=-1
     */
    suspend fun eval(cronExpr: String, fromTsSec: Double = 0.0): CronEval =
        executionBus.cronEval(cronExpr, fromTsSec)
}
