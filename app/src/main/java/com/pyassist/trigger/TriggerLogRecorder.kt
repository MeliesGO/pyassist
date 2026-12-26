package com.pyassist.trigger

import android.content.Context
import android.util.Log
import com.pyassist.data.db.TriggerLogEntity
import com.pyassist.di.AppEntryPoint
import dagger.hilt.android.EntryPointAccessors

/**
 * 触发器评估日志记录器（D1 排障可见性）：自动触发链路（事件/通知/定时/PY_EVENT）每次评估
 * 落一行 trigger_logs——fire 成功记来源（执行结果在 run_logs），未触发记原因（未满足条件/
 * 限频/防自触发）。手动/HTTP/深链等用户主动发起的触发不记录（用户自己知道，只添噪音）。
 *
 * 判定点分布在主进程（通知监听/静态 Receiver）与 :py 进程（PythonService 内动态事件源），
 * 统一经 EntryPointAccessors 取本进程 DAO 写库（Room 文件两进程共享，多实例失效通知已开，
 * 总览页 Flow 对 :py 写入也能实时刷新）；记录失败只告警不抛出——日志不能反过来卡触发链路。
 */
object TriggerLogRecorder {

    private const val TAG = "TriggerLogRecorder"

    /** 单触发器保留条数（超出裁掉最旧的，防高频事件撑爆表）。 */
    private const val KEEP_PER_TRIGGER = 50

    /** 全库保留时长（触发器删除后的孤儿行兜底清理）。 */
    private const val RETENTION_MS = 14L * 24 * 60 * 60 * 1000

    /** 记一次评估结果。reason 建议带上下文（事件名/条件摘要/包名标题），展示在触发器总览页；
     *  detail 存判定链明细（P2：逐项条件评估/冷却剩余秒数/限频间隔），触发器详情视图展开看。 */
    suspend fun log(context: Context, triggerId: Long, fired: Boolean, reason: String, detail: String = "") {
        try {
            val dao = EntryPointAccessors.fromApplication(
                context.applicationContext, AppEntryPoint::class.java
            ).triggerLogDao()
            val now = System.currentTimeMillis()
            dao.insert(TriggerLogEntity(triggerId = triggerId, ts = now, fired = fired, reason = reason, detail = detail))
            dao.pruneForTrigger(triggerId, KEEP_PER_TRIGGER)
            dao.pruneBefore(now - RETENTION_MS)
            // A+B 观察聚合器：命中事件镜像进 DataSpace「triggers」空间（未触发的跳过——
            // 高频事件的"未满足"会灌库，排障语义由 trigger_logs 本表承担）
            if (fired) {
                com.pyassist.data.DataSpaceWriter.append(
                    context, "triggers",
                    org.json.JSONObject().put("trigger_id", triggerId).put("reason", reason.take(80)),
                    now
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "触发器评估日志写入失败 triggerId=$triggerId", t)
        }
    }
}
