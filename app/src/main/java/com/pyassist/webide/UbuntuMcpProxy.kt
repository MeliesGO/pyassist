package com.pyassist.webide

import android.content.Context
import android.util.Log
import com.pyassist.data.StateStore
import com.pyassist.data.UbuntuEnvManager
import dagger.hilt.android.qualifiers.ApplicationContext
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/** 安装通道：npm 全局安装 / pip 系统安装（noble 是 PEP 668 externally-managed，proot 容器内 --break-system-packages 可接受）。 */
enum class McpChannel { NPM, PIP }

/** 一个托管 MCP 服务：名称（唯一键）+ 通道 + 安装包名 + 完整启动命令（proot 内，PATH 含 /usr/local/bin）+ 代理端口 + 用途说明。
 *  extraInstallCmd：可选的安装后置命令（拼在主安装命令后 && 执行）——playwright 这类"装完包还要下载浏览器
 *  运行时"的服务用；空串不影响其余预设。 */
data class HostedMcpService(
    val name: String,
    val channel: McpChannel,
    val installPkg: String,
    val startCmd: String,
    val port: Int,
    val hint: String,
    val extraInstallCmd: String = ""
)

/**
 * MCP 托管服务预设表、安装/启动命令分派、ubuntu_mcp.json 持久化格式、自定义服务表与端口池
 * （纯逻辑，JVM 可测）。
 * 持久化向后兼容：P2 旧文件只有 {"installed":[...]}，无 autostart 键 → 已安装即自启（默认开）；
 * 无 custom 键 → 无自定义服务。预设的静态信息（端口/命令）不落盘，漂移只认本表；
 * 自定义服务全字段落盘（preset 表外无其他事实源）。
 */
object UbuntuMcpPresets {

    /** 标记文件名（filesDir 下；McpAdminApi 判托管身份也读它）。 */
    const val FLAGS_FILE_NAME = "ubuntu_mcp.json"

    /** 六个一键预设：npm 系（filesystem 限 /root/shared 主打 / memory / everything）+ pip 系（fetch / time / sqlite）
     *  + 第七预设 playwright（真浏览器网页自动化，npm 通道 + extraInstallCmd 下载 chromium 运行时）。 */
    val PRESETS = listOf(
        HostedMcpService(
            "filesystem", McpChannel.NPM, "@modelcontextprotocol/server-filesystem",
            "npx -y @modelcontextprotocol/server-filesystem /root/shared", 8851,
            "AI 经它安全读写工作区（限 /root/shared）"
        ),
        HostedMcpService(
            "memory", McpChannel.NPM, "@modelcontextprotocol/server-memory",
            "npx -y @modelcontextprotocol/server-memory", 8852,
            "知识图谱记忆（rootfs 内持久）"
        ),
        HostedMcpService(
            "everything", McpChannel.NPM, "@modelcontextprotocol/server-everything",
            "npx -y @modelcontextprotocol/server-everything", 8853,
            "协议自检/演示（全 MCP 特性样本）"
        ),
        HostedMcpService(
            "fetch", McpChannel.PIP, "mcp-server-fetch",
            "python3 -m mcp_server_fetch", 8854,
            "网页抓取转 Markdown"
        ),
        HostedMcpService(
            "time", McpChannel.PIP, "mcp-server-time",
            "python3 -m mcp_server_time", 8855,
            "时间/时区换算"
        ),
        HostedMcpService(
            "sqlite", McpChannel.PIP, "mcp-server-sqlite",
            // 2026-09-17 pypi 实证：该包无 __main__.py（-m 形态不可用），db 路径是 --db-path 旗标——走 pip 装的 console script
            "mcp-server-sqlite --db-path /root/shared/pyassist.db", 8856,
            "工作区共享 SQLite 库（/root/shared/pyassist.db）"
        ),
        // playwright 真浏览器（2026-09-24 真机实证：chromium 153 arm64 + headless shell 安装点火通过，662MB）：
        // - 必须默认 chromium 通道（--browser chrome 的 Google Chrome 在 linux/arm64 官方不支持）；
        // - --headless（proot 无显示服务器）+ --no-sandbox（proot 假 root 无 kernel userns，原生旗标）；
        // - --image-responses omit：mcpc.call 只取 text/resource_link，image content 会被静默丢弃——
        //   截图改为落 --output-dir（/root/shared 下 agent 可读、视觉链路可判图）；
        // - --timeout-navigation 45000：默认 60s 超过代理 CALL_TIMEOUT 50s，压到 45s 让浏览器先超时；
        // - 启动前自检浏览器目录（rootfs 重置后缺浏览器时自动补下，已装则秒过）；
        // - ⚠️ 勿加 PLAYWRIGHT_DOWNLOAD_HOST=npmmirror：镜像的 builds/cft/ 路径 404（2026-09-24 实测），
        //   官方 cdn.playwright.dev 本机直连可用；
        // - extraInstallCmd 的 --with-deps 走 apt 装系统库（USTC 镜像已配）。
        HostedMcpService(
            "playwright", McpChannel.NPM, "@playwright/mcp",
            "mkdir -p /root/shared/browser-output && " +
                "([ -d /root/.cache/ms-playwright ] || npx -y playwright install chromium) && " +
                "exec npx -y @playwright/mcp@latest --headless --no-sandbox --image-responses omit --timeout-navigation 45000 --output-dir /root/shared/browser-output",
            8857,
            "真浏览器网页自动化（导航/点击/填表/截图落盘到工作区）",
            extraInstallCmd = "npx -y playwright install --with-deps chromium"
        )
    )

    /** 安装命令按通道分派：NPM 全局安装；PIP 系统安装（--break-system-packages 见 [McpChannel] 注释）。
     *  extraInstallCmd 非空时 && 续跑（如 playwright 下载 chromium 运行时 + apt 系统依赖）。 */
    fun installCommand(cfg: HostedMcpService): String = when (cfg.channel) {
        McpChannel.NPM -> "npm install -g ${cfg.installPkg}"
        McpChannel.PIP -> "pip3 install --break-system-packages ${cfg.installPkg}"
    }.let { base -> if (cfg.extraInstallCmd.isBlank()) base else "$base && ${cfg.extraInstallCmd}" }

    /** 卸载命令按通道分派（purge 包体用）：NPM 全局卸载；PIP 系统卸载（-y 免交互）。 */
    fun uninstallCommand(cfg: HostedMcpService): String = when (cfg.channel) {
        McpChannel.NPM -> "npm uninstall -g ${cfg.installPkg}"
        McpChannel.PIP -> "pip3 uninstall -y --break-system-packages ${cfg.installPkg}"
    }

    /** 登记进 McpClientStore 的服务名（ubuntu- 前缀标示来源、避免与用户手填的外部服务撞名）。 */
    fun registerName(name: String): String = "ubuntu-$name"

    /** 启动命令缺省推导（mcp_install 不显式传 start_cmd 时；照预设表既有形态）。 */
    fun defaultStartCmd(channel: McpChannel, pkg: String): String = when (channel) {
        McpChannel.NPM -> "npx -y $pkg"
        // pip 包名横线转下划线即模块名（mcp-server-fetch → mcp_server_fetch，预设同款）；
        // 无 __main__.py 的包（如 mcp-server-sqlite）需显式传 start_cmd（console script 形态）
        McpChannel.PIP -> "python3 -m ${pkg.replace('-', '_')}"
    }

    /** 自定义服务名形态：小写字母/数字起头，≤32 位，可含 -_（进 proot 命令与注册名，收紧防爆）。 */
    private val CUSTOM_NAME_RE = Regex("^[a-z0-9][a-z0-9_-]{0,31}$")

    /** 自定义名可用性：形态合法且不与预设撞名（撞名会截胡预设的安装/启停分派）。 */
    fun validCustomName(name: String): Boolean =
        CUSTOM_NAME_RE.matches(name) && PRESETS.none { it.name == name }

    /** 自定义端口池（顺延避开预设 8851-8857 与本机既有口）。 */
    const val CUSTOM_PORT_MIN = 8858
    const val CUSTOM_PORT_MAX = 8930

    /** 池内保留口：8765 HTTP 触发器 / 8766 WebIDE / 8899 upy worker / 11435 llama.cpp。 */
    val RESERVED_PORTS = setOf(8765, 8766, 8899, 11435)

    /**
     * 端口分配：池内从小到大首个可用口；跳过保留口/预设口/已被自定义项占用的口，
     * [probe] 做真实预绑定探测（true=可绑定）。全满返回 null。
     */
    fun allocatePort(usedPorts: Set<Int>, probe: (Int) -> Boolean): Int? {
        for (p in CUSTOM_PORT_MIN..CUSTOM_PORT_MAX) {
            if (p in RESERVED_PORTS || p in usedPorts) continue
            if (PRESETS.any { it.port == p }) continue
            if (probe(p)) return p
        }
        return null
    }

    /** 显式指定端口可用性：不在保留/预设/已占且预绑定可成。 */
    fun portAvailable(port: Int, usedPorts: Set<Int>, probe: (Int) -> Boolean): Boolean =
        port in 1025..65535 && port !in RESERVED_PORTS && port !in usedPorts &&
            PRESETS.none { it.port == port } && probe(port)

    /** ubuntu_mcp.json 持久化形态：installed 名字集合 + autostart 名字集合（null=键缺失，旧格式）+ custom 自定义服务表。 */
    data class McpFlags(
        val installed: Set<String>,
        val autostart: Set<String>?,
        val custom: Map<String, HostedMcpService> = emptyMap()
    )

    /** 解析标记文件；缺失/损坏返回空 flags（非字符串项丢弃——org.json optString 会把数字强转成串）。
     *  custom 键缺省=空表；畸形自定义项（缺字段/端口非法）丢弃保其余。 */
    fun parseFlags(text: String): McpFlags = runCatching {
        val o = JSONObject(text)
        fun names(key: String): Set<String>? {
            val arr = o.optJSONArray(key) ?: return null
            return (0 until arr.length())
                .mapNotNull { (arr.opt(it) as? String)?.takeIf(String::isNotBlank) }.toSet()
        }
        McpFlags(names("installed") ?: emptySet(), names("autostart"), parseCustom(o.optJSONObject("custom")))
    }.getOrDefault(McpFlags(emptySet(), null, emptyMap()))

    /** custom 子对象 → 服务表（逐项宽容解析：坏项丢、好项留）。 */
    private fun parseCustom(o: JSONObject?): Map<String, HostedMcpService> {
        o ?: return emptyMap()
        val out = LinkedHashMap<String, HostedMcpService>()
        for (name in o.keys()) {
            val c = o.optJSONObject(name) ?: continue
            val channel = runCatching { McpChannel.valueOf(c.optString("channel").uppercase()) }.getOrNull()
                ?: continue
            val pkg = c.optString("package").takeIf { it.isNotBlank() } ?: continue
            val cmd = c.optString("startCmd").takeIf { it.isNotBlank() } ?: continue
            val port = c.optInt("port").takeIf { it in 1025..65535 } ?: continue
            out[name] = HostedMcpService(name, channel, pkg, cmd, port, c.optString("hint"))
        }
        return out
    }

    /** 序列化标记（显式 JSONArray——Android 内建 org.json 的 put 不做 Collection→JSONArray 包装，2026-09-17 真机踩坑）。 */
    fun flagsToJson(
        installed: Set<String>,
        autostart: Set<String>?,
        custom: Map<String, HostedMcpService> = emptyMap()
    ): String {
        val o = JSONObject()
        o.put("installed", JSONArray().apply { installed.sorted().forEach { put(it) } })
        if (autostart != null) o.put("autostart", JSONArray().apply { autostart.sorted().forEach { put(it) } })
        if (custom.isNotEmpty()) {
            o.put("custom", JSONObject().apply {
                custom.forEach { (name, s) ->
                    put(name, JSONObject()
                        .put("channel", s.channel.name.lowercase())
                        .put("package", s.installPkg)
                        .put("startCmd", s.startCmd)
                        .put("port", s.port)
                        .put("hint", s.hint))
                }
            })
        }
        return o.toString()
    }

    /** 自启判定：autostart 键缺失（旧格式/从未动过开关）→ 已安装即自启（默认开）；键在则按集合。 */
    fun autostartOf(flags: McpFlags, name: String): Boolean =
        flags.autostart?.contains(name) ?: flags.installed.contains(name)
}

/**
 * 按需拉起门闸（纯逻辑，JVM 可测）：同 key 并发 ensure 只放行一次 factory（双检锁），
 * 其余调用复用结果；缓存值失效（alive=false）清尸体后重放；factory 返回 null 不缓存（下次重试）。
 * 互斥按 key 分桶（2026-09-21 起）：不同 key 的拉起互不阻塞——单把全局锁会让一个慢冷启
 * （MCP 预握手最长 180s）把其他服务的按需拉起全部堵死。
 */
class EnsureGate<K, V : Any>(private val alive: (V) -> Boolean) {
    private val values = ConcurrentHashMap<K, V>()
    private val mutexes = ConcurrentHashMap<K, Mutex>()

    /** 当前缓存值（不管死活，状态展示用；拉起判定走 ensure）。 */
    fun peek(key: K): V? = values[key]

    /** 取活值或现造：同 key 并发只造一次；factory null=失败不缓存。 */
    suspend fun ensure(key: K, factory: () -> V?): V? {
        values[key]?.takeIf(alive)?.let { return it }
        return mutexes.getOrPut(key) { Mutex() }.withLock {
            values[key]?.takeIf(alive)?.let { return it }
            values.remove(key)
            val v = factory() ?: return null
            values[key] = v
            v
        }
    }

    /** 摘除缓存值（显式停止/清理用），返回被摘值。 */
    fun remove(key: K): V? = values.remove(key)
}

/**
 * Ubuntu 内 MCP 服务托管代理（P2 stdio→HTTP 代理 + P3 自拉起/按需拉起/pip 通道 + 自定义服务表）：
 * 每个服务 = proot 进程（npx/python3 起 MCP stdio 服务）+ 常驻 127.0.0.1:&lt;port&gt;/mcp 端点。
 * 传输语义严格对齐 McpClientStore/pyext.mcpc（单端点 POST、纯 JSON 响应、通知 202）；
 * initialize 等响应 180s（冷启预算），其余 50s（先于 mcpc 60s socket 超时把结构化 504 送达）。
 * P3：已安装服务端点常驻，请求到达时经 [EnsureGate] 现场 spawn（并发只起一次，spawn 含
 * initialize 预握手——就绪才收业务请求）；用户[启动]过的服务默认自启（可关），
 * App 冷启动 [warmupOnAppStart] 全部拉起；显式[停止]关端点+注销+摘自启（防重启复活）。
 * 自定义服务（agent mcp_install 链路）：[prepareCustomInstall] 校验+端口池分配+落盘 →
 * 装包（调用侧跑安装命令）→ [finishCustomInstall] 标记+端点+登记；[uninstallCustom] 全量卸载。
 * 服务表 = 预设（静态）+ 自定义（ubuntu_mcp.json 持久化），装/启/停/自拉起同一分派。
 */
@Singleton
class UbuntuMcpProxy @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val env: UbuntuEnvManager
) {
    /** 托管服务运行状态（管理页展示）。 */
    enum class ServiceState { NOT_INSTALLED, INSTALLED, RUNNING, DEAD }

    /** 管理页行数据：预设 + 状态 + 自启开关。 */
    data class ServiceOverview(val service: HostedMcpService, val state: ServiceState, val autostart: Boolean)

    /** 运行中服务的句柄组（端点独立持有于 [endpoints]，与进程死活解耦）。 */
    private class Runtime(val process: Process, val session: StdioMcpSession)

    private val endpoints = ConcurrentHashMap<String, ApplicationEngine>()
    private val spawnGate = EnsureGate<String, Runtime>(alive = { it.process.isAlive && it.session.alive })
    private val flagsFile get() = StateStore.ubuntuMcpFile(ctx)

    /** 闲置自停（省电止血）：每服务最近一次请求时刻；看门狗据此停掉闲置 proot 进程（端点保留，按需复活）。 */
    private val lastUsed = ConcurrentHashMap<String, Long>()
    private val idleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val watchdogRunning = AtomicBoolean(false)

    // ─── 标记持久化 ───

    private fun flags(): UbuntuMcpPresets.McpFlags =
        UbuntuMcpPresets.parseFlags(
            runCatching {
                StateStore.get(ctx).getJson(StateStore.domainUbuntuMcp(), flagsFile, "{}")
            }.getOrDefault("")
        )

    /** 原子改 flags（StateStore 事务读-改-写；首次落笔把缺失的 autostart 默认集合固化为显式集合）。
     *  跨进程共享（:py McpAdminApi 也经 StateStore 读 state_kv[ubuntu_mcp]），不再写旧 JSON 文件。 */
    @Synchronized
    private fun mutateFlags(
        block: (installed: MutableSet<String>, autostart: MutableSet<String>,
                custom: MutableMap<String, HostedMcpService>) -> Unit
    ) {
        StateStore.get(ctx).mutateJson(StateStore.domainUbuntuMcp(), flagsFile, "{}") { cur ->
            val f = UbuntuMcpPresets.parseFlags(cur)
            val installed = f.installed.toMutableSet()
            val autostart = (f.autostart ?: f.installed).toMutableSet()
            val custom = f.custom.toMutableMap()
            block(installed, autostart, custom)
            UbuntuMcpPresets.flagsToJson(installed, autostart, custom)
        }
    }

    /** 服务解析：预设优先，自定义表兜底（泛化入口——装/启/停/状态/自拉起重用同一分派）。 */
    fun serviceOf(name: String): HostedMcpService? =
        UbuntuMcpPresets.PRESETS.find { it.name == name } ?: flags().custom[name]

    /** 全量托管服务（预设 + 已登记自定义；管理页 overview 与冷启动自拉起的数据源）。 */
    fun allServices(): List<HostedMcpService> = UbuntuMcpPresets.PRESETS + flags().custom.values

    /** 已安装（标记口径）。 */
    fun isInstalled(name: String): Boolean = flags().installed.contains(name)

    /** 自启开关状态（旧格式默认开）。 */
    fun isAutostart(name: String): Boolean = UbuntuMcpPresets.autostartOf(flags(), name)

    /** 拨自启开关（管理页 Switch）。 */
    fun setAutostart(name: String, on: Boolean) =
        mutateFlags { _, auto, _ -> if (on) auto += name else auto -= name }

    // ─── 状态查询 ───

    /** 服务状态：运行中（进程+会话都活）/ 已停止（进程退出，端点仍在，请求会按需重拉）/ 已安装 / 未安装。 */
    fun stateOf(name: String): ServiceState {
        val rt = spawnGate.peek(name)
        if (rt != null) {
            return if (rt.process.isAlive && rt.session.alive) ServiceState.RUNNING else ServiceState.DEAD
        }
        return if (isInstalled(name)) ServiceState.INSTALLED else ServiceState.NOT_INSTALLED
    }

    /** 预设 + 自定义全量托管服务状态表（管理页数据源；自定义项装完即出现在管理页）。 */
    fun overview(): List<ServiceOverview> =
        allServices().map { ServiceOverview(it, stateOf(it.name), isAutostart(it.name)) }

    /** 已安装托管服务的注册名→状态表（agent 侧 list 标注 managed 用；跨进程经 McpOpsService 暴露）。 */
    fun managedStates(): Map<String, String> =
        allServices().filter { isInstalled(it.name) }
            .associate { UbuntuMcpPresets.registerName(it.name) to stateOf(it.name).name }

    // ─── 安装 / 启动 / 停止 / 冷启动自拉起 ───

    /**
     * 安装托管服务（预设/自定义同一分派：通道分派命令，900s 超时，输出逐行回调）；
     * 成功写安装标记并即刻布防常驻端点。
     */
    suspend fun installService(name: String, onLine: (String) -> Unit): Boolean {
        val cfg = serviceOf(name) ?: return false
        val code = env.runCommand(UbuntuMcpPresets.installCommand(cfg), 900_000, onLine)
        val ok = code == 0
        if (ok) {
            mutateFlags { inst, _, _ -> inst += name }
            ensureEndpoint(cfg)   // 按需拉起安全网即刻布防（端点空闲成本极低）
        }
        return ok
    }

    /**
     * 启动托管服务：常驻端点 + proot 进程 + 登记 McpClientStore + 记入自启（默认开）。
     * 返回错误文案，null=成功。幂等（运行中直接返回）。
     */
    suspend fun startService(name: String): String? = withContext(Dispatchers.IO) {
        val cfg = serviceOf(name) ?: return@withContext "未知服务 $name"
        if (!env.isReady()) return@withContext "Ubuntu 环境未就绪"
        if (!isInstalled(name)) return@withContext "服务未安装"
        ensureEndpoint(cfg)?.let { return@withContext it }
        if (spawnGate.ensure(name) { spawnOnce(cfg) } == null) return@withContext "进程启动失败"
        registerService(cfg)
        mutateFlags { _, auto, _ -> auto += name }   // 用户[启动]过的默认自启
        Log.i(TAG, "$name 已启动：http://127.0.0.1:${cfg.port}/mcp → ${cfg.startCmd}")
        null
    }

    /** 停止托管服务：杀进程 + 关端点 + 注销登记 + 摘自启（显式停止 = 防重启复活）。幂等。 */
    suspend fun stopService(name: String) = withContext(Dispatchers.IO) {
        spawnGate.remove(name)?.let { destroyRuntime(it) }
        endpoints.remove(name)?.let { runCatching { it.stop(500, 1000) } }
        McpClientStore.remove(ctx, UbuntuMcpPresets.registerName(name))
        mutateFlags { _, auto, _ -> auto -= name }
    }

    /**
     * App 冷启动自拉起（PyAssistApp 主进程 IO 协程调用）：延迟 5s 等环境稳定，
     * Ubuntu 未就绪直接跳过（深链/小组件会频繁拉起 App，下次冷启动再试）；
     * 全部已安装服务（预设+自定义）端点常驻（按需拉起安全网），自启标记的直接拉起。幂等。
     * 外部 URL 类服务（注册表里的非 ubuntu- 项）进程不在本代理托管范围，不做复活（如实 unmanaged）。
     */
    suspend fun warmupOnAppStart() = withContext(Dispatchers.IO) {
        delay(5_000)
        if (!env.isReady()) return@withContext
        allServices().forEach { cfg ->
            if (!isInstalled(cfg.name)) return@forEach
            ensureEndpoint(cfg)
            if (isAutostart(cfg.name)) {
                spawnGate.ensure(cfg.name) { spawnOnce(cfg) }
            }
        }
    }

    // ─── 自定义服务（agent mcp_install 链路；跨进程经 McpOpsService 触达本单例） ───

    /** 自定义安装第一步结果：cfg=已落盘的自定义项（含分配端口）；error 非空=失败（未落盘）。 */
    data class PrepareInstallResult(
        val cfg: HostedMcpService?,
        val installCmd: String?,
        val error: String?
    )

    /** 当前已被托管服务占用的端口（预设口 + 已登记自定义口 + 保留口）。 */
    private fun usedPorts(): Set<Int> =
        (UbuntuMcpPresets.PRESETS.map { it.port } + flags().custom.values.map { it.port } +
            UbuntuMcpPresets.RESERVED_PORTS).toSet()

    /** 端口预绑定探测（true=可绑定；与 ensureEndpoint 同款 ServerSocket 探法）。 */
    private fun probePort(port: Int): Boolean = try {
        ServerSocket().use { it.bind(InetSocketAddress("127.0.0.1", port)) }
        true
    } catch (t: Throwable) {
        false
    }

    /**
     * 自定义安装第一步（不装包，秒回）：名称/通道/包名校验 → 端口分配（缺省池内探测，
     * 显式端口查冲突）→ 自定义项落盘（未装标记——装包失败也保留，管理页可重试）。
     */
    @Synchronized
    fun prepareCustomInstall(
        name: String, channelRaw: String, pkg: String, startCmdRaw: String, portRaw: Int
    ): PrepareInstallResult {
        if (!env.isReady()) {
            return PrepareInstallResult(null, null, "Ubuntu 环境未就绪（先到 设置 → 运行环境 一键安装）")
        }
        val n = name.trim()
        if (!UbuntuMcpPresets.validCustomName(n)) {
            return PrepareInstallResult(null, null,
                "名称「$n」非法（小写字母/数字起头，≤32 位，可含 -_）或与预设撞名")
        }
        if (flags().custom.containsKey(n)) {
            return PrepareInstallResult(null, null, "自定义服务「$n」已存在（先 mcp_remove 卸载再装）")
        }
        val channel = runCatching { McpChannel.valueOf(channelRaw.trim().uppercase()) }.getOrNull()
            ?: return PrepareInstallResult(null, null, "channel 仅支持 npm/pip")
        val p = pkg.trim()
        if (p.isEmpty()) return PrepareInstallResult(null, null, "package 不能为空")
        val cmd = startCmdRaw.trim().ifBlank { UbuntuMcpPresets.defaultStartCmd(channel, p) }
        val used = usedPorts()
        val port = if (portRaw > 0) {
            if (!UbuntuMcpPresets.portAvailable(portRaw, used, ::probePort)) {
                return PrepareInstallResult(null, null, "端口 $portRaw 不可用（保留/冲突/被占用）")
            }
            portRaw
        } else {
            UbuntuMcpPresets.allocatePort(used, ::probePort)
                ?: return PrepareInstallResult(null, null, "端口池耗尽（${UbuntuMcpPresets.CUSTOM_PORT_MIN}-${UbuntuMcpPresets.CUSTOM_PORT_MAX} 全占）")
        }
        val cfg = HostedMcpService(n, channel, p, cmd, port, "自定义 MCP（agent mcp_install 安装）")
        mutateFlags { _, _, custom -> custom[n] = cfg }
        return PrepareInstallResult(cfg, UbuntuMcpPresets.installCommand(cfg), null)
    }

    /**
     * 自定义安装收尾（装包成功后）：写安装+自启标记（agent 装的默认自启——重启复活）、
     * 布防常驻端点、登记进 MCP 客户端注册表。返回错误文案，null=成功。
     */
    suspend fun finishCustomInstall(name: String): String? = withContext(Dispatchers.IO) {
        val cfg = flags().custom[name] ?: return@withContext "自定义服务「$name」不存在"
        mutateFlags { inst, auto, _ -> inst += name; auto += name }
        ensureEndpoint(cfg)?.let { return@withContext it }
        registerService(cfg)
        Log.i(TAG, "自定义 MCP $name 已登记：http://127.0.0.1:${cfg.port}/mcp → ${cfg.startCmd}")
        null
    }

    /**
     * 自定义托管服务安装全包（agent mcp_install 自包含链路；跨进程经 McpOpsService MSG_INSTALL_FULL 触达）：
     * 主进程 env.runCommand 跑装包（900s，输出只进 logcat+失败尾 1500 字，**不过 agent 上下文**）→
     * 成功后走 [finishCustomInstall]（安装+自启标记/常驻端点/登记注册表）。返回错误文案，null=成功。
     * 装包失败：自定义项保留未安装态（管理页可重试装或卸载），与旧 :py 侧装包语义一致。
     */
    suspend fun installCustomFull(name: String): String? = withContext(Dispatchers.IO) {
        val cfg = flags().custom[name]
            ?: return@withContext "自定义服务「$name」不存在（先 mcp_install 登记）"
        if (!env.isReady()) return@withContext "Ubuntu 环境未就绪"
        val tail = StringBuilder()
        val code = env.runCommand(UbuntuMcpPresets.installCommand(cfg), 900_000) { line ->
            if (tail.length > 2000) tail.delete(0, tail.length - 2000)
            tail.append(line).append('\n')
            Log.i(TAG, "install $name: $line")
        }
        if (code != 0) {
            return@withContext "安装命令失败（退出码 $code）：${tail.toString().trim().takeLast(1500)}"
        }
        finishCustomInstall(name)
    }

    /** 自定义服务卸载（agent mcp_remove 链路出口）：停进程+关端点+注销登记+摘安装/自启标记+删自定义项。幂等。 */
    suspend fun uninstallCustom(name: String): String? = withContext(Dispatchers.IO) {
        if (!flags().custom.containsKey(name)) return@withContext "自定义服务「$name」不存在"
        stopService(name)
        mutateFlags { inst, _, custom -> inst -= name; custom -= name }
        null
    }

    /**
     * 卸载托管服务（管理页出口，预设/自定义同一分派）：停进程+关端点+注销登记+摘安装/自启标记
     * （自定义连自定义项一起删，预设保留自定义表外的静态定义可重装）；
     * [purge]=true 时再按通道卸载包体（npm uninstall -g / pip3 uninstall -y）。
     * 返回错误文案，null=成功；purge 失败时登记已摘（不算卸载失败），错误文案如实带回。
     */
    suspend fun uninstallService(name: String, purge: Boolean, onLine: (String) -> Unit = {}): String? =
        withContext(Dispatchers.IO) {
            val cfg = serviceOf(name) ?: return@withContext "未知服务 $name"
            if (!isInstalled(name) && !flags().custom.containsKey(name)) {
                return@withContext "服务 $name 未安装"
            }
            stopService(name)   // 幂等：杀进程+关端点+注销+摘自启
            mutateFlags { inst, auto, custom -> inst -= name; auto -= name; custom -= name }
            if (purge) {
                val code = env.runCommand(UbuntuMcpPresets.uninstallCommand(cfg), 900_000, onLine)
                if (code != 0) return@withContext "登记已摘除，但包体卸载失败（退出码 $code）"
            }
            null
        }

    /**
     * 自定义服务修改（仅自定义项可改——预设是静态表）：startCmd/port/hint 更新，名称不可改（唯一键）。
     * 运行中先停；端口变更会关旧端点、布防新端点并修正注册表 URL；改完若之前在跑则现场拉起。
     * 安装/自启标记原样保留。返回错误文案，null=成功。
     */
    suspend fun updateCustom(name: String, startCmd: String, port: Int, hint: String): String? =
        withContext(Dispatchers.IO) {
            val cur = flags().custom[name]
                ?: return@withContext "自定义服务「$name」不存在（预设服务不可修改，只能卸载重装）"
            val cmd = startCmd.trim()
            if (cmd.isEmpty()) return@withContext "启动命令不能为空"
            if (port != cur.port &&
                !UbuntuMcpPresets.portAvailable(port, usedPorts() - cur.port, ::probePort)
            ) {
                return@withContext "端口 $port 不可用（保留/冲突/被占用）"
            }
            val wasRunning = stateOf(name) == ServiceState.RUNNING
            val wasAutostart = isAutostart(name)
            stopService(name)   // 关旧端点+注销旧 URL+摘自启（幂等，未运行也只是清理）
            val updated = cur.copy(startCmd = cmd, port = port, hint = hint.trim())
            mutateFlags { _, auto, custom ->
                custom[name] = updated
                if (wasAutostart) auto += name   // stopService 摘了自启，恢复原状
            }
            if (isInstalled(name)) {
                ensureEndpoint(updated)?.let { return@withContext it }
                registerService(updated)
                if (wasRunning && spawnGate.ensure(name) { spawnOnce(updated) } == null) {
                    return@withContext "配置已保存，但进程拉起失败（管理页可手动启动）"
                }
            }
            null
        }

    // ─── 内部：进程拉起 / 端点 / 登记 ───

    /**
     * 现场拉起 proot 服务进程（EnsureGate 保证并发只放一次）；失败返回 null（不缓存，下次重试）。
     * K5 修复：spawn 后做 initialize 预握手（INIT_TIMEOUT 预算，覆盖 npx/pip 冷启 60~120s），
     * 就绪才把 Runtime 交给请求侧——业务请求不再靠 stdin 缓冲硬扛冷启（旧形态 tools/list 进
     * 缓冲干等 60s 超时的 504 多为冷启未完成）；预握手失败杀进程不缓存。
     */
    private fun spawnOnce(cfg: HostedMcpService): Runtime? {
        if (!env.isReady()) return null
        val proc = runCatching { env.spawnInteractive(cfg.startCmd) }
            .onFailure { Log.e(TAG, "${cfg.name} 进程启动失败", it) }
            .getOrNull() ?: return null
        val session = StdioMcpSession(proc.outputStream, proc.inputStream, proc.errorStream) {
            Log.w(TAG, "${cfg.name} 进程已退出")
        }
        val warm = runBlocking {
            session.request(WARMUP_INIT_JSON, WARMUP_INIT_ID, INIT_TIMEOUT_MS)
        } != null
        if (!warm) {
            Log.w(TAG, "${cfg.name} 预握手失败（进程未就绪/非 MCP 服务），已清理")
            runCatching { session.close() }
            runCatching { proc.destroy() }
            return null
        }
        session.notify("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        Log.i(TAG, "${cfg.name} 已拉起并就绪：${cfg.startCmd}")
        lastUsed[cfg.name] = System.currentTimeMillis()
        kickWatchdog()
        return Runtime(proc, session)
    }

    /** 清理运行体：关会话（stdin EOF）→ destroy 进程。 */
    private fun destroyRuntime(rt: Runtime) {
        runCatching { rt.session.close() }
        runCatching { rt.process.destroy() }
    }

    /** 闲置自停：杀进程+摘门闸（端点/登记/自启标记全保留，下次请求经 EnsureGate 按需复活）。 */
    private fun stopIdle(name: String) {
        val rt = spawnGate.remove(name) ?: return
        destroyRuntime(rt)
        lastUsed.remove(name)
        Log.i(TAG, "$name 闲置自停（端点保留，按需复活）")
    }

    /**
     * 启动闲置看门狗（幂等，单实例）：每 [IDLE_CHECK_MS] 扫活进程，闲置超 [IDLE_TIMEOUT_MS] 即停；
     * 全部停完自行退出（无永久轮询），下次 spawn 再 kick。省电止血：7 个 proot MCP 进程不再 24h 常开。
     */
    private fun kickWatchdog() {
        if (!watchdogRunning.compareAndSet(false, true)) return
        idleScope.launch {
            try {
                while (true) {
                    delay(IDLE_CHECK_MS)
                    val now = System.currentTimeMillis()
                    var anyAlive = false
                    for (cfg in allServices()) {
                        val rt = spawnGate.peek(cfg.name) ?: continue
                        if (!(rt.process.isAlive && rt.session.alive)) continue
                        anyAlive = true
                        val used = lastUsed[cfg.name] ?: now
                        if (now - used >= IDLE_TIMEOUT_MS) stopIdle(cfg.name)
                    }
                    if (!anyAlive) break
                }
            } finally {
                watchdogRunning.set(false)
            }
        }
    }

    /** 端点常驻（幂等）：已起直接跳过；端口预绑定探测失败返回错误文案（CIO start 异步，照 WebIdeServer 惯例先探）。 */
    private fun ensureEndpoint(cfg: HostedMcpService): String? {
        if (endpoints.containsKey(cfg.name)) return null
        try {
            ServerSocket().use { it.bind(InetSocketAddress("127.0.0.1", cfg.port)) }
        } catch (t: Throwable) {
            return "端口 ${cfg.port} 被占用：${t.message}"
        }
        return try {
            endpoints[cfg.name] = startEndpoint(cfg)
            null
        } catch (e: Exception) {
            "代理端点启动失败：${e.message}"
        }
    }

    /**
     * 起 127.0.0.1:&lt;port&gt; 的 POST /mcp 端点：请求到达先按需拉起（已安装未运行现场 spawn，
     * EnsureGate 幂等；未安装/环境未就绪回错误 JSON），随后 JSON-RPC 写 stdin、等匹配 id 的
     * 响应行回写（纯 JSON——McpClientStore/mcpc 都收；通知无 id → 202 空体）；超时 → 错误 JSON（504）。
     */
    private fun startEndpoint(cfg: HostedMcpService): ApplicationEngine =
        embeddedServer(CIO, host = "127.0.0.1", port = cfg.port) {
            routing {
                post("/mcp") {
                    val body = call.receiveText()
                    lastUsed[cfg.name] = System.currentTimeMillis()   // 请求到达即记活跃（闲置自停看门狗据此）
                    val rt = spawnGate.ensure(cfg.name) { spawnOnce(cfg) }
                    if (rt == null) {
                        call.respondText(
                            errorJson(null, -32000, "服务未安装或 Ubuntu 环境未就绪"),
                            ContentType.Application.Json, HttpStatusCode.ServiceUnavailable
                        )
                        return@post
                    }
                    val session = rt.session
                    val id = runCatching { JSONObject(body).opt("id") }.getOrNull()
                    if (id == null || id == JSONObject.NULL) {
                        // 通知（notifications/initialized 等）：透传不等响应，202 空体（mcpc want_response=False 兼容）
                        session.notify(body)
                        call.respond(HttpStatusCode.Accepted)
                        return@post
                    }
                    val timeoutMs = if (body.contains("\"initialize\"")) INIT_TIMEOUT_MS else CALL_TIMEOUT_MS
                    val resp = session.request(body, id.toString(), timeoutMs)
                    if (resp == null) {
                        val dead = !session.alive
                        call.respondText(
                            errorJson(id, -32001, if (dead) "服务进程已退出" else "等待响应超时（${timeoutMs / 1000}s）"),
                            ContentType.Application.Json,
                            if (dead) HttpStatusCode.ServiceUnavailable else HttpStatusCode.GatewayTimeout
                        )
                    } else {
                        call.respondText(resp, ContentType.Application.Json)
                    }
                }
            }
        }.start(wait = false)

    /** 登记进现有 MCP 客户端注册表 → Agent 工具自动并入（已存在则按现状修正/启用）。 */
    private fun registerService(cfg: HostedMcpService) {
        val regName = UbuntuMcpPresets.registerName(cfg.name)
        val url = "http://127.0.0.1:${cfg.port}/mcp"
        val existing = McpClientStore.list(ctx).find { it.name == regName }
        if (existing == null) {
            McpClientStore.add(ctx, McpClientStore.McpRemote(regName, url))
        } else if (existing.url != url) {
            McpClientStore.remove(ctx, regName)
            McpClientStore.add(ctx, McpClientStore.McpRemote(regName, url))
        } else if (!existing.enabled) {
            McpClientStore.setEnabled(ctx, regName, true)
        }
    }

    /** 组 JSON-RPC 错误响应（id 原样回带，null 为通知/未知）。 */
    private fun errorJson(id: Any?, code: Int, message: String): String =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id ?: JSONObject.NULL)
            .put("error", JSONObject().put("code", code).put("message", message))
            .toString()

    private companion object {
        const val TAG = "UbuntuMcpProxy"

        /** initialize 等响应超时（首次 npx/pip 服务冷启 60~120s，放宽到 180s）。 */
        const val INIT_TIMEOUT_MS = 180_000L

        /**
         * 其余调用等响应超时（K5：60s→50s——消费侧 mcpc socket 超时 60s，
         * 结构化 504 必须先于客户端裸超时报文送达，错误才带得上 phase/工具名）。
         */
        const val CALL_TIMEOUT_MS = 50_000L

        /** 闲置自停阈值（ms）：进程无请求达此时长即停（端点保留按需复活）。省电止血，默认 10 分钟。 */
        const val IDLE_TIMEOUT_MS = 10 * 60 * 1000L

        /** 闲置看门狗扫描间隔（ms）：仅有活进程时跑，全停即退（无永久轮询）。 */
        const val IDLE_CHECK_MS = 60_000L

        /** spawn 预握手的 initialize 报文/id（字符串 id 防与业务数字 id 撞配）。 */
        const val WARMUP_INIT_ID = "pyassist-warmup"
        const val WARMUP_INIT_JSON = """{"jsonrpc":"2.0","id":"pyassist-warmup","method":"initialize",""" +
            """"params":{"protocolVersion":"2025-11-25","capabilities":{},""" +
            """"clientInfo":{"name":"pyassist-proxy","version":"1.0"}}}"""
    }
}
