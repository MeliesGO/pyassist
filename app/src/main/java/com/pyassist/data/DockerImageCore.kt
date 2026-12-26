package com.pyassist.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * Docker 镜像直跑（Phase1）纯逻辑层：镜像名规范化（latest 缺省 tag / library/ 补全 / 显式注册表判定）、
 * 镜像源候选表与逐源回退顺序、skopeo inspect --config JSON 解析（Env/Entrypoint/Cmd/WorkingDir/ExposedPorts）、
 * shell 词引用与默认启动命令合并、已拉取镜像元信息与 Docker 服务定义 JSON 读写、guest 环境合并、低端口提醒。
 * 无 Android 依赖，JVM 单测直测；IO 与进程管理分别在 DockerImageManager / DockerRuntime。
 */
object DockerImageCore {

    // ─── 镜像名规范化与镜像源 ───

    /**
     * 镜像源候选表（拉取逐源回退顺序即表序；2026-09-25 尖刺实测两源可用）。
     * 直连 docker.io 不放——Docker Hub 官方源被 DNS 污染拉不动（尖刺实证）。
     */
    val REGISTRY_MIRRORS = listOf("docker.m.daocloud.io", "docker.1ms.run")

    /** proot 内镜像存储挂载点（宿主侧 = ubuntuDir/docker，经 buildProotCommand extraBinds 挂入）。 */
    const val GUEST_DOCKER_DIR = "/root/docker"

    /** 拉取/解包/自检超时（镜像层可能百 MB 级，copy 给 30 分钟）。 */
    const val PULL_TIMEOUT_MS = 1_800_000L
    const val INSPECT_TIMEOUT_MS = 120_000L
    const val UNPACK_TIMEOUT_MS = 600_000L
    const val APT_INSTALL_TIMEOUT_MS = 900_000L
    const val TOOL_CHECK_TIMEOUT_MS = 60_000L

    /** 镜像名合法字符集（ref 会插进 proot 内 shell 命令行——白名单防注入）。 */
    private val NAME_CHARSET = Regex("^[A-Za-z0-9._/:@+-]+$")

    /** 安全 shell 单词字符集（命中则免引用）。 */
    private val SAFE_WORD = Regex("^[A-Za-z0-9_/:=.,@%+-]+$")

    /** 规范化后的镜像引用。 */
    data class ImageRef(
        /** 仓库路径（docker Hub 官方镜像已补 library/），不含注册表与 tag。 */
        val path: String,
        val tag: String,
        /** 用户显式写的注册表（null = docker Hub 名字，走 [REGISTRY_MIRRORS]）。 */
        val registry: String?,
        /** 展示名（官方镜像剥掉 library/ 前缀；显式注册表保留）。 */
        val display: String
    )

    /**
     * 规范化镜像名：补 latest 缺省 tag；无斜杠的 Hub 官方名补 library/；
     * 首段含 '.' 或 ':' 或为 localhost 的判为显式注册表原样保留（docker.io / index.docker.io
     * 归一为 Hub 名字——直连被污染，照样走镜像源）。非法输入抛 IllegalArgumentException。
     */
    fun normalizeImage(input: String): ImageRef {
        val s = input.trim()
        require(s.isNotEmpty()) { "镜像名不能为空" }
        require(!s.any { it.isWhitespace() }) { "镜像名不能含空白字符" }
        require(NAME_CHARSET.matches(s)) { "镜像名含非法字符（仅允许字母/数字/. _ - / : @）" }
        // tag：最后一个 ':' 位于最后一个 '/' 之后才算（host:5000/x 的 ':' 是注册表端口）
        val slash = s.lastIndexOf('/')
        val colon = s.lastIndexOf(':')
        val tagged = colon > slash
        val tag = if (tagged) s.substring(colon + 1) else "latest"
        var body = if (tagged) s.substring(0, colon) else s
        require(body.isNotEmpty() && tag.isNotEmpty()) { "镜像名/tag 不能为空" }
        var registry: String? = null
        val firstSeg = body.substringBefore('/')
        if ('/' in body && ('.' in firstSeg || ':' in firstSeg || firstSeg == "localhost")) {
            registry = firstSeg
            body = body.substringAfter('/')
        }
        if (registry == "docker.io" || registry == "index.docker.io") registry = null
        val path = if (registry == null && '/' !in body) "library/$body" else body
        require(path.isNotEmpty()) { "仓库路径不能为空" }
        val display = (registry?.let { "$it/" } ?: "") + path.removePrefix("library/") + ":" + tag
        return ImageRef(path = path, tag = tag, registry = registry, display = display)
    }

    /** 拉取候选完整引用（docker:// 后那段）：显式注册表 → 仅直连一个；Hub 名字 → 逐镜像源回退。 */
    fun pullCandidates(ref: ImageRef): List<String> =
        if (ref.registry != null) listOf("${ref.registry}/${ref.path}:${ref.tag}")
        else REGISTRY_MIRRORS.map { "$it/${ref.path}:${ref.tag}" }

    /** 镜像存储目录名（ubuntuDir/docker/ 下）：展示名消毒（保留 . _ -，其余折 _）。 */
    fun safeImageName(display: String): String =
        display.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "image" }

    /** 服务名默认值（拉取对话框预填）：镜像展示名去 tag 后消毒成 NAME_REGEX 形态。 */
    fun defaultServiceName(display: String): String =
        display.substringBeforeLast(':')
            .replace(Regex("[^A-Za-z0-9_-]"), "-")
            .trim('-')
            .take(32)
            .ifBlank { "docker-svc" }

    // ─── skopeo inspect --config 解析 ───

    /** 镜像配置（OCI config 段的归一化投影）。 */
    data class ImageConfig(
        val env: Map<String, String>,
        val entrypoint: List<String>,
        val cmd: List<String>,
        val workingDir: String,
        val exposedPorts: List<Int>
    ) {
        /** docker 语义默认启动命令：entrypoint + cmd 拼接（shell 词引用）；两者皆空 → null。 */
        val defaultCommand: String?
            get() = joinShellWords(entrypoint + cmd).ifBlank { null }

        /** 暴露端口里的低端口（<1024；Android 普通应用内核拒绑，需改高端口）。 */
        val lowPorts: List<Int> get() = exposedPorts.filter { it in 1 until 1024 }
    }

    /** 解析 skopeo inspect（--config 输出字段在 "config" 子对象；兼容裸 inspect 顶层同名字段）。非法 JSON 抛异常。 */
    fun parseInspectConfig(json: String): ImageConfig {
        val root = JSONObject(json)
        val o = root.optJSONObject("config") ?: root
        return ImageConfig(
            env = parseEnvArray(o.optJSONArray("Env")),
            entrypoint = parseStringList(o.opt("Entrypoint")),
            cmd = parseStringList(o.opt("Cmd")),
            workingDir = o.optString("WorkingDir"),
            exposedPorts = parseExposedPorts(o.optJSONObject("ExposedPorts"))
        )
    }

    /** shell 单词引用：安全字符集原样，其余单引号包裹（内部 ' 折 '\''）。 */
    fun shellQuote(word: String): String =
        if (SAFE_WORD.matches(word)) word else "'" + word.replace("'", "'\\''") + "'"

    /** argv 列表 → shell 命令行（逐词引用后空格连接）。 */
    fun joinShellWords(words: List<String>): String = words.joinToString(" ") { shellQuote(it) }

    /** Env 数组（"K=V" 形态）→ 有序表；无 '=' 的项按空值收。 */
    private fun parseEnvArray(arr: JSONArray?): Map<String, String> {
        val env = LinkedHashMap<String, String>()
        arr ?: return env
        for (i in 0 until arr.length()) {
            val s = arr.optString(i) ?: continue
            val eq = s.indexOf('=')
            if (eq < 0) env[s] = "" else env[s.substring(0, eq)] = s.substring(eq + 1)
        }
        return env
    }

    /** Entrypoint/Cmd：exec-form 数组直取；罕见 String（shell-form 残留）按单词兜底；其余空表。 */
    private fun parseStringList(v: Any?): List<String> = when (v) {
        is JSONArray -> (0 until v.length()).mapNotNull { v.optString(it).takeIf(String::isNotEmpty) }
        is String -> if (v.isBlank()) emptyList() else listOf(v)
        else -> emptyList()
    }

    /** ExposedPorts 对象键（"80/tcp"、"53/udp"）→ 去重排序的端口号表（协议段丢弃）。 */
    private fun parseExposedPorts(o: JSONObject?): List<Int> {
        o ?: return emptyList()
        val ports = sortedSetOf<Int>()
        for (k in o.keys()) {
            k.substringBefore('/').toIntOrNull()?.let { ports += it }
        }
        return ports.toList()
    }

    // ─── Docker 服务定义（<工作区>/services/docker/<name>.json） ───

    /** Docker 服务定义（restart 只收 no/on-failure——always 是 upy 体系能力，主进程托管不做）。 */
    data class DockerDef(
        val name: String,
        /** 镜像展示名（= 拉取时规范化 display；safeImageName 反解 rootfs 目录）。 */
        val image: String,
        /** 启动命令（空 = 镜像默认 entrypoint/cmd）。 */
        val cmd: String = "",
        val env: Map<String, String> = emptyMap(),
        val restart: ServiceSupervisorCore.RestartPolicy = ServiceSupervisorCore.RestartPolicy.ON_FAILURE,
        val autostart: Boolean = false,
        /** 监听意图声明（proot 共享宿主网络无法强制，仅备注/展示）。 */
        val host: String = "127.0.0.1",
        val createdAt: Long = 0L
    )

    /** 校验定义，返回错误文案（null = 合法）。 */
    fun validateDockerDef(def: DockerDef): String? = when {
        !ServiceSupervisorCore.NAME_REGEX.matches(def.name) -> "名称须为 1-32 位字母/数字/_/-"
        def.image.isBlank() -> "镜像不能为空"
        def.restart == ServiceSupervisorCore.RestartPolicy.ALWAYS -> "docker 服务 restart 只支持 no/on-failure"
        def.host != "127.0.0.1" && def.host != "0.0.0.0" -> "host 只支持 127.0.0.1 或 0.0.0.0"
        def.env.keys.any { it.isBlank() || '=' in it } -> "env 键名非法"
        else -> null
    }

    /** 解析服务定义 JSON；非法抛 IllegalArgumentException。 */
    fun parseDockerDef(text: String): DockerDef {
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
        val restart = ServiceSupervisorCore.RestartPolicy.of(o.optString("restart").ifBlank { null })
            ?: if (o.has("restart") && o.optString("restart").isNotBlank())
                throw IllegalArgumentException("restart 须为 no/on-failure")
            else ServiceSupervisorCore.RestartPolicy.ON_FAILURE
        val def = DockerDef(
            name = o.optString("name"),
            image = o.optString("image"),
            cmd = o.optString("cmd"),
            env = env,
            autostart = o.optBoolean("autostart", false),
            restart = restart,
            host = o.optString("host").ifBlank { "127.0.0.1" },
            createdAt = o.optLong("createdAt")
        )
        validateDockerDef(def)?.let { throw IllegalArgumentException(it) }
        return def
    }

    /** 容错解析（坏 JSON / 非法字段 → null；对账与列表兜底用）。 */
    fun parseDockerDefOrNull(text: String): DockerDef? = runCatching { parseDockerDef(text) }.getOrNull()

    /** 定义 → JSON（落盘形态；显式 put 全字段）。 */
    fun dockerDefToJson(def: DockerDef): String {
        val o = JSONObject()
            .put("name", def.name)
            .put("image", def.image)
            .put("cmd", def.cmd)
            .put("autostart", def.autostart)
            .put("restart", def.restart.wire)
            .put("host", def.host)
            .put("createdAt", def.createdAt)
        val env = JSONObject()
        def.env.forEach { (k, v) -> env.put(k, v) }
        o.put("env", env)
        return o.toString()
    }

    // ─── 运行时拼装辅助 ───

    /** 实际启动命令：用户 cmd 非空优先，否则镜像默认；皆空 → null（调用方报错）。proot 下自动剥 tini 前缀。 */
    fun resolveRunCmd(def: DockerDef, cfg: ImageConfig?): String? =
        adaptProotCommand(def.cmd.ifBlank { cfg?.defaultCommand ?: "" })

    /**
     * proot 适配（纯函数）：剥掉 `tini --` / `tini -s --` / `/sbin/tini --` 前缀。
     * 原因：tini 在 proot 里既不是 PID 1 又拿不到终端控制权（tcsetpgrp FATAL），
     * 容器默认 entrypoint `tini -- /docker-entrypoint.sh` 直接起不来（n8n 实测）。
     * 剥掉后由 proot 自身承担子进程回收，语义等价。
     */
    fun adaptProotCommand(cmd: String?): String? {
        val raw = cmd?.trim().orEmpty()
        if (raw.isEmpty()) return null
        // 词切分（保持引号词完整交给 shell，这里只认命令位前缀）
        val tiniPrefixes = listOf(
            "tini -- ", "tini -s -- ", "tini -g -- ", "tini -sg -- ",
            "/sbin/tini -- ", "/sbin/tini -s -- ",
            "tini --", "tini -s --", "/sbin/tini --"
        )
        for (p in tiniPrefixes) {
            if (raw.startsWith(p)) {
                val rest = raw.removePrefix(p).trim()
                return rest.ifEmpty { null }
            }
        }
        return raw
    }

    /** guest 环境合并：镜像 env 打底，用户 env 覆盖同名键（有序，稳定输出）。 */
    fun mergedGuestEnv(imageEnv: Map<String, String>, userEnv: Map<String, String>): Map<String, String> =
        LinkedHashMap<String, String>().apply { putAll(imageEnv); putAll(userEnv) }

    /** 服务日志文件名（<工作区>/services/logs/ 下；docker- 前缀与 upy 服务日志区分）。 */
    fun dockerLogFileName(name: String) = "docker-$name.log"

    /** 低端口提醒文案（入参为镜像暴露端口，内部筛 <1024；无低端口 → null）。日志与 UI 共用同一来源。 */
    fun lowPortHint(exposedPorts: List<Int>): String? {
        val low = exposedPorts.filter { it in 1 until 1024 }
        if (low.isEmpty()) return null
        return "⚠ 镜像暴露端口含低端口 ${low.joinToString()}：" +
            "Android 普通应用不能绑 <1024 端口，请在启动命令里改高端口（如 8080）"
    }

    // ─── 已拉取镜像元信息（ubuntuDir/docker/<safe>/image.json） ───

    /** 已拉取镜像元信息。 */
    data class PulledImage(
        val safeName: String,
        val display: String,
        /** 实际拉成功的完整引用（含镜像源前缀）。 */
        val ref: String,
        val tag: String,
        val config: ImageConfig,
        val pulledAt: Long
    )

    fun imageConfigToJson(cfg: ImageConfig): JSONObject {
        val o = JSONObject()
        val env = JSONObject()
        cfg.env.forEach { (k, v) -> env.put(k, v) }
        o.put("env", env)
        o.put("entrypoint", JSONArray().apply { cfg.entrypoint.forEach { put(it) } })
        o.put("cmd", JSONArray().apply { cfg.cmd.forEach { put(it) } })
        o.put("workingDir", cfg.workingDir)
        o.put("exposedPorts", JSONArray().apply { cfg.exposedPorts.forEach { put(it) } })
        return o
    }

    fun parseImageConfig(o: JSONObject): ImageConfig = ImageConfig(
        env = run {
            val e = o.optJSONObject("env")
            val m = LinkedHashMap<String, String>()
            if (e != null) for (k in e.keys()) m[k] = e.optString(k)
            m
        },
        entrypoint = parseStringList(o.opt("entrypoint")),
        cmd = parseStringList(o.opt("cmd")),
        workingDir = o.optString("workingDir"),
        exposedPorts = run {
            val arr = o.optJSONArray("exposedPorts")
            if (arr == null) emptyList()
            else (0 until arr.length()).mapNotNull { arr.optInt(it).takeIf { p -> p > 0 } }
        }
    )

    fun imageMetaToJson(p: PulledImage): String = JSONObject()
        .put("safeName", p.safeName)
        .put("display", p.display)
        .put("ref", p.ref)
        .put("tag", p.tag)
        .put("config", imageConfigToJson(p.config))
        .put("pulledAt", p.pulledAt)
        .toString()

    /** 容错解析镜像元信息（缺失/损坏 → null）。 */
    fun parseImageMeta(text: String): PulledImage? = runCatching {
        val o = JSONObject(text)
        val safe = o.optString("safeName")
        val display = o.optString("display")
        if (safe.isBlank() || display.isBlank()) return null
        PulledImage(
            safeName = safe,
            display = display,
            ref = o.optString("ref"),
            tag = o.optString("tag").ifBlank { "latest" },
            config = parseImageConfig(o.optJSONObject("config") ?: JSONObject()),
            pulledAt = o.optLong("pulledAt")
        )
    }.getOrNull()

    // ─── OCI 层解析（zstd 兼容解包回退用） ───

    /** OCI 镜像层引用（digest = sha256:xxx，mediaType 决定解压器）。 */
    data class OciLayer(val digest: String, val mediaType: String, val size: Long = 0) {
        /** 层压缩形态：zstd / gzip / raw。 */
        val compression: String
            get() = when {
                mediaType.endsWith("+zstd") || mediaType.contains("zstd") -> "zstd"
                mediaType.endsWith("+gzip") || mediaType.contains("gzip") ||
                    mediaType.contains("tar.gzip") -> "gzip"
                else -> "raw"
            }
    }

    /**
     * 解析 OCI index.json → manifest → layers（纯函数）。
     * @param indexJson `oci/index.json` 文本
     * @param manifestJson 被引用 manifest 的文本（digest 命中的那个）
     * @return 层列表（按应用顺序）；解析失败返回空表
     */
    fun parseOciLayers(indexJson: String, manifestJson: String): List<OciLayer> {
        // manifest 可能被包在 index.manifests[0] 之外单独传入；这里只解析 manifest 里的 layers
        return runCatching {
            val m = JSONObject(manifestJson)
            val arr = m.optJSONArray("layers") ?: return emptyList()
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val digest = o.optString("digest")
                val mt = o.optString("mediaType")
                if (digest.isBlank()) null
                else OciLayer(digest = digest, mediaType = mt, size = o.optLong("size"))
            }
        }.getOrDefault(emptyList())
    }

    /** 从 index.json 取首个 manifest 的 digest（纯函数）；无则 null。 */
    fun ociManifestDigest(indexJson: String): String? = runCatching {
        val arr = JSONObject(indexJson).optJSONArray("manifests") ?: return null
        (0 until arr.length()).firstNotNullOfOrNull { i ->
            arr.optJSONObject(i)?.optString("digest")?.takeIf { it.isNotBlank() }
        }
    }.getOrNull()

    /** 层 digest `sha256:abc` → blobs 路径片段 `blobs/sha256/abc`。 */
    fun blobRelPath(digest: String): String {
        val hex = digest.substringAfter(':', digest)
        val algo = digest.substringBefore(':', "sha256")
        return "blobs/$algo/$hex"
    }
}
