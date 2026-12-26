package com.pyassist.api

import android.content.Context
import com.pyassist.data.StateStore
import com.pyassist.webide.McpClientStore
import com.pyassist.webide.McpOpsService
import com.pyassist.webide.UbuntuMcpPresets
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * MCP 客户端/托管管理桥（agent mcp_admin 工具组）：暴露给 pyext.mcpc_admin。
 * 调用方向：Python → Kotlin（:py 进程内，经 Chaquopy 直调；线程=Python 执行线程，非主线程）。
 *
 * 进程模型：注册表读写（McpClientStore，文件型）:py 本地直做；托管面（自定义安装/卸载/停止/
 * 托管状态）跨进程经 McpOpsService 触达主进程 UbuntuMcpProxy 单例（端点/进程只归主进程管）。
 * 方法签名只用 String/Int，返回一律 JSON 字符串（{"ok":true,...} / {"ok":false,"error":...}）。
 */
class McpAdminApi(private val ctx: Context) {

    private val flagsFile get() = StateStore.ubuntuMcpFile(ctx)

    private fun flags(): UbuntuMcpPresets.McpFlags =
        UbuntuMcpPresets.parseFlags(
            runCatching {
                StateStore.get(ctx).getJson(StateStore.domainUbuntuMcp(), flagsFile, "{}")
            }.getOrDefault("")
        )

    // ─── 注册表面（外部 URL 类服务；本机托管服务别走这里，走 install 系列） ───

    /** Python→Kotlin：注册外部 MCP 服务（name 唯一键；url 须 http(s)；token 可空）。 */
    fun register(name: String, url: String, token: String): String = rpc {
        val err = McpClientStore.add(
            ctx, McpClientStore.McpRemote(name.trim(), url.trim(), token.trim())
        )
        if (err != null) errorJson(err) else JSONObject().put("name", name.trim())
    }

    /**
     * Python→Kotlin：移除 MCP 服务——托管自定义（ubuntu-<自定义>）全量卸载（进程/端点/登记/标记/自定义项）；
     * 托管预设（ubuntu-<预设>）停止并注销（安装标记保留，管理页可重启）；普通外部服务摘注册表。
     */
    fun remove(name: String): String = rpc {
        val n = name.trim()
        if (n.isEmpty()) return@rpc errorJson("name 不能为空")
        val svc = n.removePrefix("ubuntu-")
        val isHostedName = n.startsWith("ubuntu-")
        when {
            isHostedName && flags().custom.containsKey(svc) -> {
                val r = JSONObject(runBlocking {
                    McpOpsService.call(ctx, McpOpsService.MSG_UNINSTALL, McpOpsService.argsOf(svc))
                })
                if (r.optBoolean("ok")) r.put("note", "托管自定义服务已全量卸载（进程/端点/登记/标记）") else r
            }
            isHostedName && UbuntuMcpPresets.PRESETS.any { it.name == svc } -> {
                val r = JSONObject(runBlocking {
                    McpOpsService.call(ctx, McpOpsService.MSG_STOP, McpOpsService.argsOf(svc))
                })
                if (r.optBoolean("ok")) r.put("note", "预设托管服务已停止并注销（安装标记保留，管理页可重新启动）") else r
            }
            else -> {
                if (McpClientStore.list(ctx).none { it.name == n }) {
                    return@rpc errorJson("服务「$n」不存在（mcp_test/mcp_list 查已登记服务）")
                }
                val err = McpClientStore.remove(ctx, n)
                if (err != null) errorJson(err) else JSONObject().put("note", "已从注册表移除")
            }
        }
    }

    /**
     * Python→Kotlin：注册表清单 + 托管标注（managed=本代理托管中，unmanaged=外部自跑进程，
     * App 重启无人复活——如实标注，别假装能管）+ 注册表损坏标记。
     */
    fun list(): String = rpc {
        val states = runCatching {
            JSONObject(runBlocking {
                McpOpsService.call(ctx, McpOpsService.MSG_MANAGED)
            }).optJSONObject("states")
        }.getOrNull()
        val arr = JSONArray()
        McpClientStore.list(ctx).forEach { s ->
            val state = states?.optString(s.name)?.takeIf { it.isNotBlank() }
            arr.put(JSONObject()
                .put("name", s.name).put("url", s.url).put("enabled", s.enabled)
                .put("managed", state != null)
                .apply { if (state != null) put("state", state) })
        }
        JSONObject().put("servers", arr).put("corrupted", McpClientStore.isCorrupt(ctx))
    }

    /** Python→Kotlin：测试连通（握手 + 工具清单）；单次探测（冷启等待重试由 Python 侧编排）。 */
    fun test(name: String): String = rpc {
        val n = name.trim()
        val srv = McpClientStore.list(ctx).find { it.name == n }
            ?: return@rpc errorJson("服务「$n」不存在（mcp_list 查已登记服务）")
        val handshake = runBlocking { McpClientStore.test(srv) }
        val ok = handshake.startsWith("连接成功")
        val tools = if (ok) runBlocking { McpClientStore.listTools(srv) } else emptyList()
        val arr = JSONArray()
        tools.forEach { t -> arr.put(JSONObject().put("name", t.name).put("description", t.description)) }
        JSONObject().put("ok", ok).put("handshake", handshake).put("tools", arr)
    }

    // ─── 托管面（自定义安装/卸载；跨进程到主进程代理单例） ───

    /** Python→Kotlin：自定义安装第一步（校验+端口分配+自定义项落盘；返回 installCmd 供 :py 侧跑装包）。 */
    fun prepareInstall(name: String, channel: String, pkg: String, startCmd: String, port: Int): String = rpc {
        JSONObject(runBlocking {
            McpOpsService.call(
                ctx, McpOpsService.MSG_PREPARE_INSTALL,
                McpOpsService.installArgs(name.trim(), channel.trim(), pkg.trim(), startCmd.trim(), port)
            )
        })
    }

    /** Python→Kotlin：自定义安装收尾（装包成功后：安装+自启标记、常驻端点、登记注册表）。 */
    fun finishInstall(name: String): String = rpc {
        JSONObject(runBlocking {
            McpOpsService.call(ctx, McpOpsService.MSG_FINISH_INSTALL, McpOpsService.argsOf(name.trim()))
        })
    }

    /**
     * Python→Kotlin：自定义安装全包（主进程跑装包 900s + 标记/端点/登记——输出不过 agent 上下文；
     * 单次桥调用最长 ~15.5 分钟，agent 侧一轮同步等待是设计内行为）。
     */
    fun installFull(name: String): String = rpc {
        JSONObject(runBlocking {
            McpOpsService.call(ctx, McpOpsService.MSG_INSTALL_FULL, McpOpsService.argsOf(name.trim()), 930_000)
        })
    }

    private fun errorJson(msg: String): JSONObject = JSONObject().put("ok", false).put("error", msg)

    /** 统一出口：block 返回的 JSONObject 缺 ok 字段时补 ok=true；异常归一为 ok=false。 */
    private inline fun rpc(block: () -> JSONObject): String = try {
        val o = block()
        if (!o.has("ok")) o.put("ok", true)
        o.toString()
    } catch (t: Throwable) {
        errorJson(t.message ?: t.javaClass.simpleName).toString()
    }
}
