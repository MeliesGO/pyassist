package com.pyassist.ui.settings

import com.pyassist.ui.navigation.Routes

/**
 * 设置内搜索索引（设置体系重构 P1）：静态表覆盖主页原 16 散条目 + 各子页主要设置点，
 * 标题+同义词 contains 过滤（忽略大小写），点击直达目标路由。
 *
 * TODO(P1 后续)：子页内高亮——点击搜索项时经 SavedStateHandle 传 [SettingsSearchEntry.highlightKey]
 * 到目标子页，子页按 key 滚动定位/闪烁高亮；子页消费端逐页接入，本次只保证主页直达路由。
 */
data class SettingsSearchEntry(
    val title: String,
    val synonyms: List<String>,
    val route: String,
    val group: String,
    /** 子页内高亮锚点 key（子页消费端未接前仅透传存档）。 */
    val highlightKey: String? = null
)

/** 设置搜索索引表与过滤逻辑（纯数据+纯函数，JVM 可测）。 */
object SettingsSearchIndex {

    const val GROUP_AI = "模型与引擎"
    const val GROUP_ASSISTANT = "助手与语音"
    const val GROUP_BODY = "助手与语音 · 主动行为"
    const val GROUP_CONNECT = "连接与设备"
    const val GROUP_ENV = "运行环境与扩展"
    const val GROUP_SECURITY = "安全与权限"
    const val GROUP_DATA = "数据与存储"
    const val GROUP_APPEARANCE = "外观与布局"
    const val GROUP_TOOLS = "功能入口"

    /** 主页自身可直达项的伪高亮 key（主页项没有子路由，消费端=主页自身，P1 仅记账）。 */
    const val HIGHLIGHT_APPEARANCE = "appearance"
    const val HIGHLIGHT_FLOATING = "floating"
    const val HIGHLIGHT_APP_LOCK = "app_lock"
    const val HIGHLIGHT_SHIZUKU = "shizuku"

    val ALL: List<SettingsSearchEntry> = listOf(
        // ─── AI 与模型 ───
        SettingsSearchEntry("AI 引擎", listOf("ai", "引擎", "引擎管理", "engine", "管理中心"), Routes.AI_ENGINE_SETTINGS, GROUP_AI),
        SettingsSearchEntry("LLM 平台（意图解析引擎）", listOf("llm", "意图解析", "大脑", "平台", "provider"), Routes.AI_LLM_SETTINGS, GROUP_AI),
        SettingsSearchEntry("请求超时", listOf("超时", "timeout", "llm_timeout_sec", "请求超时"), Routes.AI_LLM_SETTINGS, GROUP_AI, "llm_timeout"),
        SettingsSearchEntry("视觉模型与判图引擎", listOf("vision", "视觉", "屏幕操作", "screen", "判图", "看图"), Routes.AI_LLM_SETTINGS, GROUP_AI, "vision_model"),
        SettingsSearchEntry("本地模型服务（Ollama）", listOf("ollama", "11434", "本地模型服务", "termux"), Routes.AI_LLM_SETTINGS, GROUP_AI, "ollama"),
        SettingsSearchEntry("API Key 管理", listOf("key", "apikey", "api key", "密钥"), Routes.AI_API_KEYS, GROUP_AI),
        SettingsSearchEntry("OpenAI 兼容平台", listOf("平台管理", "profile", "deepseek", "通义", "base url", "端点", "openai"), Routes.OPENAI_PROFILES, GROUP_AI),
        SettingsSearchEntry("TTS 语音合成", listOf("tts", "语音合成", "播报", "语音引擎"), Routes.AI_TTS_SETTINGS, GROUP_ASSISTANT),
        SettingsSearchEntry("TTS 音色", listOf("音色", "voice", "冰糖", "tts_voice"), Routes.AI_TTS_SETTINGS, GROUP_ASSISTANT, "tts_voice"),
        SettingsSearchEntry("语音助手（唤醒）", listOf("语音助手", "唤醒", "唤醒词", "wakeword", "伊迪丝"), Routes.VOICE_WAKE_SETTINGS, GROUP_ASSISTANT),
        SettingsSearchEntry("唤醒引擎", listOf("kws", "离线唤醒", "sherpa"), Routes.VOICE_WAKE_SETTINGS, GROUP_ASSISTANT, "wake_engine"),
        SettingsSearchEntry("指令识别（ASR）", listOf("asr", "识别", "paraformer", "指令识别"), Routes.VOICE_WAKE_SETTINGS, GROUP_ASSISTANT, "asr_engine"),
        SettingsSearchEntry("本地模型（军港）", listOf("模型下载", "军港", "配额", "试听", "小模型舰队"), Routes.LOCAL_MODELS, GROUP_AI),
        SettingsSearchEntry("算力路由", listOf("算力", "路由", "小模型", "大模型", "云", "本地", "六档", "脑子"), Routes.MODEL_ROUTING, GROUP_AI),
        SettingsSearchEntry("向量记忆库", listOf("向量", "语义搜索", "embedding", "zvec", "记忆库", "重建"), Routes.VECTOR_MEMORY, GROUP_AI),
        SettingsSearchEntry("云端语义嵌入", listOf("云端", "语义嵌入", "语义模型"), Routes.AI_ENGINE_SETTINGS, GROUP_AI, "cloud_embedding"),
        SettingsSearchEntry("云端用量统计", listOf("用量", "token", "usage", "统计"), Routes.AI_ENGINE_SETTINGS, GROUP_AI, "cloud_usage"),
        SettingsSearchEntry("助手记忆（便签）", listOf("便签", "助手记忆", "memory"), Routes.AI_ENGINE_SETTINGS, GROUP_AI, "assistant_memory"),
        SettingsSearchEntry("人格卡", listOf("persona", "人设", "性格", "人格"), Routes.AI_HUB, GROUP_ASSISTANT),
        // ─── AI 与助手 · 主动行为 ───
        SettingsSearchEntry("主动行为（体设置）", listOf("体", "体设置", "主动智能", "主动", "body"), Routes.BODY_SETTINGS, GROUP_ASSISTANT),
        SettingsSearchEntry("追求开关", listOf("追求"), Routes.BODY_SETTINGS, GROUP_BODY, "aspire"),
        SettingsSearchEntry("交情开关", listOf("交情"), Routes.BODY_SETTINGS, GROUP_BODY, "bond"),
        SettingsSearchEntry("感官开关", listOf("感官"), Routes.BODY_SETTINGS, GROUP_BODY, "sense"),
        SettingsSearchEntry("飞轮开关", listOf("飞轮"), Routes.BODY_SETTINGS, GROUP_BODY, "flywheel"),
        SettingsSearchEntry("早安问候", listOf("早安", "早上好"), Routes.BODY_SETTINGS, GROUP_BODY, "morning"),
        SettingsSearchEntry("晚安总结", listOf("晚安", "深夜"), Routes.BODY_SETTINGS, GROUP_BODY, "night"),
        // ─── 连接与扩展 ───
        SettingsSearchEntry("互联设置", listOf("互联", "token", "连接", "网络服务"), Routes.INTERCONNECT_SETTINGS, GROUP_CONNECT),
        SettingsSearchEntry("HTTP 触发", listOf("http", "8765", "webhook", "触发"), Routes.INTERCONNECT_SETTINGS, GROUP_CONNECT, "http_trigger"),
        SettingsSearchEntry("Web IDE", listOf("web ide", "ide", "8766"), Routes.INTERCONNECT_SETTINGS, GROUP_CONNECT, "web_ide"),
        SettingsSearchEntry("深链（pyassist://）", listOf("深链", "deeplink", "pyassist"), Routes.INTERCONNECT_SETTINGS, GROUP_CONNECT, "deeplink"),
        SettingsSearchEntry("快捷入口", listOf("磁贴", "小组件", "桌面", "快捷方式"), Routes.SHORTCUT_CENTER, GROUP_CONNECT),
        SettingsSearchEntry("远程文件", listOf("remote", "电脑文件", "远程"), Routes.REMOTE_FILES, GROUP_CONNECT),
        SettingsSearchEntry("远程执行", listOf("remote", "远程命令", "执行"), Routes.REMOTE_EXECUTE, GROUP_CONNECT),
        SettingsSearchEntry("设备管理", listOf("设备", "多设备", "电脑端"), Routes.DEVICES, GROUP_CONNECT),
        // ─── 自动化与工具 ───
        SettingsSearchEntry("运行日志", listOf("日志", "logs", "执行记录", "失败"), Routes.LOGS, GROUP_TOOLS),
        SettingsSearchEntry("触发器总览", listOf("触发器", "trigger", "自动化状态"), Routes.TRIGGER_OVERVIEW, GROUP_TOOLS),
        SettingsSearchEntry("场景模式", listOf("场景", "scene", "一键"), Routes.SCENES, GROUP_TOOLS),
        SettingsSearchEntry("节点库", listOf("节点", "node", "自定义节点"), Routes.NODE_LIBRARY, GROUP_TOOLS),
        SettingsSearchEntry("技能管理", listOf("技能", "skill", "skills"), Routes.SKILLS, GROUP_TOOLS),
        SettingsSearchEntry("目标管理", listOf("目标", "goal", "进度"), Routes.GOALS, GROUP_TOOLS),
        SettingsSearchEntry("智能任务", listOf("智能任务", "晨报", "复盘", "smart task"), Routes.SMART_TASKS, GROUP_TOOLS),
        // ─── 运行环境 ───
        SettingsSearchEntry("运行环境", listOf("环境", "env", "runtime"), Routes.ENV_SETTINGS, GROUP_ENV),
        SettingsSearchEntry("Ubuntu 环境", listOf("ubuntu", "linux", "rootfs", "安装", "重置"), Routes.UBUNTU_ENV, GROUP_ENV),
        SettingsSearchEntry("Ubuntu 工具与终端", listOf("终端", "terminal", "docker", "mcp 服务托管"), Routes.UBUNTU_TOOLS, GROUP_ENV),
        SettingsSearchEntry("服务管家", listOf("服务", "常驻服务", "supervisor", "自启"), Routes.SERVICES, GROUP_ENV),
        SettingsSearchEntry("MCP 客户端", listOf("mcp", "外部服务", "工具调用"), Routes.MCP_CLIENT, GROUP_ENV),
        SettingsSearchEntry("插件管理", listOf("插件", "plugin", "六面"), Routes.PLUGINS, GROUP_ENV),
        SettingsSearchEntry("Shizuku", listOf("shizuku", "shell", "adb", "uid 2000"), Routes.ENV_SETTINGS, GROUP_ENV, HIGHLIGHT_SHIZUKU),
        SettingsSearchEntry("能力目录", listOf("capability", "能力注册表"), Routes.CAPABILITY, GROUP_ENV),
        // ─── 安全与权限 ───
        SettingsSearchEntry("权限与授权", listOf("权限", "通知监听", "无障碍", "短信", "定位", "蓝牙"), Routes.PERMISSIONS_SETTINGS, GROUP_SECURITY),
        SettingsSearchEntry("保活设置", listOf("保活", "keepalive", "后台存活", "电池优化"), Routes.KEEPALIVE_GUIDE, GROUP_SECURITY),
        SettingsSearchEntry("启动锁", listOf("启动锁", "指纹", "解锁", "applock"), Routes.MY_SETTINGS, GROUP_SECURITY, HIGHLIGHT_APP_LOCK),
        SettingsSearchEntry("悬浮球", listOf("悬浮球", "悬浮窗", "气泡", "floating"), Routes.MY_SETTINGS, GROUP_SECURITY, HIGHLIGHT_FLOATING),
        // ─── 数据与存储 ───
        SettingsSearchEntry("存储与用量", listOf("数据", "存储", "用量"), Routes.DATA_SETTINGS, GROUP_DATA),
        SettingsSearchEntry("备份与恢复", listOf("备份", "恢复", "backup", "导出", "快照"), Routes.BACKUP_SETTINGS, GROUP_DATA),
        SettingsSearchEntry("工作区位置", listOf("工作区", "workspace", "sdcard", "存储位置"), Routes.WORKSPACE_SETTINGS, GROUP_DATA),
        SettingsSearchEntry("旧位置残留清理", listOf("残留", "清理旧位置", "清扫"), Routes.WORKSPACE_SETTINGS, GROUP_DATA, "legacy_cleanup"),
        SettingsSearchEntry("存储占用", listOf("占用", "空间", "体积", "清理"), Routes.DATA_SETTINGS, GROUP_DATA, "storage_usage"),
        // ─── 外观 ───
        SettingsSearchEntry("深色模式", listOf("深色", "dark", "主题", "theme", "浅色"), Routes.MY_SETTINGS, GROUP_APPEARANCE, HIGHLIGHT_APPEARANCE),
        SettingsSearchEntry("背景个性化", listOf("背景", "极光", "渐变", "壁纸"), Routes.MY_SETTINGS, GROUP_APPEARANCE, "background"),
        SettingsSearchEntry("底栏 Tab 显隐", listOf("tab", "底栏", "显示隐藏", "导航"), Routes.MY_SETTINGS, GROUP_APPEARANCE, "tab_visibility"),
    )

    /** 输入即过滤：标题/同义词 contains（忽略大小写），空串返回全量。 */
    fun filter(query: String): List<SettingsSearchEntry> {
        val q = query.trim()
        if (q.isEmpty()) return ALL
        return ALL.filter { e ->
            e.title.contains(q, ignoreCase = true) || e.synonyms.any { it.contains(q, ignoreCase = true) }
        }
    }
}
