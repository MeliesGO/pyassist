package com.pyassist.webapp

/** WebApp 能力权限表：manifest.permissions 的白名单词表 + 中文标签（授权弹窗展示用）。 */
object WebAppPerms {
    const val RUN_SCRIPT = "run_script"   // 调用容器内 Python/JS 脚本
    const val STATE = "state"             // 读写容器状态（界面数据互通）
    const val NOTIFY = "notify"           // 发系统通知
    const val TOAST = "toast"             // Toast 短提示
    const val CLIPBOARD = "clipboard"     // 读写剪贴板
    const val VIBRATE = "vibrate"         // 震动马达
    const val POPUP = "popup"             // 全局弹窗（卡片/确认框，需悬浮窗权限）
    const val FILE = "file"               // 文件选择（读 txt/md 等文本文件）
    const val VDB = "vdb"                 // 向量记忆库（读写本应用私有空间 webapp:<appId>）
    const val NET = "net"                 // 网络访问（PyAssist.fetch，域名白名单 net_hosts 限定，原生侧发请求无 CORS）

    val ALL = setOf(RUN_SCRIPT, STATE, NOTIFY, TOAST, CLIPBOARD, VIBRATE, POPUP, FILE, VDB, NET)

    /** bridge 方法 → 所需权限（log 诊断方法不在此表——免权限）。 */
    fun permFor(method: String): String? = when (method) {
        "run_script" -> RUN_SCRIPT
        "get_state", "set_state" -> STATE
        "notify" -> NOTIFY
        "toast" -> TOAST
        "clipboard_get", "clipboard_set" -> CLIPBOARD
        "vibrate" -> VIBRATE
        "popup_show", "popup_confirm" -> POPUP
        "pick_file" -> FILE
        "vdb_remember", "vdb_recall", "vdb_forget", "vdb_stats", "vdb_scan" -> VDB
        "fetch" -> NET
        else -> null
    }

    fun label(perm: String): String = when (perm) {
        RUN_SCRIPT -> "运行脚本（调用本容器内的 Python 脚本）"
        STATE -> "读写应用状态（界面数据互通）"
        NOTIFY -> "发送系统通知"
        TOAST -> "弹出 Toast 提示"
        CLIPBOARD -> "读写剪贴板"
        VIBRATE -> "使用震动马达"
        POPUP -> "在其他应用上方弹卡片/确认框"
        FILE -> "选择文件（读取 txt/md 等文本文件）"
        VDB -> "读写向量记忆库（语义搜索，本应用私有空间）"
        NET -> "访问网络（按 manifest 的 net_hosts 域名白名单发 HTTP 请求）"
        else -> perm
    }
}
