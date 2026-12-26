package com.pyassist

import com.pyassist.webide.McpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MCP 协议层（webide/McpServer.kt）JSON-RPC 向量测试：
 * 握手版本协商、id 回声、notification 静默、tools/list/call、四类错误码与 HTTP 状态映射。
 */
class McpServerTest {

    private val json = Json { ignoreUnknownKeys = true }

    /** 假工具源：一个带参数 schema 的动态工具 + 固定执行结果。 */
    private fun newServer(
        tools: List<McpServer.McpTool> = listOf(
            McpServer.McpTool(
                "checkin", "签到脚本",
                buildJsonObject {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("duration") {
                            put("type", "integer")
                            put("description", "时长")
                            put("default", 25)
                        }
                    }
                    putJsonArray("required") { add(kotlinx.serialization.json.JsonPrimitive("duration")) }
                }
            )
        ),
        result: McpServer.McpCallResult = McpServer.McpCallResult("status: SUCCESS\nok"),
        throwOnCall: Boolean = false,
        resources: List<McpServer.McpResource> = emptyList(),
        resourceContent: McpServer.McpResourceContent? = null
    ) = McpServer(
        listTools = { tools },
        callTool = { _, _ -> if (throwOnCall) error("boom") else result },
        listResources = { resources },
        readResource = { resourceContent }
    )

    private fun parse(body: String?): JsonObject {
        requireNotNull(body) { "响应体不应为空" }
        return json.parseToJsonElement(body).jsonObject
    }

    @Test
    fun initialize_echoesVersionAndShape() = runBlocking {
        val (status, body) = newServer().handle(
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}"""
        )
        assertEquals(200, status)
        val result = parse(body)["result"]!!.jsonObject
        // 支持的版本原样回声
        assertEquals("2025-03-26", result["protocolVersion"]!!.jsonPrimitive.content)
        assertEquals("pyassist", result["serverInfo"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertTrue(result["capabilities"]!!.jsonObject.containsKey("tools"))
        assertEquals("2.0", parse(body)["jsonrpc"]!!.jsonPrimitive.content)
        assertEquals(1, parse(body)["id"]!!.jsonPrimitive.int)
    }

    @Test
    fun initialize_unknownVersionFallsToDefault() = runBlocking {
        val (_, body) = newServer().handle(
            """{"jsonrpc":"2.0","id":"abc","method":"initialize","params":{"protocolVersion":"2999-01-01"}}"""
        )
        val r = parse(body)
        assertEquals(McpServer.DEFAULT_VERSION, r["result"]!!.jsonObject["protocolVersion"]!!.jsonPrimitive.content)
        // 字符串 id 原样回声
        assertEquals("abc", r["id"]!!.jsonPrimitive.content)
    }

    @Test
    fun initialize_echoesLatestVersionAndFallsToLatest() = runBlocking {
        // 2025-11-25 在支持表内 → 原样回声（本实现子集在各版本间语义一致）
        val (_, body) = newServer().handle(
            """{"jsonrpc":"2.0","id":13,"method":"initialize","params":{"protocolVersion":"2025-11-25"}}"""
        )
        assertEquals("2025-11-25", parse(body)["result"]!!.jsonObject["protocolVersion"]!!.jsonPrimitive.content)
        // 规范：未知版本应回落到本端支持的最高版本
        assertEquals(McpServer.SUPPORTED_VERSIONS.last(), McpServer.DEFAULT_VERSION)
    }

    @Test
    fun notification_getsNoResponse() = runBlocking {
        val (status, body) = newServer().handle("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        assertEquals(202, status)
        assertNull(body)
        // 带 id 的 notifications/* 同样静默（客户端容错路径）
        val (s2, b2) = newServer().handle("""{"jsonrpc":"2.0","id":9,"method":"notifications/cancelled"}""")
        assertEquals(202, s2)
        assertNull(b2)
    }

    @Test
    fun ping_returnsEmptyResult() = runBlocking {
        val (status, body) = newServer().handle("""{"jsonrpc":"2.0","id":2,"method":"ping"}""")
        assertEquals(200, status)
        assertEquals(JsonObject(emptyMap()), parse(body)["result"]!!.jsonObject)
    }

    @Test
    fun toolsList_mapsToolsWithSchema() = runBlocking {
        val (_, body) = newServer().handle("""{"jsonrpc":"2.0","id":3,"method":"tools/list"}""")
        val tools = parse(body)["result"]!!.jsonObject["tools"]!!.jsonArray
        assertEquals(1, tools.size)
        val t = tools[0].jsonObject
        assertEquals("checkin", t["name"]!!.jsonPrimitive.content)
        assertEquals("签到脚本", t["description"]!!.jsonPrimitive.content)
        val schema = t["inputSchema"]!!.jsonObject
        assertEquals("object", schema["type"]!!.jsonPrimitive.content)
        assertEquals("integer", schema["properties"]!!.jsonObject["duration"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("duration", schema["required"]!!.jsonArray[0].jsonPrimitive.content)
    }

    @Test
    fun toolsCall_successAndIsErrorPassthrough() = runBlocking {
        val ok = newServer().handle(
            """{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"checkin","arguments":{"duration":30}}}"""
        )
        assertEquals(200, ok.first)
        val result = parse(ok.second)["result"]!!.jsonObject
        val content = result["content"]!!.jsonArray[0].jsonObject
        assertEquals("text", content["type"]!!.jsonPrimitive.content)
        assertTrue(content["text"]!!.jsonPrimitive.content.contains("SUCCESS"))
        assertEquals(false, result["isError"]!!.jsonPrimitive.content.toBoolean())

        val fail = newServer(result = McpServer.McpCallResult("status: FAILED", isError = true))
            .handle("""{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"checkin"}}""")
        assertEquals(true, parse(fail.second)["result"]!!.jsonObject["isError"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun toolsCall_invalidParams() = runBlocking {
        // 未知工具 → -32602
        val (_, b1) = newServer().handle("""{"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"nope"}}""")
        assertEquals(-32602, parse(b1)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        // 缺 name → -32602
        val (_, b2) = newServer().handle("""{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{}}""")
        assertEquals(-32602, parse(b2)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
    }

    @Test
    fun unknownMethod_returns32601() = runBlocking {
        val (status, body) = newServer().handle("""{"jsonrpc":"2.0","id":8,"method":"sampling/createMessage"}""")
        assertEquals(200, status)
        val err = parse(body)["error"]!!.jsonObject
        assertEquals(-32601, err["code"]!!.jsonPrimitive.int)
        assertTrue(err["message"]!!.jsonPrimitive.content.contains("sampling/createMessage"))
    }

    @Test
    fun malformedRequests_mapTo400() = runBlocking {
        // 非 JSON → -32700
        val (s1, b1) = newServer().handle("not json at all")
        assertEquals(400, s1)
        assertEquals(-32700, parse(b1)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        // batch 数组 → -32600
        val (s2, b2) = newServer().handle("""[{"jsonrpc":"2.0","id":1,"method":"ping"}]""")
        assertEquals(400, s2)
        assertEquals(-32600, parse(b2)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        // 非对象 → -32600
        val (s3, b3) = newServer().handle("""42""")
        assertEquals(400, s3)
        assertEquals(-32600, parse(b3)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        // 缺 method → -32600（id 尽量回声）
        val (s4, b4) = newServer().handle("""{"jsonrpc":"2.0","id":11}""")
        assertEquals(400, s4)
        val e4 = parse(b4)
        assertEquals(-32600, e4["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        assertEquals(11, e4["id"]!!.jsonPrimitive.int)
    }

    @Test
    fun executorThrow_mapsTo32603() = runBlocking {
        val (status, body) = newServer(throwOnCall = true).handle(
            """{"jsonrpc":"2.0","id":12,"method":"tools/call","params":{"name":"checkin"}}"""
        )
        assertEquals(200, status)
        val err = parse(body)["error"]!!.jsonObject
        assertEquals(-32603, err["code"]!!.jsonPrimitive.int)
        assertTrue(err["message"]!!.jsonPrimitive.content.contains("boom"))
    }

    @Test
    fun toolName_sanitizesDots() {
        assertEquals("a_b", com.pyassist.webide.McpTools.toolNameOf("a.b"))
        assertEquals("plain_name-1", com.pyassist.webide.McpTools.toolNameOf("plain_name-1"))
    }

    @Test
    fun toolsList_emitsAnnotations() = runBlocking {
        val tools = listOf(
            McpServer.McpTool(
                "dev_stat", "状态", buildJsonObject { put("type", "object") },
                annotations = mapOf("readOnlyHint" to true, "openWorldHint" to false)
            ),
            McpServer.McpTool("no_ann", "无注解", buildJsonObject { put("type", "object") })
        )
        val (_, body) = newServer(tools = tools).handle("""{"jsonrpc":"2.0","id":20,"method":"tools/list"}""")
        val arr = parse(body)["result"]!!.jsonObject["tools"]!!.jsonArray
        val ann = arr[0].jsonObject["annotations"]!!.jsonObject
        assertEquals(true, ann["readOnlyHint"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(false, ann["openWorldHint"]!!.jsonPrimitive.content.toBoolean())
        // 空注解表不发射 annotations 字段（省字节，客户端按缺省处理）
        assertTrue(!arr[1].jsonObject.containsKey("annotations"))
    }

    @Test
    fun validateCron5_acceptsOnlyFiveFields() {
        assertTrue(com.pyassist.webide.McpTools.validateCron5("0 9 * * *"))
        assertTrue(com.pyassist.webide.McpTools.validateCron5("*/30 8-18 * * 1-5"))
        assertTrue(com.pyassist.webide.McpTools.validateCron5("  0  9  *  *  *  "))  // 多余空白容忍
        assertEquals(false, com.pyassist.webide.McpTools.validateCron5("0 9 * *"))
        assertEquals(false, com.pyassist.webide.McpTools.validateCron5("0 9 * * * *"))
        assertEquals(false, com.pyassist.webide.McpTools.validateCron5(""))
    }

    // ─── P3：structuredContent / outputSchema / resources ───

    @Test
    fun initialize_advertisesResourcesCapability() = runBlocking {
        val (_, body) = newServer().handle("""{"jsonrpc":"2.0","id":30,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}""")
        val caps = parse(body)["result"]!!.jsonObject["capabilities"]!!.jsonObject
        assertTrue("应声明 resources 能力", caps.containsKey("resources"))
        assertTrue(caps.containsKey("tools"))
    }

    @Test
    fun toolsCall_passesStructuredContent() = runBlocking {
        val structured = buildJsonObject {
            put("battery", 64)
            put("running", "")
        }
        val srv = newServer(result = McpServer.McpCallResult("{\"battery\":64}", structured = structured))
        val (_, body) = srv.handle("""{"jsonrpc":"2.0","id":31,"method":"tools/call","params":{"name":"checkin"}}""")
        val result = parse(body)["result"]!!.jsonObject
        assertEquals(64, result["structuredContent"]!!.jsonObject["battery"]!!.jsonPrimitive.int)
        // 文本兜底仍在（旧客户端只读 content）
        assertTrue(result["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content.contains("battery"))
    }

    @Test
    fun toolsList_emitsOutputSchema() = runBlocking {
        val tools = listOf(
            McpServer.McpTool(
                "dev_stat", "状态", buildJsonObject { put("type", "object") },
                outputSchema = buildJsonObject {
                    put("type", "object")
                    putJsonObject("properties") { putJsonObject("battery") { put("type", "integer") } }
                }
            )
        )
        val (_, body) = newServer(tools = tools).handle("""{"jsonrpc":"2.0","id":32,"method":"tools/list"}""")
        val t = parse(body)["result"]!!.jsonObject["tools"]!!.jsonArray[0].jsonObject
        assertEquals(
            "integer",
            t["outputSchema"]!!.jsonObject["properties"]!!.jsonObject["battery"]!!.jsonObject["type"]!!.jsonPrimitive.content
        )
    }

    @Test
    fun resourcesListAndRead() = runBlocking {
        val srv = newServer(
            resources = listOf(McpServer.McpResource("pyassist://script/18", "签到", "源码", "text/x-python")),
            resourceContent = McpServer.McpResourceContent("pyassist://script/18", "text/x-python", "print(1)")
        )
        val (_, lb) = srv.handle("""{"jsonrpc":"2.0","id":33,"method":"resources/list"}""")
        val arr = parse(lb)["result"]!!.jsonObject["resources"]!!.jsonArray
        assertEquals("pyassist://script/18", arr[0].jsonObject["uri"]!!.jsonPrimitive.content)
        assertEquals("text/x-python", arr[0].jsonObject["mimeType"]!!.jsonPrimitive.content)

        val (_, rb) = srv.handle("""{"jsonrpc":"2.0","id":34,"method":"resources/read","params":{"uri":"pyassist://script/18"}}""")
        val contents = parse(rb)["result"]!!.jsonObject["contents"]!!.jsonArray
        assertEquals("print(1)", contents[0].jsonObject["text"]!!.jsonPrimitive.content)
    }

    @Test
    fun resourcesRead_unknownUriAndMissingParam() = runBlocking {
        val srv = newServer()  // resourceContent=null = 全部未知
        val (_, b1) = srv.handle("""{"jsonrpc":"2.0","id":35,"method":"resources/read","params":{"uri":"pyassist://script/999"}}""")
        assertEquals(-32602, parse(b1)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        val (_, b2) = srv.handle("""{"jsonrpc":"2.0","id":36,"method":"resources/read","params":{}}""")
        assertEquals(-32602, parse(b2)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
    }

    // ─── P3 二期：prompts / templates / resource_link / blob ───

    /** 带 prompt 与模板的服务端（协议新增能力的测试夹具）。 */
    private fun newFullServer() = McpServer(
        listTools = { listOf(McpServer.McpTool("t", "d", buildJsonObject { put("type", "object") })) },
        callTool = { _, _ ->
            McpServer.McpCallResult(
                "ok", links = listOf(McpServer.McpResourceLink("pyassist://artifact/9/a.csv", "a.csv", "text/csv", "产物"))
            )
        },
        readResource = { McpServer.McpResourceContent("pyassist://artifact/9/p.png", "image/png", blob = "aGVsbG8=") },
        listPrompts = {
            listOf(
                McpServer.McpPrompt(
                    "onboarding", "上手引导",
                    listOf(McpServer.McpPromptArg("task", "任务", required = false))
                )
            )
        },
        getPrompt = { name, _ ->
            if (name == "onboarding") McpServer.McpPromptResult("上手引导", "先 list_scripts") else null
        },
        listResourceTemplates = {
            listOf(McpServer.McpResourceTemplate("pyassist://script/{id}", "脚本源码", "按 id 读", "text/x-python"))
        }
    )

    @Test
    fun initialize_advertisesPromptsWhenPresent() = runBlocking {
        val (_, body) = newFullServer().handle("""{"jsonrpc":"2.0","id":40,"method":"initialize"}""")
        val caps = parse(body)["result"]!!.jsonObject["capabilities"]!!.jsonObject
        assertTrue("有 prompt 时应声明 prompts 能力", caps.containsKey("prompts"))
        // 无 prompt 的服务端不声明（客户端据此隐藏斜杠命令入口）
        val (_, b2) = newServer().handle("""{"jsonrpc":"2.0","id":41,"method":"initialize"}""")
        assertTrue(!parse(b2)["result"]!!.jsonObject["capabilities"]!!.jsonObject.containsKey("prompts"))
    }

    @Test
    fun promptsListAndGet() = runBlocking {
        val srv = newFullServer()
        val (_, lb) = srv.handle("""{"jsonrpc":"2.0","id":42,"method":"prompts/list"}""")
        val arr = parse(lb)["result"]!!.jsonObject["prompts"]!!.jsonArray
        assertEquals("onboarding", arr[0].jsonObject["name"]!!.jsonPrimitive.content)
        val args = arr[0].jsonObject["arguments"]!!.jsonArray
        assertEquals("task", args[0].jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals(false, args[0].jsonObject["required"]!!.jsonPrimitive.content.toBoolean())

        val (_, gb) = srv.handle("""{"jsonrpc":"2.0","id":43,"method":"prompts/get","params":{"name":"onboarding","arguments":{"task":"看看家里"}}}""")
        val result = parse(gb)["result"]!!.jsonObject
        val msg = result["messages"]!!.jsonArray[0].jsonObject
        assertEquals("user", msg["role"]!!.jsonPrimitive.content)
        assertTrue(msg["content"]!!.jsonObject["text"]!!.jsonPrimitive.content.contains("list_scripts"))
    }

    @Test
    fun promptsGet_unknownAndMissingName() = runBlocking {
        val srv = newFullServer()
        val (_, b1) = srv.handle("""{"jsonrpc":"2.0","id":44,"method":"prompts/get","params":{"name":"nope"}}""")
        assertEquals(-32602, parse(b1)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        val (_, b2) = srv.handle("""{"jsonrpc":"2.0","id":45,"method":"prompts/get","params":{}}""")
        assertEquals(-32602, parse(b2)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
    }

    @Test
    fun resourceTemplatesList() = runBlocking {
        val (_, body) = newFullServer().handle("""{"jsonrpc":"2.0","id":46,"method":"resources/templates/list"}""")
        val arr = parse(body)["result"]!!.jsonObject["resourceTemplates"]!!.jsonArray
        assertEquals("pyassist://script/{id}", arr[0].jsonObject["uriTemplate"]!!.jsonPrimitive.content)
        assertEquals("text/x-python", arr[0].jsonObject["mimeType"]!!.jsonPrimitive.content)
    }

    @Test
    fun toolsCall_emitsResourceLinks() = runBlocking {
        val (_, body) = newFullServer().handle("""{"jsonrpc":"2.0","id":47,"method":"tools/call","params":{"name":"t"}}""")
        val content = parse(body)["result"]!!.jsonObject["content"]!!.jsonArray
        // 文本兜底在前，resource_link 紧随其后
        assertEquals("text", content[0].jsonObject["type"]!!.jsonPrimitive.content)
        val link = content[1].jsonObject
        assertEquals("resource_link", link["type"]!!.jsonPrimitive.content)
        assertEquals("pyassist://artifact/9/a.csv", link["uri"]!!.jsonPrimitive.content)
        assertEquals("text/csv", link["mimeType"]!!.jsonPrimitive.content)
    }

    @Test
    fun resourcesRead_emitsBlobForBinary() = runBlocking {
        val (_, body) = newFullServer().handle("""{"jsonrpc":"2.0","id":48,"method":"resources/read","params":{"uri":"pyassist://artifact/9/p.png"}}""")
        val c = parse(body)["result"]!!.jsonObject["contents"]!!.jsonArray[0].jsonObject
        // blob 与 text 互斥：二进制只发 blob（base64）
        assertEquals("aGVsbG8=", c["blob"]!!.jsonPrimitive.content)
        assertTrue(!c.containsKey("text"))
    }

    // ─── run_task 报告提取（extractTaskReport：__PA__ 行协议里取最后一条 say） ───

    @Test
    fun extractTaskReport_picksLastSayLine() {
        val out = "[agent] 工具调用 think {\"thought\":\"...\"}\n" +
            "__PA__{\"kind\":\"thought\",\"text\":\"推理\",\"type\":\"step\"}\n" +
            "__PA__{\"content\":\"流式中间帧\",\"type\":\"stream\"}\n" +
            "__PA__{\"content\":\"第一版不是最终\",\"type\":\"say\"}\n" +
            "__PA__{\"content\":\"最终报告\\n带换行\",\"type\":\"say\"}\n" +
            "[voice_assistant] 静默模式，跳过播报"
        assertEquals("最终报告\n带换行", com.pyassist.webide.McpTools.extractTaskReport(out))
    }

    @Test
    fun extractTaskReport_noSayOrBrokenJson_returnsNull() {
        assertNull(com.pyassist.webide.McpTools.extractTaskReport("plain output\nno events"))
        assertNull(com.pyassist.webide.McpTools.extractTaskReport("__PA__{broken json"))
        assertNull(com.pyassist.webide.McpTools.extractTaskReport("__PA__{\"content\":\"\",\"type\":\"say\"}"))
    }

    // ─── create_app 纯函数（任务文本构造 / 页名解析 / appId 消毒——与 pyext scaffold 同规则） ───

    @Test
    fun createApp_pagesParsing() {
        assertEquals(listOf("home"), com.pyassist.webide.McpTools.parsePagesArg(null))
        assertEquals(listOf("home"), com.pyassist.webide.McpTools.parsePagesArg(""))
        assertEquals(listOf("home"), com.pyassist.webide.McpTools.parsePagesArg("[]"))
        assertEquals(listOf("home", "stats"),
            com.pyassist.webide.McpTools.parsePagesArg("""["home","stats"]"""))
        assertEquals(listOf("home", "stats"), com.pyassist.webide.McpTools.parsePagesArg("home, stats"))  // 逗号兜底
        assertEquals(listOf("home"), com.pyassist.webide.McpTools.parsePagesArg("{broken"))
    }

    @Test
    fun createApp_appIdSanitize_matchesAgent() {
        // 与 pyext agent scaffold_webapp 的消毒规则一致：/ \ → _，.. → _
        assertEquals("喝水提醒", com.pyassist.webide.McpTools.appIdForName("喝水提醒"))
        assertEquals("a_b", com.pyassist.webide.McpTools.appIdForName("a/b"))
        assertEquals("a_b", com.pyassist.webide.McpTools.appIdForName("a\\b"))
        assertEquals("x_y", com.pyassist.webide.McpTools.appIdForName("x..y"))
    }

    @Test
    fun createApp_taskText_pinsPipeline() {
        val t = com.pyassist.webide.McpTools.buildCreateAppTask("喝水提醒", listOf("home", "stats"), "极简风")
        // 产线顺序钉死：骨架 → 逐页填充 → 逐页验收 → 交付
        assertTrue(t.indexOf("scaffold_webapp") < t.indexOf("write_webapp_file"))
        assertTrue(t.indexOf("write_webapp_file") < t.indexOf("verify_webapp"))
        assertTrue(t.contains("喝水提醒"))
        assertTrue(t.contains("""["home","stats"]"""))
        assertTrue(t.contains("极简风"))
        assertTrue(t.contains("appId"))
        // 空描述不留尾巴
        assertTrue(!com.pyassist.webide.McpTools.buildCreateAppTask("x", listOf("home"), "")
            .contains("需求描述"))
    }
}
