package com.pyassist.api

import android.content.Context
import android.util.Log
import com.pyassist.data.UbuntuEnvManager
import com.pyassist.data.UpyWorkerManager
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Python→Kotlin：内置 proot Ubuntu 环境（P0 spike 已真机验证，P1 暴露脚本面）——
 * isReady/run 经 PyAssistBridge.ubuntu 暴露给 pyext.ubuntu；调用方是 Python 执行线程
 * （非主线程），runBlocking 同步阻塞可接受。环境安装/重置在主进程设置页完成，
 * :py 进程只读复用同一 filesDir（proot 来自 APK nativeLibraryDir，两进程共享）。
 */
class UbuntuApi(context: Context) {

    // UbuntuEnvManager 唯一依赖是 @ApplicationContext，直接构造即可（不走 Hilt——:py 进程无注入环境）
    private val env = UbuntuEnvManager(context.applicationContext)
    private val worker = UpyWorkerManager(context.applicationContext, env)

    /** Python→Kotlin：Ubuntu 环境是否就绪（proot 就位 + rootfs 已解压）；异常兜底 false。 */
    fun isReady(): Boolean = runCatching { env.isReady() }.getOrDefault(false)

    /**
     * Python→Kotlin：在 Ubuntu 环境内执行 shell 命令（bash -lc，stdout/stderr 合并，超时 destroy）→
     * JSON {"ready":true,"exit_code":N,"output":"<尾部输出，截 8192 字符>"}；
     * 未就绪 → {"ready":false}；异常兜底 null（Python 侧 None）。
     */
    fun run(cmd: String, timeoutSec: Int): String? = try {
        if (!env.isReady()) {
            """{"ready":false}"""
        } else {
            val tail = StringBuilder()
            val code = runBlocking {
                env.runCommand(cmd, timeoutSec.toLong().coerceAtLeast(1L) * 1000L) { line ->
                    if (tail.length > OUTPUT_ROLLING_CAP) tail.delete(0, tail.length - OUTPUT_ROLLING_CAP)
                    tail.append(line).append('\n')
                }
            }
            buildJsonObject {
                put("ready", true)
                put("exit_code", code)
                put("output", tail.toString().takeLast(OUTPUT_TAIL_MAX))
            }.toString()
        }
    } catch (t: Throwable) {
        Log.e(TAG, "run 执行失败", t)
        null
    }

    /**
     * Python→Kotlin：保证 upy worker（Ubuntu 常驻 Python，127.0.0.1:8899）可用——
     * 未跑则懒起（健康轮询最长 30s），已跑幂等，死亡自动重起。
     * 返回 JSON {"ok":true|false,"error":"..."}；异常兜底 {"ok":false}。
     */
    fun ensureWorker(): String = try {
        val ok = runBlocking { worker.ensureWorker() }
        """{"ok":$ok}"""
    } catch (t: Throwable) {
        Log.e(TAG, "ensureWorker 失败", t)
        """{"ok":false,"error":"${t.message ?: t.javaClass.simpleName}"}"""
    }

    /** Python→Kotlin：upy worker 状态 JSON（env_ready/script_installed/model_installed/healthy/health）；异常兜底 null。 */
    fun workerStatus(): String? = try {
        runBlocking { worker.statusJson() }
    } catch (t: Throwable) {
        Log.e(TAG, "workerStatus 失败", t)
        null
    }

    private companion object {
        const val TAG = "UbuntuApi"

        /** 返回给脚本的输出尾部上限（字符）。 */
        const val OUTPUT_TAIL_MAX = 8192

        /** 累计缓冲滚动上限（超长截头，防大输出撑爆内存）。 */
        const val OUTPUT_ROLLING_CAP = 16384
    }
}
