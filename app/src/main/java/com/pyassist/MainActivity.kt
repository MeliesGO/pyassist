package com.pyassist

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import com.pyassist.data.ScriptRepository
import com.pyassist.data.db.ScriptEntity
import com.pyassist.di.AppEntryPoint
import com.pyassist.trigger.TriggerManager
import com.pyassist.trigger.manual.ShareHandler
import com.pyassist.trigger.manual.SharePayload
import com.pyassist.trigger.manual.ShareScriptPickerSheet
import com.pyassist.trigger.manual.ShortcutHelper
import com.pyassist.trigger.manual.VoiceIntentHelper
import com.pyassist.ui.lock.AppLock
import com.pyassist.ui.lock.AppLockScreen
import com.pyassist.ui.navigation.PyNavHost
import com.pyassist.ui.navigation.Routes
import com.pyassist.ui.theme.PyAssistTheme
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.launch

/**
 * 单 Activity 入口：正常启动承载 NavHost；
 * ACTION_RUN_SCRIPT（快捷方式/小组件/小爱口令）→ 直接 fire 并 finish，不进 UI；
 * ACTION_VIEW + pyassist:// 深链（Step 36）→ 同样无头 fire 并 finish；
 * ACTION_SEND（分享菜单）→ 正常进 UI 并弹底部弹窗选脚本。
 *
 * 启动锁（设置页开关）：正常启动路径在解锁前只渲染 AppLockScreen 占位页（不含任何脚本内容），
 * 认证成功才挂 NavHost；解锁状态用 rememberSaveable 保持在进程内（配置更改不丢、进程重启重新锁）。
 * ACTION_RUN_SCRIPT 无头路径在 setContent 之前 return，天然不经过锁；
 * ACTION_SEND 按需求不经过锁，但未解锁时不挂 NavHost、只给脚本选择弹窗，弹窗关闭即 finish。
 *
 * 依赖不用 @Inject 字段注入（原因见 AppEntryPoint 的说明），经 EntryPointAccessors 获取；
 * @AndroidEntryPoint 保留，Compose 里 hiltViewModel() 需要。
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    private lateinit var triggerManager: TriggerManager
    private lateinit var scriptRepository: ScriptRepository

    /** 13+ 通知权限（主动消息/引擎通知都靠它；此前只在保活引导页申请，漏开引导页则永远无提醒）。 */
    private val notifPermissionLauncher =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { }

    /** 待处理的分享内容（文本或图片）；非 null 时在 NavHost 之上弹脚本选择底部弹窗。 */
    private var sharedPayload by mutableStateOf<SharePayload?>(null)

    /** 本次是否分享入口（ACTION_SEND）：启动锁对该路径豁免，但未解锁时只给分享弹窗。 */
    private var shareMode by mutableStateOf(false)

    /** 外部深链目标路由（Step 45：磁贴未绑定点击拉起快捷入口页），导航一次后置 null。 */
    private var deepLinkRoute by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 液态玻璃改造：沉浸式边到边（透明系统栏，极光底延伸进状态栏/导航栏区域）
        enableEdgeToEdge()
        val entryPoint = EntryPointAccessors.fromApplication(applicationContext, AppEntryPoint::class.java)
        triggerManager = entryPoint.triggerManager()
        scriptRepository = entryPoint.scriptRepository()
        if (handleRunScript(intent)) return   // 直接运行：不 setContent，fire 完 finish
        if (handleDeepLink(intent)) return    // pyassist:// 深链：同样无头 fire 完 finish
        if (intent?.action == ACTION_OPEN_SHORTCUT_CENTER) deepLinkRoute = Routes.SHORTCUT_CENTER
        handleWidgetOpenPanel(intent)
        shareMode = intent?.action == Intent.ACTION_SEND
        handleShare(intent)
        setContent {
            // 主题模式（设置页改完返回即生效：ON_RESUME 重读 prefs）
            val themePrefs = remember { applicationContext.getSharedPreferences(
                com.pyassist.ui.theme.ThemeMode.PREFS_NAME, android.content.Context.MODE_PRIVATE) }
            var themeMode by remember { mutableStateOf(com.pyassist.ui.theme.ThemeMode.fromPrefs(themePrefs)) }
            val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
            androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
                val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                    if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                        themeMode = com.pyassist.ui.theme.ThemeMode.fromPrefs(themePrefs)
                    }
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
            }
            val darkTheme = when (themeMode) {
                com.pyassist.ui.theme.ThemeMode.LIGHT -> false
                com.pyassist.ui.theme.ThemeMode.DARK -> true
                com.pyassist.ui.theme.ThemeMode.SYSTEM -> androidx.compose.foundation.isSystemInDarkTheme()
            }
            PyAssistTheme(darkTheme = darkTheme) {
                var unlocked by rememberSaveable { mutableStateOf(!AppLock.isEnabled(applicationContext)) }
                if (!unlocked && !shareMode) {
                    AppLockScreen(onUnlocked = { unlocked = true })
                } else {
                    // 未解锁的分享路径不挂 NavHost（不暴露脚本列表页），只保留分享弹窗
                    if (unlocked) PyNavHost(
                        deepLinkRoute = deepLinkRoute,
                        onDeepLinkConsumed = { deepLinkRoute = null }
                    )
                    val scripts by produceState(initialValue = emptyList<ScriptEntity>()) {
                        scriptRepository.observeAll().collect { value = it }
                    }
                    sharedPayload?.let { payload ->
                        ShareScriptPickerSheet(
                            summary = if (payload.type == SharePayload.TYPE_TEXT) payload.text
                            else "图片分享（${payload.mime}）：${payload.path.substringAfterLast('/')}",
                            scripts = scripts,
                            onPick = { script -> fireShare(script.id, payload) },
                            onDismiss = {
                                sharedPayload = null
                                if (!unlocked && shareMode) finish()
                            }
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (handleRunScript(intent)) return
        if (handleDeepLink(intent)) return
        if (intent.action == ACTION_OPEN_SHORTCUT_CENTER) deepLinkRoute = Routes.SHORTCUT_CENTER
        handleWidgetOpenPanel(intent)
        shareMode = intent.action == Intent.ACTION_SEND
        handleShare(intent)
    }

    override fun onStart() {
        super.onStart()
        // 跨进程前台标记：ChatApi（:py 进程）据此判定是否响铃——静态 startedActivities 只在主进程可靠
        com.pyassist.ui.UiForeground.mark(this, true)
        // 通知权限：Android 13+ 需运行时申请；未授予则主动消息只剩角标没有系统提醒
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            androidx.core.content.ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.POST_NOTIFICATIONS
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onStop() {
        com.pyassist.ui.UiForeground.mark(this, false)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        // Step 15：语音助手恢复点。microphone 类型前台服务只能在「前台可感」状态拉起
        // （真机验证：Application.onCreate / 开机广播里拉起会 SecurityException），
        // 所以不在 PyAssistApp/BootReceiver 启动，改在 Activity 回前台时补拉（幂等）。
        try {
            if (com.pyassist.trigger.voice.VoiceWakeService.isEnabled(applicationContext)) {
                com.pyassist.trigger.voice.VoiceWakeService.start(applicationContext)
            }
        } catch (t: Throwable) {
            android.util.Log.w("MainActivity", "语音助手服务拉起失败: $t")
        }
    }

    /**
     * 识别 ACTION_RUN_SCRIPT：取出 scriptId 与触发来源 → TriggerManager.fire → finish。
     * @return true 表示该 intent 是"直接运行"指令（调用方不应再走 UI 流程）。
     */
    /** 面板小组件点行：带面板路径拉起 App，导航直达面板页。 */
    private fun handleWidgetOpenPanel(intent: Intent?) {
        if (intent?.action != com.pyassist.trigger.manual.PanelListWidgetProvider.ACTION_OPEN) return
        val path = intent.getStringExtra(com.pyassist.trigger.manual.PanelListWidgetProvider.EXTRA_PATH) ?: return
        val dir = intent.getStringExtra(com.pyassist.trigger.manual.PanelListWidgetProvider.EXTRA_DIR) ?: return
        deepLinkRoute = "panel/" +
            java.net.URLEncoder.encode(path, "UTF-8") + "/" + java.net.URLEncoder.encode(dir, "UTF-8")
    }

    private fun handleRunScript(intent: Intent?): Boolean {
        if (intent?.action != ShortcutHelper.ACTION_RUN_SCRIPT) return false
        if (!com.pyassist.trigger.manual.IntentAuth.verify(applicationContext, intent)) {
            android.util.Log.w("MainActivity", "拒绝未带有效凭证的 ACTION_RUN_SCRIPT")
            finish()
            return true
        }
        val scriptId = intent.getLongExtra(ShortcutHelper.EXTRA_SCRIPT_ID, -1L)
        if (scriptId <= 0) {
            finish()
            return true
        }
        val trigger = intent.getStringExtra(ShortcutHelper.EXTRA_TRIGGER)
            ?: TriggerManager.TRIGGER_SHORTCUT
        val triggerType = when (trigger) {
            TriggerManager.TRIGGER_WIDGET -> TriggerManager.TYPE_MANUAL_WIDGET
            else -> TriggerManager.TYPE_MANUAL_SHORTCUT
        }
        // fire 是挂起函数且内部要建日志/绑定服务，等它发完再 finish，避免生命周期取消丢消息
        lifecycleScope.launch {
            triggerManager.fire(
                applicationContext,
                scriptId,
                triggerType,
                mapOf(TriggerManager.KEY_TRIGGER to trigger)
            )
            finish()
        }
        return true
    }

    /**
     * 识别 pyassist://run/<id|uuid> 深链（Step 36，超级小爱/训练计划/NFC 的公共落点）：
     * 白名单=「小爱语音调用」开关（VoiceIntentHelper），query 参数并入 extras
     * （trigger=intent、call=<key>），fire 后 toast 回执并 finish。
     * @return true 表示该 intent 是 pyassist 深链（无论成败，调用方不应再走 UI 流程）。
     */
    private fun handleDeepLink(intent: Intent?): Boolean {
        if (intent?.action != Intent.ACTION_VIEW) return false
        val uri = intent.data ?: return false
        if (uri.scheme != "pyassist") return false
        // pyassist://r/<kind>/<key>：统一资源深链（UR 层 P3，pyres:// 的落地形态）。
        // 现支持 script（无头 fire，复用 run 通道含小爱白名单闸）与 webapp（开容器页）；
        // 其余资源类型（workflow/panel/service/…）由 capability.resolve 给指引，深链不直达。
        if (uri.host == "r") {
            val segs = uri.path?.removePrefix("/")?.split('/')?.filter { it.isNotBlank() } ?: emptyList()
            val key = segs.getOrNull(1).orEmpty()
            when (segs.getOrNull(0)) {
                "script" -> {
                    if (key.isEmpty()) { toast("无法识别的资源链接"); return true }
                    val q = uri.query?.let { "?$it" } ?: ""
                    return handleDeepLink(intent.setData(android.net.Uri.parse("pyassist://run/$key$q")))
                }
                "webapp" -> {
                    if (key.isEmpty()) { toast("无法识别的资源链接"); return true }
                    deepLinkRoute = com.pyassist.ui.navigation.Routes.webapp(key)
                    return false
                }
                else -> {
                    toast("此资源类型暂不支持深链直达：${segs.getOrNull(0) ?: "?"}")
                    return true
                }
            }
        }
        // pyassist://webapp/<appId>：打开 WebApp 容器页——需要 UI，只设 deepLinkRoute，
        // 返回 false 让 onCreate 继续走 setContent（run 深链才是无头 fire+finish）
        if (uri.host == "webapp") {
            val appId = uri.path?.removePrefix("/")?.trim().orEmpty()
            if (appId.isEmpty()) {
                toast("无法识别的 PyAssist 链接")
                return true
            }
            deepLinkRoute = com.pyassist.ui.navigation.Routes.webapp(appId)
            return false
        }
        // pyassist://designer：打开低代码画板（同上，进 UI 导航）
        if (uri.host == "designer") {
            deepLinkRoute = com.pyassist.ui.navigation.Routes.DESIGNER
            return false
        }
        // pyassist://models：打开本地模型库（小模型舰队军港）——设置页「语音助手」的
        // ASR/TTS 模型下载入口统一收编军港，页内以深链跳转（singleTop 回到自身 onNewIntent 导航）
        if (uri.host == "models") {
            deepLinkRoute = com.pyassist.ui.navigation.Routes.LOCAL_MODELS
            return false
        }
        // pyassist://ai：直达聊天页（主动消息通知深链，ChatApi；0=恢复最近会话）
        if (uri.host == "ai") {
            deepLinkRoute = com.pyassist.ui.navigation.Routes.aiChat()
            return false
        }
        // pyassist://mining：立即跑一轮行为模式挖掘（主动闭环手动/测试入口）。无头 fire+finish
        if (uri.host == "mining") {
            com.pyassist.trigger.reflect.PatternMiningScheduler.runNow(applicationContext)
            toast("已发起行为模式挖掘，完成会在 AI 页告诉你")
            finish()
            return true
        }
        // pyassist://floating/menu：展开悬浮球快捷菜单（自动化用）。属悬浮球开关内能力——
        // 未开启悬浮球或无悬浮窗权限时不响应；无头处理，弹完菜单即 finish
        if (uri.host == "floating") {
            val p = com.pyassist.trigger.manual.FloatingBubbleService.prefs(applicationContext)
            if (p.getBoolean(com.pyassist.trigger.manual.FloatingBubbleService.KEY_FLOATING_ENABLED, false) &&
                android.provider.Settings.canDrawOverlays(this)
            ) {
                applicationContext.startService(
                    Intent(applicationContext, com.pyassist.trigger.manual.FloatingBubbleService::class.java)
                        .putExtra(com.pyassist.trigger.manual.FloatingBubbleService.EXTRA_SHOW_MENU, true)
                )
            }
            finish()
            return true
        }
        lifecycleScope.launch {
            val key = uri.path?.removePrefix("/")?.trim().orEmpty()
            if (uri.host != "run" || key.isEmpty()) {
                toast("无法识别的 PyAssist 链接")
                finish()
                return@launch
            }
            val script = key.toLongOrNull()?.let { scriptRepository.getById(it) }
                ?: scriptRepository.getByUuid(key)
            when {
                script == null -> toast("脚本不存在：$key")
                !VoiceIntentHelper.isEnabled(applicationContext, script.id) ->
                    toast("「${script.name}」未开启小爱语音调用")
                else -> {
                    val extras = LinkedHashMap<String, String>()
                    uri.queryParameterNames.forEach { k -> extras[k] = uri.getQueryParameter(k).orEmpty() }
                    extras["call"] = key
                    extras[TriggerManager.KEY_TRIGGER] = TriggerManager.TRIGGER_INTENT
                    triggerManager.fire(applicationContext, script.id, TriggerManager.TYPE_MANUAL_INTENT, extras)
                    toast("已执行：${script.name}")
                }
            }
            finish()
        }
        return true
    }

    private fun toast(msg: String) =
        android.widget.Toast.makeText(applicationContext, msg, android.widget.Toast.LENGTH_SHORT).show()

    companion object {
        /** Step 45：磁贴未绑定点击等外部入口拉起「快捷入口」管理页的自定义 action（正常进 UI 并导航）。 */
        const val ACTION_OPEN_SHORTCUT_CENTER = "com.pyassist.ACTION_OPEN_SHORTCUT_CENTER"
    }

    /** 识别 ACTION_SEND：文本直接取；图片等 EXTRA_STREAM 先落盘 workspace/shared，再交给 Compose 弹底部弹窗。 */
    private fun handleShare(intent: Intent?) {
        ShareHandler.extractText(intent)?.let {
            sharedPayload = SharePayload(SharePayload.TYPE_TEXT, text = it)
            return
        }
        lifecycleScope.launch {
            ShareHandler.saveStream(applicationContext, intent)?.let { sharedPayload = it }
        }
    }

    /**
     * 底部弹窗选定脚本后：带分享内容 fire，然后关闭整个页面。
     * 文本 extras：{"trigger":"share","type":"text","text":...}（保持原字段不变，仅补 type）；
     * 图片 extras：{"trigger":"share","type":"image","path":<绝对路径>,"mime":<类型>}，脚本自行 open(path) 读取。
     */
    private fun fireShare(scriptId: Long, payload: SharePayload) {
        lifecycleScope.launch {
            val extras = mutableMapOf(
                TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_SHARE,
                "type" to payload.type
            )
            if (payload.type == SharePayload.TYPE_TEXT) {
                extras["text"] = payload.text
            } else {
                extras["path"] = payload.path
                extras["mime"] = payload.mime
            }
            triggerManager.fire(applicationContext, scriptId, TriggerManager.TYPE_MANUAL_SHARE, extras)
            finish()
        }
    }
}
