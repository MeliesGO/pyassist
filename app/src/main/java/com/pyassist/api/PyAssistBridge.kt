package com.pyassist.api

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.pyassist.api.accessibility.AccessibilityApi
import org.json.JSONObject

/** Python→Kotlin 桥接聚合入口：注入 pyassist._bridge 后，脚本经 pyassist 包调用各能力；方法签名只用 str/int/bool/Map。 */
class PyAssistBridge(private val context: Context, val extras: Map<String, String>) {

    // notify 保持普通属性生成 getNotify()：Chaquopy 中 java.lang.Object.notify() 方法优先于同名字段/属性（真机验证），
    // Python 侧只能显式调 getNotify() 绕过冲突；其余三个无冲突，用 @JvmField 暴露真实字段，
    // 因为 Chaquopy 不做 bean 属性合成（getXxx 不会映射成 .xxx），字段式访问 .clipboard/.tts/.device 依赖真实字段
    val notify: NotifyApi = NotifyApi(context)
    @JvmField
    val clipboard: ClipboardApi = ClipboardApi(context)
    @JvmField
    val tts: TtsApi = TtsApi(context)
    @JvmField
    val device: DeviceApi = DeviceApi(context)
    // Step 12：accessibility 与 java.lang.Object 方法无重名，照 clipboard/tts/device 用 @JvmField 暴露真实字段
    @JvmField
    val accessibility: AccessibilityApi = AccessibilityApi()
    // Step 13：应用跳转 / 媒体控制 / 通信，均无 Object 方法重名，@JvmField 暴露真实字段
    @JvmField
    val apps: AppApi = AppApi(context)
    @JvmField
    val media: MediaApi = MediaApi(context)
    @JvmField
    val comm: CommApi = CommApi(context)
    // Step 14：蓝牙，无 Object 方法重名，@JvmField 暴露真实字段
    @JvmField
    val bt: BtApi = BtApi(context)
    // 音频播放：pyext.voice 语音合成的出声通道（不依赖系统 TTS 引擎）
    @JvmField
    val sound: SoundApi = SoundApi()
    // Step 18：sherpa 本地 TTS（离线合成，模型运行时下载）
    @JvmField
    val localTts: LocalTtsApi = LocalTtsApi(context)
    // 全局弹窗：脚本在任何 App 上方弹卡片展示信息（需悬浮窗权限）
    @JvmField
    val popup: PopupApi = PopupApi(context)
    // Step 31：设备注册表远程联动（pyext.remote），无 Object 方法重名，@JvmField 暴露真实字段
    @JvmField
    val remote: RemoteApi = RemoteApi(context)
    // Step 50：Agent 工具面（pyext.agent 的 App 数据读写；只读+创建+更新+启停，无删除）
    @JvmField
    val agent: AgentApi = AgentApi(context)
    // 向量数据库（pyassist.vdb：空间隔离 + 配额；zvec native 不可用时 Python 侧回退 memdb SQLite）
    @JvmField
    val vdb: VectorDbApi = VectorDbApi(context)
    // 本地视觉能力（pyext.vision 的离线 OCR / 模板匹配点击；无 Object 方法重名，@JvmField 暴露真实字段）
    @JvmField
    val vision: com.pyassist.api.vision.VisionApi = com.pyassist.api.vision.VisionApi(context)
    // 内置 proot Ubuntu 环境（pyext.ubuntu：P0 spike 已验证，P1 暴露 isReady/run；无 Object 方法重名，@JvmField 暴露真实字段）
    @JvmField
    val ubuntu: UbuntuApi = UbuntuApi(context)
    // Shizuku shell 级执行（pyext.shizuku；完全可选，未装/未启动/未授权优雅缺席；无 Object 方法重名）
    @JvmField
    val shizuku: ShizukuApi = ShizukuApi(context)
    // 常驻服务管家（pyext.services：upy supervisor 管理面——定义/启停/日志/预设；无 Object 方法重名）
    @JvmField
    val services: ServicesApi = ServicesApi(context)
    // MCP 客户端/托管管理面（pyext.mcpc_admin：注册表增删/托管安装/连通测试；无 Object 方法重名）
    @JvmField
    val mcpAdmin: McpAdminApi = McpAdminApi(context)
    // AI 页主动消息通道（pyassist.chat_post：无头任务成果写进聊天会话自动上屏；无 Object 方法重名）
    @JvmField
    val chat: ChatApi = ChatApi(context)
    // 系统日历读写（预见/日程提醒；pyext/calendar.py 经此读 Android ContentProvider）
    @JvmField
    val calendar: CalendarApi = CalendarApi(context)

    /** Python→Kotlin：Toast 短提示。运行在执行线程，切主线程显示。 */
    fun toast(text: String) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
        }
    }

    /** Python→Kotlin：触发上下文的 JSON 字符串。 */
    fun extrasJson(): String = JSONObject(extras).toString()

    /** Python→Kotlin：获取 MiMo API Key（仅取设置页用户配置；不再内置构建期 Key）。 */
    fun getApiKey(): String {
        val prefs = context.getSharedPreferences("voice_wake", Context.MODE_PRIVATE)
        return prefs.getString("api_key", "") ?: ""
    }

    /** Python→Kotlin：获取 Ollama 配置地址。 */
    fun getOllamaUrl(): String {
        val prefs = context.getSharedPreferences("voice_wake", Context.MODE_PRIVATE)
        return prefs.getString("ollama_url", "http://127.0.0.1:11434") ?: "http://127.0.0.1:11434"
    }
}
