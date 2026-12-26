package com.pyassist.api

import android.content.Context
import android.util.Log
import com.pyassist.data.ServiceSupervisorCore
import com.pyassist.data.ServicesManager
import com.pyassist.data.UbuntuEnvManager
import com.pyassist.data.UpyWorkerManager
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/**
 * Python→Kotlin：常驻服务管家（pyext.services 桥面）——经 ServicesManager 驱动 upy supervisor
 * （svc_* JSON-RPC，127.0.0.1:8899）。调用方是 Python 执行线程（非主线程），runBlocking 同步
 * 阻塞可接受（同 UbuntuApi 先例）。:py 进程无 Hilt，manager 直接构造（唯一依赖是 ApplicationContext）。
 * 全部方法返回 JSON 字符串 {"ok":bool,...}；异常兜底 {"ok":false,"error":...}，不抛给 Python。
 */
class ServicesApi(context: Context) {

    private val env = UbuntuEnvManager(context.applicationContext)
    private val svc = ServicesManager(context.applicationContext, env, UpyWorkerManager(context.applicationContext, env))

    /** Python→Kotlin：管理面是否可用（env 装好 + worker 拉起 + supervisor 角色在位）；err 文案可直接上 UI。 */
    fun ready(): String = try {
        when (val err = runBlocking { svc.ensureReady() }) {
            null -> """{"ok":true}"""
            else -> errJson(err)
        }
    } catch (t: Throwable) {
        Log.e(TAG, "ready 失败", t)
        errJson(t.message ?: t.javaClass.simpleName)
    }

    /** Python→Kotlin：全部服务状态（含 def_error 坏定义）。 */
    fun list(): String = try {
        val arr = org.json.JSONArray()
        runBlocking { svc.listServices() }.forEach { arr.put(infoJson(it)) }
        JSONObject().put("ok", true).put("services", arr).toString()
    } catch (t: Throwable) {
        errJson(t.message ?: t.javaClass.simpleName)
    }

    /** Python→Kotlin：单服务状态详单。 */
    fun status(name: String): String = try {
        val info = runBlocking { svc.listServices() }.firstOrNull { it.name == name }
            ?: return errJson("未知服务「$name」（先 svc_list 核对）")
        JSONObject().put("ok", true).put("service", infoJson(info)).toString()
    } catch (t: Throwable) {
        errJson(t.message ?: t.javaClass.simpleName)
    }

    /** Python→Kotlin：启动服务（幂等；拉起 proot 内长驻进程）。 */
    fun start(name: String): String = action { svc.start(name) }

    /** Python→Kotlin：停止服务（显式停止，不再自动重拉）。 */
    fun stop(name: String): String = action { svc.stop(name) }

    /** Python→Kotlin：重启服务。 */
    fun restart(name: String): String = action { svc.restart(name) }

    /** Python→Kotlin：删除服务（运行中先停；定义文件删除，日志保留）。 */
    fun remove(name: String): String = action { svc.remove(name) }

    /** Python→Kotlin：日志尾 N 行（默认 200，钳 1..1000）。 */
    fun tailLog(name: String, lines: Int): String = try {
        val ls = runBlocking { svc.tailLog(name, lines.coerceIn(1, 1000)) }
        val arr = org.json.JSONArray()
        ls.forEach { arr.put(it) }
        JSONObject().put("ok", true).put("lines", arr).toString()
    } catch (t: Throwable) {
        errJson(t.message ?: t.javaClass.simpleName)
    }

    /** Python→Kotlin：新建/更新服务定义（definition JSON 字符串；同名覆盖，运行中进程不动）。 */
    fun save(defJson: String): String = try {
        val def = ServiceSupervisorCore.parseDef(defJson)
        action { svc.saveService(def) }
    } catch (t: Throwable) {
        errJson("定义非法：${t.message}")
    }

    /** Python→Kotlin：预设模板表（静态常量，不依赖环境就绪；installable=false 的走自定义新建）。 */
    fun presets(): String = try {
        val arr = org.json.JSONArray()
        ServiceSupervisorCore.PRESETS.forEach { p ->
            arr.put(JSONObject()
                .put("id", p.id)
                .put("name", p.name)
                .put("desc", p.desc)
                .put("port", p.port?.let { JSONObject.wrap(it) } ?: JSONObject.NULL)
                .put("installable", p.installCmd != null)
                .put("def", JSONObject(ServiceSupervisorCore.defToJson(p.def))))
        }
        JSONObject().put("ok", true).put("presets", arr).toString()
    } catch (t: Throwable) {
        errJson(t.message ?: t.javaClass.simpleName)
    }

    // ─── 内部 ───

    private fun action(block: suspend () -> String?): String = try {
        when (val err = runBlocking { block() }) {
            null -> """{"ok":true}"""
            else -> errJson(err)
        }
    } catch (t: Throwable) {
        errJson(t.message ?: t.javaClass.simpleName)
    }

    private fun errJson(msg: String): String =
        JSONObject().put("ok", false).put("error", msg).toString()

    private fun infoJson(s: ServicesManager.ServiceInfo): JSONObject = JSONObject()
        .put("name", s.name)
        .put("state", s.state.wire)
        .put("pid", s.pid?.let { JSONObject.wrap(it) } ?: JSONObject.NULL)
        .put("uptime_s", s.uptimeS)
        .put("consecutive_restarts", s.consecutiveRestarts)
        .put("total_restarts", s.totalRestarts)
        .put("last_exit_code", s.lastExitCode?.let { JSONObject.wrap(it) } ?: JSONObject.NULL)
        .put("next_retry_in_s", s.nextRetryInS)
        .put("autostart", s.autostart)
        .put("restart", s.restart)
        .put("host", s.host)
        .put("cmd", s.cmd)
        .put("workdir", s.workdir)
        .put("def_error", s.defError ?: JSONObject.NULL)

    private companion object {
        const val TAG = "ServicesApi"
    }
}
