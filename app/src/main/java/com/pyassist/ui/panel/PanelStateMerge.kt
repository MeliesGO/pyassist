package com.pyassist.ui.panel

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 面板状态合并写（供桌面小组件等面板页外调用方使用）。
 * 与 PanelScreen.writeStateFileSync 同源同语义（照抄，不许简化——B5/B7 跨进程并发血泪史）：
 * .lock 旁车文件 tryLock 重试 3 次（与 Python panel.py 的 fcntl 是同一把记录锁）、抢不到放弃本次
 * （绝不带锁阻塞调用方）、锁内读旧 JSON → 合并 values → tmp+rename 原子写；一切异常吞掉不崩调用方。
 * PanelScreen 那份后续可收编到此处复用，本次不动它。
 * ⚠️ 与 PanelScreen 版唯一差异：JSON 读写用 kotlinx-serialization 而非 org.json——org.json 在
 * 本地单测是 android.jar 桩（"not mocked" 全抛异常），不换库则本类完全不可单测；
 * 产物同为标准 JSON（Python json.dump / org.json 均可解析），锁与原子写语义逐字保留。
 */
object PanelStateMerge {

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * 把 values 合并进 stateDir/{panelId}.json 的 "values" 对象（同键覆盖，旧键与 values 之外的
     * 根字段——log/data 等——原样保留）。panelId 空 / values 空直接返回（不建任何文件，含 .lock）。
     * 注意：stateDir 不存在时 RandomAccessFile 抛异常被吞 = 静默放弃，调用方需自行 mkdirs
     * （与 PanelScreen 进页先 mkdirs 的用法一致）。
     */
    fun mergeValues(stateDir: File, panelId: String, values: Map<String, String>) {
        if (panelId.isBlank() || values.isEmpty()) return
        val stateFile = File(stateDir, "${panelId}.json")
        val lockFile = File(stateDir, "${panelId}.json.lock")
        try {
            java.io.RandomAccessFile(lockFile, "rw").use { raf ->
                var lock: java.nio.channels.FileLock? = null
                for (attempt in 1..3) {
                    lock = try { raf.channel.tryLock() } catch (_: Exception) { null }
                    if (lock != null) break
                    try { Thread.sleep(50) } catch (_: InterruptedException) { return }
                }
                if (lock == null) return  // Python 侧持续占锁：放弃本次，绝不带锁阻塞调用方
                try {
                    // 坏文件（半截 JSON/根非对象）：org.json 版抛异常被外层吞 = 放弃本次，此处等价 return
                    val obj = if (stateFile.exists()) {
                        json.parseToJsonElement(stateFile.readText()) as? JsonObject ?: return
                    } else JsonObject(emptyMap())
                    val v = (obj["values"] as? JsonObject)?.toMutableMap() ?: mutableMapOf()
                    values.forEach { (k, value) -> v[k] = JsonPrimitive(value) }
                    val merged = obj.toMutableMap()
                    merged["values"] = JsonObject(v)
                    val tmp = File(stateDir, "${panelId}.json.tmp")
                    tmp.writeText(JsonObject(merged).toString())
                    tmp.renameTo(stateFile)
                } finally {
                    lock.release()
                }
            }
        } catch (_: Exception) {
        }
    }
}
