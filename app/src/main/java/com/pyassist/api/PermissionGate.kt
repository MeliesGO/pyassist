package com.pyassist.api

/**
 * 插件脚本权限沙箱（P1，docs/插件化运行时施工方案.md §2.4）：桥层高危面方法首行拦截。
 * 上下文 = 线程本地（[bind]/[unbind] 由 PythonExecutor.execute 在执行线程包裹）——
 * Chaquopy Python→Kotlin 回调与调用同线程，故 Api 方法能读到；脚本内新开线程调桥 = 无上下文
 * （与 extras 线程本地契约同限制，strict=OFF 时按系统面放行）。
 *
 * 判定矩阵（[allow] 纯函数，JVM 直测）：
 *  - 无上下文 + strict=OFF → 放行（系统面，存量兼容）
 *  - 无上下文 + strict=ON  → 拒绝高危族
 *  - 有上下文 + 声明含该权限 → 放行
 *  - 有上下文 + 未声明     → 拒绝（fail-closed）
 *
 * agent 99 工具链不走此闸（另有 _DANGER_LEVEL 确认闸，职责不同）。
 * 已知限制：权限变更下次执行生效（每 run 重新 bind）；files/net 等日常面 v1 不拦；
 * 脚本内新开线程调桥 = 无上下文（见上）。
 */
object PermissionGate {

    /** 权限被拒时抛出（Python 侧可 catch 到中文 message）。 */
    class PermissionDeniedException(message: String) : Exception(message)

    /** v1 高危七族 wire 名（与 PluginCore.PluginPerm 一致；其余面走宽不拦）。 */
    val HIGH_RISK: Set<String> = setOf(
        "a11y", "notify", "clipboard", "popup", "shizuku", "termux", "remote"
    )

    /** 某次脚本执行的权限上下文。 */
    data class Ctx(val pluginId: String, val perms: Set<String>)

    /** 线程本地绑定态：无上下文时 ctx=null；strict 照 prefs「收紧存量脚本」。 */
    private data class Bound(val ctx: Ctx?, val strict: Boolean)

    private val tls = ThreadLocal<Bound?>()

    /** 纯判定：ctx=null 表示无上下文（系统面）。 */
    fun allow(ctx: Ctx?, perm: String, strict: Boolean): Boolean {
        if (perm !in HIGH_RISK) return true
        if (ctx == null) return !strict
        return perm in ctx.perms
    }

    /**
     * Kotlin→执行线程：进入脚本前绑定。
     * @param ctx null=系统面（普通脚本/agent 内置工具）
     * @param strict prefs `script_perm_strict`（收紧存量脚本开关）
     */
    fun bind(ctx: Ctx?, strict: Boolean) {
        tls.set(Bound(ctx, strict))
    }

    /** 解绑（finally 必调，防线程复用串味）。 */
    fun unbind() {
        tls.remove()
    }

    /** 当前线程上下文（无 = null）。 */
    fun current(): Ctx? = tls.get()?.ctx

    /** 当前线程是否收紧模式（未 bind 时 false）。 */
    fun currentStrict(): Boolean = tls.get()?.strict ?: false

    /**
     * 桥层方法首行调用。无权限抛 [PermissionDeniedException]。
     * strict 读 bind 时注入的 prefs 值（Api 类多数无 Context，不在 check 里碰 Android）。
     */
    fun check(perm: String) {
        val b = tls.get()
        val ctx = b?.ctx
        val strict = b?.strict ?: false
        if (allow(ctx, perm, strict)) return
        throw PermissionDeniedException(
            if (ctx == null) "收紧模式下禁止访问高危能力「$perm」——可在「权限与授权 → 脚本权限」关闭收紧"
            else "插件 ${ctx.pluginId} 未声明权限「$perm」——请在 manifest.permissions 声明并重新授权"
        )
    }

    /** prefs「收紧存量脚本」（`plugin_sandbox`/`script_perm_strict`，默认 false）。Kotlin→bind 时读数。 */
    fun strictEnabled(ctx: android.content.Context): Boolean =
        ctx.getSharedPreferences("plugin_sandbox", android.content.Context.MODE_PRIVATE)
            .getBoolean("script_perm_strict", false)

    /** 写收紧开关（设置页用）。 */
    fun setStrictEnabled(ctx: android.content.Context, enabled: Boolean) {
        ctx.getSharedPreferences("plugin_sandbox", android.content.Context.MODE_PRIVATE)
            .edit().putBoolean("script_perm_strict", enabled).apply()
    }
}
