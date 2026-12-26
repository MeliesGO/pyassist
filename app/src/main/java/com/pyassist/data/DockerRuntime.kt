package com.pyassist.data

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Docker 镜像直跑运行时（主进程进程生命周期，Phase1）：服务定义持久化（<工作区>/services/docker/<name>.json，
 * 容错坏 JSON）、顶层 proot 直挂镜像 rootfs（ubuntuDir/docker/<safe>/bundle/rootfs，buildProotCommand 泛化版）
 * spawn、stdout/stderr 落 <工作区>/services/logs/docker-<name>.log（1MB 截断滚动，照服务日志惯例）、
 * on-failure 崩溃重拉（指数退避 1s→60s、跑满 10s 清零连击、连崩 >5 进失败态，常量与 upy supervisor 同源）、
 * App 冷启动按 autostart 重拉（PyAssistApp 登记）。
 *
 * ⚠️ 保活弱于 upy 托管：upy supervisor 跑在 ubuntu proot 内、不能 spawn 顶层 proot（嵌套 proot 内层 loader
 * 被 SELinux 拒 exec，exit 182——2026-09-25 尖刺实证），故 docker 服务不进 upy 体系、由本类在主进程直接
 * 管理 Process：主进程死则服务死，App 冷启动按 autostart 重拉，无 worker 级守护。
 * 镜像 rootfs 不依赖 Ubuntu 环境本体（proot 二进制在 APK nativeLibraryDir），环境未装也能跑已拉取的镜像。
 * 一切 suspend 函数均在 Dispatchers.IO 执行。
 */
@Singleton
class DockerRuntime @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val env: UbuntuEnvManager,
    private val images: DockerImageManager
) {
    /** 运行态（UI 状态灯映射用；STOPPED 无槽位时由 listInfos 推导，不进 slots）。 */
    enum class RunState { RUNNING, WAITING, FAILED, STOPPED }

    /** 列表行投影（定义 + 运行态 + 镜像摘要；UI 直接消费）。 */
    data class DockerInfo(
        val name: String,
        val def: DockerImageCore.DockerDef?,
        val defError: String?,
        val state: RunState,
        val pid: Int?,
        val uptimeS: Long,
        val consecutiveRestarts: Int,
        val totalRestarts: Int,
        val lastExitCode: Int?,
        val nextRetryInS: Int,
        /** 定义指向的镜像 rootfs 不在（未拉取/被删）。 */
        val imageMissing: Boolean,
        val exposedPorts: List<Int>,
        val lowPorts: List<Int>
    )

    /** 运行槽位（进程句柄 + 重拉计数；全部可变字段均在 [lock] 下读写）。 */
    private class Slot(
        var def: DockerImageCore.DockerDef,
        var proc: Process? = null,
        var state: RunState = RunState.STOPPED,
        var startedAtMs: Long = 0L,
        var consecutiveRestarts: Int = 0,
        var totalRestarts: Int = 0,
        var lastExitCode: Int? = null,
        var nextRetryAtMs: Long = 0L,
        var manualStop: Boolean = false,
        var writer: LogWriter? = null
    )

    private val defsDir get() = File(WorkspaceManager.rootOf(ctx), "services/docker")
    private val logsDir get() = File(WorkspaceManager.rootOf(ctx), "services/logs")
    private val nativeLibDir: File get() = File(ctx.applicationInfo.nativeLibraryDir)

    private val slots = ConcurrentHashMap<String, Slot>()
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // ─── 定义读写 ───

    /** 读服务定义（坏 JSON → null；编辑预填/启动解析用）。 */
    suspend fun loadDef(name: String): DockerImageCore.DockerDef? = withContext(Dispatchers.IO) {
        runCatching { DockerImageCore.parseDockerDef(File(defsDir, "$name.json").readText()) }.getOrNull()
    }

    /** 新建/更新定义（先本地校验再落盘；运行中的槽位定义跟随，下次重拉生效——照 upy svc_save 语义）。 */
    suspend fun saveDef(def: DockerImageCore.DockerDef): String? = withContext(Dispatchers.IO) {
        DockerImageCore.validateDockerDef(def)?.let { return@withContext it }
        defsDir.mkdirs()
        File(defsDir, "${def.name}.json").writeText(DockerImageCore.dockerDefToJson(def))
        synchronized(lock) { slots[def.name]?.def = def }
        null
    }

    /** 自启开关（读定义原文改单字段，其余不动）。 */
    suspend fun setAutostart(name: String, on: Boolean): String? = withContext(Dispatchers.IO) {
        val def = loadDef(name) ?: return@withContext "定义缺失或损坏：services/docker/$name.json"
        saveDef(def.copy(autostart = on))
    }

    // ─── 启停 ───

    /** 启动服务（幂等：运行中/待重拉直接拒绝）；返回错误文案，null=成功。 */
    suspend fun start(name: String): String? = withContext(Dispatchers.IO) {
        val def = loadDef(name) ?: return@withContext "定义缺失或损坏：services/docker/$name.json"
        synchronized(lock) {
            val slot = slots.getOrPut(name) { Slot(def) }
            if (slot.state == RunState.RUNNING || slot.state == RunState.WAITING) {
                return@withContext "「$name」已在运行/待重拉"
            }
            slot.def = def
            slot.manualStop = false
            slot.consecutiveRestarts = 0
            slot.state = RunState.STOPPED
        }
        spawnNow(name)
    }

    /** 停止服务（手动停不打重拉；幂等——未运行直接 null）。 */
    suspend fun stop(name: String): String? = withContext(Dispatchers.IO) {
        val slot = synchronized(lock) { slots[name] } ?: return@withContext null
        synchronized(lock) { slot.manualStop = true }
        slot.proc?.let { p ->
            p.destroy()
            val t0 = System.currentTimeMillis()
            while (p.isAlive && System.currentTimeMillis() - t0 < 2_000) Thread.sleep(100)
            if (p.isAlive) p.destroyForcibly()
        }
        // WAITING 槽位无进程无 waiter 收尾，这里直接摘；RUNNING 槽位由 watchExit 见 manualStop 摘除
        synchronized(lock) {
            if (slot.proc == null) {
                slot.writer?.close()
                slot.writer = null
                slots.remove(name, slot)
            }
        }
        null
    }

    /** 重启（先停后起；停止失败不阻断）。 */
    suspend fun restart(name: String): String? = withContext(Dispatchers.IO) {
        stop(name)
        start(name)
    }

    /** spawn 顶层 proot 直挂镜像 rootfs（镜像 env+用户 env 合并注入，WorkingDir 缺则建——docker 语义）。 */
    private fun spawnNow(name: String): String? {
        val slot = synchronized(lock) { slots[name] } ?: return "定义缺失"
        val def = slot.def
        val safe = DockerImageCore.safeImageName(def.image)
        val rootfs = images.bundleRootfs(safe)
        if (!rootfs.isDirectory) return "镜像未拉取（docker/$safe）——先「拉取镜像」"
        // 容器镜像 resolv.conf 常缺失（依赖 Docker 内嵌 DNS 127.0.0.11，proot 里没有）→
        // 启动前写公共 DNS，否则 getaddrinfo EAI_AGAIN（n8n 配 API key 验证实测）
        UbuntuEnvCore.writeResolvConf(rootfs)
        val cfg = images.loadMeta(safe)?.config
        val shellCmd = DockerImageCore.resolveRunCmd(def, cfg)
            ?: return "无启动命令：镜像无 entrypoint/cmd，请在定义里填启动命令"
        // 镜像默认命令是单 argv 合并语义，前挂 exec 让服务进程替换 sh，退出码/信号直达
        val finalCmd = if (def.cmd.isBlank()) "exec $shellCmd" else shellCmd
        val workDir = cfg?.workingDir?.takeIf { it.isNotBlank() } ?: "/"
        File(rootfs, workDir.removePrefix("/")).mkdirs()
        val cmd = UbuntuEnvCore.buildProotCommand(
            nativeLibDir, env.ubuntuDir, resolveWsRoot(), finalCmd,
            rootfs = rootfs,
            guestWorkDir = workDir,
            guestShell = listOf("/bin/sh", "-c"),
            guestEnv = DockerImageCore.mergedGuestEnv(cfg?.env ?: emptyMap(), def.env)
        )
        File(env.ubuntuDir, "tmp").mkdirs()
        val pb = ProcessBuilder(cmd).directory(env.ubuntuDir).redirectErrorStream(true)
        pb.environment().putAll(UbuntuEnvCore.prootEnv(nativeLibDir, env.ubuntuDir))
        val proc = try {
            pb.start()
        } catch (e: Exception) {
            return "spawn 失败：${e.message}"
        }
        val writer = LogWriter(logFile(name))
        DockerImageCore.lowPortHint(cfg?.lowPorts ?: emptyList())?.let { writer.append("[pyassist] $it") }
        writer.append("[pyassist] 启动：$finalCmd")
        synchronized(lock) {
            slot.proc = proc
            slot.writer = writer
            slot.state = RunState.RUNNING
            slot.startedAtMs = System.currentTimeMillis()
            slot.nextRetryAtMs = 0L
        }
        pumpOutput(proc, writer)
        watchExit(name, proc)
        Log.i(TAG, "docker 服务「$name」已启动（镜像 $safe）")
        return null
    }

    /** 守护线程泵子进程合并输出 → 日志文件（阻塞 readLine，进程死 EOF 收尾）。 */
    private fun pumpOutput(proc: Process, writer: LogWriter) {
        Thread {
            runCatching {
                proc.inputStream.bufferedReader().use { r ->
                    while (true) writer.append(r.readLine() ?: break)
                }
            }.onFailure { Log.w(TAG, "读 docker 服务输出中断", it) }
        }.apply { isDaemon = true; name = "docker-svc-out" }.start()
    }

    /** 退出看护（on-failure 重拉，退避/连击/稳定阈值常量照 upy supervisor 双端契约）。 */
    private fun watchExit(name: String, proc: Process) {
        scope.launch {
            val code = runCatching { proc.waitFor() }.getOrDefault(-1)
            var respawnAtMs = 0L
            synchronized(lock) {
                val slot = slots[name] ?: return@launch
                if (slot.proc !== proc) return@launch   // 旧实例收尾（已被重启换柄）
                slot.proc = null
                slot.lastExitCode = code
                val uptimeMs = System.currentTimeMillis() - slot.startedAtMs
                // 照 upy：跑满稳定阈值（10s）的退出清零连击后再计本次——快崩快起才会累计进 failed
                if (uptimeMs >= ServiceSupervisorCore.STABLE_MS) slot.consecutiveRestarts = 0
                when {
                    slot.manualStop -> {
                        slot.writer?.append("[pyassist] 已手动停止（退出码 $code）")
                        slots.remove(name)
                    }
                    slot.def.restart != ServiceSupervisorCore.RestartPolicy.ON_FAILURE -> {
                        slot.writer?.append("[pyassist] 已退出（码 $code，restart=no 不重拉）")
                        slots.remove(name)
                    }
                    ServiceSupervisorCore.shouldGiveUp(slot.consecutiveRestarts + 1) -> {
                        slot.consecutiveRestarts += 1
                        slot.totalRestarts += 1
                        slot.state = RunState.FAILED
                        slot.writer?.append(
                            "[pyassist] 退出码 $code，连崩超限（>${ServiceSupervisorCore.MAX_RESTARTS}）进失败态；手动启动可复活"
                        )
                    }
                    else -> {
                        slot.consecutiveRestarts += 1
                        slot.totalRestarts += 1
                        slot.state = RunState.WAITING
                        val backoff = ServiceSupervisorCore.backoffDelayMs(slot.consecutiveRestarts)
                        slot.nextRetryAtMs = System.currentTimeMillis() + backoff
                        slot.writer?.append("[pyassist] 退出码 $code，${backoff / 1000}s 后第 ${slot.consecutiveRestarts} 次重拉")
                        respawnAtMs = slot.nextRetryAtMs
                    }
                }
                slot.writer?.close()
                slot.writer = null
            }
            if (respawnAtMs > 0L) {
                val wait = respawnAtMs - System.currentTimeMillis()
                if (wait > 0) delay(wait)
                val go = synchronized(lock) {
                    val s = slots[name]
                    s != null && !s.manualStop && s.state == RunState.WAITING && s.proc == null
                }
                if (go) {
                    spawnNow(name)?.let { err ->
                        appendSysLog(name, "重拉 spawn 失败：$err")
                        synchronized(lock) { slots[name]?.state = RunState.FAILED }
                    }
                }
            }
        }
    }

    // ─── 状态 / 日志 ───

    /** 全部 docker 服务投影（定义文件 ∪ 运行槽位并集；坏 JSON 行 defError 展示）。 */
    suspend fun listInfos(): List<DockerInfo> = withContext(Dispatchers.IO) {
        val defs = LinkedHashMap<String, Pair<DockerImageCore.DockerDef?, String?>>()
        defsDir.listFiles()?.filter { it.isFile && it.name.endsWith(".json") }?.sortedBy { it.name }?.forEach { f ->
            val parsed = runCatching { DockerImageCore.parseDockerDef(f.readText()) }
            val name = parsed.getOrNull()?.name ?: f.name.removeSuffix(".json")
            defs[name] = parsed.getOrNull() to parsed.exceptionOrNull()?.message
        }
        val names = defs.keys + slots.keys
        names.map { name ->
            val (def, defErr) = defs[name] ?: (null to null)
            val slot = slots[name]
            val safe = def?.image?.let { DockerImageCore.safeImageName(it) }
            val meta = safe?.let { images.loadMeta(it) }
            val ports = meta?.config?.exposedPorts ?: emptyList()
            DockerInfo(
                name = name,
                def = def,
                defError = defErr,
                state = slot?.state ?: RunState.STOPPED,
                pid = slot?.proc?.takeIf { it.isAlive }?.let { procPid(it) },
                uptimeS = slot?.takeIf { it.state == RunState.RUNNING }
                    ?.let { (System.currentTimeMillis() - it.startedAtMs) / 1000 } ?: 0L,
                consecutiveRestarts = slot?.consecutiveRestarts ?: 0,
                totalRestarts = slot?.totalRestarts ?: 0,
                lastExitCode = slot?.lastExitCode,
                nextRetryInS = slot?.takeIf { it.state == RunState.WAITING }
                    ?.let { ((it.nextRetryAtMs - System.currentTimeMillis()) / 1000).toInt().coerceAtLeast(0) } ?: 0,
                imageMissing = def != null && safe != null && !images.imagePulled(safe),
                exposedPorts = ports,
                lowPorts = ports.filter { it in 1 until 1024 }
            )
        }.sortedBy { it.name }
    }

    /** 日志尾 N 行（默认 200；文件 ≤1MB 全读截尾即可）。 */
    suspend fun tailLog(name: String, lines: Int = 200): List<String> = withContext(Dispatchers.IO) {
        val f = logFile(name)
        if (!f.isFile) return@withContext emptyList()
        f.readLines().let { if (it.size > lines) it.takeLast(lines) else it }
    }

    /**
     * 删除服务：先停；定义文件删除、日志保留（照 upy 惯例）；[deleteRootfs]=true 且无其他服务
     * 共用同镜像时连镜像 rootfs 一起删。返回结果文案（直接进输出区）。
     */
    suspend fun remove(name: String, deleteRootfs: Boolean): String = withContext(Dispatchers.IO) {
        stop(name)
        val def = loadDef(name)
        File(defsDir, "$name.json").delete()
        var note = "已删除「$name」（日志保留在 services/logs/）"
        if (deleteRootfs && def != null) {
            val sharedByOther = defsDir.listFiles()
                ?.filter { it.isFile && it.name != "$name.json" }
                ?.mapNotNull { DockerImageCore.parseDockerDefOrNull(it.readText()) }
                ?.any { it.image == def.image } == true
            if (sharedByOther) {
                note += "；镜像 rootfs 被其他服务共用，保留"
            } else {
                images.remove(DockerImageCore.safeImageName(def.image))
                note += "；镜像 rootfs 已一并删除"
            }
        }
        note
    }

    /** App 冷启动按 autostart 重拉（仅主进程调；逐服务容错，全部幂等；不依赖 Ubuntu 环境）。 */
    suspend fun warmupOnAppStart() = withContext(Dispatchers.IO) {
        defsDir.listFiles()?.filter { it.isFile && it.name.endsWith(".json") }?.forEach { f ->
            val def = DockerImageCore.parseDockerDefOrNull(f.readText()) ?: return@forEach
            if (!def.autostart) return@forEach
            start(def.name)?.let { Log.w(TAG, "autostart「${def.name}」：$it") }
        }
    }

    // ─── 内部工具 ───

    private fun logFile(name: String): File = File(logsDir, DockerImageCore.dockerLogFileName(name))

    /** 取子进程 pid 展示用（android.jar 桩缺 java.lang.Process.pid()，反射运行时实现；拿不到 → null 不显示）。 */
    private fun procPid(proc: Process): Int? = runCatching {
        (proc.javaClass.getMethod("pid").invoke(proc) as? Number)?.toInt()
    }.getOrNull()

    /** 槽位系统行（启动/退出/重拉事件）写日志。 */
    private fun appendSysLog(name: String, msg: String) {
        synchronized(lock) { slots[name]?.writer }?.append("[pyassist] $msg")
    }

    /** 工作区挂载点宿主侧解析（照 UbuntuEnvManager 防御惯例：/saf/ 伪路径跳过，其余先 mkdirs）。 */
    private fun resolveWsRoot(): File? {
        val root = WorkspaceManager.rootOf(ctx)
        if (root.path.startsWith(WorkspaceManager.SAF_PATH_PREFIX)) return null
        root.mkdirs()
        return root
    }

    /** 服务日志写器：追加 + 1MB 轮转（旧档只留 .1；阈值与 upy supervisor 双端契约同源）。 */
    private class LogWriter(private val file: File) {
        private var out: BufferedWriter? = null
        private var size: Long = if (file.isFile) file.length() else 0L

        @Synchronized
        fun append(line: String) {
            runCatching {
                val bytes = line.toByteArray(Charsets.UTF_8).size + 1
                if (ServiceSupervisorCore.shouldRotate(size, bytes)) rotate()
                if (out == null) {
                    file.parentFile?.mkdirs()
                    out = BufferedWriter(OutputStreamWriter(FileOutputStream(file, true), Charsets.UTF_8))
                }
                out!!.write(line)
                out!!.newLine()
                out!!.flush()
                size += bytes
            }.onFailure { Log.w(TAG, "写服务日志失败", it) }
        }

        @Synchronized
        fun close() {
            runCatching { out?.close() }
            out = null
        }

        private fun rotate() {
            runCatching { out?.close() }
            out = null
            val old = File(file.parentFile, file.name + ".1")
            old.delete()
            file.renameTo(old)
            size = 0L
        }
    }

    private companion object {
        const val TAG = "DockerRuntime"
    }
}
