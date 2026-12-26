package com.pyassist.data

import android.content.Context
import android.content.SharedPreferences
import com.pyassist.trigger.http.HttpTriggerServer
import java.util.UUID

/**
 * 网口凭证与绑定地址 Store（分权多 token 的唯一事实源）：HTTP 触发（8765）/ Web IDE（8766）/
 * MCP（/mcp，与 Web IDE 同 socket）三个网口各自独立 token 与绑定地址开关。
 *
 * 向后兼容（存量已配对客户端/桌面端不断连）：
 * - 迁移：旧共用 token（http_trigger prefs 的 token 键，含首次读取自动生成语义）在首启/惰性读取时
 *   复制到三个未初始化的键位，已存在的键一律不覆盖（幂等）。
 * - 校验顺序：本口 token 优先，落空再试旧共用 token；两路皆空 = 拒绝（fail-closed，须轮换生成 token）。
 * - 旧共用键永不删除，作为全口兜底凭证保留；要全端失效须用 rotateAll（等价旧版「重新生成」语义）。
 */
object NetTokenStore {

    /** 三个网口键位（prefs 键后缀即此 key）。 */
    enum class NetPort(val key: String) {
        HTTP_TRIGGER("http_trigger"),
        WEBIDE("webide"),
        MCP("mcp")
    }

    /** 绑定地址：仅本机回环（默认安全值）/ 局域网全网卡（需用户在设置页显式开启）。 */
    enum class BindAddr(val host: String) {
        LOOPBACK("127.0.0.1"),
        LAN("0.0.0.0")
    }

    private const val PREFS_NAME = "net_auth"
    private const val KEY_TOKEN_PREFIX = "token_" // token_http_trigger / token_webide / token_mcp
    private const val KEY_BIND_PREFIX = "bind_"   // bind_http_trigger / bind_webide / bind_mcp

    /** 网口凭证 SharedPreferences（token_* / bind_* 键）。 */
    fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // ─── token 读写（Android 层） ───

    /**
     * 本口 token；键未初始化时惰性迁移——取旧共用 token 值写入（旧键本身含首次自动生成语义，
     * 故全新安装与升级安装走同一条路径，结果一致：三口 token 初始都等于旧共用值）。
     */
    fun tokenFor(context: Context, port: NetPort): String {
        val p = prefs(context)
        val key = KEY_TOKEN_PREFIX + port.key
        if (p.contains(key)) return p.getString(key, "").orEmpty()
        val legacy = legacyToken(context)
        p.edit().putString(key, legacy).apply()
        return legacy
    }

    /** 设置某口 token（空串 = 该口无有效凭证，fail-closed 拒绝访问，需 rotate 重新生成）。 */
    fun setToken(context: Context, port: NetPort, token: String) {
        prefs(context).edit().putString(KEY_TOKEN_PREFIX + port.key, token).apply()
    }

    /** 轮换某口 token：生成新随机值写入并返回。旧共用兜底不动——该口的旧共用凭证仍可用（兼容语义）。 */
    fun rotate(context: Context, port: NetPort): String {
        val t = generateToken()
        setToken(context, port, t)
        return t
    }

    /** 全局轮换：三口 + 旧共用一键同换新 token（等价旧版互联设置「重新生成」：旧 token 全端即刻失效）。 */
    fun rotateAll(context: Context): String {
        val t = generateToken()
        val edit = prefs(context).edit()
        NetPort.entries.forEach { edit.putString(KEY_TOKEN_PREFIX + it.key, t) }
        edit.apply()
        HttpTriggerServer.setToken(context, t)
        return t
    }

    /** 旧共用 token（http_trigger prefs 的 token 键）：全口兜底凭证，保留首次读取自动生成语义。 */
    fun legacyToken(context: Context): String = HttpTriggerServer.token(context)

    /** 首启迁移：把旧共用 token 复制到所有未初始化键位（幂等；已存在/已轮换过的键不覆盖）。 */
    fun migrateIfNeeded(context: Context) {
        val p = prefs(context)
        val plan = migrationPlan(
            legacyToken(context),
            NetPort.entries.associateWith { port ->
                val key = KEY_TOKEN_PREFIX + port.key
                if (p.contains(key)) p.getString(key, "") else null
            }
        )
        if (plan.isEmpty()) return
        val edit = p.edit()
        plan.forEach { (port, token) -> edit.putString(KEY_TOKEN_PREFIX + port.key, token) }
        edit.apply()
    }

    /**
     * 鉴权（Android 层入口）：provided 为客户端呈上的 token（不含 "Bearer " 前缀；null = 未提供）。
     * 校验顺序纯逻辑见 [accept]。
     */
    fun isAuthorized(context: Context, port: NetPort, provided: String?): Boolean =
        accept(provided, tokenFor(context, port), legacyToken(context))

    // ─── 绑定地址（服务启动时读取；MCP 与 Web IDE 同 socket，走路由层来源收口） ───

    /** 本口绑定地址（默认 LOOPBACK 仅本机；显式 LAN 才全网卡；非法存量值回落 LOOPBACK）。 */
    fun bindFor(context: Context, port: NetPort): BindAddr =
        parseBind(prefs(context).getString(KEY_BIND_PREFIX + port.key, null))

    /** 设置本口绑定地址。HTTP 触发/Web IDE 需重启服务生效（UI 已做即时停启）；MCP 路由层即时生效。 */
    fun setBind(context: Context, port: NetPort, addr: BindAddr) {
        prefs(context).edit().putString(KEY_BIND_PREFIX + port.key, addr.host).apply()
    }

    // ─── 纯逻辑（无 Android 依赖，JVM 单测直调） ───

    /**
     * 校验顺序：本口 token 优先，落空再试旧共用 token；两路皆空或未提供凭证 = 拒绝（fail-closed）。
     */
    fun accept(provided: String?, portToken: String, legacyToken: String): Boolean {
        if (provided.isNullOrEmpty()) return false
        if (portToken.isNotEmpty() && provided == portToken) return true
        if (legacyToken.isNotEmpty() && provided == legacyToken) return true
        return false
    }

    /** 迁移计划：把旧共用 token 复制到未初始化的键位（existing 中值为 null 的键）；已有键不覆盖。 */
    fun migrationPlan(legacyToken: String, existing: Map<NetPort, String?>): Map<NetPort, String> =
        NetPort.entries.filter { existing[it] == null }.associateWith { legacyToken }

    /** 生成随机 token（UUID 去横线，32 位十六进制）。 */
    fun generateToken(): String = UUID.randomUUID().toString().replace("-", "")

    /** 绑定地址解析：显式 0.0.0.0 才 LAN，其余（含缺省/非法值）回落 LOOPBACK 安全默认。 */
    fun parseBind(raw: String?): BindAddr = when (raw) {
        BindAddr.LAN.host -> BindAddr.LAN
        else -> BindAddr.LOOPBACK
    }
}
