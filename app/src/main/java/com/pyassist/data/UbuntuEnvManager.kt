package com.pyassist.data

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 内置 Ubuntu 环境（P0 spike）Android 粘合层：files/ubuntu 下的安装/状态探测/命令执行/重置。
 * 下载与解包纯逻辑在 [UbuntuEnvCore]（JVM 可测）；本类只做 IO 粘合，与 Chaquopy 无关。
 * 一切 suspend 函数均在 Dispatchers.IO 执行，严禁主线程调用阻塞版。
 */
@Singleton
class UbuntuEnvManager @Inject constructor(@ApplicationContext private val ctx: Context) {

    val ubuntuDir: File get() = File(ctx.filesDir, "ubuntu")
    private val cacheDir get() = File(ubuntuDir, "cache")
    private val rootfsDir get() = File(ubuntuDir, "rootfs")

    /** proot 及依赖以 lib*.so 形态打进 APK（nativeLibraryDir，apk_data_file 域不受 app_data_file 的 exec 禁令）。 */
    private val nativeLibDir: File get() = File(ctx.applicationInfo.nativeLibraryDir)

    /** 环境就绪：APK 内 proot 就位 + rootfs 已解压（etc/os-release 在）。 */
    fun isReady(): Boolean =
        File(nativeLibDir, "libproot.so").canExecute() && File(rootfsDir, "etc/os-release").isFile

    /** 有残留（装了一半或已安装），用于决定「重置」按钮可用性。 */
    fun hasResidue(): Boolean = ubuntuDir.exists()

    /**
     * 工作区挂载点宿主侧路径（proot 内 [UbuntuEnvCore.SHARED_MOUNT_GUEST]）：
     * 与 WorkspaceManager 同源解析（prefs workspace_root，缺省 files/workspace；
     * SAF uri 根本身就被 rootOf 回落默认根，天然不在此挂载）。
     */
    fun sharedMountRoot(): File = WorkspaceManager.rootOf(ctx)

    /** 解析用于 -b 挂载的工作区根：/saf/ 伪路径（防御，rootOf 不会产生）跳过挂载；其余先 mkdirs 再挂。 */
    private fun resolveMountRoot(): File? {
        val root = sharedMountRoot()
        if (root.path.startsWith(WorkspaceManager.SAF_PATH_PREFIX)) return null
        root.mkdirs()   // proot 挂不存在路径会报错
        return root
    }

    /**
     * 一键安装：下载 Ubuntu rootfs（已存在且大小对的缓存直接复用）→ 解压 →
     * DNS 与 apt 镜像改写 → 清缓存。proot 运行库已内置于 APK，无需下载。
     * [onStage] 阶段文案、[onProgress] 下载百分比（-1=不确定）、[onLog] 输出区行。
     */
    suspend fun install(
        onStage: (String) -> Unit,
        onProgress: (Int) -> Unit,
        onLog: (String) -> Unit
    ) = withContext(Dispatchers.IO) {
        cacheDir.mkdirs()
        onStage("下载 Ubuntu rootfs（约 61MB）…")
        val tar = File(cacheDir, UbuntuEnvCore.ROOTFS_FILE_NAME)
        if (tar.length() != UbuntuEnvCore.ROOTFS_SIZE) {
            onLog("下载 ${UbuntuEnvCore.ROOTFS_FILE_NAME}…")
            UbuntuEnvCore.downloadWithRetry(UbuntuEnvCore.ROOTFS_URL, tar, UbuntuEnvCore.ROOTFS_SIZE) { done, total ->
                onProgress(if (total > 0) (done * 100 / total).toInt() else -1)
            }
            onLog("✓ rootfs 下载完成")
        } else {
            onLog("复用已下载的 rootfs 缓存")
        }
        onStage("解压 rootfs…")
        onProgress(-1)
        UbuntuEnvCore.extractRootfs(tar, rootfsDir, onLog) { n -> onStage("解压 rootfs（已处理 $n 项）…") }
        onLog("✓ rootfs 解压完成")
        UbuntuEnvCore.writeResolvConf(rootfsDir)
        onLog("✓ 已写入 DNS（223.5.5.5 / 8.8.8.8）")
        val mirrored = UbuntuEnvCore.rewriteAptMirror(rootfsDir)
        onLog(if (mirrored.isEmpty()) "apt 源无需改写" else "✓ apt 源已换 USTC 镜像：${mirrored.joinToString()}")
        cacheDir.deleteRecursively()
        if (!isReady()) error("安装后自检失败：proot 或 rootfs 缺失")
    }

    /**
     * 在 proot Ubuntu 环境内执行 shell 命令：stdout/stderr 合并逐行回调（IO 线程），
     * 超时 [UbuntuEnvCore.RUN_TIMEOUT_MS] 或协程取消时 destroy（兜底 destroyForcibly）。返回退出码（-1=异常/被杀）。
     */
    suspend fun runCommand(
        cmd: String,
        timeoutMs: Long = UbuntuEnvCore.RUN_TIMEOUT_MS,
        onLine: (String) -> Unit
    ): Int = runCommand(cmd, timeoutMs, emptyList(), onLine)

    /**
     * 带额外挂载的 [runCommand] 变体（Docker 拉取管线把 ubuntuDir/docker 挂到
     * [DockerImageCore.GUEST_DOCKER_DIR] 用；重载而非可选参数——存量位置参数传 lambda 的调用点零改动）。
     */
    suspend fun runCommand(
        cmd: String,
        timeoutMs: Long,
        extraBinds: List<Pair<File, String>>,
        onLine: (String) -> Unit
    ): Int = withContext(Dispatchers.IO) {
        if (!isReady()) {
            onLine("环境未安装，请先「一键安装」")
            return@withContext -1
        }
        File(ubuntuDir, "tmp").mkdirs()
        val pb = ProcessBuilder(
            UbuntuEnvCore.buildProotCommand(nativeLibDir, ubuntuDir, resolveMountRoot(), cmd, extraBinds = extraBinds)
        )
            .directory(ubuntuDir)
            .redirectErrorStream(true)
        pb.environment().putAll(UbuntuEnvCore.prootEnv(nativeLibDir, ubuntuDir))
        onLine("$ $cmd")
        val proc = try {
            pb.start()
        } catch (e: Exception) {
            onLine("启动失败：${e.message}")
            return@withContext -1
        }
        // 读流在守护线程（阻塞 readLine 不响应协程取消），行与 EOF 标记经队列回传，协程侧轮询实现超时/取消可中断
        val eof = Any()
        val queue = LinkedBlockingQueue<Any>()
        Thread {
            runCatching {
                proc.inputStream.bufferedReader().use { r ->
                    while (true) queue.put(r.readLine() ?: break)
                }
            }.onFailure { Log.w(TAG, "read proot output", it) }
            queue.put(eof)
        }.apply { isDaemon = true; name = "ubuntu-env-out" }.start()
        var timedOut = false
        try {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (true) {
                ensureActive()
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) {
                    timedOut = true
                    break
                }
                when (val item = queue.poll(minOf(remaining, 200L), TimeUnit.MILLISECONDS)) {
                    null -> Unit   // 轮询片到点，回头检查超时/取消
                    eof -> break
                    is String -> onLine(item)
                }
            }
        } finally {
            if (proc.isAlive) {
                proc.destroy()
                val t0 = System.currentTimeMillis()
                while (proc.isAlive && System.currentTimeMillis() - t0 < 2_000) Thread.sleep(100)
                if (proc.isAlive) proc.destroyForcibly()
            }
        }
        if (timedOut) onLine("⚠ 超过 ${timeoutMs / 1000}s，已强制终止")
        val code = if (proc.isAlive) -1 else runCatching { proc.exitValue() }.getOrDefault(-1)
        onLine(if (timedOut) "[已终止]" else "[退出码 $code]")
        code
    }

    /** 重置：整个 files/ubuntu 删除（含缓存与 rootfs）。 */
    suspend fun reset() = withContext(Dispatchers.IO) {
        ubuntuDir.deleteRecursively()
    }

    /** nodejs 是否已装进 rootfs（官方 tarball /usr/local 优先，apt 旧装 /usr/bin 兜底；免起进程）。 */
    fun nodejsInstalled(): Boolean =
        UbuntuEnvCore.detectNodejs(rootfsDir) != UbuntuEnvCore.NodejsFlavor.NONE

    /** nodejs 安装形态（管理页区分「Node 22 官方包」与「apt 旧版 18」用）。 */
    fun nodejsFlavor(): UbuntuEnvCore.NodejsFlavor = UbuntuEnvCore.detectNodejs(rootfsDir)

    /** python3-pip 是否已装进 rootfs（探 /usr/bin/pip3，免起进程；pip 通道预设的安装门禁）。 */
    fun pipInstalled(): Boolean = File(rootfsDir, "usr/bin/pip3").isFile

    /**
     * 拉起交互式 proot 进程（P2 MCP stdio 托管用）：stdin 可写 / stdout 按行读 / stderr 独立，
     * 生命周期归调用方（destroy/流关闭）。与 runCommand 同一命令拼装（含工作区挂载），
     * redirectErrorStream=false——stdout 是 JSON-RPC 行协议，stderr 噪声由调用方排空。
     */
    fun spawnInteractive(cmd: String): Process {
        File(ubuntuDir, "tmp").mkdirs()
        val pb = ProcessBuilder(UbuntuEnvCore.buildProotCommand(nativeLibDir, ubuntuDir, resolveMountRoot(), cmd))
            .directory(ubuntuDir)
            .redirectErrorStream(false)
        pb.environment().putAll(UbuntuEnvCore.prootEnv(nativeLibDir, ubuntuDir))
        return pb.start()
    }

    private companion object {
        const val TAG = "UbuntuEnvManager"
    }
}
