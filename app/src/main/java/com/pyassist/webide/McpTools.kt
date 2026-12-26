package com.pyassist.webide

import android.content.Context
import android.os.BatteryManager
import com.pyassist.api.NotifyApi
import com.pyassist.api.VectorDbApi
import com.pyassist.di.AppEntryPoint
import com.pyassist.data.ParamSpec
import com.pyassist.data.ScriptParamExtractor
import com.pyassist.data.VectorDbQuota
import com.pyassist.trigger.TriggerManager
import com.pyassist.trigger.voice.VoiceWakeService
import com.pyassist.ui.panel.ActionCard2
import com.pyassist.ui.panel.PanelDirs
import com.pyassist.ui.panel.PanelScripts
import com.pyassist.ui.panel.PanelState
import com.pyassist.ui.panel.PanelStateMerge
import com.pyassist.ui.panel.PanelStore
import com.pyassist.ui.panel.ToggleCard2
import dagger.hilt.android.EntryPointAccessors
import java.io.File
import java.net.URLConnection
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * MCP 工具映射（B 方案接线层）：把 app 现有能力翻译成 [McpServer] 的工具模型。
 *
 * - 动态工具：每个「对外暴露」脚本 = 一个工具（名=exposeName 清洗、描述=name/description、
 *   inputSchema=参数表单化 P1 的 [ScriptParamExtractor] 现算）；调用走 /call 同语义
 *   （findExposedByKey 白名单 + TriggerManager.fire + runLogDao 轮询等终态——不订阅 SharedFlow，
 *   规避先 fire 后订阅的丢事件竞态，与 8765 /call wait 同策略）。
 * - 静态工具：只读（状态/脚本/日志/面板/工作流/触发器/场景/向量库空间与检索查询）+ 执行（run_workflow/emit_event/
 *   notify/stop_execution/run_panel_card/run_scene）+ 管理（write_script/run_script/触发器增删/向量库写入删除，「MCP 管理权限」开关闸口）。
 * - 异步执行：run_script/run_workflow 默认同步等终态（≤120s），超时自动转轮询引导；
 *   wait=false 立即返回 logId/runId 后台跑，配 read_runlog/read_workflow_run 轮询、stop_execution 中止。
 * - 产物回传：result_text 内联；文件产物只给路径与大小（不内联 base64——省 token，
 *   大文件走 8765 /api/files/download 自取）。
 */
object McpTools {

    /** tools/call 同步等待上限（与 8765 /call 的 timeout 上限一致）。 */
    private const val WAIT_TIMEOUT_MS = 120_000L
    private const val POLL_MS = 400L
    private const val MAX_OUTPUT_CHARS = 8192
    private const val MAX_RESULT_TEXT_CHARS = 4096
    /** read_script 源码返回上限（防超长脚本打爆上下文）。 */
    private const val MAX_SCRIPT_CHARS = 20_000
    /** notify 工具的系统通知 id（与脚本 notify 默认 1001 区分，互不覆盖）。 */
    private const val MCP_NOTIFY_ID = 1002

    /** MCP 工具名合法字符集 [a-zA-Z0-9_-]；exposeName 允许的 '.' 不合规，统一转 '_'（反向查找同规则）。 */
    fun toolNameOf(exposeName: String): String = exposeName.replace('.', '_')

    private fun ep(appCtx: Context): AppEntryPoint =
        EntryPointAccessors.fromApplication(appCtx, AppEntryPoint::class.java)

    // ─── 工具注解（MCP 2025-03-26）：客户端据此给只读工具自动放行、执行工具弹确认 ───
    /** 只读工具：无副作用可自动放行。 */
    private val ANN_READ = mapOf("readOnlyHint" to true, "idempotentHint" to true, "openWorldHint" to false)
    /** 本机副作用执行（通知/事件）：非只读、不具破坏性、不幂等。 */
    private val ANN_EXEC = mapOf("readOnlyHint" to false, "destructiveHint" to false, "idempotentHint" to false, "openWorldHint" to false)
    /** 对外有副作用的执行（脚本/工作流：内容不可知，保守不标 destructive）。 */
    private val ANN_EXEC_WORLD = mapOf("readOnlyHint" to false, "destructiveHint" to false, "idempotentHint" to false, "openWorldHint" to true)
    /** 写入类管理操作（改源码/删触发器）：破坏性提示，客户端应弹确认。 */
    private val ANN_WRITE = mapOf("readOnlyHint" to false, "destructiveHint" to true, "idempotentHint" to false, "openWorldHint" to false)
    /** 配置变更（暴露开关/触发器启停）：非破坏、幂等——重复设置同态无副作用。 */
    private val ANN_CONFIG = mapOf("readOnlyHint" to false, "destructiveHint" to false, "idempotentHint" to true, "openWorldHint" to false)

    /** 全部工具（静态 + 已暴露脚本）；每次 tools/list 现取，暴露变更即时生效。 */
    suspend fun listTools(appCtx: Context): List<McpServer.McpTool> {
        val tools = mutableListOf<McpServer.McpTool>()
        // ── 只读工具（P1：AI 从"能动手但瞎"变成"看得见"）；P3：结构化返回（text 兜底旧客户端） ──
        tools += McpServer.McpTool(
            "device_status", "查看设备状态（电量/正在运行的脚本/当前时间）",
            schema { }, ANN_READ,
            outputSchema = outSchema("battery" to "integer", "running" to "string", "time" to "integer")
        )
        tools += McpServer.McpTool(
            "list_scripts", "列出设备上全部脚本（id/名称/描述/是否已对外暴露）；调用前先看有什么",
            schema { }, ANN_READ,
            outputSchema = outSchema("count" to "integer", "scripts" to "array")
        )
        tools += McpServer.McpTool(
            "read_script", "按 id 或名称读取一个脚本的源码与描述（改写/调用前先看懂它）",
            schema {
                prop("id", num("脚本 id（与 name 二选一）", integer = true))
                prop("name", str("脚本名称（与 id 二选一）"))
            }, ANN_READ
        )
        tools += McpServer.McpTool(
            "list_runlogs", "列出最近的脚本运行记录（logId/脚本/状态/时间/输出尾部），可按状态或脚本过滤",
            schema {
                prop("limit", num("条数（默认 10，上限 50）", integer = true))
                prop("status", enumSchema("按状态过滤", listOf("RUNNING", "SUCCESS", "FAILED", "KILLED", "TIMEOUT")))
                prop("scriptId", num("按脚本 id 过滤", integer = true))
            }, ANN_READ,
            outputSchema = outSchema("logs" to "array")
        )
        tools += McpServer.McpTool(
            "read_runlog", "按 logId 查询一次脚本运行的终态与输出尾部",
            schema(required = listOf("logId")) { prop("logId", num("运行日志 id", integer = true)) }, ANN_READ
        )
        tools += McpServer.McpTool(
            "read_workflow_run", "按 runId 查询一次工作流运行的终态与错误（配合 run_workflow wait=false 轮询）",
            schema(required = listOf("runId")) { prop("runId", num("工作流运行 id", integer = true)) }, ANN_READ,
            outputSchema = outSchema("status" to "string", "runId" to "integer", "durationMs" to "integer")
        )
        tools += McpServer.McpTool(
            "list_panels", "列出设备上的控制面板（名称/图标/目录名）",
            schema { }, ANN_READ,
            outputSchema = outSchema("panels" to "array")
        )
        tools += McpServer.McpTool(
            "get_panel_state", "读取一个面板的实时状态键值（温度/开关等，面板目录名或显示名）",
            schema(required = listOf("panel")) { prop("panel", str("面板目录名或显示名")) }, ANN_READ,
            outputSchema = outSchema("panel" to "string", "dir" to "string", "values" to "object")
        )
        tools += McpServer.McpTool(
            "list_workflows", "列出设备上的工作流（id/名称/描述/是否启用）",
            schema { }, ANN_READ,
            outputSchema = outSchema("workflows" to "array")
        )
        tools += McpServer.McpTool(
            "list_triggers", "列出全部触发器（类型/目标/配置/启停/下次触发时间）",
            schema { }, ANN_READ,
            outputSchema = outSchema("triggers" to "array")
        )
        // ── 执行工具 ──
        tools += McpServer.McpTool(
            "run_workflow", "执行一个工作流；默认同步等待终态（≤120s，超时自动转轮询引导），wait=false 立即返回 runId 后台跑（配 read_workflow_run 轮询）；先用 list_workflows 拿 id",
            schema(required = listOf("id")) {
                prop("id", num("工作流 id", integer = true))
                prop("extras", str("可选：传给工作流的变量，JSON 对象字符串"))
                prop("wait", bool("可选：true（默认）同步等待终态；false 立即返回 runId 后台执行"))
            }, ANN_EXEC_WORLD,
            outputSchema = outSchema("status" to "string", "runId" to "integer", "durationMs" to "integer")
        )
        tools += McpServer.McpTool(
            "emit_event", "向设备事件总线注入事件：订阅该 topic 的 PY_EVENT 触发器会唤起对应脚本/工作流",
            schema(required = listOf("topic")) {
                prop("topic", str("事件 topic（支持中文）"))
                prop("data", str("可选事件数据（字符串）"))
            }, ANN_EXEC_WORLD
        )
        tools += McpServer.McpTool(
            "notify", "在设备上发一条系统通知（提醒/播报结论的最直接方式）",
            schema(required = listOf("title", "text")) {
                prop("title", str("通知标题"))
                prop("text", str("通知内容"))
            }, ANN_EXEC
        )
        tools += McpServer.McpTool(
            "stop_execution", "停止一个正在运行的脚本（logId 来自 run_script 返回或 list_runlogs）；仅脚本运行可停，工作流暂不支持",
            schema(required = listOf("logId")) { prop("logId", num("运行日志 id", integer = true)) }, ANN_EXEC,
            outputSchema = outSchema("logId" to "integer", "status" to "string", "stopRequested" to "boolean")
        )
        tools += McpServer.McpTool(
            "run_panel_card", "触发面板上一张绑定脚本的卡（toggle 卡自动取反并乐观落盘，action 卡直接执行），等同按小组件执行钮；panel 用目录名或显示名，card 用卡片 id 或 label",
            schema(required = listOf("panel", "card")) {
                prop("panel", str("面板目录名或显示名"))
                prop("card", str("卡片 id 或 label"))
            }, ANN_EXEC_WORLD,
            outputSchema = outSchema("panel" to "string", "card" to "string", "status" to "string", "logId" to "integer", "value" to "string")
        )
        tools += McpServer.McpTool(
            "list_scenes", "列出设备上的场景（命名动作组合：脚本/面板卡/通知/事件顺序执行）；执行前先用它拿场景 id",
            schema { }, ANN_READ,
            outputSchema = outSchema("count" to "integer", "scenes" to "array")
        )
        tools += McpServer.McpTool(
            "run_scene", "执行一个场景：动作按序执行、单个失败不中断后续，返回逐动作结果（id 来自 list_scenes）",
            schema(required = listOf("id")) {
                prop("id", num("场景 id", integer = true))
            }, ANN_EXEC_WORLD,
            outputSchema = outSchema("ok" to "boolean", "scene" to "string", "results" to "array")
        )
        // ── 向量记忆库（zvec 多空间：agent=AI 私有记忆 / shared:exam=共享知识库 / webapp:<appId>=应用数据 / script:<id>=脚本私有）──
        tools += McpServer.McpTool(
            "vdb_list_spaces",
            "查看这部手机的长期记忆库全貌：这是跨会话、跨 AI 共享的持久语义记忆（本机向量库，离线可用）。" +
                "空间语义：agent=机内助手私有经验；shared:<名>=共享知识（任何 AI 可读写的公共知识，如 shared:exam 备考库）；" +
                "webapp:<应用id>=某应用沉淀的私有数据；script:<id>=脚本私有。返回每个空间的条目数/配额/超限策略。" +
                "不知道该查/存哪个空间时先调它",
            schema { }, ANN_READ,
            outputSchema = outSchema("spaces" to "array")
        )
        tools += McpServer.McpTool(
            "vdb_search",
            "检索手机的长期记忆库（语义+全文融合，按相关度排序）：用户偏好、历史经验、共享知识、应用沉淀的数据都在这里。" +
                "任何「你记得…吗/以前…/按我的习惯…」类问题先查这里；要给用户记住新东西用 vdb_remember。条目 meta.source 记录写入来源（agent/mcp）",
            schema(required = listOf("query")) {
                prop("query", str("检索语句（自然语言，如「用户的作息偏好」）"))
                prop("space", str("空间名（缺省 agent=助手私有；共享知识用 shared:<名>；应用数据用 webapp:<id>；全部空间用 vdb_list_spaces 查）"))
                prop("topk", num("返回条数（默认 5，上限 20）", integer = true))
            }, ANN_READ,
            outputSchema = outSchema("count" to "integer", "items" to "array")
        )
        tools += McpServer.McpTool(
            "vdb_scan",
            "浏览手机长期记忆库某空间的条目清单（新的在前，不做语义排序）——盘点「都记了些什么」/按分类（kind）过滤/按内容子串过滤用它；" +
                "模糊语义查找用 vdb_search。返回条目含 pk/kind/content/meta/hits/updated_at",
            schema(required = listOf("space")) {
                prop("space", str("空间名（agent / shared:<名> / webapp:<应用id> / script:<id>）"))
                prop("kind", str("可选：按 kind 精确过滤（如 knowledge/experience/preference）"))
                prop("search", str("可选：内容子串过滤"))
                prop("limit", num("条数（默认 20，上限 100）", integer = true))
            }, ANN_READ,
            outputSchema = outSchema("count" to "integer", "items" to "array")
        )
        // ── 管理工具（P2：「MCP 管理权限」开关开启才暴露；调用侧再强制一次） ──
        if (WebIdeServer.isMcpManageEnabled(appCtx)) {
            tools += McpServer.McpTool(
                "write_script", "新建或更新脚本源码（更新前自动版本快照可回滚）；id 编辑、name 按名更新或新建",
                schema(required = listOf("content")) {
                    prop("id", num("脚本 id（编辑已有）", integer = true))
                    prop("name", str("脚本名（按名更新；不存在则新建）"))
                    prop("content", str("完整 Python 源码"))
                }, ANN_WRITE
            )
            tools += McpServer.McpTool(
                "run_script", "按 id 或名称即席执行任意脚本（无需先开「对外暴露」）；默认同步等待终态（≤120s，超时自动转轮询引导），wait=false 立即返回 logId 后台跑（配 read_runlog 轮询、stop_execution 中止）",
                schema {
                    prop("id", num("脚本 id（与 name 二选一）", integer = true))
                    prop("name", str("脚本名称（与 id 二选一）"))
                    prop("params", str("可选：传给脚本的参数，JSON 对象字符串"))
                    prop("wait", bool("可选：true（默认）同步等待终态；false 立即返回 logId 后台执行"))
                }, ANN_EXEC_WORLD,
                outputSchema = outSchema("status" to "string", "logId" to "integer", "durationMs" to "integer")
            )
            tools += McpServer.McpTool(
                "add_cron_trigger", "给脚本挂定时触发器（cron 5 段表达式，如 0 9 * * * = 每天 9 点；可带条件，如 AI 判断 [{\"type\":\"llm\",\"prompt\":\"…\"}]）",
                schema(required = listOf("cron")) {
                    prop("cron", str("cron 表达式（分 时 日 月 周）"))
                    prop("scriptId", num("脚本 id（与 scriptName 二选一）", integer = true))
                    prop("scriptName", str("脚本名称（与 scriptId 二选一）"))
                    prop("conditions", str("可选：触发条件 JSON 数组（type 见条件契约：time_range/charging/network/battery_level/screen/bt_mac/bt_connected/llm）"))
                }, ANN_EXEC
            )
            tools += McpServer.McpTool(
                "delete_script", "按 id 或名称删除一个脚本（级联删触发器/语音入口/小组件绑定/版本历史，运行记录保留；⚠️ 不可恢复）",
                schema {
                    prop("id", num("脚本 id（与 name 二选一）", integer = true))
                    prop("name", str("脚本名称（与 id 二选一）"))
                }, ANN_WRITE
            )
            tools += McpServer.McpTool(
                "set_expose", "开关脚本的「对外暴露」：暴露后成为 MCP 命名工具 + /call 端点，取消即下线；exposeName 不传时沿用现有别名或脚本名",
                schema(required = listOf("enabled")) {
                    prop("id", num("脚本 id（与 name 二选一）", integer = true))
                    prop("name", str("脚本名称（与 id 二选一）"))
                    prop("enabled", bool("true=暴露，false=取消暴露"))
                    prop("exposeName", str("可选：暴露别名（字母/数字/._-），不传=沿用现有或脚本名"))
                }, ANN_CONFIG
            )
            tools += McpServer.McpTool(
                "delete_trigger", "按 id 删除一个触发器（定时任务会同步取消排程）",
                schema(required = listOf("id")) { prop("id", num("触发器 id", integer = true)) }, ANN_WRITE
            )
            tools += McpServer.McpTool(
                "toggle_trigger", "启用/停用一个触发器（SCHEDULE 型联动重新排程或取消；比 delete_trigger 温和，随时可切回）",
                schema(required = listOf("id", "enabled")) {
                    prop("id", num("触发器 id", integer = true))
                    prop("enabled", bool("true=启用，false=停用"))
                }, ANN_CONFIG
            )
            tools += McpServer.McpTool(
                "run_task", "把手机当代理人：提交自然语言任务，机内 agent 带工具集自主规划执行（查数据/跑脚本/建脚本/建定时/写面板状态/记知识等），返回最终报告；默认同步等 ≤120s，超时转轮询引导（read_runlog），wait=false 立即返回 logId；工具白名单内预授权不弹窗、名单外一律拒绝",
                schema(required = listOf("task")) {
                    prop("task", str("自然语言任务（写清目标与约束，如：把 runs 空间今天失败的脚本找出来修一遍并验证）"))
                    prop("wait", bool("可选：true（默认）同步等待报告；false 立即返回 logId 后台执行"))
                }, ANN_EXEC_WORLD,
                outputSchema = outSchema("status" to "string", "logId" to "integer", "report" to "string")
            )
            tools += McpServer.McpTool(
                "create_app",
                "下一个「建应用」单：在手机上创建一个可持久使用、可钉到桌面、有专属入口的 WebApp 应用" +
                    "（WebApp 2.0 容器：preact/htm 前端 + 容器内 Python/JS 后端脚本，可引 npm 包，离线可用）。" +
                    "机内 agent 走固定产线：scaffold_webapp 搭骨架（薄入口+路由表+页件+store/api 收口）→ 按 description 逐页填充" +
                    "（自写 ui 组件库 + appkit）→ verify_webapp 逐页截图验收 → 交付；" +
                    "只给 name/pages/description 即可，实现细节 agent 自理。" +
                    "默认同步等 ≤120s（大应用建议 wait=false + read_runlog 轮询）；成功后 structured 带 appId",
                schema(required = listOf("name")) {
                    prop("name", str("应用名（也是容器目录名/唯一 appId；如「喝水提醒」）"))
                    prop("pages", str("可选：页名 JSON 数组字符串（如 [\"home\",\"stats\"]；缺省 [\"home\"]；页名 ASCII 字母开头，第一页挂路由 '/'）"))
                    prop("description", str("可选：需求描述（给谁用/核心功能/要展示什么数据/风格偏好），越具体成品越准"))
                    prop("wait", bool("可选：true（默认）同步等待报告；false 立即返回 logId 后台执行（配 read_runlog 轮询）"))
                }, ANN_EXEC_WORLD,
                outputSchema = outSchema("status" to "string", "logId" to "integer", "appId" to "string", "report" to "string")
            )
            tools += McpServer.McpTool(
                "vdb_remember",
                "往手机的长期记忆库写入/更新一条记忆（跨会话、跨 AI 共享，本机持久存储）。" +
                    "该存：用户明确让你记住的事、你的偏好发现、沉淀的公共知识；别存：一次性闲聊、可从别处查到的临时状态。" +
                    "同内容自动去重更新；写共享知识用 shared:<名> 空间，应用数据用 webapp:<id>。条目自动打 meta.source 来源标记（默认 mcp）",
                schema(required = listOf("space", "content")) {
                    prop("space", str("空间名（agent=助手私有 / shared:<名>=跨 AI 共享知识 / webapp:<应用id>=应用私有 / script:<id>=脚本私有）"))
                    prop("content", str("要记住的内容（≤500 字，写具体——含糊的记忆没有召回价值）"))
                    prop("kind", str("可选：分类（默认 knowledge；经验 experience / 偏好 preference）"))
                    prop("meta", str("可选：元数据 JSON 对象字符串（如 {\"topic\":\"作息\"}）"))
                    prop("source", str("可选：来源标记（默认 mcp；落进 meta.source，管理页可按来源筛选）"))
                }, ANN_EXEC
            )
            tools += McpServer.McpTool(
                "vdb_forget", "按主键删除手机长期记忆库的条目（pk 来自 vdb_search/vdb_scan 结果；⚠️ 不可恢复——用户没让删时别动）",
                schema(required = listOf("space", "pks")) {
                    prop("space", str("空间名"))
                    prop("pks", str("主键，或主键 JSON 数组字符串（批量）"))
                }, ANN_WRITE
            )
        }
        runCatching {
            val entry = ep(appCtx)
            entry.scriptDao().getExposed().forEach { s ->
                val params = runCatching {
                    ScriptParamExtractor.extract(entry.scriptRepository().readContent(s.id))
                }.getOrDefault(emptyList())
                tools += McpServer.McpTool(
                    name = toolNameOf(s.exposeName),
                    description = s.description.ifBlank { s.name },
                    inputSchema = paramsSchema(params),
                    annotations = ANN_EXEC_WORLD
                )
            }
        }
        return tools
    }

    /**
     * 执行一个工具（协议层已校验工具存在）；抛异常会被协议层包成 -32603。
     * 逐条写审计日志（McpAudit）：工具名/参数摘要/成败/耗时——AI 行为可追溯。
     */
    suspend fun executeTool(appCtx: Context, name: String, args: JsonObject): McpServer.McpCallResult {
        val start = System.currentTimeMillis()
        val result = try {
            dispatch(appCtx, name, args)
        } catch (e: Exception) {
            McpAudit.log(appCtx, name, args.toString(), ok = false, durationMs = System.currentTimeMillis() - start)
            throw e
        }
        McpAudit.log(appCtx, name, args.toString(), !result.isError, System.currentTimeMillis() - start)
        return result
    }

    private suspend fun dispatch(appCtx: Context, name: String, args: JsonObject): McpServer.McpCallResult {
        return when (name) {
            "device_status" -> deviceStatus(appCtx)
            "list_scripts" -> listScripts(appCtx)
            "read_script" -> readScript(appCtx, args)
            "list_runlogs" -> listRunlogs(appCtx, args)
            "read_runlog" -> readRunlog(appCtx, args)
            "read_workflow_run" -> readWorkflowRun(appCtx, args)
            "list_panels" -> listPanels(appCtx)
            "get_panel_state" -> getPanelState(appCtx, args)
            "list_workflows" -> listWorkflows(appCtx)
            "list_triggers" -> listTriggers(appCtx)
            "run_workflow" -> runWorkflow(appCtx, args)
            "emit_event" -> emitEvent(appCtx, args)
            "notify" -> notifyUser(appCtx, args)
            "stop_execution" -> stopExecution(appCtx, args)
            "run_panel_card" -> runPanelCard(appCtx, args)
            "list_scenes" -> listScenes(appCtx)
            "run_scene" -> runScene(appCtx, args)
            "vdb_list_spaces" -> vdbListSpaces(appCtx)
            "vdb_search" -> vdbSearch(appCtx, args)
            "vdb_scan" -> vdbScan(appCtx, args)
            "vdb_remember" -> gated(appCtx) { vdbRemember(appCtx, args) }
            "vdb_forget" -> gated(appCtx) { vdbForget(appCtx, args) }
            "run_task" -> gated(appCtx) { runTask(appCtx, args) }
            "create_app" -> gated(appCtx) { createApp(appCtx, args) }
            // 管理工具：调用侧强制闸口（tools/list 可能已被客户端缓存，不能只做列表过滤）
            "write_script" -> gated(appCtx) { writeScript(appCtx, args) }
            "run_script" -> gated(appCtx) { runScript(appCtx, args) }
            "add_cron_trigger" -> gated(appCtx) { addCronTrigger(appCtx, args) }
            "delete_trigger" -> gated(appCtx) { deleteTrigger(appCtx, args) }
            "toggle_trigger" -> gated(appCtx) { toggleTrigger(appCtx, args) }
            "delete_script" -> gated(appCtx) { deleteScript(appCtx, args) }
            "set_expose" -> gated(appCtx) { setExpose(appCtx, args) }
            else -> runExposedScript(appCtx, name, args)
        }
    }

    /** 管理权限闸口：「MCP 管理权限」关闭时管理工具一律拒绝。 */
    private suspend fun gated(appCtx: Context, block: suspend () -> McpServer.McpCallResult): McpServer.McpCallResult =
        if (WebIdeServer.isMcpManageEnabled(appCtx)) block()
        else McpServer.McpCallResult("管理工具已禁用：请在 App 内 设置 → 互联设置 开启「MCP 管理权限」", isError = true)

    // ─── 静态工具 ───

    private fun deviceStatus(appCtx: Context): McpServer.McpCallResult {
        val bm = appCtx.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val battery = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val running = runCatching { ep(appCtx).executionBus().runningScriptName.value }.getOrNull()
        val obj = buildJsonObject {
            put("battery", battery)
            put("running", running ?: "")
            put("time", System.currentTimeMillis())
        }
        return McpServer.McpCallResult(obj.toString(), structured = obj)
    }

    private fun emitEvent(appCtx: Context, args: JsonObject): McpServer.McpCallResult {
        val topic = args["topic"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (topic.isEmpty()) return McpServer.McpCallResult("参数错误：topic 必填且非空", isError = true)
        val data = args["data"]?.jsonPrimitive?.contentOrNull
        ep(appCtx).pyEventDispatcher().fireExternal(topic, data, "mcp")
        return McpServer.McpCallResult("事件已注入: $topic")
    }

    private suspend fun readRunlog(appCtx: Context, args: JsonObject): McpServer.McpCallResult {
        val logId = args["logId"]?.jsonPrimitive?.longOrNull
            ?: args["logId"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
        if (logId == null) return McpServer.McpCallResult("参数错误：logId 必填且为整数", isError = true)
        val log = ep(appCtx).runLogDao().getById(logId)
            ?: return McpServer.McpCallResult("日志不存在: $logId", isError = true)
        return McpServer.McpCallResult(formatRunlog(appCtx, log))
    }

    // ─── 只读工具（P1：脚本库/日志/面板/工作流的可视面） ───

    private suspend fun listScripts(appCtx: Context): McpServer.McpCallResult {
        val list = ep(appCtx).scriptRepository().observeAll().first()
        if (list.isEmpty()) return McpServer.McpCallResult("（无脚本）")
        val obj = buildJsonObject {
            put("count", list.size)
            putJsonArray("scripts") {
                list.forEach { s ->
                    add(buildJsonObject {
                        put("id", s.id)
                        put("name", s.name)
                        if (s.description.isNotBlank()) put("description", s.description)
                        put("exposed", s.exposeName.isNotBlank())
                        if (s.exposeName.isNotBlank()) put("exposeName", s.exposeName)
                    })
                }
            }
        }
        return McpServer.McpCallResult(obj.toString(), structured = obj)
    }

    private suspend fun readScript(appCtx: Context, args: JsonObject): McpServer.McpCallResult {
        val entry = ep(appCtx)
        val id = args["id"]?.jsonPrimitive?.longOrNull
            ?: args["id"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
        val name = args["name"]?.jsonPrimitive?.contentOrNull?.trim()
        val script = when {
            id != null -> entry.scriptDao().getById(id)
            !name.isNullOrBlank() -> entry.scriptRepository().observeAll().first().firstOrNull { it.name == name }
            else -> return McpServer.McpCallResult("参数错误：id 或 name 至少填一个", isError = true)
        } ?: return McpServer.McpCallResult("脚本不存在（id=${id ?: "—"} name=${name ?: "—"}）", isError = true)
        val content = entry.scriptRepository().readContent(script.id)
        val truncated = content.length > MAX_SCRIPT_CHARS
        val text = buildString {
            append("名称: ").append(script.name).append('\n')
            if (script.description.isNotBlank()) append("描述: ").append(script.description).append('\n')
            if (script.exposeName.isNotBlank()) append("暴露名: ").append(script.exposeName).append('\n')
            append(if (truncated) "源码（截断至 $MAX_SCRIPT_CHARS 字符）:\n" else "源码:\n")
            append(if (truncated) content.take(MAX_SCRIPT_CHARS) else content)
        }
        return McpServer.McpCallResult(text)
    }

    private suspend fun listRunlogs(appCtx: Context, args: JsonObject): McpServer.McpCallResult {
        val dao = ep(appCtx).runLogDao()
        val limit = (args["limit"]?.jsonPrimitive?.longOrNull ?: 10L).toInt().coerceIn(1, 50)
        val status = args["status"]?.jsonPrimitive?.contentOrNull?.trim()?.uppercase()
        val scriptId = args["scriptId"]?.jsonPrimitive?.longOrNull
        // DAO 无状态过滤查询：有过滤时多取 3 倍再内存过滤（单页上限 50，最坏 150 行可接受）
        val fetch = if (status.isNullOrBlank()) limit else (limit * 3).coerceAtMost(150)
        val page = if (scriptId != null) dao.getPageForScript(scriptId, 0, fetch) else dao.getPage(0, fetch)
        val logs = page.filter { status.isNullOrBlank() || it.status == status }.take(limit)
        if (logs.isEmpty()) return McpServer.McpCallResult("（无匹配的运行记录）")
        val obj = buildJsonObject {
            putJsonArray("logs") {
                logs.forEach { l ->
                    add(buildJsonObject {
                        put("logId", l.id)
                        put("scriptId", l.scriptId)
                        put("status", l.status)
                        put("triggerType", l.triggerType)
                        put("startedAt", l.startedAt)
                        if (l.finishedAt > 0) put("finishedAt", l.finishedAt)
                        val tail = l.output.trimEnd().takeLast(120)
                        if (tail.isNotEmpty()) put("outputTail", tail)
                    })
                }
            }
        }
        return McpServer.McpCallResult(obj.toString(), structured = obj)
    }

    private fun listPanels(appCtx: Context): McpServer.McpCallResult {
        val panels = PanelDirs.scan(appCtx)
        if (panels.isEmpty()) return McpServer.McpCallResult("（无面板）")
        val obj = buildJsonObject {
            putJsonArray("panels") {
                panels.forEach { (name, icon, f) ->
                    add(buildJsonObject {
                        put("name", name)
                        if (icon.isNotBlank()) put("icon", icon)
                        put("dir", f.parentFile?.name ?: "")
                    })
                }
            }
        }
        return McpServer.McpCallResult(obj.toString(), structured = obj)
    }

    private fun getPanelState(appCtx: Context, args: JsonObject): McpServer.McpCallResult {
        val q = args["panel"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (q.isEmpty()) return McpServer.McpCallResult("参数错误：panel 必填", isError = true)
        val panels = PanelDirs.scan(appCtx)
        // 目录名优先，显示名次之（与 link 原语的面板定位同语义）
        val hit = panels.firstOrNull { (_, _, f) -> f.parentFile?.name == q }
            ?: panels.firstOrNull { (n, _, _) -> n == q }
            ?: return McpServer.McpCallResult("面板不存在: $q（先用 list_panels 看有哪些）", isError = true)
        val dirName = hit.third.parentFile?.name
            ?: return McpServer.McpCallResult("面板目录解析失败", isError = true)
        val stateFile = File(appCtx.filesDir, "panel_state/$dirName.json")
        if (!stateFile.exists()) {
            return McpServer.McpCallResult("面板「${hit.first}」暂无状态快照（尚未有脚本/数据源写入状态）")
        }
        val obj = runCatching { Json.parseToJsonElement(stateFile.readText()).jsonObject }.getOrNull()
            ?: return McpServer.McpCallResult("状态文件解析失败（可能正在写入，重试即可）", isError = true)
        val result = buildJsonObject {
            put("panel", hit.first)
            put("dir", dirName)
            put("values", obj["values"]?.jsonObject ?: JsonObject(emptyMap()))
        }
        return McpServer.McpCallResult(result.toString(), structured = result)
    }

    private suspend fun listWorkflows(appCtx: Context): McpServer.McpCallResult {
        val list = ep(appCtx).workflowDao().observeAll().first()
        if (list.isEmpty()) return McpServer.McpCallResult("（无工作流）")
        val obj = buildJsonObject {
            putJsonArray("workflows") {
                list.forEach { w ->
                    add(buildJsonObject {
                        put("id", w.id)
                        put("name", w.name)
                        if (w.description.isNotBlank()) put("description", w.description)
                        put("enabled", w.enabled)
                    })
                }
            }
        }
        return McpServer.McpCallResult(obj.toString(), structured = obj)
    }

    // ─── 执行工具 ───

    private suspend fun listTriggers(appCtx: Context): McpServer.McpCallResult {
        val list = ep(appCtx).triggerDao().observeAll().first()
        if (list.isEmpty()) return McpServer.McpCallResult("（无触发器）")
        val obj = buildJsonObject {
            putJsonArray("triggers") {
                list.forEach { t ->
                    add(buildJsonObject {
                        put("id", t.id)
                        put("type", t.type)
                        put("targetType", t.targetType)
                        put("scriptId", t.scriptId)
                        put("enabled", t.enabled)
                        if (t.configJson.isNotBlank()) put("config", t.configJson)
                        if (t.nextRunAt > 0) put("nextRunAt", t.nextRunAt)
                    })
                }
            }
        }
        return McpServer.McpCallResult(obj.toString(), structured = obj)
    }

    private suspend fun runWorkflow(appCtx: Context, args: JsonObject): McpServer.McpCallResult {
        val id = args["id"]?.jsonPrimitive?.longOrNull
            ?: args["id"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            ?: return McpServer.McpCallResult("参数错误：id 必填且为整数", isError = true)
        val entry = ep(appCtx)
        val wf = entry.workflowDao().getById(id)
            ?: return McpServer.McpCallResult("工作流不存在: $id", isError = true)
        // extras 兼容两种形态：JSON 对象 或 JSON 对象字符串（模型自然写法都接）
        val vars = mutableMapOf<String, String>()
        when (val ex = args["extras"]) {
            is JsonObject -> ex.forEach { (k, v) -> vars[k] = (v as? JsonPrimitive)?.content ?: v.toString() }
            is JsonPrimitive -> ex.contentOrNull?.let { raw ->
                runCatching {
                    (Json.parseToJsonElement(raw) as? JsonObject)
                        ?.forEach { (k, v) -> vars[k] = (v as? JsonPrimitive)?.content ?: v.toString() }
                }
            }
            else -> {}
        }
        val wait = (args["wait"] as? JsonPrimitive)?.contentOrNull?.lowercase() != "false"
        val runId = entry.workflowRunner().run(id, "mcp", vars)
        if (!wait) {
            return McpServer.McpCallResult(
                "已后台启动工作流「${wf.name}」（runId=$runId）。用 read_workflow_run(runId=$runId) 轮询终态",
                structured = buildJsonObject { put("status", "RUNNING"); put("runId", runId) }
            )
        }
        // 轮询 DAO 等终态（与脚本执行同策略）
        val deadline = System.currentTimeMillis() + WAIT_TIMEOUT_MS
        var run = entry.workflowRunDao().getById(runId)
        while (run != null && run.status == "RUNNING" && System.currentTimeMillis() < deadline) {
            delay(POLL_MS)
            run = entry.workflowRunDao().getById(runId)
        }
        if (run == null) return McpServer.McpCallResult("运行记录缺失: runId=$runId", isError = true)
        val text = buildString {
            append("工作流: ").append(wf.name).append('\n')
            append("status: ").append(run.status).append('\n')
            append("runId: ").append(run.id)
            if (run.error.isNotBlank()) append("\n错误: ").append(run.error)
        }
        if (run.status == "RUNNING") {
            // 同步等待超时：不判失败（长任务场景），转为轮询引导
            return McpServer.McpCallResult(
                text + "\n提示: 同步等待超时（>120s），工作流仍在运行——用 read_workflow_run(runId=$runId) 轮询终态",
                structured = wfRunStructured(run)
            )
        }
        return McpServer.McpCallResult(text, isError = run.status != "SUCCESS", structured = wfRunStructured(run))
    }

    /** read_workflow_run：runId → 运行终态/错误（run_workflow wait=false 的轮询出口）。 */
    private suspend fun readWorkflowRun(appCtx: Context, args: JsonObject): McpServer.McpCallResult {
        val runId = args["runId"]?.jsonPrimitive?.longOrNull
            ?: args["runId"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            ?: return McpServer.McpCallResult("参数错误：runId 必填且为整数", isError = true)
        val run = ep(appCtx).workflowRunDao().getById(runId)
            ?: return McpServer.McpCallResult("工作流运行记录不存在: runId=$runId", isError = true)
        val text = buildString {
            append("status: ").append(run.status).append('\n')
            append("runId: ").append(run.id).append('\n')
            append("workflowId: ").append(run.workflowId)
            if (run.error.isNotBlank()) append("\n错误: ").append(run.error)
        }
        return McpServer.McpCallResult(text, structured = wfRunStructured(run))
    }

    /** 工作流运行记录 → structuredContent（终态才带 durationMs）。 */
    private fun wfRunStructured(run: com.pyassist.data.db.WorkflowRunEntity): JsonObject = buildJsonObject {
        put("status", run.status)
        put("runId", run.id)
        if (run.finishedAt > 0) put("durationMs", run.finishedAt - run.startedAt)
    }

    private fun notifyUser(appCtx: Context, args: JsonObject): McpServer.McpCallResult {
        val title = args["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val text = args["text"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (title.isEmpty() && text.isEmpty()) {
            return McpServer.McpCallResult("参数错误：title/text 至少一个非空", isError = true)
        }
        // 与脚本 pyassist.notify 同一实现（channel_result 渠道；无权限时其实现内降级为日志）
        NotifyApi(appCtx).notify(title.ifBlank { "PyAssist" }, text, MCP_NOTIFY_ID)
        return McpServer.McpCallResult("已发通知（设备无通知权限时降级为日志）")
    }

    // ─── 管理工具（P2：均经 gated() 闸口进入） ───

    private suspend fun writeScript(appCtx: Context, args: JsonObject): McpServer.McpCallResult {
        val repo = ep(appCtx).scriptRepository()
        val content = args["content"]?.jsonPrimitive?.contentOrNull
        if (content.isNullOrBlank()) return McpServer.McpCallResult("参数错误：content 必填且非空", isError = true)
        val id = args["id"]?.jsonPrimitive?.longOrNull
            ?: args["id"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
        val name = args["name"]?.jsonPrimitive?.contentOrNull?.trim()
        if (id != null) {
            // 编辑已有（saveContent 保存前自动版本快照，可回滚）
            val target = repo.getById(id)
                ?: return McpServer.McpCallResult("脚本不存在: id=$id", isError = true)
            repo.saveContent(target.id, content)
            return McpServer.McpCallResult("已更新脚本「${target.name}」(id=${target.id})，旧版本已快照")
        }
        if (!name.isNullOrBlank()) {
            val existing = repo.getByName(name)
            if (existing != null) {
                repo.saveContent(existing.id, content)
                return McpServer.McpCallResult("已更新脚本「$name」(id=${existing.id})，旧版本已快照")
            }
            val newId = repo.create(name, content)
            return McpServer.McpCallResult(
                "已创建脚本「$name」(id=$newId)。提示：默认未对外暴露——经 MCP 调用用 run_script 即席执行，" +
                    "或在 App 内开启「对外暴露」让它成为命名工具"
            )
        }
        return McpServer.McpCallResult("参数错误：id（编辑）或 name（按名更新/新建）至少填一个", isError = true)
    }

    private suspend fun runScript(appCtx: Context, args: JsonObject): McpServer.McpCallResult {
        val entry = ep(appCtx)
        val id = args["id"]?.jsonPrimitive?.longOrNull
            ?: args["id"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
        val name = args["name"]?.jsonPrimitive?.contentOrNull?.trim()
        val script = when {
            id != null -> entry.scriptDao().getById(id)
            !name.isNullOrBlank() -> entry.scriptRepository().getByName(name)
            else -> return McpServer.McpCallResult("参数错误：id 或 name 至少填一个", isError = true)
        } ?: return McpServer.McpCallResult("脚本不存在（id=${id ?: "—"} name=${name ?: "—"}）", isError = true)
        // params 兼容 JSON 对象 / JSON 对象字符串；extras 全字符串化（脚本侧自行转类型）
        val extras = mutableMapOf<String, String>()
        fun putParam(k: String, v: kotlinx.serialization.json.JsonElement) {
            extras[k] = (v as? JsonPrimitive)?.content ?: v.toString()
        }
        when (val p = args["params"]) {
            is JsonObject -> p.forEach { (k, v) -> putParam(k, v) }
            is JsonPrimitive -> p.contentOrNull?.let { raw ->
                runCatching { (Json.parseToJsonElement(raw) as? JsonObject)?.forEach { (k, v) -> putParam(k, v) } }
            }
            else -> {}
        }
        extras[TriggerManager.KEY_TRIGGER] = "mcp"
        val wait = (args["wait"] as? JsonPrimitive)?.contentOrNull?.lowercase() != "false"
        if (wait) return fireScriptAndWait(appCtx, script.id, extras)
        // wait=false：立即返回 logId 后台执行——长任务不受 120s 同步上限约束，AI 用 read_runlog 轮询
        val logId = entry.triggerManager().fire(appCtx, script.id, "mcp", extras)
        return McpServer.McpCallResult(
            "已后台启动脚本「${script.name}」（logId=$logId）。用 read_runlog(logId=$logId) 轮询终态；要中止用 stop_execution",
            structured = buildJsonObject { put("status", "RUNNING"); put("logId", logId) }
        )
    }

    private suspend fun addCronTrigger(appCtx: Context, args: JsonObject): McpServer.McpCallResult {
        val entry = ep(appCtx)
        val cron = args["cron"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (!validateCron5(cron)) {
            return McpServer.McpCallResult("参数错误：cron 应为 5 段表达式（分 时 日 月 周，如 0 9 * * *），当前: $cron", isError = true)
        }
        val id = args["scriptId"]?.jsonPrimitive?.longOrNull
            ?: args["scriptId"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
        val name = args["scriptName"]?.jsonPrimitive?.contentOrNull?.trim()
        val script = when {
            id != null -> entry.scriptDao().getById(id)
            !name.isNullOrBlank() -> entry.scriptRepository().getByName(name)
            else -> return McpServer.McpCallResult("参数错误：scriptId 或 scriptName 至少填一个", isError = true)
        } ?: return McpServer.McpCallResult("脚本不存在", isError = true)
        // 可选触发条件（JSON 数组；非空输入解析不出条件 = 非法，直接拒）
        val conditionsRaw = args["conditions"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (conditionsRaw.isNotEmpty() && com.pyassist.trigger.condition.TriggerCondition.parseList(conditionsRaw).isEmpty()) {
            return McpServer.McpCallResult("参数错误：conditions 不是合法的条件 JSON 数组，当前: ${conditionsRaw.take(100)}", isError = true)
        }
        // 与 AgentApi.createTrigger 同一套路：ScheduleConfig 落库 + ScheduleCoordinator 排程回写 nextRunAt
        val configJson = com.pyassist.trigger.schedule.ScheduleConfig(cron = cron).toJson()
        val tid = entry.triggerDao().insert(
            com.pyassist.data.db.TriggerEntity(
                scriptId = script.id, type = TriggerManager.TYPE_SCHEDULE, configJson = configJson,
                conditionsJson = conditionsRaw, createdAt = System.currentTimeMillis()
            )
        )
        entry.triggerDao().getById(tid)?.let {
            com.pyassist.trigger.schedule.ScheduleCoordinator.apply(appCtx, it, entry.nextRunCalculator())
        }
        val next = entry.triggerDao().getById(tid)?.nextRunAt ?: 0
        return McpServer.McpCallResult(
            "已创建定时触发器 id=$tid（脚本「${script.name}」 cron「$cron」）" +
                if (next > 0) "，下次触发时间戳 $next" else "，⚠️ 未能排程（表达式可能非法，请检查）"
        )
    }

    private suspend fun deleteTrigger(appCtx: Context, args: JsonObject): McpServer.McpCallResult {
        val id = args["id"]?.jsonPrimitive?.longOrNull
            ?: args["id"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            ?: return McpServer.McpCallResult("参数错误：id 必填且为整数", isError = true)
        val entry = ep(appCtx)
        val t = entry.triggerDao().getById(id)
            ?: return McpServer.McpCallResult("触发器不存在: $id", isError = true)
        entry.triggerDao().deleteById(id)
        // 定时任务同步取消排程（与 UI 删除路径一致）
        if (t.type == TriggerManager.TYPE_SCHEDULE) {
            runCatching { com.pyassist.trigger.schedule.ScheduleCoordinator.cancel(appCtx, id) }
        }
        return McpServer.McpCallResult("已删除触发器 id=$id（${t.type}）")
    }

    /** toggle_trigger：启停触发器（与 UI 开关同路径——SCHEDULE 型 apply 内部取消+重排/清 nextRunAt）。 */
    private suspend fun toggleTrigger(appCtx: Context, args: JsonObject): McpServer.McpCallResult {
        val id = args["id"]?.jsonPrimitive?.longOrNull
            ?: args["id"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            ?: return McpServer.McpCallResult("参数错误：id 必填且为整数", isError = true)
        val enabledRaw = (args["enabled"] as? JsonPrimitive)?.contentOrNull?.lowercase()
        if (enabledRaw != "true" && enabledRaw != "false") {
            return McpServer.McpCallResult("参数错误：enabled 必填（true/false）", isError = true)
        }
        val enabled = enabledRaw == "true"
        val entry = ep(appCtx)
        val t = entry.triggerDao().getById(id)
            ?: return McpServer.McpCallResult("触发器不存在: $id", isError = true)
        val updated = t.copy(enabled = enabled)
        entry.triggerDao().update(updated)
        if (updated.type == TriggerManager.TYPE_SCHEDULE) {
            com.pyassist.trigger.schedule.ScheduleCoordinator.apply(appCtx, updated, entry.nextRunCalculator())
        }
        val next = entry.triggerDao().getById(id)?.nextRunAt ?: 0
        return McpServer.McpCallResult(
            "已${if (enabled) "启用" else "停用"}触发器 id=$id（${t.type}）" +
                if (enabled && next > 0) "，下次触发时间戳 $next" else ""
        )
    }

    /** delete_script：走 ScriptRepository.delete 全级联（触发器/语音入口/小组件绑定/版本历史/脚本数据）。 */
    private suspend fun deleteScript(appCtx: Context, args: JsonObject): McpServer.McpCallResult {
        val entry = ep(appCtx)
        val id = args["id"]?.jsonPrimitive?.longOrNull
            ?: args["id"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
        val name = args["name"]?.jsonPrimitive?.contentOrNull?.trim()
        val script = when {
            id != null -> entry.scriptDao().getById(id)
            !name.isNullOrBlank() -> entry.scriptRepository().getByName(name)
            else -> return McpServer.McpCallResult("参数错误：id 或 name 至少填一个", isError = true)
        } ?: return McpServer.McpCallResult("脚本不存在（id=${id ?: "—"} name=${name ?: "—"}）", isError = true)
        entry.scriptRepository().delete(script.id)
        return McpServer.McpCallResult("已删除脚本「${script.name}」(id=${script.id})：触发器/小组件绑定/版本历史已级联清理，运行记录保留")
    }

    /** set_expose：对外暴露开关（exposeName 空串=关闭；别名校验/冲突走仓库同套规则）。 */
    private suspend fun setExpose(appCtx: Context, args: JsonObject): McpServer.McpCallResult {
        val entry = ep(appCtx)
        val enabled = (args["enabled"] as? JsonPrimitive)?.contentOrNull?.lowercase() == "true"
        val id = args["id"]?.jsonPrimitive?.longOrNull
            ?: args["id"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
        val name = args["name"]?.jsonPrimitive?.contentOrNull?.trim()
        val script = when {
            id != null -> entry.scriptDao().getById(id)
            !name.isNullOrBlank() -> entry.scriptRepository().getByName(name)
            else -> return McpServer.McpCallResult("参数错误：id 或 name 至少填一个", isError = true)
        } ?: return McpServer.McpCallResult("脚本不存在（id=${id ?: "—"} name=${name ?: "—"}）", isError = true)
        if (!enabled) {
            if (script.exposeName.isBlank()) {
                return McpServer.McpCallResult("脚本「${script.name}」本就不在暴露状态，无需关闭")
            }
            entry.scriptRepository().setExposure(script.id, "")
            return McpServer.McpCallResult("已取消暴露「${script.exposeName}」（MCP 命名工具与 /call 端点即刻下线）")
        }
        val exposeArg = args["exposeName"]?.jsonPrimitive?.contentOrNull?.trim()
        val target = when {
            !exposeArg.isNullOrBlank() -> exposeArg
            script.exposeName.isNotBlank() -> script.exposeName
            else -> script.name
        }
        return when (entry.scriptRepository().setExposure(script.id, target)) {
            com.pyassist.data.ExposureResult.OK -> McpServer.McpCallResult(
                "已暴露脚本「${script.name}」为命名工具「${toolNameOf(target)}」（下次 tools/list 出现；/call/$target 同生效）"
            )
            com.pyassist.data.ExposureResult.INVALID -> McpServer.McpCallResult(
                "exposeName 非法：仅允许字母/数字/._-，当前: $target", isError = true
            )
            com.pyassist.data.ExposureResult.CONFLICT -> McpServer.McpCallResult(
                "exposeName「$target」已被其他脚本占用，换一个试试", isError = true
            )
        }
    }

    // ─── 场景模式（SceneExecutor：动作顺序执行、单动作失败不中断） ───

    /** list_scenes：全量场景（id/名称/图标/动作数）。 */
    private suspend fun listScenes(appCtx: Context): McpServer.McpCallResult {
        val list = ep(appCtx).sceneDao().getAll()
        if (list.isEmpty()) return McpServer.McpCallResult("（无场景）")
        val obj = buildJsonObject {
            put("count", list.size)
            putJsonArray("scenes") {
                list.forEach { s ->
                    add(buildJsonObject {
                        put("id", s.id)
                        put("name", s.name)
                        if (s.icon.isNotBlank()) put("icon", s.icon)
                        put("actionCount", com.pyassist.scene.SceneAction.parseList(s.actionsJson).size)
                    })
                }
            }
        }
        return McpServer.McpCallResult(obj.toString(), structured = obj)
    }

    /** run_scene：同步执行（整体预算与工具等待上限一致 120s），逐动作结果 + 整体 ok。 */
    private suspend fun runScene(appCtx: Context, args: JsonObject): McpServer.McpCallResult {
        val id = args["id"]?.jsonPrimitive?.longOrNull
            ?: args["id"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            ?: return McpServer.McpCallResult("参数错误：id 必填且为整数", isError = true)
        val r = ep(appCtx).sceneExecutor().runScene(id, WAIT_TIMEOUT_MS)
            ?: return McpServer.McpCallResult("场景不存在: id=$id（先用 list_scenes 看有哪些）", isError = true)
        val text = buildString {
            append("场景「${r.sceneName}」").append(if (r.ok) "全部成功" else "存在失败")
                .append("（${r.durationMs}ms）：\n")
            r.results.forEachIndexed { i, o ->
                append("${i + 1}. [${o.type}] ${if (o.ok) "✓" else "✗"} ${o.detail}\n")
            }
        }.trimEnd()
        val structured = buildJsonObject {
            put("ok", r.ok)
            put("scene", r.sceneName)
            put("durationMs", r.durationMs)
            putJsonArray("results") {
                r.results.forEach { o ->
                    add(buildJsonObject {
                        put("type", o.type)
                        put("ok", o.ok)
                        put("detail", o.detail)
                    })
                }
            }
        }
        return McpServer.McpCallResult(text, isError = !r.ok, structured = structured)
    }

    // ─── 面板卡执行（镜像小组件 ⚡执行链路：PanelCardWidgetProvider.runCard 同语义） ───

    /**
     * run_panel_card：参数校验后委托 [runPanelCardCore]，把结构化产物包成 McpCallResult
     * （超时转轮询引导、产物链接、formatRunlog 文本均保持原契约）。
     */
    private suspend fun runPanelCard(appCtx: Context, args: JsonObject): McpServer.McpCallResult {
        val q = args["panel"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val cardQ = args["card"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (q.isEmpty() || cardQ.isEmpty()) {
            return McpServer.McpCallResult("参数错误：panel 与 card 均必填", isError = true)
        }
        val r = runPanelCardCore(appCtx, q, cardQ, "mcp", WAIT_TIMEOUT_MS)
        val log = r.log ?: return McpServer.McpCallResult(r.detail, isError = true)
        val head = buildString {
            append("面板「${r.panelName}」卡「${r.cardLabel.ifBlank { r.cardId }}」")
            if (r.toggledTo != null) append("已切换为 ${if (PanelState.isOn(r.toggledTo)) "开" else "关"}。")
            append('\n')
        }
        val structured = buildJsonObject {
            put("panel", r.panelId)
            put("card", r.cardId)
            put("status", r.status)
            put("logId", r.logId)
            r.toggledTo?.let { put("value", it) }
            if (log.finishedAt > 0) put("durationMs", log.finishedAt - log.startedAt)
        }
        if (r.status == "RUNNING") {
            return McpServer.McpCallResult(
                head + formatRunlog(appCtx, log) + "\n提示: 同步等待超时（>120s），脚本仍在运行——" +
                    "用 read_runlog(logId=${r.logId}) 轮询终态，要中止用 stop_execution",
                structured = structured
            )
        }
        return McpServer.McpCallResult(
            head + formatRunlog(appCtx, log),
            isError = r.status != "SUCCESS",
            structured = structured,
            links = artifactLinks(appCtx, log.id)
        )
    }

    /** 面板卡执行产物（run_panel_card 核心逻辑的结构化结果；MCP 工具与场景执行器共用）。 */
    internal data class PanelCardRun(
        val ok: Boolean,                 // 脚本落定且 SUCCESS（未发起执行/失败=false）
        val detail: String,              // 人读摘要（错误原因/切换结果/超时提示）
        val status: String = "",         // run_logs 终态；未发起执行为空串
        val logId: Long = 0L,
        val log: com.pyassist.data.db.RunLogEntity? = null,
        val toggledTo: String? = null,   // toggle 卡取反后的值；非 toggle/未执行为 null
        val panelId: String = "",
        val panelName: String = "",
        val cardId: String = "",
        val cardLabel: String = ""
    )

    /**
     * run_panel_card 核心（MCP 工具与场景执行器 SceneExecutor 共用）：定位面板卡（id 或 label）→
     * 仅 toggle/action 且绑脚本可执行；toggle 按当前状态取反、extras 回写 binding 并乐观落盘
     * （PanelStateMerge 与面板页/panel.py 同锁）；执行走 ExecutionBus.startExecutionWithPath，
     * 轮询 DAO 等终态（上限 timeoutMs；协程取消联动 stopExecution）。
     */
    internal suspend fun runPanelCardCore(
        appCtx: Context,
        q: String,
        cardQ: String,
        triggerType: String,
        timeoutMs: Long
    ): PanelCardRun {
        val entry = ep(appCtx)
        val repo = entry.scriptRepository()
        val panels = PanelDirs.scan(appCtx)
        val hit = panels.firstOrNull { (_, _, f) -> f.parentFile?.name == q }
            ?: panels.firstOrNull { (n, _, _) -> n == q }
            ?: return PanelCardRun(false, "面板不存在: $q（先用 list_panels 看有哪些）")
        val panelFile = hit.third
        val panelDir = panelFile.parentFile
            ?: return PanelCardRun(false, "面板目录解析失败")
        val panelId = panelDir.name
        val cards = PanelStore.load(panelFile).sections.flatMap { it.cards }.mapNotNull { it.card }
        val card = cards.firstOrNull { it.id == cardQ || it.label == cardQ }
            ?: return PanelCardRun(false,
                "卡片不存在: $cardQ。该面板可执行卡（toggle/action 且绑脚本）: " +
                    (cards.filter {
                        (it is ToggleCard2 && it.script.isNotBlank()) || (it is ActionCard2 && it.script.isNotBlank())
                    }.joinToString("、") { "${it.id}（${it.label}）" }.ifBlank { "无" }))
        val script = when (card) {
            is ToggleCard2 -> card.script
            is ActionCard2 -> card.script
            else -> ""
        }
        val fixed = when (card) {
            is ToggleCard2 -> card.fixed
            is ActionCard2 -> card.fixed
            else -> null
        }
        if (script.isBlank() || fixed == null) {
            return PanelCardRun(false, "卡「${card.label.ifBlank { card.id }}」未绑定脚本，不可执行")
        }
        // 解析脚本引用：本地文件名 / @uuid 库引用 / 裸名兜底（与面板页/小组件同一套 PanelScripts.resolve）
        val resolved = PanelScripts.resolve(repo, panelDir.absolutePath, script)
        if (!resolved.file.exists()) {
            return PanelCardRun(false, "脚本不存在: $script")
        }
        val stateDir = File(appCtx.filesDir, "panel_state").apply { mkdirs() }
        // 面板上下文 extras：脚本内 pyassist.panel.set 依赖 __panel_id / __panel_state_dir
        val extras = fixed.toMutableMap()
        extras["trigger"] = triggerType
        extras["__panel_id"] = panelId
        extras["__panel_state_dir"] = stateDir.absolutePath
        var toggledTo: String? = null
        if (card is ToggleCard2) {
            val pk = PanelState.primaryKey(card)
            val cur = readPanelValues(stateDir, panelId)[pk]
            val newVal = (!PanelState.isOn(cur)).toString()
            if (card.binding.isNotBlank()) extras[card.binding] = newVal
            PanelStateMerge.mergeValues(stateDir, panelId, mapOf(pk to newVal))  // 乐观落盘
            toggledTo = newVal
        }
        if (resolved.entityName.isNotBlank()) extras["__display_name"] = resolved.entityName
        if (resolved.entityId > 0) repo.incrementRunCount(resolved.entityId)
        val bus = entry.executionBus()
        val logId = bus.startExecutionWithPath(
            scriptId = resolved.entityId, customScriptPath = resolved.file.absolutePath,
            displayName = card.label.ifBlank { resolved.entityName.ifBlank { resolved.file.nameWithoutExtension } },
            triggerType = triggerType, extras = extras
        )
        // 轮询 DAO 等终态；调用方协程取消联动 kill（与 fireScriptAndWait 同策略）
        val deadline = System.currentTimeMillis() + timeoutMs
        var log = entry.runLogDao().getById(logId)
        try {
            while (log != null && log.status == "RUNNING" && System.currentTimeMillis() < deadline) {
                delay(POLL_MS)
                log = entry.runLogDao().getById(logId)
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            runCatching { entry.executionBus().stopExecution(logId) }
            throw ce
        }
        if (log == null) return PanelCardRun(false, "运行记录缺失: logId=$logId", logId = logId)
        val cardLabel = card.label.ifBlank { card.id }
        val detail = when {
            log.status == "RUNNING" ->
                "面板「${hit.first}」卡「$cardLabel」等待超时（>${timeoutMs / 1000}s），仍在运行 logId=$logId"
            toggledTo != null ->
                "面板「${hit.first}」卡「$cardLabel」已切换为 ${if (PanelState.isOn(toggledTo)) "开" else "关"}（${log.status}）"
            else -> "面板「${hit.first}」卡「$cardLabel」→ ${log.status}"
        }
        return PanelCardRun(
            ok = log.status == "SUCCESS", detail = detail, status = log.status, logId = logId,
            log = log, toggledTo = toggledTo,
            panelId = panelId, panelName = hit.first, cardId = card.id, cardLabel = cardLabel
        )
    }

    /** 读 panel_state/{panelId}.json 的 values（半截写入解析失败按无状态降级，与小组件同语义）。 */
    private fun readPanelValues(stateDir: File, panelId: String): Map<String, String> = runCatching {
        val f = File(stateDir, "$panelId.json")
        if (!f.exists()) return@runCatching emptyMap()
        (Json.parseToJsonElement(f.readText()).jsonObject["values"] as? JsonObject)
            ?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }
            ?.toMap() ?: emptyMap()
    }.getOrDefault(emptyMap())

    /** cron 宽松校验：5 段表达式（段内合法性由 ScheduleCoordinator/NextRunCalculator 处理，非法时排程清 0 不炸）。 */
    internal fun validateCron5(cron: String): Boolean =
        cron.trim().split(Regex("\\s+")).size == 5

    // ─── 动态工具（已暴露脚本） ───

    private suspend fun runExposedScript(appCtx: Context, name: String, args: JsonObject): McpServer.McpCallResult {
        val entry = ep(appCtx)
        val script = entry.scriptDao().getExposed().firstOrNull { toolNameOf(it.exposeName) == name }
            ?: return McpServer.McpCallResult("工具不再存在（脚本可能已取消暴露）: $name", isError = true)
        // 参数全字符串化（extras 语义不变：脚本侧自行 int()/float()），固定键对齐 /call
        val extras = mutableMapOf<String, String>()
        args.forEach { (k, v) ->
            extras[k] = (v as? JsonPrimitive)?.content ?: v.toString()
        }
        extras["call"] = script.exposeName
        extras[TriggerManager.KEY_TRIGGER] = "mcp"
        return fireScriptAndWait(appCtx, script.id, extras)
    }

    /** fire + 轮询等终态（≤120s）+ 客户端断开联动 kill（runExposedScript/runScript 共用）。 */
    private suspend fun fireScriptAndWait(appCtx: Context, scriptId: Long, extras: Map<String, String>): McpServer.McpCallResult {
        val entry = ep(appCtx)
        val logId = entry.triggerManager().fire(appCtx, scriptId, "mcp", extras)

        // 轮询 DAO 等终态（与 8765 /call wait 同策略；不订阅 SharedFlow 防竞态丢事件）
        val deadline = System.currentTimeMillis() + WAIT_TIMEOUT_MS
        var log = entry.runLogDao().getById(logId)
        try {
            while (log != null && log.status == "RUNNING" && System.currentTimeMillis() < deadline) {
                delay(POLL_MS)
                log = entry.runLogDao().getById(logId)
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            // MCP cancellation：客户端断开连接（Ktor 取消请求协程）→ 杀掉脚本，不死等 120s
            runCatching { entry.executionBus().stopExecution(logId) }
            throw ce
        }
        if (log == null) return McpServer.McpCallResult("运行记录缺失: logId=$logId", isError = true)
        if (log.status == "RUNNING") {
            // 同步等待超时：不判失败（脚本可能本来就要跑很久），转轮询引导，与 wait=false 殊途同归
            return McpServer.McpCallResult(
                formatRunlog(appCtx, log) + "\n提示: 同步等待超时（>120s），脚本仍在运行——" +
                    "用 read_runlog(logId=$logId) 轮询终态，要中止用 stop_execution",
                structured = runStructured(log)
            )
        }
        return McpServer.McpCallResult(
            formatRunlog(appCtx, log),
            isError = log.status != "SUCCESS",
            structured = runStructured(log),
            links = artifactLinks(appCtx, log.id)
        )
    }

    /** stop_execution：脚本运行按 logId 中止（ExecutionBus 现成能力；终态运行直接回现状不报错）。 */
    private suspend fun stopExecution(appCtx: Context, args: JsonObject): McpServer.McpCallResult {
        val logId = args["logId"]?.jsonPrimitive?.longOrNull
            ?: args["logId"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            ?: return McpServer.McpCallResult("参数错误：logId 必填且为整数", isError = true)
        val entry = ep(appCtx)
        val log = entry.runLogDao().getById(logId)
            ?: return McpServer.McpCallResult("运行记录不存在: logId=$logId", isError = true)
        if (log.status != "RUNNING") {
            return McpServer.McpCallResult(
                "该运行已处终态（${log.status}），无需停止",
                structured = buildJsonObject { put("logId", logId); put("status", log.status) }
            )
        }
        entry.executionBus().stopExecution(logId)
        return McpServer.McpCallResult(
            "已发送停止指令（logId=$logId），状态稍后转为 KILLED，可用 read_runlog 确认",
            structured = buildJsonObject { put("logId", logId); put("stopRequested", true) }
        )
    }

    /** 脚本运行记录 → structuredContent（终态才带 durationMs）。 */
    private fun runStructured(log: com.pyassist.data.db.RunLogEntity): JsonObject = buildJsonObject {
        put("status", log.status)
        put("logId", log.id)
        if (log.finishedAt > 0) put("durationMs", log.finishedAt - log.startedAt)
    }

    /** 运行结果文本：状态 + 输出尾部 + result_text（≤4KB）+ 产物路径清单（不内联 base64）。 */
    private fun formatRunlog(appCtx: Context, log: com.pyassist.data.db.RunLogEntity): String {
        val sb = StringBuilder()
        sb.append("status: ").append(log.status).append('\n')
        sb.append("logId: ").append(log.id).append('\n')
        val out = log.output.takeLast(MAX_OUTPUT_CHARS).trimEnd()
        if (out.isNotEmpty()) sb.append("输出（尾部）:\n").append(out).append('\n')
        val dir = com.pyassist.data.ArtifactRoots.resolveDir(
            appCtx.filesDir, com.pyassist.data.WorkspaceManager.rootOf(appCtx), log.id
        ) ?: return sb.toString().trimEnd()
        val files = dir.listFiles()?.filter { it.isFile }.orEmpty()
        files.firstOrNull { it.name == "_result.txt" }?.let { f ->
            val text = f.readText(Charsets.UTF_8).take(MAX_RESULT_TEXT_CHARS).trimEnd()
            if (text.isNotEmpty()) sb.append("结果:\n").append(text).append('\n')
        }
        val artifacts = files.filter { it.name != "_result.txt" }
        if (artifacts.isNotEmpty()) {
            sb.append("产物（resource_link 附后，resources/read 直接读；>1MB 大文件走 /api/files/download?path=）:\n")
            artifacts.forEach { f ->
                val mime = URLConnection.guessContentTypeFromName(f.name) ?: "application/octet-stream"
                sb.append("- outbox/${log.id}/${f.name} ($mime, ${f.length()}B)\n")
            }
        }
        return sb.toString().trimEnd()
    }

    // ─── 向量记忆库工具（zvec 多空间：直接走 VectorDbApi 文本级 API，不过 :py 进程） ───

    /** 空间名校验（与 VectorDbApi 写入侧同一白名单，防 zvec filter 注入）。 */
    private fun validSpace(s: String?): Boolean = !s.isNullOrBlank() && VectorDbQuota.isValidSpace(s)

    private fun vdbListSpaces(appCtx: Context): McpServer.McpCallResult {
        val api = VectorDbApi(appCtx)
        val info = org.json.JSONObject(api.engineInfo())
        if (!info.optBoolean("effective")) {
            return McpServer.McpCallResult(
                "向量引擎不可用（native=${info.optBoolean("native")}，被禁用=${info.optBoolean("disabled")}）", isError = true
            )
        }
        val arr = org.json.JSONArray(api.spaceList())
        val out = buildJsonObject {
            putJsonArray("spaces") {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(buildJsonObject {
                        put("space", o.getString("space"))
                        put("count", o.getLong("count"))
                        put("maxEntries", o.getInt("maxEntries"))
                        put("policy", o.getString("policy"))
                    })
                }
            }
        }
        return McpServer.McpCallResult(out.toString(), structured = out)
    }

    private fun vdbSearch(appCtx: Context, args: JsonObject): McpServer.McpCallResult {
        val q = args["query"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (q.isEmpty()) return McpServer.McpCallResult("参数错误：query 必填且非空", isError = true)
        val space = args["space"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: "agent"
        if (!validSpace(space)) return McpServer.McpCallResult("参数错误：非法空间名 $space", isError = true)
        val topk = (args["topk"]?.jsonPrimitive?.longOrNull ?: 5L).toInt().coerceIn(1, 20)
        val arr = runCatching { org.json.JSONArray(VectorDbApi(appCtx).recallText(q, space, topk)) }
            .getOrElse { return McpServer.McpCallResult("检索失败：${it.message}", isError = true) }
        if (arr.length() == 0) return McpServer.McpCallResult("（无相关条目）")
        return vdbItemsResult(arr)
    }

    private fun vdbScan(appCtx: Context, args: JsonObject): McpServer.McpCallResult {
        val space = args["space"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (!validSpace(space)) return McpServer.McpCallResult("参数错误：space 必填且为合法空间名", isError = true)
        val kind = args["kind"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val search = args["search"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val limit = (args["limit"]?.jsonPrimitive?.longOrNull ?: 20L).toInt().coerceIn(1, 100)
        val arr = runCatching { org.json.JSONArray(VectorDbApi(appCtx).scan(space, kind, search, limit)) }
            .getOrElse { return McpServer.McpCallResult("浏览失败：${it.message}", isError = true) }
        if (arr.length() == 0) return McpServer.McpCallResult("（空间 $space 无匹配条目）")
        return vdbItemsResult(arr)
    }

    /** search/scan 共用的条目整形：pk/score(可缺)/kind/content/meta/hits/updated_at。 */
    private fun vdbItemsResult(arr: org.json.JSONArray): McpServer.McpCallResult {
        val out = buildJsonObject {
            put("count", arr.length())
            putJsonArray("items") {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(buildJsonObject {
                        put("pk", o.getString("pk"))
                        if (o.has("score")) put("score", o.getDouble("score"))
                        put("kind", o.optString("kind"))
                        put("content", o.optString("content"))
                        val meta = o.opt("meta")
                        if (meta != null && meta.toString() != "{}") put("meta", meta.toString())
                        if (o.has("hits")) put("hits", o.getLong("hits"))
                        if (o.has("updated_at")) put("updated_at", o.getLong("updated_at"))
                    })
                }
            }
        }
        return McpServer.McpCallResult(out.toString(), structured = out)
    }

    private fun vdbRemember(appCtx: Context, args: JsonObject): McpServer.McpCallResult {
        val space = args["space"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (!validSpace(space)) return McpServer.McpCallResult("参数错误：space 必填且为合法空间名", isError = true)
        val content = args["content"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (content.isEmpty()) return McpServer.McpCallResult("参数错误：content 必填且非空", isError = true)
        val kind = args["kind"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: "knowledge"
        val source = args["source"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: "mcp"
        val meta = args["meta"]?.jsonPrimitive?.contentOrNull
        // 来源标记：meta.source 统一落（调用方显式传的 meta.source 优先，缺省补本通道来源）
        val metaWithSource = runCatching {
            val o = if (meta.isNullOrBlank()) org.json.JSONObject() else org.json.JSONObject(meta)
            if (!o.has("source")) o.put("source", source)
            o.toString()
        }.getOrElse {
            return McpServer.McpCallResult("参数错误：meta 必须是 JSON 对象字符串", isError = true)
        }
        val r = runCatching { org.json.JSONObject(VectorDbApi(appCtx).rememberText(space, kind, content, metaWithSource)) }
            .getOrElse { return McpServer.McpCallResult("写入失败：${it.message}", isError = true) }
        return if (r.optString("status") == "ok") {
            McpServer.McpCallResult("已写入空间 $space（pk=${r.optString("pk")}）")
        } else {
            McpServer.McpCallResult("空间 $space 配额已满（策略 reject），未写入", isError = true)
        }
    }

    private fun vdbForget(appCtx: Context, args: JsonObject): McpServer.McpCallResult {
        val space = args["space"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (!validSpace(space)) return McpServer.McpCallResult("参数错误：space 必填且为合法空间名", isError = true)
        val raw = args["pks"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (raw.isEmpty()) return McpServer.McpCallResult("参数错误：pks 必填", isError = true)
        val pksJson = if (raw.startsWith("[")) raw else org.json.JSONArray().put(raw).toString()
        val n = runCatching { VectorDbApi(appCtx).forget(pksJson, space) }
            .getOrElse { return McpServer.McpCallResult("删除失败：${it.message}", isError = true) }
        return McpServer.McpCallResult("已删除 $n 条（空间 $space）")
    }

    // ─── 任务面（run_task：机内 agent 无头执行自然语言任务，复用 internal:assistant 通道） ───

    /** agent 任务超时（与语音助手一致：30 分钟——assistant 自身的上限也是它）。 */
    private const val TASK_TIMEOUT_MS = 30 * 60 * 1000L

    /**
     * run_task 工具白名单（与 skill 白名单同语义：名单内预授权不弹窗，名单外 agent 调用被拒并收到说明）。
     * 覆盖 查询/执行/生成/记忆 生产面；排除 跨设备执行/远程文件/删除/视觉操作 高危面。
     */
    private val TASK_TOOLS = listOf(
        "think", "update_plan", "get_time", "device_status", "api_lookup",
        "list_scripts", "get_script", "list_triggers", "list_workflows", "list_nodes",
        "list_panels", "get_panel_state", "list_webapps", "read_webapp_file",
        "list_sessions", "read_session", "read_skill",
        "list_data_spaces", "query_data", "data_stats",
        "memory_search", "memory_stats", "memory_save",
        "vdb_list_spaces", "vdb_search", "vdb_scan", "vdb_save",
        "list_devices", "check_device", "device_capabilities", "list_packages",
        "run_script", "run_workflow", "run_panel_card", "run_webapp_script", "verify_webapp",
        "ensure_imports", "install_package",
        "create_script", "update_script", "create_skill",
        "create_trigger", "create_agent_trigger", "toggle_trigger",
        "set_panel_state", "create_webapp", "write_webapp_file", "scaffold_webapp", "patch_webapp_file",
        "goal_create", "goal_list", "goal_update", "goal_archive",
        "notify", "submit_proposal"
    )

    private suspend fun runTask(appCtx: Context, args: JsonObject): McpServer.McpCallResult {
        val task = args["task"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (task.isEmpty()) return McpServer.McpCallResult("参数错误：task 必填且非空", isError = true)
        val entry = ep(appCtx)
        // 机内 agent 引擎配置（与语音助手同一份 voice_wake prefs：用户配置的 OpenAI 兼容端点/Ollama 生效，
        // 不落内置 MiMo 缺省——否则未配置/已失效端点上任务必败）
        val voiceConfig = VoiceWakeService.assistantConfigJson(appCtx, silent = true)
        val extras = mapOf(
            TriggerManager.KEY_TRIGGER to "mcp",
            "voice_command" to task,
            "force_agent" to "1",
            "skill_name" to "MCP 任务",
            "skill_tools" to org.json.JSONArray(TASK_TOOLS).toString(),
            "voice_config" to voiceConfig
        )
        val logId = entry.executionBus().startExecutionWithPath(
            0L, "internal:assistant", "MCP 任务", "mcp", extras, timeoutMs = TASK_TIMEOUT_MS
        )
        val wait = (args["wait"] as? JsonPrimitive)?.contentOrNull?.lowercase() != "false"
        if (!wait) {
            return McpServer.McpCallResult(
                "已后台启动任务（logId=$logId）。用 read_runlog(logId=$logId) 轮询终态" +
                    "（输出里 __PA__ 的 say 行为最终报告），要中止用 stop_execution",
                structured = buildJsonObject { put("status", "RUNNING"); put("logId", logId) }
            )
        }
        // 轮询 DAO 等终态（与 fireScriptAndWait 同策略；客户端断开联动停止任务）
        val deadline = System.currentTimeMillis() + WAIT_TIMEOUT_MS
        var log = entry.runLogDao().getById(logId)
        try {
            while (log != null && log.status == "RUNNING" && System.currentTimeMillis() < deadline) {
                delay(POLL_MS)
                log = entry.runLogDao().getById(logId)
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            runCatching { entry.executionBus().stopExecution(logId) }
            throw ce
        }
        if (log == null) return McpServer.McpCallResult("运行记录缺失: logId=$logId", isError = true)
        val report = extractTaskReport(log.output)
        val structured = buildJsonObject {
            put("status", log.status)
            put("logId", log.id)
            report?.let { put("report", it.take(MAX_RESULT_TEXT_CHARS)) }
            if (log.finishedAt > 0) put("durationMs", log.finishedAt - log.startedAt)
        }
        if (log.status == "RUNNING") {
            return McpServer.McpCallResult(
                "任务仍在执行（>120s 未结束）——用 read_runlog(logId=$logId) 轮询终态，要中止用 stop_execution",
                structured = structured
            )
        }
        val text = buildString {
            append("status: ").append(log.status).append('\n')
            append("logId: ").append(log.id).append('\n')
            if (report != null) append("报告:\n").append(report.take(MAX_RESULT_TEXT_CHARS))
            else append("（未解析到最终报告，输出尾部如下）\n").append(log.output.takeLast(2000).trimEnd())
        }
        return McpServer.McpCallResult(text, isError = log.status != "SUCCESS", structured = structured)
    }

    /** 从 internal:assistant 运行输出提取最终报告：最后一行 __PA__{"type":"say"} 的 content（行协议 JSON 自带转义）。 */
    internal fun extractTaskReport(output: String): String? {
        var report: String? = null
        output.lineSequence().forEach { line ->
            val t = line.trim()
            if (t.startsWith("__PA__")) {
                runCatching {
                    val o = Json.parseToJsonElement(t.removePrefix("__PA__")).jsonObject
                    if (o["type"]?.jsonPrimitive?.contentOrNull == "say") {
                        report = o["content"]?.jsonPrimitive?.contentOrNull
                    }
                }
            }
        }
        return report?.takeIf { it.isNotBlank() }
    }

    // ─── create_app：外部 AI 的「建应用」下单入口（run_task 同通道，技能白名单收窄到 WebApp 产线） ───

    /**
     * create_app 工具白名单：仅 WebApp 产线（骨架/写文件/补丁/验收/试跑/读文件/列表 + 思考与计划）。
     * 与 TASK_TOOLS 并存不冲突：run_task 是通用代理人，create_app 是专职产线。
     */
    private val CREATE_APP_TOOLS = listOf(
        "scaffold_webapp", "write_webapp_file", "patch_webapp_file", "verify_webapp",
        "run_webapp_script", "read_webapp_file", "list_webapps",
        "think", "update_plan", "api_lookup", "read_skill"
    )

    /** name → 预期 appId（与 pyext agent scaffold_webapp 同名消毒规则一致；重名时 agent 自行换名，此处仅尽力回填）。 */
    internal fun appIdForName(name: String): String =
        name.trim().replace(Regex("[/\\\\]"), "_").replace("..", "_")

    /** 页名参数解析：JSON 数组字符串优先，逗号分隔兜底；数组形态但不可解析 → 缺省 ["home"]（不拿坏串当页名）。 */
    internal fun parsePagesArg(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return listOf("home")
        val t = raw.trim()
        if (t.startsWith("[") || t.startsWith("{")) {
            val arr = runCatching { Json.parseToJsonElement(t) as? JsonArray }.getOrNull()
                ?: return listOf("home")
            return arr.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
                .filter { it.isNotEmpty() }.ifEmpty { listOf("home") }
        }
        return t.split(',').map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf("home") }
    }

    /** create_app 的任务文本（纯函数，单测直调）：结构化指令钉死产线顺序，实现细节交给机内 agent。 */
    internal fun buildCreateAppTask(name: String, pages: List<String>, description: String): String = buildString {
        append("创建一个名为「").append(name).append("」的手机 WebApp 应用（PyAssist WebApp 2.0 容器：")
        append("可持久使用、可钉桌面、脚本页「应用」标签可见）。\n")
        append("严格按产线执行：\n")
        append("1) scaffold_webapp(name=\"").append(name).append("\", pages=")
        append(kotlinx.serialization.json.JsonArray(pages.map { JsonPrimitive(it) }))
        append(") 搭骨架（同名已存在就换名加序号并继续）；\n")
        append("2) 按需求用 write_webapp_file 逐页填充 src/pages/*.js：UI 一律拼 ui 组件库（import {...} from 'ui'），")
        append("状态走 src/store.js，后端调用收口 src/api.js 的 facade（api.py/api.logic），")
        append("后端脚本进 py/ 并用 run_webapp_script 试跑验证；\n")
        append("3) verify_webapp 带 route 逐页截图验收（不过就修好再验，最多 3 轮）；\n")
        append("4) 全部页面验收通过后交付。\n")
        if (description.isNotBlank()) append("需求描述：").append(description)
        append("\n最终报告必须含：appId、页面清单、每页验收结论。")
    }

    private suspend fun createApp(appCtx: Context, args: JsonObject): McpServer.McpCallResult {
        val name = args["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (name.isEmpty()) return McpServer.McpCallResult("参数错误：name 必填且非空", isError = true)
        val pages = parsePagesArg(args["pages"]?.jsonPrimitive?.contentOrNull)
        val description = args["description"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val entry = ep(appCtx)
        // 与 run_task 同通道（internal:assistant），技能收窄到「WebApp 创作」产线白名单
        val voiceConfig = VoiceWakeService.assistantConfigJson(appCtx, silent = true)
        val extras = mapOf(
            TriggerManager.KEY_TRIGGER to "mcp",
            "voice_command" to buildCreateAppTask(name, pages, description),
            "force_agent" to "1",
            "skill_name" to "WebApp 创作",
            "skill_tools" to org.json.JSONArray(CREATE_APP_TOOLS).toString(),
            "voice_config" to voiceConfig
        )
        val logId = entry.executionBus().startExecutionWithPath(
            0L, "internal:assistant", "创建应用", "mcp", extras, timeoutMs = TASK_TIMEOUT_MS
        )
        val wait = (args["wait"] as? JsonPrimitive)?.contentOrNull?.lowercase() != "false"
        if (!wait) {
            return McpServer.McpCallResult(
                "已后台启动建应用任务（logId=$logId）。用 read_runlog(logId=$logId) 轮询终态" +
                    "（输出里 __PA__ 的 say 行为最终报告），要中止用 stop_execution",
                structured = buildJsonObject { put("status", "RUNNING"); put("logId", logId) }
            )
        }
        val deadline = System.currentTimeMillis() + WAIT_TIMEOUT_MS
        var log = entry.runLogDao().getById(logId)
        try {
            while (log != null && log.status == "RUNNING" && System.currentTimeMillis() < deadline) {
                delay(POLL_MS)
                log = entry.runLogDao().getById(logId)
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            runCatching { entry.executionBus().stopExecution(logId) }
            throw ce
        }
        if (log == null) return McpServer.McpCallResult("运行记录缺失: logId=$logId", isError = true)
        val report = extractTaskReport(log.output)
        // appId 回填：同名消毒目录存在才带（重名换名的场景以报告为准，不猜）
        val expectId = appIdForName(name)
        val appId = if (log.status == "SUCCESS" &&
            java.io.File(com.pyassist.webapp.WebAppStore.rootDir(appCtx), expectId).isDirectory) expectId else null
        val structured = buildJsonObject {
            put("status", log.status)
            put("logId", log.id)
            appId?.let { put("appId", it) }
            report?.let { put("report", it.take(MAX_RESULT_TEXT_CHARS)) }
            if (log.finishedAt > 0) put("durationMs", log.finishedAt - log.startedAt)
        }
        if (log.status == "RUNNING") {
            return McpServer.McpCallResult(
                "建应用任务仍在执行（>120s 未结束）——用 read_runlog(logId=$logId) 轮询终态，要中止用 stop_execution",
                structured = structured
            )
        }
        val text = buildString {
            append("status: ").append(log.status).append('\n')
            append("logId: ").append(log.id).append('\n')
            appId?.let { append("appId: ").append(it).append('\n') }
            if (report != null) append("报告:\n").append(report.take(MAX_RESULT_TEXT_CHARS))
            else append("（未解析到最终报告，输出尾部如下）\n").append(log.output.takeLast(2000).trimEnd())
        }
        return McpServer.McpCallResult(text, isError = log.status != "SUCCESS", structured = structured)
    }

    // ─── inputSchema 构造（kotlinx） ───

    /** 参数表单 schema → JSON Schema object。类型映射：str/enum→string、int→integer、float→number、bool→boolean。 */
    private fun paramsSchema(params: List<ParamSpec>): JsonObject = schema(
        required = params.filter { it.required }.map { it.key }
    ) {
        params.forEach { p ->
            val desc = if (p.placeholder.isNotBlank()) "${p.label}（如：${p.placeholder}）" else p.label
            val base: JsonObject = when (p.type) {
                "int" -> num(desc, integer = true, min = p.min, max = p.max)
                "float" -> num(desc, integer = false, min = p.min, max = p.max)
                "bool" -> bool(desc)
                "enum" -> enumSchema(desc, p.options)
                else -> str(desc)
            }
            prop(p.key, withDefault(base, p))
        }
    }

    /** default 注入：int/float 的字符串默认值转成 JSON 数字（schema 类型自洽）；bool 转 true/false。 */
    private fun withDefault(schema: JsonObject, p: ParamSpec): JsonObject {
        val d = p.default ?: return schema
        val dv: JsonPrimitive = when (p.type) {
            "int", "float" -> d.toDoubleOrNull()?.let { JsonPrimitive(it) } ?: return schema
            "bool" -> d.lowercase().let { if (it == "true" || it == "false") JsonPrimitive(it == "true") else return schema }
            else -> JsonPrimitive(d)
        }
        return buildJsonObject {
            schema.forEach { (k, v) -> put(k, v) }
            put("default", dv)
        }
    }

    private class SchemaBuilder {
        val props = linkedMapOf<String, JsonObject>()
        fun prop(key: String, schema: JsonObject) {
            props[key] = schema
        }
    }

    private fun schema(required: List<String> = emptyList(), block: SchemaBuilder.() -> Unit): JsonObject {
        val b = SchemaBuilder().apply(block)
        return buildJsonObject {
            put("type", "object")
            if (b.props.isNotEmpty()) {
                putJsonObject("properties") { b.props.forEach { (k, v) -> put(k, v) } }
            }
            if (required.isNotEmpty()) putJsonArray("required") { required.forEach { add(JsonPrimitive(it)) } }
        }
    }

    private fun str(desc: String): JsonObject = buildJsonObject {
        put("type", "string")
        if (desc.isNotBlank()) put("description", desc)
    }

    private fun bool(desc: String): JsonObject = buildJsonObject {
        put("type", "boolean")
        if (desc.isNotBlank()) put("description", desc)
    }

    private fun num(desc: String, integer: Boolean, min: Double? = null, max: Double? = null): JsonObject =
        buildJsonObject {
            put("type", if (integer) "integer" else "number")
            if (desc.isNotBlank()) put("description", desc)
            min?.let { put("minimum", it) }
            max?.let { put("maximum", it) }
        }

    private fun enumSchema(desc: String, options: List<String>): JsonObject = buildJsonObject {
        put("type", "string")
        if (desc.isNotBlank()) put("description", desc)
        putJsonArray("enum") { options.forEach { add(JsonPrimitive(it)) } }
    }

    /** 浅层 outputSchema（2025-06-18）：type=object + properties 类型表（足够客户端渲染字段，不追求逐字段约束）。 */
    private fun outSchema(vararg props: Pair<String, String>): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            props.forEach { (k, v) -> putJsonObject(k) { put("type", v) } }
        }
    }

    // ─── MCP 资源（P3：脚本源码/运行日志/面板状态作可挂接上下文） ───

    private const val URI_SCRIPT = "pyassist://script/"
    private const val URI_WORKFLOW = "pyassist://workflow/"
    private const val URI_WEBAPP = "pyassist://webapp/"
    private const val URI_RUNLOG = "pyassist://runlog/"
    private const val URI_PANEL = "pyassist://panel/"
    private const val URI_ARTIFACT = "pyassist://artifact/"
    /** 产物资源内联上限（超出走 HTTP 文件服务下载，不打爆客户端上下文）。 */
    private const val MAX_ARTIFACT_BYTES = 1_048_576L

    /** 资源清单：全部脚本 + 最近 50 条运行日志 + 各面板实时状态。 */
    suspend fun listResources(appCtx: Context): List<McpServer.McpResource> {
        val entry = ep(appCtx)
        val out = mutableListOf<McpServer.McpResource>()
        runCatching {
            entry.scriptRepository().observeAll().first().forEach { s ->
                out += McpServer.McpResource(
                    "$URI_SCRIPT${s.id}", s.name,
                    if (s.description.isNotBlank()) s.description else "Python 脚本源码", "text/x-python"
                )
            }
        }
        runCatching {
            entry.runLogDao().getPage(0, 50).forEach { l ->
                out += McpServer.McpResource(
                    "$URI_RUNLOG${l.id}", "运行日志 #${l.id}（${l.status}）",
                    "scriptId=${l.scriptId} · ${l.triggerType}", "text/plain"
                )
            }
        }
        runCatching {
            PanelDirs.scan(appCtx).forEach { (name, _, f) ->
                val dir = f.parentFile?.name ?: return@forEach
                out += McpServer.McpResource("$URI_PANEL$dir/state", "面板状态：$name", "实时状态键值（JSON）", "application/json")
            }
        }
        // UR 层 P3：工作流图 + WebApp 容器清单入目录（外部 AI 一跳看到全部可挂接资源）
        runCatching {
            entry.workflowDao().observeAll().first().forEach { w ->
                out += McpServer.McpResource(
                    "$URI_WORKFLOW${w.id}", "工作流图：${w.name}",
                    w.description.ifBlank { "工作流编排图（JSON）" }, "application/json"
                )
            }
        }
        runCatching {
            com.pyassist.webapp.WebAppStore.scan(appCtx).forEach { info ->
                out += McpServer.McpResource(
                    "$URI_WEBAPP${info.appId}/manifest", "WebApp：${info.name}",
                    "容器清单（appId=${info.appId}）", "application/json"
                )
            }
        }
        return out
    }

    /** 资源读取：uri 分发；未知 uri 返回 null（协议层映射 -32602）。 */
    suspend fun readResource(appCtx: Context, uri: String): McpServer.McpResourceContent? {
        return when {
            uri.startsWith(URI_SCRIPT) -> {
                val id = uri.removePrefix(URI_SCRIPT).toLongOrNull() ?: return null
                if (ep(appCtx).scriptDao().getById(id) == null) return null
                val content = ep(appCtx).scriptRepository().readContent(id)
                McpServer.McpResourceContent(uri, "text/x-python", content.take(MAX_SCRIPT_CHARS))
            }
            uri.startsWith(URI_RUNLOG) -> {
                val id = uri.removePrefix(URI_RUNLOG).toLongOrNull() ?: return null
                val log = ep(appCtx).runLogDao().getById(id) ?: return null
                McpServer.McpResourceContent(uri, "text/plain", formatRunlog(appCtx, log))
            }
            uri.startsWith(URI_PANEL) && uri.endsWith("/state") -> {
                // 目录名防穿越：含路径分隔符直接拒
                val dir = uri.removePrefix(URI_PANEL).removeSuffix("/state")
                if (dir.isBlank() || '/' in dir || '\\' in dir) return null
                val f = File(appCtx.filesDir, "panel_state/$dir.json")
                if (!f.exists()) return null
                val text = runCatching { f.readText() }.getOrNull() ?: return null
                McpServer.McpResourceContent(uri, "application/json", text)
            }
            uri.startsWith(URI_WORKFLOW) -> {
                val id = uri.removePrefix(URI_WORKFLOW).toLongOrNull() ?: return null
                val w = ep(appCtx).workflowDao().getById(id) ?: return null
                val repo = ep(appCtx).workflowRepository()
                // readResource 本身是挂起点：直接 await（runBlocking 在协程上下文有死锁风险）
                val graph = runCatching { repo.enrichScriptPaths(repo.readGraph(w)) }.getOrElse { w.graphJson }
                McpServer.McpResourceContent(uri, "application/json", graph)
            }
            uri.startsWith(URI_WEBAPP) && uri.endsWith("/manifest") -> {
                val appId = uri.removePrefix(URI_WEBAPP).removeSuffix("/manifest")
                // appId 消毒：仅容器直接子目录名（同 webAppDirIn 纪律），manifest 只读
                if (appId.isBlank() || '/' in appId || '\\' in appId || appId == ".." || appId == ".") return null
                val dir = com.pyassist.webapp.WebAppStore.appDir(appCtx, appId)
                if (!dir.isDirectory) return null
                val mf = java.io.File(dir, "manifest.json")
                if (!mf.isFile) return null
                val text = runCatching { mf.readText() }.getOrNull() ?: return null
                McpServer.McpResourceContent(uri, "application/json", text)
            }
            // pyassist://artifact/{logId}/{fileName}：脚本产物（文本走 text、二进制走 blob base64；>1MB 拒绝内联）
            uri.startsWith(URI_ARTIFACT) -> {
                val rest = uri.removePrefix(URI_ARTIFACT)
                val logId = rest.substringBefore('/').toLongOrNull() ?: return null
                val name = rest.substringAfter('/', "")
                // 文件名防穿越：禁止分隔符与 ..（只允许单段文件名）
                if (name.isBlank() || '/' in name || '\\' in name || name == ".." || name == ".") return null
                val f = com.pyassist.data.ArtifactRoots.resolveFile(
                    appCtx.filesDir, com.pyassist.data.WorkspaceManager.rootOf(appCtx), logId, name
                ) ?: return null
                val mime = URLConnection.guessContentTypeFromName(name) ?: "application/octet-stream"
                if (f.length() > MAX_ARTIFACT_BYTES) {
                    return McpServer.McpResourceContent(
                        uri, "text/plain",
                        "产物过大（${f.length()}B > 1MB），不经 MCP 内联——走 HTTP 文件服务 /api/files/download?path=outbox/$logId/$name 下载"
                    )
                }
                val isText = mime.startsWith("text/") ||
                    name.substringAfterLast('.', "").lowercase() in listOf("json", "csv", "log", "md", "py", "txt", "xml", "yaml", "yml")
                if (isText) {
                    McpServer.McpResourceContent(uri, mime, f.readText(Charsets.UTF_8))
                } else {
                    McpServer.McpResourceContent(
                        uri, mime,
                        blob = android.util.Base64.encodeToString(f.readBytes(), android.util.Base64.NO_WRAP)
                    )
                }
            }
            else -> null
        }
    }

    // ─── prompts（内置提示词模板：客户端一键载入，教 AI 正确使用本服务；内容同步 pyassist-scripting 技能） ───

    private val PROMPTS = listOf(
        McpServer.McpPrompt(
            "pyassist_onboarding", "PyAssist 设备上手引导：先看什么、怎么调工具、长任务怎么跑",
            listOf(McpServer.McpPromptArg("task", "可选：想用这台设备做什么（一句话），引导会针对性收尾"))
        ),
        McpServer.McpPrompt("pyassist_script_guide", "PyAssist 脚本编写要点：运行环境、pyassist/pyext API、产物回传、调试")
    )

    fun listPrompts(): List<McpServer.McpPrompt> = PROMPTS

    /** prompts/get 渲染：单条 user 消息文本。 */
    fun getPrompt(name: String, args: JsonObject): McpServer.McpPromptResult? = when (name) {
        "pyassist_onboarding" -> {
            val task = args["task"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val text = buildString {
                append("你已通过 MCP 接入一台 Android 手机上的 PyAssist 自动化服务。先摸清家底再动手：\n")
                append("1. device_status 看设备状态；list_scripts 看已有脚本；read_script 读源码；")
                append("list_panels + get_panel_state 看控制面板；list_triggers 看触发器；list_workflows 看工作流。\n")
                append("2. 工具表里的自定义名字工具 = 用户「对外暴露」的脚本，按其描述与参数 schema 直接调用。\n")
                append("3. 执行：run_workflow 跑工作流、run_panel_card 按面板卡（toggle 自动取反）、run_script 即席跑任意脚本（需管理权限）。\n")
                append("   任务面：run_task 把手机当代理人——一句自然语言任务，机内 agent 自主规划执行并回报告（需管理权限；白名单外危险动作会被拒）。\n")
                append("   默认同步等终态 ≤120s，但脚本本身上限 5 分钟——长任务传 wait=false 立即拿 logId/runId，")
                append("再用 read_runlog / read_workflow_run 轮询，stop_execution 中止跑飞的脚本。\n")
                append("4. 写入类操作（write_script/delete_script/set_expose/触发器增删启停）只在用户开了「MCP 管理权限」后出现；")
                append("列表里没有就提示用户去 设置→互联 开启。\n")
                append("5. 脚本产物（result.file/image 登记的文件）以 resource_link 附在执行结果里，resources/read 直接取回。\n")
                append("6. notify 发系统通知是播报结论最直接的方式；emit_event 可向事件总线注入 topic 唤起订阅脚本。\n")
                append("7. 向量记忆库（zvec 多空间知识库）：vdb_list_spaces 看全部空间；vdb_search 语义检索（知识点/资料/沉淀知识类问答先查 shared:exam 等共享知识库）；")
                append("vdb_scan 浏览空间条目；vdb_remember 写入、vdb_forget 删除（写入类需「MCP 管理权限」）。")
                if (task.isNotEmpty()) append("\n本次目标：").append(task).append("。先做只读探查（第 1 条）再规划执行，写入操作前先向用户确认。")
            }
            McpServer.McpPromptResult("PyAssist 设备上手引导", text)
        }
        "pyassist_script_guide" -> McpServer.McpPromptResult(
            "PyAssist 脚本编写要点",
            "为 PyAssist（Android 手机，Chaquopy CPython 3.11）写脚本的要点：\n" +
                "1. 环境：脚本在独立后台进程执行，无终端无交互（禁 input()）；print/traceback 进运行日志；单次上限 5 分钟（TIMEOUT 强杀），循环必须能自退。\n" +
                "2. 路径：相对路径读写 App workspace 私有目录（持久化）；不要写 /sdcard 等绝对路径。\n" +
                "3. 触发上下文：from pyassist import intent_extra；intent_extra()[\"trigger\"] 标识来源（mcp/schedule/event/panel_widget/...），被触发的脚本先校验来源再干活。\n" +
                "4. 参数：extras 全字符串，自行 int()/float()；头部 `# @param key 类型 label=... [default=][required][options=][min=][max=]` 声明后调用方有表单/schema。\n" +
                "5. 能力：notify/toast/clipboard/tts/voice.speak 播报；accessibility 读屏点击；pyext 高阶库（store/logx/http/a11y/popup/media/bt/remote 多设备）；网络用 requests 且必加 timeout。\n" +
                "6. 产物：from pyassist import result；result.text(\"≤4KB\")/result.file(\"report.csv\")/result.image(\"plot.png\")——调用方经 resource_link 取回。\n" +
                "7. 调试：run_script 即席跑，看 isError + 输出尾部 + 完整 traceback；read_runlog 复查历史。\n" +
                "写完用 write_script 落库（自动版本快照可回滚），需定时就 add_cron_trigger（cron 5 段，如 0 9 * * *）。"
        )
        else -> null
    }

    /** resources/templates/list：URI 模板声明（客户端据此构造资源地址/自动补全）。 */
    fun listResourceTemplates(): List<McpServer.McpResourceTemplate> = listOf(
        McpServer.McpResourceTemplate("$URI_SCRIPT{id}", "脚本源码", "按脚本 id 读源码（超 2 万字符截断）", "text/x-python"),
        McpServer.McpResourceTemplate("$URI_RUNLOG{logId}", "运行记录", "按 logId 读一次运行的终态与输出尾部", "text/plain"),
        McpServer.McpResourceTemplate("$URI_PANEL{dir}/state", "面板状态", "面板实时状态键值（JSON）", "application/json"),
        McpServer.McpResourceTemplate("$URI_ARTIFACT{logId}/{file}", "脚本产物", "执行产物文件（≤1MB 内联：文本走 text、二进制走 blob）", "application/octet-stream")
    )

    /** 产物文件 → resource_link 列表（附在执行结果里；_result.txt 是文本结果不是产物，排除）。 */
    private fun artifactLinks(appCtx: Context, logId: Long): List<McpServer.McpResourceLink> {
        val dir = com.pyassist.data.ArtifactRoots.resolveDir(
            appCtx.filesDir, com.pyassist.data.WorkspaceManager.rootOf(appCtx), logId
        ) ?: return emptyList()
        return dir.listFiles()?.filter { it.isFile && it.name != "_result.txt" }?.map { f ->
            McpServer.McpResourceLink(
                uri = "$URI_ARTIFACT$logId/${f.name}",
                name = f.name,
                mimeType = URLConnection.guessContentTypeFromName(f.name) ?: "application/octet-stream",
                description = "产物（${f.length()}B）"
            )
        }.orEmpty()
    }
}
