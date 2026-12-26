package com.pyassist.webide

import android.content.Context
import com.pyassist.data.WorkspaceManager
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.client.request.post
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * MCP 客户端注册表（AI 浪潮 G1：本机调外部 MCP 服务，与 webide/McpServer.kt 的服务端角色对偶）。
 * 存储 = workspace/mcp_servers.json（与 pyext/mcpc.py 共享同一文件：Python 侧 cwd=workspace 直读，
 * 本类是唯一写方；原子写防 Python 侧读到半截）。设置页「互联 → MCP 客户端」维护清单。
 */
object McpClientStore {

    private const val FILE_NAME = "mcp_servers.json"

    /** 一个外部 MCP 服务：name 唯一键（脚本/agent 按名引用），token 可选（Bearer）。 */
    @Serializable
    data class McpRemote(val name: String, val url: String, val token: String = "", val enabled: Boolean = true)

    private val json = Json { ignoreUnknownKeys = true }

    private fun file(ctx: Context): File =
        // 写一律落当前工作区根（P2 起 Python 侧 cwd 已是自定义根——
        // 2026-09-17 实证：写死 files/workspace 与用户自定义根分裂，ubuntu-memory 登记 Python 侧读不到）
        File(WorkspaceManager.rootOf(ctx).apply { mkdirs() }, FILE_NAME)

    /** 注册表损坏时的拒写文案（写方统一返回——宁可不写，也不拿空表覆写全表）。 */
    const val CORRUPT_ERROR =
        "注册表文件损坏（mcp_servers.json），为保护存量已拒绝写入——请到 互联 → MCP 客户端 或工作区人工修复"

    /**
     * 读注册表文件（纯逻辑，JVM 可测）：null=文件存在但读不出/解析不了（损坏）；
     * 文件不存在=空表（非损坏——首次使用就是没文件）。
     */
    internal fun readAll(f: File): List<McpRemote>? {
        if (!f.isFile) return emptyList()
        val text = runCatching { f.readText() }.getOrNull() ?: return null
        return runCatching { json.decodeFromString<List<McpRemote>>(text) }.getOrNull()
    }

    /** 入口校验（纯逻辑，JVM 可测）：名称唯一键形态 + URL 形态；返回错误文案，null=通过。 */
    fun validateEntry(name: String, url: String): String? = when {
        name.isBlank() -> "名称不能为空"
        name.length > 64 -> "名称过长（≤64 字符）"
        name.any { it.isWhitespace() } -> "名称不能含空白字符（agent 按名引用，工具名要进标识符）"
        !url.startsWith("http://") && !url.startsWith("https://") -> "URL 须以 http(s):// 开头"
        runCatching { java.net.URI(url).toURL().host.isNullOrBlank() }.getOrDefault(true) ->
            "URL 形态非法（缺主机）：$url"
        else -> null
    }

    /** Context 版读取：新根优先、旧 files/workspace 只读兜底（迁移前注册不丢）；损坏返回 null。 */
    private fun readAll(ctx: Context): List<McpRemote>? {
        val f = file(ctx)
        if (f.isFile) return readAll(f)
        // 旧位置兜底只读：读不到=无注册表（空表），不视为损坏（写会落新根，不碰旧文件）
        return runCatching { File(File(ctx.filesDir, "workspace"), FILE_NAME).readText() }
            .getOrNull()
            ?.let { text -> runCatching { json.decodeFromString<List<McpRemote>>(text) }.getOrNull() }
            ?: emptyList()
    }

    /** 注册表是否损坏（agent list 如实标注用；文件缺失=非损坏）。 */
    fun isCorrupt(ctx: Context): Boolean = readAll(ctx) == null

    /** 全部注册服务；损坏返回空表（读方降级惯例不变——写方另有损坏拒写保护）。 */
    fun list(ctx: Context): List<McpRemote> = readAll(ctx) ?: emptyList()

    /** 新增服务（纯文件版，JVM 可测）；返回错误文案，null=成功。损坏拒写（保护存量）。 */
    internal fun addTo(f: File, s: McpRemote): String? = withFileLock(f) {
        validateEntry(s.name, s.url)?.let { return@withFileLock it }
        val cur = readAll(f) ?: return@withFileLock CORRUPT_ERROR
        if (cur.any { it.name == s.name }) return@withFileLock "名称「${s.name}」已存在"
        writeTo(f, cur + s)
        null
    }

    /** 新增服务；返回错误文案，null=成功。 */
    @Synchronized
    fun add(ctx: Context, s: McpRemote): String? = addTo(file(ctx), s)

    /** 按名删除（纯文件版）；损坏拒写返回错误文案，null=成功。 */
    internal fun removeFrom(f: File, name: String): String? = withFileLock(f) {
        val cur = readAll(f) ?: return@withFileLock CORRUPT_ERROR
        writeTo(f, cur.filterNot { it.name == name })
        null
    }

    /** 按名删除；返回错误文案，null=成功（损坏拒写）。 */
    @Synchronized
    fun remove(ctx: Context, name: String): String? = removeFrom(file(ctx), name)

    /**
     * 更新服务（纯文件版，JVM 可测）：按 [originalName] 定位整条替换；改名先查撞名（排除自身）。
     * 损坏拒写。返回错误文案，null=成功。
     */
    internal fun updateIn(f: File, originalName: String, s: McpRemote): String? = withFileLock(f) {
        validateEntry(s.name, s.url)?.let { return@withFileLock it }
        val cur = readAll(f) ?: return@withFileLock CORRUPT_ERROR
        if (cur.none { it.name == originalName }) return@withFileLock "服务「$originalName」不存在"
        if (s.name != originalName && cur.any { it.name == s.name }) return@withFileLock "名称「${s.name}」已存在"
        writeTo(f, cur.map { if (it.name == originalName) s else it })
        null
    }

    /** 更新服务；返回错误文案，null=成功。注意：改名后按旧名引用的脚本/agent 调用会断（UI 须提示）。 */
    @Synchronized
    fun update(ctx: Context, originalName: String, s: McpRemote): String? =
        updateIn(file(ctx), originalName, s)

    /** 启停（停用后 agent/脚本按名引用即查无此服务，但注册信息保留）；损坏拒写返回错误文案。 */
    @Synchronized
    fun setEnabled(ctx: Context, name: String, enabled: Boolean): String? = withFileLock(file(ctx)) {
        val cur = readAll(ctx) ?: return@withFileLock CORRUPT_ERROR
        write(ctx, cur.map { if (it.name == name) it.copy(enabled = enabled) else it })
        null
    }

    /**
     * 跨进程文件锁（伴生 .lock 文件；POSIX 记录锁，:py McpAdminApi 与主进程 UI/UbuntuMcpProxy
     * 都会写注册表——@Synchronized 只锁 JVM 内，2026-09 普查 #8：跨进程读-改-写互相覆盖）。
     * 不锁目标本体：rename 换 inode 后锁即失效，伴生锁才稳定。
     */
    private fun <T> withFileLock(f: File, block: () -> T): T {
        val lockFile = File(f.parentFile, "${f.name}.lock")
        lockFile.parentFile?.mkdirs()
        java.io.RandomAccessFile(lockFile, "rw").channel.use { ch ->
            ch.lock().use { return block() }
        }
    }

    /** 原子写：tmp + rename（Python 侧可能正在读）。 */
    private fun write(ctx: Context, items: List<McpRemote>) = writeTo(file(ctx), items)

    /** 原子写（纯文件版）：唯一 tmp 名 + rename（共享 tmp 名撞车会把半截 JSON rename 成正本——同 #8）。 */
    private fun writeTo(f: File, items: List<McpRemote>) {
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, "${f.name}.${System.nanoTime()}.tmp")
        tmp.writeText(json.encodeToString(items))
        tmp.renameTo(f)
    }

    /** 一个外部工具：name + description + inputSchema 原文（JSON Schema，参数表单化用）。 */
    data class McpToolInfo(val name: String, val description: String, val schemaJson: String)

    /**
     * 拉取服务的工具清单（initialize + tools/list，15s 超时）。
     * 供 AI 聊天页「MCP 快捷入口」展示；失败返回空表（UI 侧据此显示「不可用」）。
     */
    suspend fun listTools(s: McpRemote): List<McpToolInfo> = withContext(Dispatchers.IO) {
        try {
            HttpClient(CIO) {
                install(HttpTimeout) { requestTimeoutMillis = 15_000 }
            }.use { client ->
                val initRaw = postRaw(client, s, """{"jsonrpc":"2.0","id":0,"method":"initialize","params":{""" +
                    """"protocolVersion":"2025-11-25","capabilities":{},""" +
                    """"clientInfo":{"name":"pyassist","version":"1.0"}}}""")
                if (parsePayload(initRaw) == null) return@withContext emptyList()
                val listRaw = postRaw(client, s, """{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
                val o = parsePayload(listRaw) ?: return@withContext emptyList()
                val arr = o.optJSONObject("result")?.optJSONArray("tools") ?: return@withContext emptyList()
                (0 until arr.length()).mapNotNull { i ->
                    val t = arr.optJSONObject(i) ?: return@mapNotNull null
                    val n = t.optString("name")
                    if (n.isBlank()) null else McpToolInfo(
                        n, t.optString("description"),
                        t.optJSONObject("inputSchema")?.toString() ?: ""
                    )
                }
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** 组包 POST（JSON 体 + 鉴权/Accept 头），返回原始响应文本。 */
    private suspend fun postRaw(client: HttpClient, s: McpRemote, payload: String): String {
        val resp = client.post(s.url) {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            if (s.token.isNotBlank()) header(HttpHeaders.Authorization, "Bearer ${s.token}")
            setBody(payload)
        }
        return resp.bodyAsText()
    }

    /** 响应正文 → JSON（SSE 形态取首条 data: 行）；非 JSON/SSE 返回 null。 */
    private fun parsePayload(raw: String): org.json.JSONObject? {
        val text = if (raw.trimStart().startsWith("{")) raw
        else raw.lines().firstOrNull { it.startsWith("data:") }?.removePrefix("data:")?.trim()
            ?: return null
        return runCatching { org.json.JSONObject(text) }.getOrNull()
    }
    suspend fun test(s: McpRemote): String = withContext(Dispatchers.IO) {
        try {
            HttpClient(CIO) {
                install(HttpTimeout) { requestTimeoutMillis = 10_000 }
            }.use { client ->
                val resp = client.post(s.url) {
                    contentType(ContentType.Application.Json)
                    header(HttpHeaders.Accept, "application/json, text/event-stream")
                    if (s.token.isNotBlank()) header(HttpHeaders.Authorization, "Bearer ${s.token}")
                    setBody("""{"jsonrpc":"2.0","id":0,"method":"initialize","params":{""" +
                        """"protocolVersion":"2025-11-25","capabilities":{},""" +
                        """"clientInfo":{"name":"pyassist","version":"1.0"}}}""")
                }
                val raw = resp.bodyAsText()
                val payload = if (raw.trimStart().startsWith("{")) raw
                else raw.lines().firstOrNull { it.startsWith("data:") }?.removePrefix("data:")?.trim()
                    ?: return@withContext "握手失败：响应非 JSON 也非 SSE"
                val o = org.json.JSONObject(payload)
                val result = o.optJSONObject("result")
                    ?: return@withContext "握手失败：${o.optJSONObject("error")?.optString("message") ?: "无 result"}"
                val info = result.optJSONObject("serverInfo")
                "连接成功：${info?.optString("name") ?: "?"} ${info?.optString("version") ?: ""}".trim() +
                    "（协议 ${result.optString("protocolVersion", "?")}）"
            }
        } catch (e: Exception) {
            "连接失败：${e.message ?: e.javaClass.simpleName}"
        }
    }
}
