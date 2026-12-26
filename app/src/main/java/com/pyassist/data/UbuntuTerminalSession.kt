package com.pyassist.data

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import javax.inject.Inject
import javax.inject.Singleton

/** 终端命令历史（纯逻辑，JVM 可测）：空白丢弃、连续重复去重、封顶 50（新的在尾）。 */
class TerminalHistory(private val cap: Int = 50) {
    private val items = ArrayList<String>()

    @Synchronized
    fun push(cmd: String) {
        val c = cmd.trim()
        if (c.isEmpty()) return
        if (items.lastOrNull() != c) {
            items.add(c)
            while (items.size > cap) items.removeAt(0)
        }
    }

    @Synchronized
    fun list(): List<String> = items.toList()
}

/**
 * Ubuntu 行式终端会话（P3）：@Singleton 持有长活 proot bash 进程（`bash -lc "exec /bin/bash"`——
 * stdin 行喂命令，cd/环境变量随会话保持），离开页面会话保留、回来直接重连输出。
 * stdout/stderr 行流合并进 [output]（StateFlow 累计文本，100KB 截头）。
 * 限制：无 tty 的行式终端，全屏 TUI（vim/nano/htop）不可用；Ctrl+C 写 \x03 是尽力而为
 * （管道无 tty 行规不转 SIGINT），可靠中断用 [close] 杀会话。
 */
@Singleton
class UbuntuTerminalSession @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val env: UbuntuEnvManager
) {
    private val _output = MutableStateFlow("")

    /** 终端累计输出（页面 collect 上屏；后台持续追加，重连即全量回放）。 */
    val output: StateFlow<String> = _output

    /** 命令历史（会话存活期）。 */
    val history = TerminalHistory()

    private var proc: Process? = null
    private var writer: BufferedWriter? = null
    private val writeLock = Any()

    @Volatile
    var alive: Boolean = false
        private set

    /** 拉起会话（幂等：活着直接复用；Ubuntu 未就绪返回 false 并在输出区留提示）。 */
    @Synchronized
    fun ensureStarted(): Boolean {
        proc?.takeIf { it.isAlive }?.let { return true }
        if (!env.isReady()) {
            append("✗ Ubuntu 环境未就绪，请先在「Ubuntu 环境」页完成安装")
            return false
        }
        val p = runCatching { env.spawnInteractive("exec /bin/bash") }.getOrNull()
            ?: run {
                append("✗ 会话启动失败")
                return false
            }
        proc = p
        writer = BufferedWriter(OutputStreamWriter(p.outputStream, Charsets.UTF_8))
        alive = true
        append("── 新会话（/root，工作区挂载于 /root/shared）──")
        Thread { readLoop(p) }.apply { isDaemon = true; name = "ubuntu-term-out" }.start()
        Thread {
            runCatching { p.errorStream.bufferedReader().forEachLine { append(it) } }
        }.apply { isDaemon = true; name = "ubuntu-term-err" }.start()
        return true
    }

    /** 发一行命令（回车语义：写命令 + \n）；入历史、本地回显。 */
    fun send(cmd: String) {
        val c = cmd.trim()
        if (c.isEmpty()) return
        if (!ensureStarted()) return
        history.push(c)
        append("$ $c")
        synchronized(writeLock) {
            runCatching {
                writer!!.write(c)
                writer!!.newLine()
                writer!!.flush()
            }.onFailure {
                markDead()
                append("✗ 会话已断开：${it.message}")
            }
        }
    }

    /** Ctrl+C：写 \x03（管道无 tty，尽力而为；杀不掉的前台命令用 [close]）。 */
    fun interrupt() {
        synchronized(writeLock) {
            runCatching {
                writer?.write(3)
                writer?.flush()
            }
        }
    }

    /** 关闭会话：杀进程（bash 收 EOF + destroy），输出保留供回看。 */
    fun close() {
        markDead()
        runCatching { writer?.close() }
        proc?.destroy()
        append("── 会话已关闭 ──")
    }

    private fun readLoop(p: Process) {
        runCatching { p.inputStream.bufferedReader().forEachLine { append(it) } }
        markDead()
        append("── 会话结束（exit ${runCatching { p.exitValue() }.getOrDefault(-1)}）──")
    }

    private fun markDead() {
        alive = false
    }

    private fun append(line: String) {
        _output.value = (_output.value + line + "\n").let {
            if (it.length > OUTPUT_CAP) "…（早期输出已截断）\n" + it.takeLast(OUTPUT_CAP) else it
        }
    }

    private companion object {
        const val OUTPUT_CAP = 100_000
    }
}
