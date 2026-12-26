package com.pyassist.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * 常驻服务管家纯逻辑层：服务定义 JSON 解析/校验、重启退避与日志轮转常量（双端契约：
 * 与 assets/upy/upy_supervisor.py 常量一致）、预设模板表、运行时长格式化。无 Android 依赖，JVM 单测直测。
 * 实际进程管理在 proot 内 upy supervisor 执行；本层供 UI 校验/展示与 ServicesManager 组协议用。
 */
object ServiceSupervisorCore {

    /** 服务定义目录（proot 内；= 工作区 services/，用户可直改）。 */
    const val SERVICES_DIR_GUEST = "/root/shared/services"

    /** 默认工作目录（proot 内）。 */
    const val DEFAULT_WORKDIR = "/root/shared"

    /** 工作区挂载点（noexec 区；双端契约：与 upy_supervisor.py SHARED_MOUNT 一致）。 */
    const val SHARED_MOUNT = "/root/shared"

    /** bins 登台区根（rootfs ext4 可执行；双端契约：与 upy_supervisor.py STAGE_ROOT 一致）。 */
    const val STAGE_ROOT = "/usr/local/pyassist-bin"

    const val NOEXEC_HINT =
        "——工作区是 noexec 挂载（Android 共享存储内核层限制，chmod 无效）：" +
            "二进制请写进定义 bins 字段登台进 rootfs，或改用解释器调用（python3/bash 等读文件形态）"

    private val CMD_WRAPPERS = setOf("nohup", "exec", "timeout", "nice", "setsid", "command")
    private val ASSIGN_RE = Regex("^[A-Za-z_][A-Za-z0-9_]*=")
    private val SEGMENT_RE = Regex("""&&|\|\||[;|\n]""")
    private val TOKEN_RE = Regex("\\s+")

    // ─── 双端契约常量（改这里必须同步 upy_supervisor.py 与双端用例） ───

    /** 单服务日志 1MB 轮转（旧档 .log.1 只留一档）。 */
    const val LOG_MAX_BYTES = 1024L * 1024L

    /** 崩溃重起指数退避：1s 起步翻倍，60s 封顶。 */
    const val BACKOFF_BASE_MS = 1_000L
    const val BACKOFF_MAX_MS = 60_000L

    /** 连续崩溃重启上限：第 1..5 次崩溃重起，第 6 次（>5）进 failed 态。 */
    const val MAX_RESTARTS = 5

    /** 稳定运行阈值：跑满此时长后退出不清零连击计数（10s）。 */
    const val STABLE_MS = 10_000L

    val NAME_REGEX = Regex("^[A-Za-z0-9_-]{1,32}$")

    /** 重启策略（wire 字与 supervisor 一致）。 */
    enum class RestartPolicy(val wire: String) {
        NO("no"), ON_FAILURE("on-failure"), ALWAYS("always");

        companion object {
            fun of(wire: String?): RestartPolicy? = entries.firstOrNull { it.wire == wire }
        }
    }

    /** 服务运行态（wire 字与 supervisor 一致；def_error = 定义文件解析失败）。 */
    enum class ServiceState(val wire: String) {
        RUNNING("running"), STOPPED("stopped"), WAITING("waiting"),
        FAILED("failed"), DEF_ERROR("def_error"), UNKNOWN("");

        companion object {
            fun of(wire: String?): ServiceState = entries.firstOrNull { it.wire == wire } ?: UNKNOWN
        }
    }

    /** 服务定义（与 supervisor 的 parse_service_def 归一化结果同构）。 */
    data class ServiceDef(
        val name: String,
        val cmd: String,
        val workdir: String = DEFAULT_WORKDIR,
        val env: Map<String, String> = emptyMap(),
        val autostart: Boolean = false,
        val restart: RestartPolicy = RestartPolicy.ON_FAILURE,
        val host: String = "127.0.0.1",
        /** 二进制登台：工作区(noexec)里的可执行文件，启动时拷进 rootfs [STAGE_ROOT]/<服务名>/ 再跑。 */
        val bins: List<String> = emptyList()
    )

    /**
     * noexec 风险检测（双端契约：与 upy_supervisor.py noexec_risk 同规则）——cmd 里"命令位"的
     * 可执行引用解析后落在 noexec 区（[SHARED_MOUNT]，Android 共享存储内核层 noexec，chmod 无效）→ 返回风险文案；否则 null。
     * 规则：按 &&/||/;/|/换行切段取命令位（跳过 VAR=x 赋值与 nohup/exec 等包装器）；命令位无 / 的裸名不查
     * （走 PATH，PATH 不含工作区）；含 / 的按 workdir 词法解析，落进 [SHARED_MOUNT] 即风险。
     * 解释器调用（python3 x.py）天然不算——命令位是 /usr 里的解释器，脚本只是被读。
     * 启发式兜底非安全边界：花括号组/timeout 时长参数等形态可能漏判（宁漏勿错拦）。
     */
    fun noexecRisk(cmd: String, workdir: String): String? {
        cmd.split(SEGMENT_RE).forEach { seg ->
            val tokens = seg.trim().split(TOKEN_RE).filter { it.isNotEmpty() }
            var i = 0
            while (i < tokens.size && (ASSIGN_RE.containsMatchIn(tokens[i]) || tokens[i] in CMD_WRAPPERS)) i++
            if (i >= tokens.size) return@forEach
            val exe = tokens[i]
            if ('/' !in exe) return@forEach
            val resolved = (
                if (exe.startsWith("/")) java.nio.file.Paths.get(exe)
                else java.nio.file.Paths.get(workdir, exe)
                ).normalize().toString()
            if (resolved == SHARED_MOUNT || resolved.startsWith("$SHARED_MOUNT/")) {
                return "命令「$exe」落在 noexec 区 $SHARED_MOUNT $NOEXEC_HINT"
            }
        }
        return null
    }

    /** 校验定义，返回错误文案（null = 合法）。与 supervisor parse_service_def 同规则。 */
    fun validateDef(def: ServiceDef): String? {
        noexecRisk(def.cmd, def.workdir)?.let { return it }
        return when {
            !NAME_REGEX.matches(def.name) -> "名称须为 1-32 位字母/数字/_/-"
            def.cmd.isBlank() -> "命令不能为空"
            def.workdir.isBlank() || !def.workdir.startsWith("/") -> "工作目录须为 proot 内绝对路径"
            def.host != "127.0.0.1" && def.host != "0.0.0.0" -> "host 只支持 127.0.0.1 或 0.0.0.0"
            def.bins.any { !it.startsWith("$SHARED_MOUNT/") || ".." in it.split("/") } ->
                "bins 须为 $SHARED_MOUNT/ 开头的绝对路径（工作区二进制登台进 rootfs 执行）"
            else -> null
        }
    }

    /** 解析服务定义 JSON（supervisor svc_save 的 definition 入参形态）；非法抛 IllegalArgumentException。 */
    fun parseDef(text: String): ServiceDef {
        val o = runCatching { JSONObject(text) }
            .getOrElse { throw IllegalArgumentException("定义不是合法 JSON：${it.message}") }
        val envObj = o.optJSONObject("env")
        val env = mutableMapOf<String, String>()
        if (envObj != null) {
            for (k in envObj.keys()) {
                val v = envObj.opt(k)
                if (v is String) env[k] = v else throw IllegalArgumentException("env.$k 须为字符串")
            }
        }
        val restart = RestartPolicy.of(o.optString("restart").ifBlank { null })
            ?: if (o.has("restart") && o.optString("restart").isNotBlank())
                throw IllegalArgumentException("restart 须为 no/on-failure/always 之一")
            else RestartPolicy.ON_FAILURE
        val host = o.optString("host").ifBlank { "127.0.0.1" }
        val binsArr = o.optJSONArray("bins")
        val bins = if (binsArr == null) emptyList()
        else (0 until binsArr.length()).mapNotNull { binsArr.optString(it).takeIf(String::isNotBlank) }
        val def = ServiceDef(
            name = o.optString("name"),
            cmd = o.optString("cmd"),
            workdir = o.optString("workdir").ifBlank { DEFAULT_WORKDIR },
            env = env,
            autostart = o.optBoolean("autostart", false),
            restart = restart,
            host = host,
            bins = bins
        )
        validateDef(def)?.let { throw IllegalArgumentException(it) }
        return def
    }

    /** 定义 → JSON（svc_save 入参 / 落盘形态；显式 put 全字段，与 supervisor 归一化输出一致）。 */
    fun defToJson(def: ServiceDef): String {
        val o = JSONObject()
            .put("name", def.name)
            .put("cmd", def.cmd)
            .put("workdir", def.workdir)
            .put("autostart", def.autostart)
            .put("restart", def.restart.wire)
            .put("host", def.host)
        if (def.bins.isNotEmpty()) {
            o.put("bins", JSONArray().apply { def.bins.forEach { put(it) } })
        }
        val env = JSONObject()
        def.env.forEach { (k, v) -> env.put(k, v) }
        o.put("env", env)
        return o.toString()
    }

    /** 第 consecutive 次连击（1 起）的重起退避毫秒：1000,2000,4000,… 封顶 60s。 */
    fun backoffDelayMs(consecutive: Int): Long {
        val shift = (consecutive - 1).coerceIn(0, 20)
        return (BACKOFF_BASE_MS shl shift).coerceAtMost(BACKOFF_MAX_MS)
    }

    /** 连击是否已超上限（> [MAX_RESTARTS] → supervisor 进 failed 态，放弃自动重启）。 */
    fun shouldGiveUp(consecutive: Int): Boolean = consecutive > MAX_RESTARTS

    /** 服务日志文件名（logs/ 下）。 */
    fun logFileName(name: String) = "$name.log"

    /** 轮转旧档名（只留一档）。 */
    fun rotatedLogName(name: String) = "$name.log.1"

    /** 是否该轮转（写前判定：当前非空且写入后超限）。 */
    fun shouldRotate(sizeBytes: Long, incomingBytes: Int): Boolean =
        sizeBytes > 0 && sizeBytes + incomingBytes > LOG_MAX_BYTES

    /** 运行时长展示：<60s→"Ns"，<1h→"Nm"，<1d→"XhYm"，否则 "XdYh"。 */
    fun formatUptime(sec: Long): String = when {
        sec < 60 -> "${sec}s"
        sec < 3600 -> "${sec / 60}m"
        sec < 86400 -> "${sec / 3600}h${sec % 3600 / 60}m"
        else -> "${sec / 86400}d${sec % 86400 / 3600}h"
    }

    // ─── 预设模板表（安装即用的引导，不预装实体；点「安装」走 proot 内下载） ───

    /** 一个预设：名称/简介/安装命令（null=无需安装，直接登记）/登记定义/展示端口。 */
    data class ServicePreset(
        val id: String,
        val name: String,
        val desc: String,
        val installCmd: String?,
        val def: ServiceDef,
        val port: Int?
    )

    /** frp 版本与资产名（2026-09-18 GitHub Releases 实证 v0.71.0 有 linux_arm64；升级改这里）。 */
    const val FRP_VERSION = "0.71.0"
    const val FRP_TARBALL_URL =
        "https://github.com/fatedier/frp/releases/download/v$FRP_VERSION/frp_${FRP_VERSION}_linux_arm64.tar.gz"

    /** alist 手动安装资产（官方文档同款 latest/download 稳定资产名）。 */
    const val ALIST_TARBALL_URL =
        "https://github.com/AlistGo/alist/releases/latest/download/alist-linux-arm64.tar.gz"

    /** NoneBot2 骨架 bot.py（安装时写入工作目录，缺才写——用户魔改不覆盖）。 */
    val NONEBOT_BOT_PY = """
        |import nonebot
        |from nonebot.adapters.onebot.v11 import Adapter as OneBotV11Adapter
        |
        |nonebot.init(host="127.0.0.1", port=8080)
        |driver = nonebot.get_driver()
        |driver.register_adapter(OneBotV11Adapter)
        |# 在这里加载插件：nonebot.load_plugin("plugins.echo")
        |nonebot.run()
        |""".trimMargin()

    /** 四个预设：frp 穿透 / alist 网盘 / NoneBot2 骨架 / 通用一条命令。端口固定写死（不占 MCP 托管段 8851-8856）。 */
    val PRESETS: List<ServicePreset> = listOf(
        ServicePreset(
            id = "frpc",
            name = "frp 内网穿透",
            desc = "frpc 客户端：把本机/proot 端口穿透到自己的公网服务器。" +
                "装完编辑工作区 services/frpc.toml 填服务器与隧道，再启动。",
            installCmd = "set -e\n" +
                "apt-get install -y curl ca-certificates\n" +
                "cd /tmp\n" +
                "curl -fsSL $FRP_TARBALL_URL -o frp.tgz\n" +
                "tar -xzf frp.tgz\n" +
                "install -m755 frp_${FRP_VERSION}_linux_arm64/frpc /usr/local/bin/frpc\n" +
                "rm -rf frp.tgz frp_${FRP_VERSION}_linux_arm64\n" +
                "[ -f $SERVICES_DIR_GUEST/frpc.toml ] || printf 'serverAddr = \"frp.example.com\"\\nserverPort = 7000\\n' > $SERVICES_DIR_GUEST/frpc.toml\n" +
                "frpc --version",
            def = ServiceDef(
                name = "frpc",
                cmd = "frpc -c $SERVICES_DIR_GUEST/frpc.toml",
                workdir = DEFAULT_WORKDIR
            ),
            port = null
        ),
        ServicePreset(
            id = "alist",
            name = "alist 文件网盘",
            desc = "把工作区/存储开成 Web 网盘。首次启动自动生成配置并钉回环 127.0.0.1:5244；" +
                "要对外访问改 data/config.json 的 scheme.address 为 0.0.0.0。",
            installCmd = "set -e\n" +
                "apt-get install -y curl ca-certificates tar gzip\n" +
                "mkdir -p /usr/local/alist\n" +
                "curl -fsSL $ALIST_TARBALL_URL | tar -xz -C /usr/local/alist\n" +
                "chmod +x /usr/local/alist/alist\n" +
                "/usr/local/alist/alist version",
            def = ServiceDef(
                name = "alist",
                // 首启先生成默认配置（8s 采样窗），随后把 scheme.address 钉回环再正式拉起
                cmd = "[ -f data/config.json ] || { timeout 8 ./alist server --data ./data >/dev/null 2>&1 || true; }\n" +
                    "python3 -c \"import json; p='data/config.json'; c=json.load(open(p)); " +
                    "c.setdefault('scheme',{})['address']='127.0.0.1'; json.dump(c,open(p,'w'),indent=2)\" || true\n" +
                    "exec ./alist server --data ./data",
                workdir = "/usr/local/alist"
            ),
            port = 5244
        ),
        ServicePreset(
            id = "nonebot2",
            name = "NoneBot2 QQ bot 骨架",
            desc = "pip 装 nonebot2+OneBot v11 适配器并生成 bot.py 骨架（127.0.0.1:8080）；" +
                "协议端/插件在工作区 services/nonebot-bot/ 自行扩展。",
            installCmd = "set -e\n" +
                "apt-get install -y python3-pip\n" +
                "pip3 install --break-system-packages 'nonebot2[fastapi]' nonebot-adapter-onebot\n" +
                "mkdir -p $SERVICES_DIR_GUEST/nonebot-bot\n" +
                "[ -f $SERVICES_DIR_GUEST/nonebot-bot/bot.py ] || cat > $SERVICES_DIR_GUEST/nonebot-bot/bot.py <<'PYEOF'\n" +
                NONEBOT_BOT_PY + "\nPYEOF\n" +
                "python3 -c \"import nonebot; print('nonebot2', nonebot.__version__)\"",
            def = ServiceDef(
                name = "nonebot2",
                cmd = "python3 bot.py",
                workdir = "$SERVICES_DIR_GUEST/nonebot-bot"
            ),
            port = 8080
        ),
        ServicePreset(
            id = "custom",
            name = "通用一条命令",
            desc = "任何能在 proot 里跑的长驻命令：自定义名称/目录/命令，交给 supervisor 托管。",
            installCmd = null,
            def = ServiceDef(name = "", cmd = ""),
            port = null
        )
    )
}
