package com.pyassist.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 插件化运行时契约核心（纯逻辑，无 Android 依赖，JVM 单测直测）：
 * manifest 解析/校验、权限枚举、pluginId 与命名前缀规则、语义化版本比较、.pypack zip 读写、
 * 插件登记表（六面来源标记）形状。IO 编排与六面登记在 [PluginStore]。
 * 契约向量：tools/tests/vectors/plugin_manifest.json（改动必须同步双端测试）。
 */
object PluginCore {

    /** 当前 App 数据库版本（manifest.minApp 上限校验；与 AppDatabase.version 同步）。 */
    const val DB_VERSION = 27

    /** pluginId 形态：小写字母/数字开头，后续字母/数字/`-`/`_`，总长 1-48。 */
    val PLUGIN_ID_RE = Regex("^[a-z0-9][a-z0-9_-]{0,47}$")

    /** 语义化版本形态（major.minor.patch，均非负整数；允许前导零但按数值比较）。 */
    val VERSION_RE = Regex("^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$")

    /** 命名前缀分隔符（显示名 = `插件Id·条目名`，卸载按前缀反查）。 */
    const val NAME_SEP = "·"

    /** 权限枚举（v1 API 族级；wire 名进 manifest.permissions）。 */
    enum class PluginPerm(val wire: String, val label: String, val risk: String) {
        A11Y("a11y", "无障碍读屏/手势/截图", "能看到一切屏幕内容——最高敏"),
        NOTIFY("notify", "发通知/回复/划掉", "可伪造提醒、替用户回消息"),
        FILES("files", "工作区文件读写", "基础权限，脚本默认需要"),
        NET("net", "出网（HTTP/socket）", "数据外发通道"),
        CLIPBOARD("clipboard", "剪贴板读写", "剪贴板常有密码/验证码"),
        TTS("tts", "语音合成播报", "发声打扰"),
        SOUND("sound", "音频播放", "发声打扰"),
        POPUP("popup", "全局弹窗", "可覆盖其他 App 弹窗"),
        VDB("vdb", "向量记忆写入", "污染记忆"),
        REMOTE("remote", "跨设备调用", "以你的身份操作别的设备"),
        SHIZUKU("shizuku", "Shizuku shell", "系统面重型委托"),
        TERMUX("termux", "Termux 终端", "系统面重型委托"),
        DOCKER("docker", "Docker 镜像/服务", "下载执行任意 rootfs 内容"),
        SERVICES("services", "常驻服务定义/启停", "持久进程面"),
        TRIGGERS("triggers", "创建/修改触发器", "自动化自举"),
        SKILLS("skills", "创建技能", "劫持触发词路由");

        companion object {
            fun of(wire: String?): PluginPerm? =
                entries.firstOrNull { it.wire == wire }

            /** 解析权限数组；含未知项返回 null 与错误文案。 */
            fun parseAll(arr: JSONArray?): Pair<List<PluginPerm>, String?> {
                if (arr == null) return emptyList<PluginPerm>() to null
                val out = mutableListOf<PluginPerm>()
                for (i in 0 until arr.length()) {
                    val w = arr.optString(i)
                    val p = of(w)
                        ?: return emptyList<PluginPerm>() to "permissions 含未知项「$w」（合法值：${entries.joinToString { it.wire }}）"
                    if (p !in out) out += p
                }
                return out to null
            }
        }
    }

    /** 服务面条目（kind: upy | docker；file 为插件内相对路径）。 */
    data class ServiceRef(val file: String, val kind: String) {
        companion object {
            const val KIND_UPY = "upy"
            const val KIND_DOCKER = "docker"
        }
    }

    /** 插件 manifest（唯一强制文件契约；六面全可选）。 */
    data class PluginManifest(
        val id: String,
        val name: String,
        val version: String,
        val icon: String = "🧩",
        val description: String = "",
        val author: String = "",
        val minApp: Int = 0,
        val permissions: List<PluginPerm> = emptyList(),
        val services: List<ServiceRef> = emptyList(),
        val mcpFile: String? = null,
        val webapp: String? = null,
        val triggers: List<String> = emptyList(),
        val scripts: List<String> = emptyList(),
        val persona: String? = null,
        val dataDir: String? = null
    ) {
        /** 六面是否全空（合法——纯 WebApp 包/纯人格包靠 webapp/persona 非空区分）。 */
        val isEmptyFaces: Boolean
            get() = services.isEmpty() && mcpFile == null && webapp == null &&
                triggers.isEmpty() && scripts.isEmpty() && persona == null

        /** 权限 wire 集合（桥层拦截与 UI 展示用）。 */
        fun permWires(): Set<String> = permissions.map { it.wire }.toSet()
    }

    // ─── 命名与前缀 ───

    /** pluginId 合法性：返回错误文案，null=通过。 */
    fun validateId(id: String): String? = when {
        id.isBlank() -> "id 不能为空"
        !PLUGIN_ID_RE.matches(id) -> "id 须为小写字母/数字开头，后续字母/数字/`-`/`_`，总长 1-48"
        else -> null
    }

    /** 条目显示名前缀（`插件Id·`）；卸载按此前缀反查同源条目。 */
    fun entryPrefix(pluginId: String): String = "$pluginId$NAME_SEP"

    /** 插件内条目注册用的限定显示名（防与既有条目撞名）。 */
    fun qualifiedName(pluginId: String, base: String): String = entryPrefix(pluginId) + base

    /** 判断显示名是否属于某插件。 */
    fun isOwnedName(pluginId: String, displayName: String): Boolean =
        displayName.startsWith(entryPrefix(pluginId))

    /**
     * 服务名键（ServiceDef/DockerDef 受 `^[A-Za-z0-9_-]{1,32}$` 约束，不能用 `·`）：
     * 未带前缀则套 `插件Id-`，并截断到 32 位。卸载反查以登记表句柄为准。
     */
    fun serviceKeyName(pluginId: String, base: String): String {
        val raw = if (isOwnedServiceName(pluginId, base)) base else "$pluginId-$base"
        return raw.take(32)
    }

    /** 服务名键是否已带插件前缀（`插件Id-`）。 */
    fun isOwnedServiceName(pluginId: String, name: String): Boolean =
        name.startsWith("$pluginId-") || name == pluginId

    // ─── 执行身份推导（P1 权限沙箱：extras 注入） ───

    /** extras 键：插件 id / 权限 wire 数组 JSON 串（PermissionGate 消费）。 */
    const val EXTRA_PLUGIN_ID = "__plugin_id"
    const val EXTRA_PLUGIN_PERMS = "__plugin_perms"

    /**
     * 从脚本归属推导插件 id（纯函数）：
     * customPath 落在 `<pluginsRoot>/<id>/` 下 → 该 id；否则 folder 像 pluginId 且目录在 → folder；皆无 → null。
     */
    fun pluginIdOf(customPath: String, folder: String, pluginsRoot: String): String? {
        val rootPrefix = pluginsRoot.trimEnd('/') + "/"
        if (customPath.startsWith(rootPrefix)) {
            val rest = customPath.substring(rootPrefix.length)
            val id = rest.substringBefore('/')
            if (id.isNotEmpty() && PLUGIN_ID_RE.matches(id)) return id
        }
        if (folder.isNotEmpty() && PLUGIN_ID_RE.matches(folder)) return folder
        return null
    }

    /** 组装沙箱 extras（[EXTRA_PLUGIN_ID]+[EXTRA_PLUGIN_PERMS]；perms 为 wire 数组 JSON）。 */
    fun pluginExtras(pluginId: String, permWires: Collection<String>): Map<String, String> =
        mapOf(
            EXTRA_PLUGIN_ID to pluginId,
            EXTRA_PLUGIN_PERMS to JSONArray(permWires.toList()).toString()
        )

    /** 解析 extras 里的权限集（缺/坏 → 空表）。 */
    fun parsePermExtras(extras: Map<String, String>): Set<String> {
        val raw = extras[EXTRA_PLUGIN_PERMS] ?: return emptySet()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i -> PluginPerm.of(arr.optString(i))?.wire }.toSet()
        }.getOrDefault(emptySet())
    }

    // ─── 语义化版本 ───

    /**
     * 版本比较（三段数值，非字符串序）：a<b 负、a==b 零、a>b 正；
     * 形态非法抛 IllegalArgumentException（manifest 校验阶段已拦）。
     */
    fun compareVersion(a: String, b: String): Int {
        val (a1, a2, a3) = splitVersion(a)
        val (b1, b2, b3) = splitVersion(b)
        if (a1 != b1) return a1.compareTo(b1)
        if (a2 != b2) return a2.compareTo(b2)
        return a3.compareTo(b3)
    }

    /** 是否构成升级（同 id 语义下 newVersion > oldVersion）。 */
    fun isUpgrade(oldVersion: String, newVersion: String): Boolean =
        compareVersion(newVersion, oldVersion) > 0

    private fun splitVersion(v: String): Triple<Int, Int, Int> {
        require(VERSION_RE.matches(v)) { "版本须为 major.minor.patch 形态：$v" }
        val p = v.split('.')
        return Triple(p[0].toInt(), p[1].toInt(), p[2].toInt())
    }

    // ─── manifest 解析与校验 ───

    /**
     * 解析 manifest 文本为数据类；非法抛 IllegalArgumentException（文案与 [validateManifest] 同源）。
     * 仅做结构/枚举/形态校验，不做文件存在性（见 [validateDir]）。
     */
    fun parseManifest(text: String): PluginManifest {
        val o = runCatching { JSONObject(text) }
            .getOrElse { throw IllegalArgumentException("manifest 不是合法 JSON：${it.message}") }
        val id = o.optString("id").trim()
        validateId(id)?.let { throw IllegalArgumentException(it) }
        val name = o.optString("name").trim()
        if (name.isBlank()) throw IllegalArgumentException("name 不能为空")
        val version = o.optString("version").trim()
        if (!VERSION_RE.matches(version)) throw IllegalArgumentException("version 须为 major.minor.patch 形态：$version")
        val minApp = o.optInt("minApp", 0)
        if (minApp < 0) throw IllegalArgumentException("minApp 不能为负")
        if (minApp > DB_VERSION) throw IllegalArgumentException("minApp 要求 App 数据库版本 $minApp，当前 $DB_VERSION——请先升级 App")
        val (perms, permErr) = PluginPerm.parseAll(o.optJSONArray("permissions"))
        permErr?.let { throw IllegalArgumentException(it) }

        val services = parseServices(o.optJSONArray("services"))
        val mcpFile = o.optJSONObject("mcp")?.optString("file")?.trim()?.takeIf { it.isNotEmpty() }
        val webapp = o.optString("webapp").trim().takeIf { it.isNotEmpty() }
        val triggers = parseStringArray(o.optJSONArray("triggers"), "triggers")
        val scripts = parseStringArray(o.optJSONArray("scripts"), "scripts")
        val persona = o.optString("persona").trim().takeIf { it.isNotEmpty() }
        val dataDir = o.optString("dataDir").trim().takeIf { it.isNotEmpty() }

        services.forEach { ref ->
            if (!isSafeRelPath(ref.file)) throw IllegalArgumentException("services.file 须为插件内相对路径（禁 .. 与绝对路径）：${ref.file}")
            when (ref.kind) {
                ServiceRef.KIND_UPY, ServiceRef.KIND_DOCKER -> Unit
                else -> throw IllegalArgumentException("services.kind 须为 upy 或 docker：${ref.kind}")
            }
        }
        (listOfNotNull(mcpFile, webapp, persona, dataDir) + triggers + scripts).forEach {
            if (!isSafeRelPath(it)) throw IllegalArgumentException("面路径须为插件内相对路径（禁 .. 与绝对路径）：$it")
        }

        return PluginManifest(
            id = id, name = name, version = version,
            icon = o.optString("icon").ifBlank { "🧩" },
            description = o.optString("description"),
            author = o.optString("author"),
            minApp = minApp,
            permissions = perms,
            services = services,
            mcpFile = mcpFile,
            webapp = webapp,
            triggers = triggers,
            scripts = scripts,
            persona = persona,
            dataDir = dataDir
        )
    }

    /**
     * 校验 manifest 文本：返回错误文案，null=合法。与 [parseManifest] 同规则的便捷入口。
     */
    fun validateManifest(text: String): String? = try {
        parseManifest(text)
        null
    } catch (e: IllegalArgumentException) {
        e.message ?: "manifest 非法"
    }

    /**
     * 校验插件目录（安装与 reconcile 共用）：manifest 形态 + id 与目录名一致 + 六面文件存在且能被对应解析器读出。
     * @param currentDbVersion 当前 App 数据库版本（默认 [DB_VERSION]）
     */
    fun validateDir(pluginDir: File, currentDbVersion: Int = DB_VERSION): String? {
        val mf = File(pluginDir, "manifest.json")
        if (!mf.isFile) return "缺少 manifest.json"
        val text = runCatching { mf.readText() }.getOrNull() ?: return "manifest.json 不可读"
        val m = try {
            parseManifest(text)
        } catch (e: IllegalArgumentException) {
            return e.message ?: "manifest 非法"
        }
        if (m.minApp > currentDbVersion) {
            return "minApp 要求 App 数据库版本 ${m.minApp}，当前 $currentDbVersion——请先升级 App"
        }
        if (m.id != pluginDir.name) return "manifest.id「${m.id}」与目录名「${pluginDir.name}」不一致（id=目录名=稳定身份）"
        return validateFaces(pluginDir, m)
    }

    /** 六面文件存在性 + 可解析（纯函数：只读 [pluginDir]，不写）。 */
    fun validateFaces(pluginDir: File, m: PluginManifest): String? {
        for (ref in m.services) {
            val f = File(pluginDir, ref.file)
            if (!f.isFile) return "服务定义缺失：${ref.file}"
            val body = runCatching { f.readText() }.getOrNull() ?: return "服务定义不可读：${ref.file}"
            when (ref.kind) {
                ServiceRef.KIND_UPY -> runCatching { ServiceSupervisorCore.parseDef(body) }
                    .getOrElse { return "upy 服务定义非法（${ref.file}）：${it.message}" }
                ServiceRef.KIND_DOCKER -> runCatching { DockerImageCore.parseDockerDef(body) }
                    .getOrElse { return "docker 服务定义非法（${ref.file}）：${it.message}" }
            }
        }
        m.mcpFile?.let { rel ->
            val body = readFace(pluginDir, rel) ?: return "MCP 条目缺失：$rel"
            validateMcpJson(body)?.let { return it }
        }
        m.webapp?.let { rel ->
            val dir = File(pluginDir, rel)
            if (!dir.isDirectory) return "WebApp 工程目录缺失：$rel"
            val mf = File(dir, "manifest.json")
            if (!mf.isFile) return "WebApp 工程缺 manifest.json：$rel"
            val body = runCatching { mf.readText() }.getOrNull() ?: return "WebApp manifest 不可读：$rel"
            val o = runCatching { JSONObject(body) }.getOrNull() ?: return "WebApp manifest 不是合法 JSON：$rel"
            if (o.optString("name").isBlank()) return "WebApp manifest 缺 name：$rel"
        }
        for (rel in m.triggers) {
            val body = readFace(pluginDir, rel) ?: return "触发器定义缺失：$rel"
            val o = runCatching { JSONObject(body) }.getOrNull() ?: return "触发器不是合法 JSON：$rel"
            if (o.optString("type").isBlank()) return "触发器缺 type：$rel"
            if (o.optString("configJson").isBlank() && o.optJSONObject("config") == null) {
                return "触发器缺 configJson：$rel"
            }
        }
        for (rel in m.scripts) {
            val f = File(pluginDir, rel)
            if (!f.isFile) return "脚本缺失：$rel"
            if (!rel.endsWith(".py") && !rel.endsWith(".js")) return "脚本须为 .py 或 .js：$rel"
        }
        m.persona?.let { rel ->
            val body = readFace(pluginDir, rel) ?: return "人格定义缺失：$rel"
            val o = runCatching { JSONObject(body) }.getOrNull() ?: return "人格不是合法 JSON：$rel"
            if (o.optString("name").isBlank()) return "人格缺 name：$rel"
        }
        m.dataDir?.let { rel ->
            val d = File(pluginDir, rel)
            if (!d.isDirectory) return "dataDir 不存在：$rel"
        }
        return null
    }

    /** MCP 条目 JSON 形态校验（复用 McpClientStore.validateEntry 规则的纯函数版；返回错误文案，null=通过）。 */
    fun validateMcpJson(body: String): String? {
        val o = runCatching { JSONObject(body) }.getOrNull() ?: return "MCP 条目不是合法 JSON"
        val name = o.optString("name").trim()
        val url = o.optString("url").trim()
        return when {
            name.isBlank() -> "MCP 条目 name 不能为空"
            name.length > 64 -> "MCP 条目 name 过长（≤64 字符）"
            name.any { it.isWhitespace() } -> "MCP 条目 name 不能含空白字符"
            !url.startsWith("http://") && !url.startsWith("https://") -> "MCP 条目 URL 须以 http(s):// 开头"
            runCatching { java.net.URI(url).toURL().host.isNullOrBlank() }.getOrDefault(true) ->
                "MCP 条目 URL 形态非法（缺主机）：$url"
            else -> null
        }
    }

    // ─── 插件登记表（六面来源标记，卸载反查用） ───

    /**
     * 安装时登记的六面句柄（id 形态：服务/MCP/显示名为限定名；触发器/脚本/人格为 Room 主键；WebApp 为 appId）。
     * 落盘于 `<ws>/plugins/.registry.json`（PluginStore 读写）。
     */
    data class FaceRefs(
        val services: List<String> = emptyList(),
        val mcp: List<String> = emptyList(),
        val webapp: String? = null,
        val triggers: List<Long> = emptyList(),
        val scripts: List<Long> = emptyList(),
        val persona: Long? = null
    ) {
        fun isEmpty(): Boolean =
            services.isEmpty() && mcp.isEmpty() && webapp == null &&
                triggers.isEmpty() && scripts.isEmpty() && persona == null

        fun toJson(): JSONObject = JSONObject().apply {
            put("services", JSONArray(services))
            put("mcp", JSONArray(mcp))
            if (webapp != null) put("webapp", webapp) else put("webapp", JSONObject.NULL)
            put("triggers", JSONArray(triggers))
            put("scripts", JSONArray(scripts))
            if (persona != null) put("persona", persona) else put("persona", JSONObject.NULL)
        }

        companion object {
            fun fromJson(o: JSONObject): FaceRefs = FaceRefs(
                services = o.optJSONArray("services").toStringList(),
                mcp = o.optJSONArray("mcp").toStringList(),
                webapp = if (o.isNull("webapp")) null else o.optString("webapp").takeIf { it.isNotBlank() },
                triggers = o.optJSONArray("triggers").toLongList(),
                scripts = o.optJSONArray("scripts").toLongList(),
                persona = if (o.isNull("persona")) null else o.optLong("persona", 0L).takeIf { it > 0 }
            )

            val EMPTY = FaceRefs()
        }
    }

    /** 单插件安装状态。 */
    data class PluginRecord(
        val id: String,
        val version: String,
        val enabled: Boolean = true,
        val installedAt: Long = 0,
        val faces: FaceRefs = FaceRefs.EMPTY
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("version", version)
            put("enabled", enabled)
            put("installedAt", installedAt)
            put("faces", faces.toJson())
        }

        companion object {
            fun fromJson(id: String, o: JSONObject): PluginRecord = PluginRecord(
                id = id,
                version = o.optString("version"),
                enabled = o.optBoolean("enabled", true),
                installedAt = o.optLong("installedAt"),
                faces = o.optJSONObject("faces")?.let { FaceRefs.fromJson(it) } ?: FaceRefs.EMPTY
            )
        }
    }

    /** 登记表 JSON 读写（纯函数，文件 IO 归 PluginStore）。 */
    fun registryToJson(records: Map<String, PluginRecord>): String {
        val o = JSONObject()
        records.forEach { (id, r) -> o.put(id, r.toJson()) }
        return o.toString()
    }

    fun parseRegistry(text: String): Map<String, PluginRecord> {
        if (text.isBlank()) return emptyMap()
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return emptyMap()
        val out = linkedMapOf<String, PluginRecord>()
        for (k in o.keys()) {
            val v = o.optJSONObject(k) ?: continue
            out[k] = PluginRecord.fromJson(k, v)
        }
        return out
    }

    // ─── .pypack zip 读写 ───

    /** 打包文件名：`<id>-<version>.pypack`。 */
    fun packName(id: String, version: String): String = "$id-$version.pypack"

    /** 判断文件名是否像 .pypack。 */
    fun isPackName(name: String): Boolean = name.endsWith(".pypack") && name.length > ".pypack".length

    /**
     * 导出插件目录为 .pypack（zip，manifest.json 在 zip 根；排除 .trash/.registry.json 等内部件）。
     * @return 写出的 zip 文件
     */
    fun pack(pluginDir: File, outFile: File): File {
        require(pluginDir.isDirectory) { "插件目录不存在：$pluginDir" }
        outFile.parentFile?.mkdirs()
        ZipOutputStream(BufferedOutputStream(FileOutputStream(outFile))).use { zos ->
            packInto(zos, pluginDir, "")
        }
        return outFile
    }

    private fun packInto(zos: ZipOutputStream, dir: File, prefix: String) {
        val children = dir.listFiles()?.sortedBy { it.name } ?: return
        for (c in children) {
            if (c.name == ".registry.json" || c.name == ".trash") continue
            val entryPath = if (prefix.isEmpty()) c.name else "$prefix/${c.name}"
            if (c.isDirectory) {
                // 先落目录项（空目录也能存活到解包，data/ 等）
                zos.putNextEntry(ZipEntry("$entryPath/"))
                zos.closeEntry()
                packInto(zos, c, entryPath)
            } else {
                zos.putNextEntry(ZipEntry(entryPath))
                FileInputStream(c).use { it.copyTo(zos) }
                zos.closeEntry()
            }
        }
    }

    /**
     * 解开 .pypack 到 destDir（destDir 应为 `<ws>/plugins/<id>/`，已存在则要求为空或覆盖语义由调用方决定）。
     * 解完校验 manifest 在根、id 与 destDir.name 一致；非法抛 IllegalArgumentException。
     */
    fun unpack(zipFile: File, destDir: File) {
        require(zipFile.isFile) { "打包文件不存在：$zipFile" }
        destDir.mkdirs()
        var sawManifest = false
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                val name = e.name.replace('\\', '/')
                if (name.startsWith("/") || name.split('/').any { it == ".." }) {
                    throw IllegalArgumentException("打包含非法路径：$name")
                }
                val out = File(destDir, name)
                if (!out.canonicalPath.startsWith(destDir.canonicalPath + File.separator) &&
                    out.canonicalPath != destDir.canonicalPath
                ) {
                    throw IllegalArgumentException("打包路径逃逸目标目录：$name")
                }
                if (e.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    FileOutputStream(out).use { zis.copyTo(it) }
                    if (name == "manifest.json") sawManifest = true
                }
                zis.closeEntry()
                e = zis.nextEntry
            }
        }
        if (!sawManifest) throw IllegalArgumentException("打包缺少根级 manifest.json")
        val err = validateDir(destDir)
        if (err != null) throw IllegalArgumentException(err)
    }

    /** 从 .pypack 里裸读根级 manifest.json 文本（不落盘；导入前预览/校验用）；无则返回 null。 */
    fun readManifestFromZip(zipFile: File): String? {
        if (!zipFile.isFile) return null
        return runCatching {
            ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
                var e = zis.nextEntry
                while (e != null) {
                    if (e.name.replace('\\', '/') == "manifest.json" && !e.isDirectory) {
                        return@runCatching zis.readBytes().toString(Charsets.UTF_8)
                    }
                    zis.closeEntry()
                    e = zis.nextEntry
                }
                null
            }
        }.getOrNull()
    }

    // ─── 内部工具 ───

    /** 插件内相对路径安全性：非空、不以 / 开头、不含 `..` 段。 */
    fun isSafeRelPath(p: String): Boolean {
        if (p.isBlank() || p.startsWith("/") || p.startsWith("\\")) return false
        if (p.split('/', '\\').any { it == ".." }) return false
        return true
    }

    private fun readFace(pluginDir: File, rel: String): String? =
        runCatching { File(pluginDir, rel).takeIf { it.isFile }?.readText() }.getOrNull()

    private fun parseServices(arr: JSONArray?): List<ServiceRef> {
        if (arr == null) return emptyList()
        val out = mutableListOf<ServiceRef>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i)
                ?: throw IllegalArgumentException("services[$i] 须为对象 {file,kind}")
            val file = o.optString("file").trim()
            if (file.isEmpty()) throw IllegalArgumentException("services[$i].file 不能为空")
            val kind = o.optString("kind").trim().ifEmpty { ServiceRef.KIND_UPY }
            out += ServiceRef(file = file, kind = kind)
        }
        return out
    }

    private fun parseStringArray(arr: JSONArray?, field: String): List<String> {
        if (arr == null) return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val s = arr.optString(i).trim()
            if (s.isEmpty()) throw IllegalArgumentException("$field[$i] 不能为空")
            out += s
        }
        return out
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return (0 until length()).map { optString(it) }.filter { it.isNotBlank() }
    }

    private fun JSONArray?.toLongList(): List<Long> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { i ->
            val v = opt(i)
            when (v) {
                is Number -> v.toLong()
                is String -> v.toLongOrNull()
                else -> null
            }
        }
    }
}
