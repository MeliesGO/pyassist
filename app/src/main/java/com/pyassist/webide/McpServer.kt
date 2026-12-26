package com.pyassist.webide

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * MCP（Model Context Protocol）服务端协议层：手写 JSON-RPC 2.0 子集（B 方案，零新依赖——
 * 官方 kotlin-sdk 需 Ktor 3.x，与项目锁定的 2.3.12 冲突，见 build.gradle.kts 版本纪律声明）。
 *
 * 实现范围（规范允许的最小有用子集）：
 * - 方法：initialize / notifications/initialized / ping / tools/list / tools/call /
 *   resources/list / resources/read / resources/templates/list / prompts/list / prompts/get
 * - 传输：Streamable HTTP 单端点 POST（GET 由路由层回 405）；无会话无 SSE（规范允许无状态）
 * - 工具 = 已暴露脚本（动态）+ 少量静态工具，由调用方以函数注入（本层不含 Android/Room 依赖，可 JVM 单测）
 *
 * JSON-RPC 纪律（全部有单测向量）：
 * - id 原样回声（string/number/null 不限类型）；无 id = notification → 处理但不回响应（HTTP 202）
 * - 信封非法（非对象/缺 method/batch 数组）→ HTTP 400 + -32600；体非 JSON → HTTP 400 + -32700
 * - 未知方法 → -32601；未知工具/参数非法 → -32602；执行器异常 → -32603
 */
class McpServer(
    /** 工具清单提供者（每次 tools/list 现取——暴露脚本可能随时增删；suspend 因 DAO 查询是挂起的）。 */
    private val listTools: suspend () -> List<McpTool>,
    /** 工具执行器：name + arguments → 执行结果（isError 映射 MCP isError 字段）。 */
    private val callTool: suspend (name: String, arguments: JsonObject) -> McpCallResult,
    /** 资源清单提供者（P3：脚本源码/运行日志/面板状态作可挂接上下文）。 */
    private val listResources: suspend () -> List<McpResource> = { emptyList() },
    /** 资源读取器：uri → 内容；null = 未知资源（映射 -32602）。 */
    private val readResource: suspend (uri: String) -> McpResourceContent? = { null },
    /** prompt 模板清单（静态，非 suspend）。空表 = initialize 不声明 prompts 能力。 */
    private val listPrompts: () -> List<McpPrompt> = { emptyList() },
    /** prompt 渲染器：name + arguments → 结果；null = 未知 prompt（映射 -32602）。 */
    private val getPrompt: (name: String, arguments: JsonObject) -> McpPromptResult? = { _, _ -> null },
    /** 资源 URI 模板清单（resources/templates/list；静态声明）。 */
    private val listResourceTemplates: () -> List<McpResourceTemplate> = { emptyList() }
) {

    /** 一个 MCP 工具：name（^[a-zA-Z0-9_-]{1,64}$）+ description + inputSchema（JSON Schema object）。 */
    data class McpTool(
        val name: String,
        val description: String,
        val inputSchema: JsonObject,
        /** 工具注解（2025-03-26 spec）：readOnlyHint/idempotentHint/destructiveHint/openWorldHint；
         *  客户端据此给只读工具自动放行、执行工具弹确认。空表 = 不发射 annotations 字段。 */
        val annotations: Map<String, Boolean> = emptyMap(),
        /** 输出 schema（2025-06-18 spec）：声明后 tools/call 的 structuredContent 须符合之；null = 纯文本工具。 */
        val outputSchema: JsonObject? = null
    )

    /** 工具执行结果：text=给模型的文本；isError=true 表示工具级失败（协议仍回 result）。
     *  structured 非空时附带 structuredContent（2025-06-18；客户端可渲染字段，text 兜底旧客户端）。
     *  links 非空时附带 resource_link 内容项（产物文件等可挂接资源，文本清单仍保留兜底）。 */
    data class McpCallResult(
        val text: String,
        val isError: Boolean = false,
        val structured: JsonObject? = null,
        val links: List<McpResourceLink> = emptyList()
    )

    /** 工具结果里的资源链接（2025-06-18 resource_link 内容类型）。 */
    data class McpResourceLink(val uri: String, val name: String, val mimeType: String, val description: String = "")

    /** 一个 MCP prompt 模板（prompts/list；客户端一键载入预设指令）。 */
    data class McpPrompt(val name: String, val description: String, val arguments: List<McpPromptArg> = emptyList())

    /** prompt 参数声明。 */
    data class McpPromptArg(val name: String, val description: String, val required: Boolean = false)

    /** prompt 渲染结果：单条 user 消息文本（本服务端场景不需要多轮/多角色）。 */
    data class McpPromptResult(val description: String, val text: String)

    /** 资源 URI 模板（resources/templates/list；客户端据此构造/补全资源地址）。 */
    data class McpResourceTemplate(val uriTemplate: String, val name: String, val description: String, val mimeType: String)

    /** 一个 MCP 资源（可挂接的只读上下文项）。 */
    data class McpResource(val uri: String, val name: String, val description: String, val mimeType: String)

    /** 资源内容：text 形态为主；blob（base64）给二进制产物文件（与 text 二选一发射，规范互斥）。 */
    data class McpResourceContent(val uri: String, val mimeType: String, val text: String = "", val blob: String? = null)

    companion object {
        /** 握手支持回声的协议版本（本实现子集在各版本间语义一致；2025-11-25 新特性均不在子集内）。 */
        val SUPPORTED_VERSIONS = listOf("2024-11-05", "2025-03-26", "2025-06-18", "2025-11-25")
        /** 未知版本时回落的本端最新版本（规范：server 应回它支持的最高版本）。 */
        const val DEFAULT_VERSION = "2025-11-25"
        const val SERVER_NAME = "pyassist"

        private val json = Json { ignoreUnknownKeys = true }
    }

    /**
     * 处理一个 POST /mcp 请求体。返回 (HTTP 状态码, 响应体)；响应体为 null = 202 通知确认（空 body）。
     */
    suspend fun handle(body: String?): Pair<Int, String?> {
        val root = try {
            if (body.isNullOrBlank()) return error(HttpStatus.BAD_REQUEST, JsonNull, -32700, "Parse error: 空请求体")
            json.parseToJsonElement(body)
        } catch (e: Exception) {
            return error(HttpStatus.BAD_REQUEST, JsonNull, -32700, "Parse error: ${e.message}")
        }
        if (root is JsonArray) {
            // 2025-03-26 起规范移除 batch；明确拒绝而不是逐条执行（防歧义语义）
            return error(HttpStatus.BAD_REQUEST, JsonNull, -32600, "Invalid Request: 不支持 batch")
        }
        if (root !is JsonObject) {
            return error(HttpStatus.BAD_REQUEST, JsonNull, -32600, "Invalid Request: 请求必须是 JSON 对象")
        }
        val method = root["method"]?.jsonPrimitive?.contentOrNull
        if (method.isNullOrBlank()) {
            return error(HttpStatus.BAD_REQUEST, root["id"] ?: JsonNull, -32600, "Invalid Request: 缺 method")
        }
        val id = root["id"]  // null = notification
        val params = root["params"] as? JsonObject

        // notification：处理但不回任何响应（202）
        if (id == null) {
            return HttpStatus.ACCEPTED to null
        }

        return when (method) {
            "initialize" -> ok(id, buildJsonObject {
                val clientVer = params?.get("protocolVersion")?.jsonPrimitive?.contentOrNull
                put("protocolVersion", if (clientVer in SUPPORTED_VERSIONS) clientVer!! else DEFAULT_VERSION)
                putJsonObject("capabilities") {
                    putJsonObject("tools") { put("listChanged", false) }
                    putJsonObject("resources") { put("subscribe", false); put("listChanged", false) }
                    if (listPrompts().isNotEmpty()) putJsonObject("prompts") { put("listChanged", false) }
                }
                putJsonObject("serverInfo") {
                    put("name", SERVER_NAME)
                    put("version", "1.0")
                }
            })
            "ping" -> ok(id, buildJsonObject {})
            "prompts/list" -> ok(id, buildJsonObject {
                putJsonArray("prompts") {
                    for (p in listPrompts()) {
                        add(buildJsonObject {
                            put("name", p.name)
                            put("description", p.description)
                            if (p.arguments.isNotEmpty()) putJsonArray("arguments") {
                                p.arguments.forEach { a ->
                                    add(buildJsonObject {
                                        put("name", a.name)
                                        put("description", a.description)
                                        put("required", a.required)
                                    })
                                }
                            }
                        })
                    }
                }
            })
            "prompts/get" -> {
                val pname = params?.get("name")?.jsonPrimitive?.contentOrNull
                if (pname.isNullOrBlank()) {
                    return error(HttpStatus.OK, id, -32602, "Invalid params: 缺 name")
                }
                val pargs = params["arguments"] as? JsonObject ?: buildJsonObject {}
                val pr = getPrompt(pname, pargs)
                    ?: return error(HttpStatus.OK, id, -32602, "Invalid params: 未知 prompt「$pname」")
                ok(id, buildJsonObject {
                    put("description", pr.description)
                    putJsonArray("messages") {
                        add(buildJsonObject {
                            put("role", "user")
                            putJsonObject("content") {
                                put("type", "text")
                                put("text", pr.text)
                            }
                        })
                    }
                })
            }
            "resources/templates/list" -> ok(id, buildJsonObject {
                putJsonArray("resourceTemplates") {
                    for (t in listResourceTemplates()) {
                        add(buildJsonObject {
                            put("uriTemplate", t.uriTemplate)
                            put("name", t.name)
                            if (t.description.isNotBlank()) put("description", t.description)
                            put("mimeType", t.mimeType)
                        })
                    }
                }
            })
            "tools/list" -> {
                val tools = listTools()  // 挂起调用提出 builder lambda（putJsonArray 非 inline 语境）
                ok(id, buildJsonObject {
                    putJsonArray("tools") {
                        for (t in tools) {
                            add(buildJsonObject {
                                put("name", t.name)
                                put("description", t.description)
                                put("inputSchema", t.inputSchema)
                                if (t.annotations.isNotEmpty()) {
                                    putJsonObject("annotations") {
                                        t.annotations.forEach { (k, v) -> put(k, v) }
                                    }
                                }
                                t.outputSchema?.let { put("outputSchema", it) }
                            })
                        }
                    }
                })
            }
            "resources/list" -> {
                val resources = listResources()
                ok(id, buildJsonObject {
                    putJsonArray("resources") {
                        for (r in resources) {
                            add(buildJsonObject {
                                put("uri", r.uri)
                                put("name", r.name)
                                if (r.description.isNotBlank()) put("description", r.description)
                                put("mimeType", r.mimeType)
                            })
                        }
                    }
                })
            }
            "resources/read" -> {
                val uri = params?.get("uri")?.jsonPrimitive?.contentOrNull
                if (uri.isNullOrBlank()) {
                    return error(HttpStatus.OK, id, -32602, "Invalid params: 缺 uri")
                }
                val content = readResource(uri)
                    ?: return error(HttpStatus.OK, id, -32602, "Invalid params: 未知资源「$uri」")
                ok(id, buildJsonObject {
                    putJsonArray("contents") {
                        add(buildJsonObject {
                            put("uri", content.uri)
                            put("mimeType", content.mimeType)
                            // text/blob 规范互斥：二进制产物走 blob（base64），其余走 text
                            if (content.blob != null) put("blob", content.blob) else put("text", content.text)
                        })
                    }
                })
            }
            "tools/call" -> {
                val name = params?.get("name")?.jsonPrimitive?.contentOrNull
                if (name.isNullOrBlank()) {
                    return error(HttpStatus.OK, id, -32602, "Invalid params: 缺 name")
                }
                val args = params["arguments"] as? JsonObject ?: buildJsonObject {}
                if (listTools().none { it.name == name }) {
                    return error(HttpStatus.OK, id, -32602, "Invalid params: 未知工具「$name」")
                }
                try {
                    val r = callTool(name, args)
                    ok(id, buildJsonObject {
                        putJsonArray("content") {
                            add(buildJsonObject {
                                put("type", "text")
                                put("text", r.text)
                            })
                            // resource_link 内容项（产物文件等）：排在文本兜底之后
                            r.links.forEach { l ->
                                add(buildJsonObject {
                                    put("type", "resource_link")
                                    put("uri", l.uri)
                                    put("name", l.name)
                                    put("mimeType", l.mimeType)
                                    if (l.description.isNotBlank()) put("description", l.description)
                                })
                            }
                        }
                        r.structured?.let { put("structuredContent", it) }
                        put("isError", r.isError)
                    })
                } catch (e: Exception) {
                    error(HttpStatus.OK, id, -32603, "Internal error: ${e.message}")
                }
            }
            // notifications/* 带 id 发来也按"静默成功"处理（客户端容错）；其余未知方法 -32601
            else -> if (method.startsWith("notifications/")) {
                HttpStatus.ACCEPTED to null
            } else {
                error(HttpStatus.OK, id, -32601, "Method not found: $method")
            }
        }
    }

    private fun ok(id: JsonElement, result: JsonObject): Pair<Int, String> =
        HttpStatus.OK to buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", result)
        }.toString()

    private fun error(http: Int, id: JsonElement, code: Int, message: String): Pair<Int, String?> =
        http to buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            putJsonObject("error") {
                put("code", code)
                put("message", message)
            }
        }.toString()

    private object HttpStatus {
        const val OK = 200
        const val ACCEPTED = 202
        const val BAD_REQUEST = 400
    }
}
