package com.pyassist.node

import android.content.Context
import android.util.Log
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.hilt.EntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** 内置节点加载器：Application 启动时扫描 assets/builtin_nodes/，自动注册到 Room。 */
object NodeBuiltinLoader {

    private const val TAG = "NodeBuiltinLoader"
    private const val ASSET_DIR = "builtin_nodes"

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface LoaderEntryPoint {
        fun nodeRepository(): NodeRepository
    }

    fun load(context: Context) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch {
            try {
                val repo = EntryPointAccessors.fromApplication(context, LoaderEntryPoint::class.java).nodeRepository()
                val assets = context.assets
                val files = assets.list(ASSET_DIR) ?: return@launch

                for (fileName in files) {
                    if (!fileName.endsWith(".py")) continue
                    val nodeName = fileName.removeSuffix(".py")
                    val meta = NODE_META[nodeName] ?: continue

                    val scriptContent = assets.open("$ASSET_DIR/$fileName").bufferedReader().readText()
                    val existing = repo.getByName(meta.name)
                    if (existing != null) {
                        // 已注册的内置节点：manifest/脚本有变化时覆盖升级（保留 id，已建图的引用不断）
                        if (repo.updateBuiltinIfStale(existing, meta, scriptContent)) {
                            Log.i(TAG, "内置节点已升级: ${meta.name}")
                        }
                        continue
                    }

                    repo.register(
                        name = meta.name, category = meta.category, description = meta.desc,
                        nodeType = meta.type, scriptContent = scriptContent,
                        manifestJson = meta.manifest, isBuiltIn = true
                    )
                    Log.i(TAG, "内置节点已注册: ${meta.name}")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "加载内置节点失败: $t")
            }
        }
    }

    /** 内置节点元数据（NodeRepository.updateBuiltinIfStale 升级比对该结构）。 */
    data class NodeMeta(val name: String, val category: String, val desc: String, val type: String, val manifest: String)

    private fun m(id: String, name: String, cat: String, desc: String, type: String, manifest: String) = id to NodeMeta(name, cat, desc, type, manifest)

    private val NODE_META = mapOf(
        // ===== 触发器 =====
        m("trigger_cron", "定时触发", "触发器", "定时触发工作流执行", "trigger",
            """{"id":"node_trigger_cron","name":"定时触发","category":"触发器","description":"定时触发工作流执行","nodeType":"trigger","ports":{"inputs":[],"outputs":[{"id":"trigger","label":"触发信号","type":"boolean"},{"id":"timestamp","label":"时间戳","type":"int"},{"id":"extras","label":"触发上下文","type":"dict"}]},"config":{"fields":[{"key":"cron","label":"Cron 表达式","type":"text","default":"0 8 * * *"}]}}"""),
        m("trigger_manual", "手动触发", "触发器", "手动触发工作流", "trigger",
            """{"id":"node_trigger_manual","name":"手动触发","category":"触发器","description":"手动触发工作流","nodeType":"trigger","ports":{"inputs":[],"outputs":[{"id":"trigger","label":"触发信号","type":"boolean"},{"id":"extras","label":"触发上下文","type":"dict"}]},"config":{"fields":[]}}"""),
        m("trigger_notify", "通知触发", "触发器", "通知监听触发工作流（在触发器面板绑定应用/关键词）", "trigger",
            """{"id":"node_trigger_notify","name":"通知触发","category":"触发器","description":"通知监听触发工作流（在触发器面板绑定应用/关键词）","nodeType":"trigger","ports":{"inputs":[],"outputs":[{"id":"trigger","label":"触发信号","type":"boolean"},{"id":"timestamp","label":"时间戳","type":"int"},{"id":"extras","label":"触发上下文","type":"dict"},{"id":"title","label":"通知标题","type":"string"},{"id":"text","label":"通知正文","type":"string"},{"id":"package","label":"来源包名","type":"string"}]},"config":{"fields":[]}}"""),
        m("trigger_event", "事件触发", "触发器", "系统事件触发工作流（充电/屏幕/耳机/网络等，触发器面板绑定）", "trigger",
            """{"id":"node_trigger_event","name":"事件触发","category":"触发器","description":"系统事件触发工作流（充电/屏幕/耳机/网络等，触发器面板绑定）","nodeType":"trigger","ports":{"inputs":[],"outputs":[{"id":"trigger","label":"触发信号","type":"boolean"},{"id":"timestamp","label":"时间戳","type":"int"},{"id":"extras","label":"触发上下文","type":"dict"},{"id":"event","label":"事件名","type":"string"},{"id":"transport","label":"网络类型","type":"string"}]},"config":{"fields":[]}}"""),
        m("trigger_share", "分享触发", "触发器", "系统分享菜单触发工作流", "trigger",
            """{"id":"node_trigger_share","name":"分享触发","category":"触发器","description":"系统分享菜单触发工作流","nodeType":"trigger","ports":{"inputs":[],"outputs":[{"id":"trigger","label":"触发信号","type":"boolean"},{"id":"timestamp","label":"时间戳","type":"int"},{"id":"extras","label":"触发上下文","type":"dict"},{"id":"type","label":"分享类型","type":"string"},{"id":"text","label":"分享文本","type":"string"},{"id":"path","label":"图片路径","type":"string"}]},"config":{"fields":[]}}"""),

        // ===== 动作 - 网络 =====
        m("action_http", "HTTP 请求", "网络", "发送 HTTP 请求并返回响应", "action",
            """{"id":"node_action_http","name":"HTTP 请求","category":"网络","description":"发送 HTTP 请求并返回响应","nodeType":"action","ports":{"inputs":[{"id":"url","label":"URL","type":"string","required":true},{"id":"method","label":"方法","type":"string","default":"GET"},{"id":"headers","label":"请求头","type":"dict","required":false},{"id":"body","label":"请求体","type":"string","required":false}],"outputs":[{"id":"status_code","label":"状态码","type":"int"},{"id":"body","label":"响应体","type":"string"},{"id":"headers","label":"响应头","type":"dict"}]},"config":{"fields":[{"key":"timeout","label":"超时","type":"number","default":10,"unit":"秒"},{"key":"follow_redirect","label":"跟随重定向","type":"boolean","default":true}]}}"""),

        // ===== 动作 - 通知解析 =====
        m("action_parse_notification", "通知解析", "通知", "从触发器 extras 解析通知信息（通用）", "action",
            """{"id":"node_action_parse_notification","name":"通知解析","category":"通知","description":"从触发器 extras 解析通知信息（通用）","nodeType":"action","ports":{"inputs":[{"id":"extras","label":"触发上下文","type":"dict","required":true}],"outputs":[{"id":"title","label":"标题","type":"string"},{"id":"text","label":"正文","type":"string"},{"id":"package","label":"包名","type":"string"},{"id":"app_name","label":"应用名","type":"string"},{"id":"has_content","label":"有内容","type":"boolean"}]},"config":{"fields":[]}}"""),
        m("data_wechat_parser", "微信消息解析", "通知", "解析微信消息格式（私聊/群聊/通话）", "data",
            """{"id":"node_data_wechat_parser","name":"微信消息解析","category":"通知","description":"解析微信消息格式（私聊/群聊/通话）","nodeType":"data","ports":{"inputs":[{"id":"title","label":"标题","type":"string","required":true},{"id":"text","label":"正文","type":"string","required":true}],"outputs":[{"id":"sender","label":"发送者","type":"string"},{"id":"content","label":"内容","type":"string"},{"id":"is_group","label":"是否群聊","type":"boolean"},{"id":"group_name","label":"群名","type":"string"},{"id":"is_call","label":"是否通话","type":"boolean"},{"id":"message_type","label":"消息类型","type":"string"}]},"config":{"fields":[]}}"""),
        m("data_text_builder", "文本构建", "工具", "根据模板和数据构建文本（通用）", "data",
            """{"id":"node_data_text_builder","name":"文本构建","category":"工具","description":"根据模板和数据构建文本（通用）","nodeType":"data","ports":{"inputs":[{"id":"data","label":"数据","type":"dict","required":true}],"outputs":[{"id":"text","label":"文本","type":"string"},{"id":"length","label":"长度","type":"int"}]},"config":{"fields":[{"key":"template","label":"模板","type":"text","default":""},{"key":"max_length","label":"最大长度","type":"number","default":200}]}}"""),
        m("action_wechat_voice", "微信语音播报", "通知", "蓝牙耳机连接时用 MiMo TTS 播报微信消息（私聊/群聊/通话）", "action",
            """{"id":"node_action_wechat_voice","name":"微信语音播报","category":"通知","description":"蓝牙耳机连接时用 MiMo TTS 播报微信消息（私聊/群聊/通话）","nodeType":"action","ports":{"inputs":[{"id":"extras","label":"触发上下文","type":"dict","required":false}],"outputs":[{"id":"spoken","label":"已播报","type":"boolean"},{"id":"text","label":"播报文本","type":"string"},{"id":"type","label":"消息类型","type":"string"},{"id":"reason","label":"跳过原因","type":"string"}]},"config":{"fields":[{"key":"check_bt","label":"检查蓝牙连接","type":"boolean","default":true},{"key":"announce_call","label":"播报通话通知","type":"boolean","default":true},{"key":"voice_prompt","label":"自定义音色描述（留空用预置音色）","type":"text","default":""},{"key":"voice","label":"预置音色（无自定义时生效）","type":"select","options":["冰糖","茉莉","苏打","白桦","Mia","Chloe","Milo","Dean"],"default":"冰糖"},{"key":"style","label":"风格指令（预置音色用）","type":"text","default":""}]}}"""),
        m("action_bt_check", "蓝牙检查", "系统", "检查蓝牙音频设备连接状态", "action",
            """{"id":"node_action_bt_check","name":"蓝牙检查","category":"系统","description":"检查蓝牙音频设备连接状态","nodeType":"action","ports":{"inputs":[],"outputs":[{"id":"connected","label":"已连接","type":"boolean"},{"id":"device_count","label":"设备数","type":"int"},{"id":"devices","label":"设备名列表","type":"list"}]},"config":{"fields":[{"key":"check_type","label":"检查类型","type":"select","options":["any","a2dp","sco"],"default":"any"}]}}"""),

        // ===== 动作 - 系统 =====
        m("action_tts", "TTS 播报", "系统", "使用系统 TTS 引擎朗读文本", "action",
            """{"id":"node_action_tts","name":"TTS 播报","category":"系统","description":"使用系统 TTS 引擎朗读文本","nodeType":"action","ports":{"inputs":[{"id":"text","label":"文本","type":"string","required":true}],"outputs":[{"id":"spoken","label":"是否成功","type":"boolean"}]},"config":{"fields":[]}}"""),
        m("action_mimo_tts", "MiMo 语音", "系统", "使用小米 MiMo V2.5 TTS 合成语音并播放", "action",
            """{"id":"node_action_mimo_tts","name":"MiMo 语音","category":"系统","description":"使用小米 MiMo V2.5 TTS 合成语音并播放","nodeType":"action","ports":{"inputs":[{"id":"text","label":"文本","type":"string","required":true}],"outputs":[{"id":"spoken","label":"是否成功","type":"boolean"}]},"config":{"fields":[{"key":"voice","label":"音色","type":"select","options":["冰糖","茉莉","苏打","白桦","Mia","Chloe","Milo","Dean"],"default":"冰糖"},{"key":"style","label":"风格指令","type":"text","default":""}]}}"""),
        m("action_notify", "发送通知", "系统", "发送系统通知", "action",
            """{"id":"node_action_notify","name":"发送通知","category":"系统","description":"发送系统通知","nodeType":"action","ports":{"inputs":[{"id":"title","label":"标题","type":"string","default":"PyAssist"},{"id":"text","label":"内容","type":"string","required":true}],"outputs":[{"id":"sent","label":"已发送","type":"boolean"}]},"config":{"fields":[{"key":"notify_id","label":"通知ID","type":"number","default":1001}]}}"""),
        m("action_toast", "Toast 提示", "系统", "显示短提示", "action",
            """{"id":"node_action_toast","name":"Toast 提示","category":"系统","description":"显示短提示","nodeType":"action","ports":{"inputs":[{"id":"text","label":"文本","type":"string","required":true}],"outputs":[{"id":"shown","label":"已显示","type":"boolean"}]},"config":{"fields":[]}}"""),
        m("action_clipboard_get", "读剪贴板", "系统", "读取剪贴板内容", "action",
            """{"id":"node_action_clipboard_get","name":"读剪贴板","category":"系统","description":"读取剪贴板内容","nodeType":"action","ports":{"inputs":[],"outputs":[{"id":"text","label":"内容","type":"string"}]},"config":{"fields":[]}}"""),
        m("action_clipboard_set", "写剪贴板", "系统", "写入剪贴板内容", "action",
            """{"id":"node_action_clipboard_set","name":"写剪贴板","category":"系统","description":"写入剪贴板内容","nodeType":"action","ports":{"inputs":[{"id":"text","label":"内容","type":"string","required":true}],"outputs":[{"id":"set","label":"已写入","type":"boolean"}]},"config":{"fields":[]}}"""),
        m("action_vibrate", "震动", "系统", "手机震动", "action",
            """{"id":"node_action_vibrate","name":"震动","category":"系统","description":"手机震动","nodeType":"action","ports":{"inputs":[{"id":"ms","label":"毫秒","type":"int","default":200}],"outputs":[{"id":"vibrated","label":"已震动","type":"int"}]},"config":{"fields":[]}}"""),
        m("action_battery", "读电量", "系统", "读取电池状态", "action",
            """{"id":"node_action_battery","name":"读电量","category":"系统","description":"读取电池状态","nodeType":"action","ports":{"inputs":[],"outputs":[{"id":"level","label":"电量","type":"int"},{"id":"charging","label":"充电中","type":"boolean"}]},"config":{"fields":[]}}"""),
        m("action_sleep", "等待", "系统", "延时等待", "action",
            """{"id":"node_action_sleep","name":"等待","category":"系统","description":"延时等待","nodeType":"action","ports":{"inputs":[{"id":"seconds","label":"秒数","type":"float","default":1}],"outputs":[{"id":"waited","label":"已等待","type":"float"}]},"config":{"fields":[]}}"""),
        m("action_log", "日志输出", "系统", "输出日志信息", "action",
            """{"id":"node_action_log","name":"日志输出","category":"系统","description":"输出日志信息","nodeType":"action","ports":{"inputs":[{"id":"message","label":"消息","type":"string","required":true}],"outputs":[{"id":"logged","label":"已记录","type":"boolean"}]},"config":{"fields":[{"key":"level","label":"级别","type":"select","options":["info","warn","error","debug"],"default":"info"}]}}"""),
        m("action_intent_extra", "获取触发上下文", "系统", "获取本次触发的上下文信息", "action",
            """{"id":"node_action_intent_extra","name":"获取触发上下文","category":"系统","description":"获取本次触发的上下文信息","nodeType":"action","ports":{"inputs":[{"id":"key","label":"键名","type":"string","required":false}],"outputs":[{"id":"value","label":"值","type":"any"},{"id":"extras","label":"全部","type":"dict"}]},"config":{"fields":[]}}"""),
        m("action_media_control", "媒体控制", "系统", "播放/暂停、上一首、下一首（需通知监听授权）", "action",
            """{"id":"node_action_media_control","name":"媒体控制","category":"系统","description":"播放/暂停、上一首、下一首（需通知监听授权）","nodeType":"action","ports":{"inputs":[],"outputs":[{"id":"done","label":"完成","type":"boolean"},{"id":"op","label":"操作","type":"string"}]},"config":{"fields":[{"key":"op","label":"操作","type":"select","options":["play_pause","next","previous"],"default":"play_pause"}]}}"""),
        m("action_volume", "音量调节", "系统", "调高/调低/设定媒体音量", "action",
            """{"id":"node_action_volume","name":"音量调节","category":"系统","description":"调高/调低/设定媒体音量","nodeType":"action","ports":{"inputs":[{"id":"value","label":"目标音量","type":"int","required":false}],"outputs":[{"id":"done","label":"完成","type":"boolean"},{"id":"volume","label":"当前音量","type":"int"},{"id":"max_volume","label":"最大音量","type":"int"}]},"config":{"fields":[{"key":"op","label":"操作","type":"select","options":["up","down","set"],"default":"up"},{"key":"value","label":"设定值","type":"number","default":10}]}}"""),
        m("action_ringer", "铃声模式", "系统", "切换静音/震动/响铃", "action",
            """{"id":"node_action_ringer","name":"铃声模式","category":"系统","description":"切换静音/震动/响铃","nodeType":"action","ports":{"inputs":[],"outputs":[{"id":"done","label":"完成","type":"boolean"},{"id":"mode","label":"当前模式","type":"int"},{"id":"label","label":"模式名","type":"string"}]},"config":{"fields":[{"key":"mode","label":"模式","type":"select","options":["0","1","2"],"default":"2"}]}}"""),
        m("action_brightness", "设置亮度", "系统", "设置屏幕亮度 0-255（需写入系统设置权限）", "action",
            """{"id":"node_action_brightness","name":"设置亮度","category":"系统","description":"设置屏幕亮度 0-255（需写入系统设置权限）","nodeType":"action","ports":{"inputs":[{"id":"level","label":"亮度","type":"int","required":false}],"outputs":[{"id":"done","label":"完成","type":"boolean"},{"id":"brightness","label":"当前亮度","type":"int"}]},"config":{"fields":[{"key":"level","label":"亮度","type":"number","default":128}]}}"""),
        m("action_global_op", "全局操作", "系统", "回桌面/最近任务/下拉通知栏/锁屏（需无障碍授权）", "action",
            """{"id":"node_action_global_op","name":"全局操作","category":"系统","description":"回桌面/最近任务/下拉通知栏/锁屏（需无障碍授权）","nodeType":"action","ports":{"inputs":[],"outputs":[{"id":"done","label":"完成","type":"boolean"},{"id":"op","label":"操作","type":"string"}]},"config":{"fields":[{"key":"op","label":"操作","type":"select","options":["home","recents","notifications","quick_settings","lock_screen"],"default":"home"}]}}"""),
        m("action_launch_app", "打开应用", "系统", "按包名拉起 App", "action",
            """{"id":"node_action_launch_app","name":"打开应用","category":"系统","description":"按包名拉起 App","nodeType":"action","ports":{"inputs":[{"id":"package","label":"包名","type":"string","required":false}],"outputs":[{"id":"done","label":"完成","type":"boolean"},{"id":"package","label":"包名","type":"string"}]},"config":{"fields":[{"key":"package","label":"包名","type":"text","default":"com.tencent.mm"}]}}"""),
        m("action_open_url", "打开链接", "系统", "调起浏览器打开 URL", "action",
            """{"id":"node_action_open_url","name":"打开链接","category":"系统","description":"调起浏览器打开 URL","nodeType":"action","ports":{"inputs":[{"id":"url","label":"URL","type":"string","required":false}],"outputs":[{"id":"done","label":"完成","type":"boolean"},{"id":"url","label":"URL","type":"string"}]},"config":{"fields":[{"key":"url","label":"URL","type":"text","default":""}]}}"""),
        m("action_current_app", "前台应用", "系统", "读取当前前台 App 包名（需无障碍授权）", "action",
            """{"id":"node_action_current_app","name":"前台应用","category":"系统","description":"读取当前前台 App 包名（需无障碍授权）","nodeType":"action","ports":{"inputs":[],"outputs":[{"id":"package","label":"包名","type":"string"},{"id":"found","label":"读到","type":"boolean"}]},"config":{"fields":[]}}"""),
        m("action_share_text", "分享文本", "系统", "调起系统分享面板分享文本", "action",
            """{"id":"node_action_share_text","name":"分享文本","category":"系统","description":"调起系统分享面板分享文本","nodeType":"action","ports":{"inputs":[{"id":"text","label":"文本","type":"string","required":false}],"outputs":[{"id":"done","label":"完成","type":"boolean"}]},"config":{"fields":[{"key":"text","label":"文本","type":"text","default":""}]}}"""),
        m("action_set_alarm", "设置闹钟", "系统", "创建系统闹钟", "action",
            """{"id":"node_action_set_alarm","name":"设置闹钟","category":"系统","description":"创建系统闹钟","nodeType":"action","ports":{"inputs":[{"id":"hour","label":"时","type":"int","required":false},{"id":"minute","label":"分","type":"int","required":false},{"id":"label","label":"标签","type":"string","required":false}],"outputs":[{"id":"done","label":"完成","type":"boolean"},{"id":"hour","label":"时","type":"int"},{"id":"minute","label":"分","type":"int"}]},"config":{"fields":[{"key":"hour","label":"时","type":"number","default":8},{"key":"minute","label":"分","type":"number","default":0},{"key":"label","label":"标签","type":"text","default":""}]}}"""),
        m("action_voice_say", "语音合成播报", "系统", "网络 TTS 合成播报（无需系统 TTS 引擎，首次需联网）", "action",
            """{"id":"node_action_voice_say","name":"语音合成播报","category":"系统","description":"网络 TTS 合成播报（无需系统 TTS 引擎，首次需联网）","nodeType":"action","ports":{"inputs":[{"id":"text","label":"文本","type":"string","required":true}],"outputs":[{"id":"spoken","label":"已播报","type":"boolean"}]},"config":{"fields":[{"key":"spd","label":"语速 1-9","type":"number","default":5}]}}"""),

        // ===== 动作 - 通信 =====
        m("action_send_sms", "发送短信", "通信", "发送短信（需短信权限）", "action",
            """{"id":"node_action_send_sms","name":"发送短信","category":"通信","description":"发送短信（需短信权限）","nodeType":"action","ports":{"inputs":[{"id":"phone","label":"号码","type":"string","required":false},{"id":"text","label":"内容","type":"string","required":false}],"outputs":[{"id":"sent","label":"已发送","type":"boolean"},{"id":"result","label":"结果","type":"string"}]},"config":{"fields":[{"key":"phone","label":"号码","type":"text","default":""}]}}"""),
        m("action_call", "拨打电话", "通信", "直接拨出电话（需电话权限，慎用）", "action",
            """{"id":"node_action_call","name":"拨打电话","category":"通信","description":"直接拨出电话（需电话权限，慎用）","nodeType":"action","ports":{"inputs":[{"id":"phone","label":"号码","type":"string","required":false}],"outputs":[{"id":"called","label":"已拨出","type":"boolean"},{"id":"result","label":"结果","type":"string"}]},"config":{"fields":[{"key":"phone","label":"号码","type":"text","default":""}]}}"""),

        // ===== 动作 - 交互（弹窗阻塞等待用户操作，需悬浮窗权限） =====
        m("action_popup_show", "弹窗展示", "交互", "在任意 App 上方弹卡片展示（需悬浮窗权限）", "action",
            """{"id":"node_action_popup_show","name":"弹窗展示","category":"交互","description":"在任意 App 上方弹卡片展示（需悬浮窗权限）","nodeType":"action","ports":{"inputs":[{"id":"title","label":"标题","type":"string","required":false},{"id":"text","label":"内容","type":"string","required":false}],"outputs":[{"id":"shown","label":"已展示","type":"boolean"}]},"config":{"fields":[{"key":"timeout","label":"自动关闭秒数(0=常驻)","type":"number","default":5}]}}"""),
        m("action_popup_ask", "弹窗输入", "交互", "弹输入框阻塞等待用户输入（需悬浮窗权限）", "action",
            """{"id":"node_action_popup_ask","name":"弹窗输入","category":"交互","description":"弹输入框阻塞等待用户输入（需悬浮窗权限）","nodeType":"action","ports":{"inputs":[],"outputs":[{"id":"answer","label":"输入内容","type":"string"},{"id":"cancelled","label":"已取消","type":"boolean"}]},"config":{"fields":[{"key":"title","label":"标题","type":"text","default":"请输入"},{"key":"hint","label":"输入提示","type":"text","default":""},{"key":"default","label":"默认值","type":"text","default":""},{"key":"timeout","label":"超时秒数","type":"number","default":60},{"key":"numeric","label":"数字键盘","type":"boolean","default":false}]}}"""),
        m("action_popup_choose", "弹窗选择", "交互", "弹单选列表阻塞等待选择（需悬浮窗权限）", "action",
            """{"id":"node_action_popup_choose","name":"弹窗选择","category":"交互","description":"弹单选列表阻塞等待选择（需悬浮窗权限）","nodeType":"action","ports":{"inputs":[{"id":"options","label":"选项列表","type":"list","required":false}],"outputs":[{"id":"index","label":"选中下标","type":"int"},{"id":"text","label":"选中项","type":"string"},{"id":"cancelled","label":"已取消","type":"boolean"}]},"config":{"fields":[{"key":"title","label":"标题","type":"text","default":"请选择"},{"key":"options","label":"选项(逗号分隔)","type":"text","default":"选项一,选项二"},{"key":"timeout","label":"超时秒数","type":"number","default":60}]}}"""),
        m("action_popup_confirm", "弹窗确认", "交互", "弹确认框阻塞等待（需悬浮窗权限）", "action",
            """{"id":"node_action_popup_confirm","name":"弹窗确认","category":"交互","description":"弹确认框阻塞等待（需悬浮窗权限）","nodeType":"action","ports":{"inputs":[{"id":"title","label":"标题","type":"string","required":false},{"id":"text","label":"内容","type":"string","required":false}],"outputs":[{"id":"confirmed","label":"已确认","type":"boolean"},{"id":"answered","label":"已应答","type":"boolean"}]},"config":{"fields":[{"key":"timeout","label":"超时秒数","type":"number","default":30}]}}"""),

        // ===== 动作 - 无障碍 =====
        m("action_screen_text", "读屏幕文字", "无障碍", "读取当前屏幕全部文字（需无障碍权限）", "action",
            """{"id":"node_action_screen_text","name":"读屏幕文字","category":"无障碍","description":"读取当前屏幕全部文字","nodeType":"action","ports":{"inputs":[],"outputs":[{"id":"lines","label":"文字列表","type":"list"},{"id":"count","label":"行数","type":"int"},{"id":"text","label":"合并文本","type":"string"}]},"config":{"fields":[]}}"""),
        m("action_click", "模拟点击", "无障碍", "模拟点击屏幕坐标（需无障碍权限）", "action",
            """{"id":"node_action_click","name":"模拟点击","category":"无障碍","description":"模拟点击屏幕坐标","nodeType":"action","ports":{"inputs":[{"id":"x","label":"X 坐标","type":"int","required":true},{"id":"y","label":"Y 坐标","type":"int","required":true}],"outputs":[{"id":"clicked","label":"已点击","type":"boolean"}]},"config":{"fields":[]}}"""),
        m("action_back", "返回键", "无障碍", "模拟按返回键（需无障碍权限）", "action",
            """{"id":"node_action_back","name":"返回键","category":"无障碍","description":"模拟按返回键","nodeType":"action","ports":{"inputs":[],"outputs":[{"id":"pressed","label":"已按下","type":"boolean"}]},"config":{"fields":[]}}"""),
        m("action_click_text", "点击文本", "无障碍", "按文本找界面元素并点击（需无障碍权限）", "action",
            """{"id":"node_action_click_text","name":"点击文本","category":"无障碍","description":"按文本找界面元素并点击（需无障碍权限）","nodeType":"action","ports":{"inputs":[{"id":"text","label":"文本","type":"string","required":false}],"outputs":[{"id":"clicked","label":"已点击","type":"boolean"}]},"config":{"fields":[{"key":"text","label":"文本","type":"text","default":""},{"key":"timeout","label":"等待出现秒数(0=不等)","type":"number","default":0}]}}"""),
        m("action_input_text", "输入文本", "无障碍", "向当前焦点输入框注入文本（需无障碍权限）", "action",
            """{"id":"node_action_input_text","name":"输入文本","category":"无障碍","description":"向当前焦点输入框注入文本（需无障碍权限）","nodeType":"action","ports":{"inputs":[{"id":"text","label":"文本","type":"string","required":false}],"outputs":[{"id":"done","label":"完成","type":"boolean"}]},"config":{"fields":[{"key":"text","label":"文本","type":"text","default":""}]}}"""),
        m("action_swipe", "滑动屏幕", "无障碍", "按绝对像素坐标滑动（需无障碍权限）", "action",
            """{"id":"node_action_swipe","name":"滑动屏幕","category":"无障碍","description":"按绝对像素坐标滑动（需无障碍权限）","nodeType":"action","ports":{"inputs":[],"outputs":[{"id":"done","label":"完成","type":"boolean"}]},"config":{"fields":[{"key":"x1","label":"起点X","type":"number","default":540},{"key":"y1","label":"起点Y","type":"number","default":1500},{"key":"x2","label":"终点X","type":"number","default":540},{"key":"y2","label":"终点Y","type":"number","default":600},{"key":"duration_ms","label":"时长毫秒","type":"number","default":300}]}}"""),
        m("action_scroll", "滚动翻页", "无障碍", "屏幕中央上/下滑动一屏（需无障碍权限）", "action",
            """{"id":"node_action_scroll","name":"滚动翻页","category":"无障碍","description":"屏幕中央上/下滑动一屏（需无障碍权限）","nodeType":"action","ports":{"inputs":[],"outputs":[{"id":"done","label":"完成","type":"boolean"},{"id":"direction","label":"方向","type":"string"}]},"config":{"fields":[{"key":"direction","label":"方向","type":"select","options":["down","up"],"default":"down"}]}}"""),

        // ===== 动作 - 文本/工具 =====
        m("action_format_text", "文本格式化", "工具", "模板替换 {{变量名}}", "action",
            """{"id":"node_action_format_text","name":"文本格式化","category":"工具","description":"模板替换 {{变量名}}","nodeType":"action","ports":{"inputs":[{"id":"template","label":"模板","type":"string","required":true},{"id":"text","label":"文本","type":"string","required":false}],"outputs":[{"id":"text","label":"结果","type":"string"}]},"config":{"fields":[{"key":"template","label":"模板","type":"text","default":""}]}}"""),
        m("action_time", "获取时间", "工具", "获取当前时间信息", "action",
            """{"id":"node_action_time","name":"获取时间","category":"工具","description":"获取当前时间信息","nodeType":"action","ports":{"inputs":[],"outputs":[{"id":"timestamp","label":"时间戳","type":"int"},{"id":"datetime","label":"日期时间","type":"string"},{"id":"hour","label":"小时","type":"int"},{"id":"minute","label":"分钟","type":"int"},{"id":"weekday","label":"星期","type":"int"}]},"config":{"fields":[{"key":"format","label":"格式","type":"text","default":"%Y-%m-%d %H:%M:%S"}]}}"""),
        m("action_url_encode", "URL 编码", "工具", "URL 编码/解码", "action",
            """{"id":"node_action_url_encode","name":"URL 编码","category":"工具","description":"URL 编码/解码","nodeType":"action","ports":{"inputs":[{"id":"text","label":"文本","type":"string","required":true}],"outputs":[{"id":"result","label":"结果","type":"string"}]},"config":{"fields":[{"key":"op","label":"操作","type":"select","options":["encode","decode","encode_plus","decode_plus"],"default":"encode"}]}}"""),
        m("action_base64", "Base64", "工具", "Base64 编码/解码", "action",
            """{"id":"node_action_base64","name":"Base64","category":"工具","description":"Base64 编码/解码","nodeType":"action","ports":{"inputs":[{"id":"text","label":"文本","type":"string","required":true}],"outputs":[{"id":"result","label":"结果","type":"string"}]},"config":{"fields":[{"key":"op","label":"操作","type":"select","options":["encode","decode"],"default":"encode"}]}}"""),
        m("action_hash", "哈希计算", "工具", "计算文本哈希值", "action",
            """{"id":"node_action_hash","name":"哈希计算","category":"工具","description":"计算文本哈希值","nodeType":"action","ports":{"inputs":[{"id":"text","label":"文本","type":"string","required":true}],"outputs":[{"id":"hash","label":"哈希值","type":"string"},{"id":"algo","label":"算法","type":"string"}]},"config":{"fields":[{"key":"algo","label":"算法","type":"select","options":["md5","sha1","sha256","sha512"],"default":"md5"}]}}"""),
        m("action_random", "随机数", "工具", "生成随机数/随机选择", "action",
            """{"id":"node_action_random","name":"随机数","category":"工具","description":"生成随机数/随机选择","nodeType":"action","ports":{"inputs":[{"id":"min","label":"最小值","type":"int","default":0},{"id":"max","label":"最大值","type":"int","default":100},{"id":"choices","label":"选项列表","type":"list","required":false}],"outputs":[{"id":"result","label":"结果","type":"any"}]},"config":{"fields":[{"key":"op","label":"类型","type":"select","options":["int","float","choice","bool","uuid"],"default":"int"}]}}"""),

        // ===== 控制 =====
        m("control_if", "IF 分支", "控制", "根据条件走不同分支", "control",
            """{"id":"node_control_if","name":"IF 分支","category":"控制","description":"根据条件走不同分支","nodeType":"control","ports":{"inputs":[{"id":"value","label":"条件值","type":"any","required":false}],"outputs":[{"id":"true","label":"真分支","type":"boolean"},{"id":"false","label":"假分支","type":"boolean"},{"id":"condition","label":"条件结果","type":"boolean"}]},"config":{"fields":[{"key":"condition","label":"条件表达式","type":"code","default":"value"}]}}"""),
        m("control_switch", "Switch 分支", "控制", "多路分支选择", "control",
            """{"id":"node_control_switch","name":"Switch 分支","category":"控制","description":"多路分支选择","nodeType":"control","ports":{"inputs":[{"id":"value","label":"匹配值","type":"any","required":true}],"outputs":[{"id":"branch","label":"匹配分支","type":"string"},{"id":"matched","label":"是否匹配","type":"boolean"}]},"config":{"fields":[{"key":"cases","label":"分支映射(JSON)","type":"code","default":"{}"},{"key":"default_branch","label":"默认分支","type":"text","default":"default"}]}}"""),
        m("control_foreach", "ForEach 循环", "控制", "遍历列表执行循环体", "control",
            """{"id":"node_control_foreach","name":"ForEach 循环","category":"控制","description":"遍历列表执行循环体","nodeType":"control","ports":{"inputs":[{"id":"items","label":"列表","type":"list","required":true}],"outputs":[{"id":"body","label":"循环体","type":"boolean"},{"id":"items_count","label":"数量","type":"int"},{"id":"results","label":"结果列表","type":"list"}]},"config":{"fields":[]}}"""),
        m("control_delay", "延时", "控制", "延时后继续执行", "control",
            """{"id":"node_control_delay","name":"延时","category":"控制","description":"延时后继续执行","nodeType":"control","ports":{"inputs":[{"id":"ms","label":"毫秒","type":"int","default":1000}],"outputs":[{"id":"trigger","label":"触发","type":"boolean"}]},"config":{"fields":[]}}"""),
        m("control_counter", "计数器", "控制", "计数/递增/递减/重置", "control",
            """{"id":"node_control_counter","name":"计数器","category":"控制","description":"计数/递增/递减/重置","nodeType":"control","ports":{"inputs":[{"id":"step","label":"步长","type":"int","default":1}],"outputs":[{"id":"value","label":"当前值","type":"int"},{"id":"reached_limit","label":"达到上限","type":"boolean"}]},"config":{"fields":[{"key":"var_name","label":"变量名","type":"text","default":"counter"},{"key":"op","label":"操作","type":"select","options":["increment","decrement","reset","set"],"default":"increment"},{"key":"limit","label":"上限(0=无限)","type":"number","default":0}]}}"""),
        m("control_parallel", "并行开始", "控制", "标记并行分支起点", "control",
            """{"id":"node_control_parallel","name":"并行开始","category":"控制","description":"标记并行分支起点","nodeType":"control","ports":{"inputs":[],"outputs":[{"id":"trigger","label":"触发","type":"boolean"}]},"config":{"fields":[]}}"""),
        m("control_merge", "并行汇合", "控制", "等待所有分支完成", "control",
            """{"id":"node_control_merge","name":"并行汇合","category":"控制","description":"等待所有分支完成","nodeType":"control","ports":{"inputs":[],"outputs":[{"id":"merged","label":"合并结果","type":"dict"},{"id":"count","label":"分支数","type":"int"}]},"config":{"fields":[]}}"""),
        m("control_break", "循环中断", "控制", "提前退出循环", "control",
            """{"id":"node_control_break","name":"循环中断","category":"控制","description":"提前退出循环","nodeType":"control","ports":{"inputs":[{"id":"reason","label":"原因","type":"string","required":false}],"outputs":[{"id":"break","label":"中断","type":"boolean"}]},"config":{"fields":[]}}"""),

        // ===== 数据 =====
        m("data_set_var", "设置变量", "数据", "设置工作流变量", "data",
            """{"id":"node_data_set_var","name":"设置变量","category":"数据","description":"设置工作流变量","nodeType":"data","ports":{"inputs":[{"id":"value","label":"值","type":"any","required":true},{"id":"name","label":"变量名","type":"string","required":false}],"outputs":[{"id":"var_name","label":"变量名","type":"string"},{"id":"value","label":"值","type":"any"}]},"config":{"fields":[{"key":"var_name","label":"变量名","type":"text","default":"var"}]}}"""),
        m("data_get_var", "读取变量", "数据", "读取工作流变量", "data",
            """{"id":"node_data_get_var","name":"读取变量","category":"数据","description":"读取工作流变量","nodeType":"data","ports":{"inputs":[{"id":"name","label":"变量名","type":"string","required":false}],"outputs":[{"id":"var_name","label":"变量名","type":"string"},{"id":"value","label":"值","type":"any"}]},"config":{"fields":[{"key":"var_name","label":"变量名","type":"text","default":"var"}]}}"""),
        m("data_json_parse", "JSON 解析", "数据", "解析 JSON 字符串", "data",
            """{"id":"node_data_json_parse","name":"JSON 解析","category":"数据","description":"解析 JSON 字符串","nodeType":"data","ports":{"inputs":[{"id":"text","label":"JSON 文本","type":"string","required":true}],"outputs":[{"id":"parsed","label":"解析结果","type":"any"},{"id":"ok","label":"成功","type":"boolean"}]},"config":{"fields":[]}}"""),
        m("data_json_stringify", "JSON 序列化", "数据", "将对象转为 JSON 字符串", "data",
            """{"id":"node_data_json_stringify","name":"JSON 序列化","category":"数据","description":"将对象转为 JSON 字符串","nodeType":"data","ports":{"inputs":[{"id":"value","label":"对象","type":"any","required":true}],"outputs":[{"id":"text","label":"JSON 文本","type":"string"}]},"config":{"fields":[{"key":"indent","label":"缩进","type":"number","default":0}]}}"""),
        m("data_regex", "正则提取", "数据", "正则表达式匹配提取", "data",
            """{"id":"node_data_regex","name":"正则提取","category":"数据","description":"正则表达式匹配提取","nodeType":"data","ports":{"inputs":[{"id":"text","label":"文本","type":"string","required":true}],"outputs":[{"id":"match","label":"匹配结果","type":"string"},{"id":"groups","label":"分组","type":"list"},{"id":"found","label":"是否匹配","type":"boolean"}]},"config":{"fields":[{"key":"pattern","label":"正则表达式","type":"text","default":""}]}}"""),
        m("data_text_op", "文本操作", "数据", "拼接/截取/替换/大小写等", "data",
            """{"id":"node_data_text_op","name":"文本操作","category":"数据","description":"拼接/截取/替换/大小写等","nodeType":"data","ports":{"inputs":[{"id":"text","label":"文本","type":"string","required":true},{"id":"arg","label":"参数","type":"string","required":false}],"outputs":[{"id":"result","label":"结果","type":"any"},{"id":"length","label":"长度","type":"int"}]},"config":{"fields":[{"key":"op","label":"操作","type":"select","options":["concat","slice","replace","upper","lower","strip","split","len","contains","startswith","endswith"],"default":"concat"},{"key":"old","label":"查找","type":"text","default":""},{"key":"new","label":"替换","type":"text","default":""},{"key":"sep","label":"分隔符","type":"text","default":","},{"key":"start","label":"起始","type":"number","default":0},{"key":"end","label":"结束","type":"number","default":0}]}}"""),
        m("data_math", "数学运算", "数据", "加减乘除/幂/取余等", "data",
            """{"id":"node_data_math","name":"数学运算","category":"数据","description":"加减乘除/幂/取余等","nodeType":"data","ports":{"inputs":[{"id":"a","label":"A","type":"float","required":true},{"id":"b","label":"B","type":"float","default":0}],"outputs":[{"id":"result","label":"结果","type":"float"}]},"config":{"fields":[{"key":"op","label":"运算","type":"select","options":["add","sub","mul","div","mod","pow","min","max","abs","round","floor","ceil"],"default":"add"}]}}"""),
        m("data_compare", "比较判断", "数据", "比较两个值返回布尔结果", "data",
            """{"id":"node_data_compare","name":"比较判断","category":"数据","description":"比较两个值返回布尔结果","nodeType":"data","ports":{"inputs":[{"id":"a","label":"A","type":"any","required":true},{"id":"b","label":"B","type":"any","required":false}],"outputs":[{"id":"result","label":"结果","type":"boolean"}]},"config":{"fields":[{"key":"op","label":"运算符","type":"select","options":["eq","ne","gt","gte","lt","lte","contains","empty","not_empty","is_true","is_false","in","not_in"],"default":"eq"}]}}"""),
        m("data_list_op", "列表操作", "数据", "追加/包含/反转/排序/去重等", "data",
            """{"id":"node_data_list_op","name":"列表操作","category":"数据","description":"追加/包含/反转/排序/去重等","nodeType":"data","ports":{"inputs":[{"id":"list","label":"列表","type":"list","required":true},{"id":"item","label":"元素","type":"any","required":false}],"outputs":[{"id":"result","label":"结果","type":"any"},{"id":"length","label":"长度","type":"int"}]},"config":{"fields":[{"key":"op","label":"操作","type":"select","options":["length","append","prepend","contains","index","reverse","sort","unique","join","first","last","slice","flatten","map_str","map_int"],"default":"length"},{"key":"sep","label":"分隔符","type":"text","default":","},{"key":"start","label":"起始","type":"number","default":0},{"key":"end","label":"结束","type":"number","default":0}]}}"""),
        m("data_dict_op", "字典操作", "数据", "取值/设值/删除/合并等", "data",
            """{"id":"node_data_dict_op","name":"字典操作","category":"数据","description":"取值/设值/删除/合并等","nodeType":"data","ports":{"inputs":[{"id":"dict","label":"字典","type":"dict","required":true},{"id":"key","label":"键","type":"string","required":false},{"id":"value","label":"值","type":"any","required":false},{"id":"other","label":"合并对象","type":"dict","required":false}],"outputs":[{"id":"result","label":"结果","type":"any"},{"id":"dict","label":"字典","type":"dict"}]},"config":{"fields":[{"key":"op","label":"操作","type":"select","options":["get","set","delete","keys","values","items","merge","has_key","length","to_json"],"default":"get"},{"key":"key","label":"键名","type":"text","default":""},{"key":"default","label":"默认值","type":"text","default":""}]}}"""),
        m("data_store_set", "持久化写入", "数据", "全局 KV 存储写入（跨运行保留，区别于运行内变量）", "data",
            """{"id":"node_data_store_set","name":"持久化写入","category":"数据","description":"全局 KV 存储写入（跨运行保留，区别于运行内变量）","nodeType":"data","ports":{"inputs":[{"id":"key","label":"键","type":"string","required":false},{"id":"value","label":"值","type":"any","required":false}],"outputs":[{"id":"saved","label":"已写入","type":"boolean"},{"id":"key","label":"键","type":"string"},{"id":"value","label":"值","type":"any"}]},"config":{"fields":[{"key":"key","label":"键名","type":"text","default":""}]}}"""),
        m("data_store_get", "持久化读取", "数据", "全局 KV 存储读取（跨运行保留）", "data",
            """{"id":"node_data_store_get","name":"持久化读取","category":"数据","description":"全局 KV 存储读取（跨运行保留）","nodeType":"data","ports":{"inputs":[{"id":"key","label":"键","type":"string","required":false}],"outputs":[{"id":"value","label":"值","type":"any"},{"id":"found","label":"命中","type":"boolean"}]},"config":{"fields":[{"key":"key","label":"键名","type":"text","default":""},{"key":"default","label":"默认值","type":"text","default":""}]}}""")
    )
}
