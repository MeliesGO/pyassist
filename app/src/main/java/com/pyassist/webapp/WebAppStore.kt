package com.pyassist.webapp

import android.content.Context
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * WebApp 容器存储（面板新体系，与旧面板 PanelStore 完全隔离）：
 * 一个容器 = `<ws>/webapps/<appId>/` 目录（manifest.json + 入口 JS + py/ 脚本 + assets/），
 * 产物归工作区 P1 起新容器一律落工作区根；旧位置 filesDir/webapps/ 只读兼容（未迁入的容器原地可用）。
 * manifest.json 的 uuid 字段是容器稳定身份（目录改名不影响，对账跟随）。
 * npm 依赖缓存在全局 filesDir/webpkgs/（name@version 版本化，多容器共享去重）；
 * 容器状态复用面板状态通道：filesDir/panel_state/webapp_<appId>.json（pyassist.panel.set 零改动可用）。
 */
object WebAppStore {

    /** 容器清单（webapps/<appId>/manifest.json）。deps 版本必须精确 pin；未知字段容忍（前向兼容）。 */
    @Serializable
    data class Manifest(
        val name: String = "",
        val icon: String = "🌐",
        val entry: String = "index.js",
        /** JSX 编译策略：htm=免编译（htm 模板字面量，默认）；babel=@babel/standalone 就地编译标准 JSX */
        val compat: String = "htm",
        /** npm 依赖：包名 → 精确版本号（如 "echarts": "5.5.0"），经 jsdelivr +esm 单文件拉取 */
        val deps: Map<String, String> = emptyMap(),
        /** pip 依赖：打开容器时装进全局 pylibs（一期共享，不做容器级隔离） */
        @kotlinx.serialization.SerialName("pip_deps")
        val pipDeps: List<String> = emptyList(),
        /** 能力声明：run_script/state/notify/toast/clipboard/vibrate/popup；首次打开向用户申请，未授权的方法调用一律拒绝 */
        val permissions: List<String> = emptyList(),
        /** 页面网络白名单（net_allow）：未设/空=页面禁止联网；["*"]=全放行；否则按域名后缀白名单（fetch/XHR/子资源一律拦 403）。
         *  只约束 WebView 页面侧出网；容器脚本（Python/JS 引擎）联网不受此限（走 run_script 授权）。 */
        @kotlinx.serialization.SerialName("net_allow")
        val netAllow: List<String>? = null,
        /** PyAssist.fetch 域名白名单（配合 "net" 权限）：精确 "example.com" 或后缀通配 "*.example.com"（含 apex）。
         *  与 net_allow 不同语义：net_allow 管 WebView 页面侧出网（受 CORS 约束），net_hosts 管桥的原生侧出网
         *  （无 CORS，每跳重定向重新校验）。空表=fetch 全拒。匹配规则见 WebAppFetch.hostAllowed。 */
        @kotlinx.serialization.SerialName("net_hosts")
        val netHosts: List<String> = emptyList(),
        /** 容器稳定身份（P1 起创建/迁入/对账补写；目录改名后凭它对账跟随，空=旧版待补） */
        val uuid: String = "",
        /** 主题声明（v2 UIKit，可空=glass-dark+跟系统=现状观感）：见 [Theme] */
        val theme: Theme? = null
    ) {
        /**
         * 主题声明（liquid.css v2 三层 token 的主题面）：preset 选语义映射预设
         * （glass-dark/glass-light 钉死深浅；plain 净雅纸白/warm 暖纸衬线，深浅随 mode）；
         * mode=auto 跟系统 / light / dark 钉死；hue=品牌色相（0-359，驱动 primary 全族）。
         */
        @Serializable
        data class Theme(
            val preset: String = "glass-dark",
            val mode: String = "auto",
            val hue: Int = 222
        ) {
            companion object {
                /** 合法预设（与 liquid.css data-lg-theme 选择器一一对应）。 */
                val PRESETS = setOf("glass-dark", "glass-light", "plain", "warm")

                /** 合法深浅钉死值（auto=不注入 data-lg-mode，跟系统）。 */
                val MODES = setOf("auto", "light", "dark")
            }

            /** 归一化：preset/mode 不在白名单回落 glass-dark/auto，hue 钳位 0-359（壳注入前兜底）。 */
            fun sanitized(): Theme = Theme(
                preset = if (preset in PRESETS) preset else "glass-dark",
                mode = if (mode in MODES) mode else "auto",
                hue = hue.coerceIn(0, 359)
            )
        }
    }

    /** 列表页用的容器摘要。 */
    data class WebAppInfo(val appId: String, val name: String, val icon: String, val dir: File)

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** 容器根目录（`<ws>/webapps`，新写入一律这里；不 mkdir——scan/appDir 容忍不存在）。 */
    fun rootDir(ctx: Context): File = File(com.pyassist.data.WorkspaceManager.rootOf(ctx), "webapps")

    /** 旧位置容器根（filesDir/webapps，只读兼容：未迁入的容器原地可读可跑）。 */
    fun legacyRootDir(ctx: Context): File = File(ctx.filesDir, "webapps")

    /** filesDir 参数化重载（= 旧位置根；纯路径拼装，单测直调）。 */
    fun rootDir(filesDir: File): File = File(filesDir, "webapps")

    /** 容器目录解析：先工作区根，再旧位置（未迁入兼容）；都不存在回落工作区根路径（新容器默认位）。 */
    fun appDir(ctx: Context, appId: String): File {
        val ws = File(rootDir(ctx), appId)
        if (ws.isDirectory) return ws
        val legacy = File(legacyRootDir(ctx), appId)
        return if (legacy.isDirectory) legacy else ws
    }

    fun pkgsDir(ctx: Context): File = File(ctx.filesDir, "webpkgs")


    /** 容器状态 id（panel_state 文件名）：webapp_ 前缀防与面板目录同名撞状态文件。 */
    fun stateId(appId: String): String = "webapp_$appId"

    fun stateDir(ctx: Context): File = stateDir(ctx.filesDir)

    /** 状态目录（filesDir 参数化重载：纯路径拼装，单测直调）。 */
    fun stateDir(filesDir: File): File = File(filesDir, "panel_state")

    /**
     * 容器脚本执行上下文三件套（extras 键值与 WebAppBridge.runScript / TriggerManager.fireWebapp 注入同款）：
     * ExecutionBus 对登记脚本（webappId 非空）自动补全，panel.set 状态回流到容器页面不失效。
     */
    fun contextExtras(ctx: Context, appId: String): Map<String, String> =
        contextExtrasIn(appDir(ctx, appId), stateDir(ctx), appId)

    /** contextExtras 的纯路径内核（单测直调）：键集合 = __panel_id/__panel_state_dir/__webapp_dir。 */
    internal fun contextExtrasIn(appDir: File, stateDir: File, appId: String): Map<String, String> = mapOf(
        "__panel_id" to stateId(appId),
        "__panel_state_dir" to stateDir.absolutePath,
        "__webapp_dir" to appDir.absolutePath
    )

    /** 读状态文件 values（唯一正确读法：JsonPrimitive.content 解码转义；文件不存在/损坏 → 空表）。
     *  WebAppBridge/JsRunner 统一走这里——手写 trim('"') 会把含引号/反斜杠的值读烂（血泪）。 */
    fun readStateValues(stateFile: File): Map<String, String> {
        if (!stateFile.isFile) return emptyMap()
        return try {
            val obj = json.parseToJsonElement(stateFile.readText()) as? kotlinx.serialization.json.JsonObject
                ?: return emptyMap()
            val values = obj["values"] as? kotlinx.serialization.json.JsonObject ?: return emptyMap()
            values.mapValues { (_, v) ->
                (v as? kotlinx.serialization.json.JsonPrimitive)?.content ?: v.toString()
            }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    /** 扫描全部容器（工作区根 + 旧位置合并，同名 appId 工作区优先；含 manifest.json 的目录才认，读坏的跳过）。 */
    fun scan(ctx: Context): List<WebAppInfo> {
        val seen = HashSet<String>()
        val out = mutableListOf<WebAppInfo>()
        for (root in listOf(rootDir(ctx), legacyRootDir(ctx))) {
            val dirs = root.listFiles { f -> f.isDirectory } ?: continue
            dirs.forEach { dir ->
                if (!seen.add(dir.name)) return@forEach
                val mf = File(dir, "manifest.json")
                if (!mf.isFile) return@forEach
                val m = try {
                    readManifest(dir)
                } catch (_: Exception) {
                    null
                } ?: return@forEach
                out += WebAppInfo(dir.name, m.name.ifBlank { dir.name }, m.icon, dir)
            }
        }
        return out.sortedBy { it.name }
    }

    fun readManifest(dir: File): Manifest =
        json.decodeFromString(File(dir, "manifest.json").readText())

    fun writeManifest(dir: File, m: Manifest) {
        File(dir, "manifest.json").writeText(json.encodeToString(Manifest.serializer(), m))
    }

    /** 确保容器 manifest 带 uuid（缺则生成写回，幂等）；返回最新 manifest（读坏 → null）。 */
    fun ensureUuid(dir: File): Manifest? {
        val m = runCatching { readManifest(dir) }.getOrNull() ?: return null
        if (m.uuid.isNotBlank()) return m
        val patched = m.copy(uuid = java.util.UUID.randomUUID().toString())
        runCatching { writeManifest(dir, patched) }
        return patched
    }

    /** appId 消毒（目录名安全）+ 重名去重（名(2)…；工作区根与旧位置两棵树上全局唯一）。 */
    private fun sanitizeName(name: String): String =
        name.trim().replace(Regex("""[/\\]"""), "_").replace("..", "_").ifBlank { "应用" }

    private fun uniqueDir(ctx: Context, name: String): File {
        val base = sanitizeName(name)
        var candidate = base
        var seq = 2
        while (File(rootDir(ctx), candidate).exists() || File(legacyRootDir(ctx), candidate).exists()) {
            candidate = "$base(${seq++})"
        }
        return File(rootDir(ctx), candidate)
    }

    /** 创建容器（WebApp 2.0 骨架：薄入口 + src/app.js 路由表 + src/pages/Home.js 欢迎页 + store/api 薄样板
     *  + hello.py 冒烟脚本）；同名自动加序号。返回 appId（目录名）。
     *  模板权限声明与模板代码用到的能力一致（run_script/state/toast）——空声明会让首开不弹授权、
     *  模板按钮全被桥拒绝（血泪：声明与代码必须同步）。 */
    fun create(ctx: Context, name: String): String {
        val dir = uniqueDir(ctx, name)
        dir.mkdirs()
        File(dir, "py").mkdirs()
        File(dir, "assets").mkdirs()
        File(dir, "src/pages").mkdirs()
        writeManifest(dir, Manifest(name = dir.name,
            permissions = listOf(WebAppPerms.RUN_SCRIPT, WebAppPerms.STATE, WebAppPerms.TOAST),
            uuid = java.util.UUID.randomUUID().toString()))
        File(dir, "index.js").writeText(TEMPLATE_ENTRY)
        File(dir, "src/app.js").writeText(TEMPLATE_APP)
        File(dir, "src/pages/Home.js").writeText(TEMPLATE_PAGE_HOME)
        File(dir, "src/store.js").writeText(TEMPLATE_STORE)
        File(dir, "src/api.js").writeText(TEMPLATE_API)
        File(dir, "py/hello.py").writeText(TEMPLATE_PY)
        return dir.name
    }

    /** 删除容器：目录递归删（工作区/旧位置按实际所在）+ 状态文件/锁 + 授权记录 + 置顶标记 + 桌面快捷方式一并清理。 */
    fun delete(ctx: Context, appId: String) {
        appDir(ctx, appId).deleteRecursively()
        val sid = stateId(appId)
        File(stateDir(ctx), "$sid.json").delete()
        File(stateDir(ctx), "$sid.json.lock").delete()
        permsPrefs(ctx).edit().remove(appId).remove("${appId}__denied").apply()
        setPinned(ctx, appId, false)
        com.pyassist.trigger.manual.ShortcutHelper.removeWebapp(ctx, appId)
    }

    // ─── 置顶（pin 状态文件 webapps/.pins.json，纯文件实现可单测；scan 不管它——只认含 manifest 的目录） ───

    /** 置顶集合（读坏/不存在 → 空集）。 */
    fun pinnedSet(ctx: Context): Set<String> = pinnedSetOf(rootDir(ctx))

    /** 置顶开关（幂等，返回是否有变化）。 */
    fun setPinned(ctx: Context, appId: String, pinned: Boolean): Boolean =
        setPinnedIn(rootDir(ctx), appId, pinned)

    /** 置顶标记文件读取（filesDir 参数化重载的底层：直接收 webapps 根目录）。 */
    internal fun pinnedSetOf(root: File): Set<String> {
        val f = File(root, ".pins.json")
        if (!f.isFile) return emptySet()
        return try {
            val arr = json.parseToJsonElement(f.readText()) as? kotlinx.serialization.json.JsonArray
                ?: return emptySet()
            arr.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }.toSet()
        } catch (_: Exception) {
            emptySet()
        }
    }

    /** 置顶标记写入（tmp+rename 原子写；空集也落盘保持一致性）。 */
    internal fun setPinnedIn(root: File, appId: String, pinned: Boolean): Boolean {
        val cur = pinnedSetOf(root)
        val next = if (pinned) cur + appId else cur - appId
        if (next == cur) return false
        root.mkdirs()
        val tmp = File(root, ".pins.json.tmp")
        tmp.writeText(kotlinx.serialization.json.JsonArray(
            next.sorted().map { kotlinx.serialization.json.JsonPrimitive(it) }).toString())
        tmp.renameTo(File(root, ".pins.json"))
        return true
    }

    /** 重命名容器（只改 manifest.name 展示名；目录名=appId 不动 → 快捷方式/状态/授权全不断）。 */
    fun rename(ctx: Context, appId: String, newName: String): Boolean =
        renameIn(appDir(ctx, appId), newName)

    /** rename 的纯文件实现（单测直调）。 */
    internal fun renameIn(dir: File, newName: String): Boolean {
        val name = newName.trim()
        if (name.isEmpty() || !File(dir, "manifest.json").isFile) return false
        val m = readManifest(dir)
        if (m.name == name) return false
        writeManifest(dir, m.copy(name = name))
        return true
    }

    // ─── 授权记录（prefs：granted 与 denied 各一份，deny 不反复打扰） ───

    private fun permsPrefs(ctx: Context) =
        ctx.getSharedPreferences("webapp_perms", Context.MODE_PRIVATE)

    fun grantedPerms(ctx: Context, appId: String): Set<String> =
        permsPrefs(ctx).getStringSet(appId, emptySet()) ?: emptySet()

    private fun deniedPerms(ctx: Context, appId: String): Set<String> =
        permsPrefs(ctx).getStringSet("${appId}__denied", emptySet()) ?: emptySet()

    /** 还需要向用户申请的权限（manifest 声明了，但既没批也没拒过的）。 */
    fun pendingPerms(ctx: Context, appId: String, m: Manifest): List<String> {
        val granted = grantedPerms(ctx, appId)
        val denied = deniedPerms(ctx, appId)
        return m.permissions.filter { it in WebAppPerms.ALL && it !in granted && it !in denied }
    }

    /** 记录用户授权决定：allow=true 入 granted，否则入 denied（下次打开不再弹）。 */
    fun recordPerms(ctx: Context, appId: String, perms: List<String>, allow: Boolean) {
        val p = permsPrefs(ctx)
        if (allow) {
            val cur = grantedPerms(ctx, appId).toMutableSet(); cur.addAll(perms)
            p.edit().putStringSet(appId, cur).apply()
        } else {
            val cur = deniedPerms(ctx, appId).toMutableSet(); cur.addAll(perms)
            p.edit().putStringSet("${appId}__denied", cur).apply()
        }
    }

    /** 单项授权变更（权限管理弹窗用）：授予=入 granted 并移出 denied；收回=移出 granted 入 denied。
     *  桥每次调用实时重读 grantedPerms，改完即时生效，无需重开页面。 */
    fun setPerm(ctx: Context, appId: String, perm: String, allow: Boolean) {
        val p = permsPrefs(ctx)
        val granted = grantedPerms(ctx, appId).toMutableSet()
        val denied = deniedPerms(ctx, appId).toMutableSet()
        if (allow) {
            granted.add(perm); denied.remove(perm)
        } else {
            granted.remove(perm); denied.add(perm)
        }
        p.edit()
            .putStringSet(appId, granted)
            .putStringSet("${appId}__denied", denied)
            .apply()
    }

    /** 给 manifest 追加权限声明（GUI 授权时自动补声明，用户不用碰 manifest.json）。返回是否有改动。 */
    fun declarePerm(ctx: Context, appId: String, perm: String): Boolean =
        declarePermIn(appDir(ctx, appId), perm)

    /** 更新网络白名单（GUI 联网开关用）：domains=null 关闭页面联网（禁全部）。返回是否有改动。 */
    fun setNetAllow(ctx: Context, appId: String, domains: List<String>?): Boolean {
        val dir = appDir(ctx, appId)
        if (!File(dir, "manifest.json").isFile) return false
        val m = readManifest(dir)
        if (m.netAllow == domains) return false
        writeManifest(dir, m.copy(netAllow = domains))
        return true
    }

    /** 域名白名单匹配（纯函数，单测直调）：null=全禁；"*"=全放行；否则后缀匹配（api.x.com 覆盖子域）。 */
    internal fun hostAllowed(host: String, netAllow: List<String>?): Boolean {
        if (netAllow == null) return false
        if (netAllow.contains("*")) return true
        return netAllow.any { host == it || host.endsWith(".$it") }
    }

    /** declarePerm 的纯文件实现（单测直调）。幂等；未知权限/目录不存在零操作。 */
    internal fun declarePermIn(dir: File, perm: String): Boolean {
        if (perm !in WebAppPerms.ALL || !File(dir, "manifest.json").isFile) return false
        val m = readManifest(dir)
        if (perm in m.permissions) return false
        writeManifest(dir, m.copy(permissions = m.permissions + perm))
        return true
    }

    // ─── 导出/导入（zip 分享/备份） ───

    /**
     * 导出容器为 zip（全部文件按相对路径打包）到 /sdcard/Documents/pyassist_webapp_<appId>_<时间戳>.zip。
     * 需要「所有文件访问」权限（同脚本备份 BackupHelper）；无权限/容器不存在返回 null。
     */
    fun exportZip(ctx: Context, appId: String): File? {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R &&
            !android.os.Environment.isExternalStorageManager()
        ) return null
        val dir = appDir(ctx, appId)
        if (!dir.isDirectory) return null
        val ts = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
        val outDir = android.os.Environment.getExternalStoragePublicDirectory(
            android.os.Environment.DIRECTORY_DOCUMENTS
        ).apply { mkdirs() }
        val out = File(outDir, "pyassist_webapp_${appId}_$ts.zip")
        try {
            java.util.zip.ZipOutputStream(java.io.BufferedOutputStream(java.io.FileOutputStream(out))).use { zos ->
                dir.walkTopDown().filter { it.isFile }.forEach { f ->
                    zos.putNextEntry(java.util.zip.ZipEntry(f.relativeTo(dir).path))
                    f.inputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
        } catch (_: Exception) {
            out.delete()
            return null
        }
        return out
    }

    /**
     * 从 zip 导入容器：条目为平铺相对路径（必须含 manifest.json）；路径消毒（禁 .. /绝对路径）；
     * 目录名取 manifest.name 唯一化（重名加序号）。返回 appId；非法包返回 null。
     * 配额：单文件 ≤2MB、总解压 ≤8MB、条目 ≤200（防 zip 炸弹塞爆存储）。
     */
    fun importZip(ctx: Context, uri: android.net.Uri): String? {
        val entries = linkedMapOf<String, ByteArray>()
        try {
            ctx.contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input) { return null }
                java.util.zip.ZipInputStream(input).use { zis ->
                    var total = 0L
                    var e = zis.nextEntry
                    while (e != null) {
                        if (!e.isDirectory) {
                            if (entries.size >= 200) return null   // 条目数上限
                            val name = e.name.replace("\\", "/").trimStart('/')
                            if (name.isNotBlank() && ".." !in name.split("/") && name.length < 512) {
                                val bytes = readCapped(zis, 2 * 1024 * 1024) ?: return null  // 单文件超 2MB 拒收
                                total += bytes.size
                                if (total > 8L * 1024 * 1024) return null   // 总量超 8MB 拒收
                                entries[name] = bytes
                            }
                        }
                        zis.closeEntry()
                        e = zis.nextEntry
                    }
                }
            }
        } catch (_: Exception) {
            return null
        }
        val manifestBytes = entries["manifest.json"] ?: return null
        val m = try {
            json.decodeFromString<Manifest>(manifestBytes.decodeToString())
        } catch (_: Exception) {
            return null
        }
        // 身份：uuid 缺或与既有容器撞车 → 重新生成写回（同包导入两次不共用身份）；先于落盘收集既有 uuid
        val takenUuids = scan(ctx).mapNotNull { info ->
            runCatching { readManifest(info.dir).uuid }.getOrNull()?.takeIf { it.isNotBlank() }
        }.toSet()
        val dir = uniqueDir(ctx, m.name.ifBlank { "导入应用" })
        dir.mkdirs()
        for ((rel, bytes) in entries) {
            val f = File(dir, rel)
            f.parentFile?.mkdirs()
            f.writeBytes(bytes)
        }
        if (m.uuid.isBlank() || m.uuid in takenUuids) {
            writeManifest(dir, m.copy(uuid = java.util.UUID.randomUUID().toString()))
        }
        return dir.name
    }

    /**
     * 存量迁入（「迁入 WebApp/工作流/节点」动作的容器族；幂等）：把旧位置 filesDir/webapps 下
     * 带 manifest.json 的容器目录整体移进 `<ws>/webapps`（补写 manifest.uuid；同名撞车加序号——
     * 调用方随后跑 WebAppScriptSync.syncAll 重登记 scripts 行）；旧根 .pins.json 并入新根。
     * 返回移动成功的容器数。
     */
    fun adoptLegacyContainers(ctx: Context): Int {
        val legacy = legacyRootDir(ctx)
        val ws = rootDir(ctx).apply { mkdirs() }
        if (legacy.canonicalFile == ws.canonicalFile) return 0
        var moved = 0
        legacy.listFiles { f -> f.isDirectory }?.forEach { dir ->
            if (!File(dir, "manifest.json").isFile) return@forEach
            val dst = uniqueDir(ctx, dir.name)
            // rename 优先，跨挂载点（内部存储 → /sdcard 工作区）回落复制+删源
            if (com.pyassist.data.WorkspaceManager.moveEntry(dir, dst)) {
                ensureUuid(dst)
                moved++
            }
        }
        val legacyPins = pinnedSetOf(legacy)
        if (legacyPins.isNotEmpty()) {
            legacyPins.forEach { setPinnedIn(ws, it, true) }
            File(legacy, ".pins.json").delete()
        }
        return moved
    }

    /**
     * 容器改名跟随（对账用）：manifest.uuid 命中旧 appId 的容器换目录名后，把按 appId 键控的
     * 本地状态一并改名——panel_state 状态文件/锁、授权记录 prefs 键、置顶标记。
     * scripts 登记行与触发器 targetPath 由调用方（WebAppScriptSync）负责。
     */
    fun renameContainerRefs(ctx: Context, oldId: String, newId: String) {
        if (oldId == newId) return
        val sd = stateDir(ctx)
        File(sd, "${stateId(oldId)}.json").let { if (it.isFile) it.renameTo(File(sd, "${stateId(newId)}.json")) }
        File(sd, "${stateId(oldId)}.json.lock").let { if (it.isFile) it.renameTo(File(sd, "${stateId(newId)}.json.lock")) }
        val p = permsPrefs(ctx)
        val granted = p.getStringSet(oldId, null)
        val denied = p.getStringSet("${oldId}__denied", null)
        if (granted != null || denied != null) {
            p.edit()
                .remove(oldId).remove("${oldId}__denied")
                .putStringSet(newId, granted ?: emptySet())
                .putStringSet("${newId}__denied", denied ?: emptySet())
                .apply()
        }
        if (pinnedSet(ctx).contains(oldId)) {
            setPinned(ctx, oldId, false)
            setPinned(ctx, newId, true)
        }
    }

    /** 上限读取（zip 炸弹防线）：读超 max 返回 null；entry 大小不可信，按实际读到的计。 */
    private fun readCapped(input: java.io.InputStream, max: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream(minOf(max, 64 * 1024))
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > max) return null
        }
        return out.toByteArray()
    }

    /** 清除授权记录（详情页菜单「重新授权」用，下次打开重新弹申请）。 */
    fun resetPerms(ctx: Context, appId: String) {
        permsPrefs(ctx).edit().remove(appId).remove("${appId}__denied").apply()
    }

    /** 新容器模板（WebApp 2.0 骨架）：薄入口 = appkit createApp + 路由表；骨架约定见 appkit.js 头注释。 */
    private val TEMPLATE_ENTRY = """import { createApp } from 'appkit';
import { routes } from './src/app.js';

createApp({ routes });
"""

    /** 路由表模板：路径 → 懒加载页面模块（一页一文件，src/pages/<Name>.js 默认导出组件）。 */
    private val TEMPLATE_APP = """// 路由表：加页面 = src/pages/ 新建文件 + 这里加一行
export const routes = {
  '/': () => import('./pages/Home.js'),
};
"""

    /** 全局状态样板：页面 store.use(key) 订阅，store.set(key, val) 写入。 */
    private val TEMPLATE_STORE = """import { createStore } from 'appkit';

// 全局状态集中在这里（约定见 appkit.js 头注释）
export const store = createStore({
  count: 0,
});
"""

    /** 后端调用样板：页面一律走这里的 facade（api.py/api.logic/api.lib），禁止直接 PyAssist.runScript。 */
    private val TEMPLATE_API = """import { api } from 'appkit';

// 后端调用收口：新增脚本调用 = 这里加一个函数
export function hello() {
  return api.py('py/hello.py', {});
}
"""

    /** 欢迎页模板：Page/GlassCard/StatTile/usePyState/api.py 各演示一次（创建即跑通验证）。 */
    private val TEMPLATE_PAGE_HOME = """import { html, usePyState } from 'appkit';
import { useState } from 'preact/hooks';
import { Page, Stack, Grid, GlassCard, PageCard, StatTile, Btn, Badge } from 'ui';
import { hello } from '../api.js';

export default function Home() {
  const [count, setCount] = useState(0);
  const [lastRun] = usePyState('last_run', '（还没跑过）');
  const [msg, setMsg] = useState('');
  const run = async () => {
    try {
      const r = await hello();
      setMsg(String(r));
      PyAssist.toast('hello.py 跑完了');
    } catch (e) { setMsg(e.message || String(e)); }
  };
  return html`
    <${'$'}{Page} title="我的 WebApp" right=${'$'}{html`<${'$'}{Badge} variant="ok" dot>运行中<//>`}>
      <${'$'}{Stack}>
        <${'$'}{GlassCard}>
          <${'$'}{Grid} cols=${'$'}{2}>
            <${'$'}{StatTile} value=${'$'}{count} label="本地计数" trend=${'$'}{1} />
            <${'$'}{StatTile} value="—" label="待填充指标" />
          <//>
          <div style="margin-top:12px">
            <${'$'}{Btn} variant="primary" onClick=${'$'}{() => setCount(count + 1)}>+1<//>
          </div>
        <//>
        <${'$'}{PageCard} title="调用 Python" sub="走后端 facade：src/api.js → api.py">
          <p class="lg-muted">${'$'}{msg || '点按钮运行容器内 py/hello.py'}</p>
          <p class="lg-muted" style="font-size:12px">状态回流 last_run：${'$'}{lastRun}</p>
          <${'$'}{Btn} onClick=${'$'}{run}>运行 hello.py<//>
        <//>
      <//>
    <//>`;
}
"""

    /** 模板 Python 脚本：bridge run_script 冒烟对象，演示输出回传与状态回流。 */
    private const val TEMPLATE_PY = """from pyassist import panel

print("你好，来自容器内 Python")
panel.set("last_run", "hello.py 跑过了")
"""

}
