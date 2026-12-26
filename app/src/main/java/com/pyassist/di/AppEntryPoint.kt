package com.pyassist.di

import com.pyassist.data.ScriptRepository
import com.pyassist.data.db.NodeDao
import com.pyassist.data.db.PyBusStateDao
import com.pyassist.data.db.TriggerDao
import com.pyassist.data.db.TriggerLogDao
import com.pyassist.data.db.WorkflowDao
import com.pyassist.data.db.WorkflowRunDao
import com.pyassist.node.NodeRepository
import com.pyassist.trigger.TriggerManager
import com.pyassist.trigger.schedule.NextRunCalculator
import com.pyassist.workflow.WorkflowRepository
import com.pyassist.workflow.WorkflowRunner
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * 手工取依赖的入口（EntryPointAccessors.fromApplication 使用）。
 *
 * ⚠️ 文档外决策（Step 8）：Activity/Service 里不用 `@Inject lateinit var` 字段注入，
 * 改走 EntryPointAccessors。原因：Dagger 2.51.1 校验字段注入时读取宿主类的 Kotlin
 * metadata，其内置 kotlinx-metadata 最高只支持 2.0.x，而本项目 Kotlin 2.1.0 编译的类
 * metadata 为 2.1.0，构建报 "Unable to read Kotlin metadata due to unsupported metadata
 * version"（google/dagger#4451）。无字段注入的类型不触发该读取（Step 0-7 已验证），
 * 从而不必升级锁定表中的 Hilt 版本。
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface AppEntryPoint {
    fun triggerManager(): TriggerManager
    fun scriptRepository(): ScriptRepository

    /** Web IDE：订阅实时输出/终态事件用。 */
    fun executionBus(): com.pyassist.engine.ExecutionBus

    /** Step 9：Receiver/Worker 里查触发器配置与算下次触发时间用。 */
    fun triggerDao(): TriggerDao
    /** D1 排障可见性：自动触发链路落评估日志用（主/:py 两进程都可能写）。 */
    fun triggerLogDao(): TriggerLogDao
    /** A+B Phase 3：建议收件箱（反思 agent 经 AgentApi 写、聊天页读）。 */
    fun proposalDao(): com.pyassist.data.db.ProposalDao
    fun nextRunCalculator(): NextRunCalculator

    /** Step 19：语音编程落地脚本时补写 description 用。 */
    fun scriptDao(): com.pyassist.data.db.ScriptDao

    /** UR 层 P2：资源影响查询（脚本/WebApp 删除确认、agent ur_deps 工具、管家巡检共用）。 */
    fun resourceImpact(): com.pyassist.data.ResourceImpact

    /** Step 11：NotifyListenerService 匹配通知过滤规则用。 */
    fun notifyFilterStore(): com.pyassist.trigger.notify.NotifyFilterStore

    /** 日志自动清理（Application 主进程启动时执行一次）用。 */
    fun logRepository(): com.pyassist.data.LogRepository

    /** PyBus State 持久化（:py 进程 StateManager 经 EntryPointAccessors 取，跨进程共用同一 SQLite 文件，WAL 串行写）。 */
    fun pybusStateDao(): PyBusStateDao

    /** 图形化编排：节点仓库 / 工作流仓库 / 工作流执行器。 */
    fun nodeRepository(): NodeRepository
    fun nodeDao(): NodeDao
    fun workflowRepository(): WorkflowRepository
    fun workflowRunner(): WorkflowRunner
    fun workflowDao(): WorkflowDao
    fun workflowRunDao(): WorkflowRunDao

    /** Step 15：语音指令分发器（VoiceWakeService / 语音设置页测试按钮用）。 */
    fun voiceDispatcher(): com.pyassist.trigger.voice.VoiceCommandDispatcher

    /** Step 20：内部事件触发分发器（Application.onCreate 主进程启动）。 */
    fun pyEventDispatcher(): com.pyassist.trigger.PyEventTriggerDispatcher

    /** Step 31：设备注册表（:py 进程 RemoteApi 经 EntryPointAccessors 取）。 */
    fun deviceDao(): com.pyassist.data.db.DeviceDao
    fun skillDao(): com.pyassist.data.db.SkillDao
    fun skillRepository(): com.pyassist.data.SkillRepository
    fun chatSessionDao(): com.pyassist.data.db.ChatSessionDao
    fun chatMessageDao(): com.pyassist.data.db.ChatMessageDao

    /** 聊天仓库（ChatApi 主动消息等跨包写入走它：insertMessage 维护会话预览 + touchSession 置顶排序）。 */
    fun chatRepository(): com.pyassist.data.ChatRepository

    /** Step 38：/pair 配对落库与设备页「配对添加」共用幂等写入。 */
    fun deviceRepository(): com.pyassist.data.DeviceRepository

    /** Step 34：HTTP 服务 /api/runlog 与 /call wait 模式查执行结果用。 */
    fun runLogDao(): com.pyassist.data.db.RunLogDao

    /** 轨迹导出（agent 上下文进化 P0）：AgentApi.exportTrajectories 批量取步骤用。 */
    fun runStepDao(): com.pyassist.data.db.RunStepDao

    /** Step 45：执行终态联动器（Application.onCreate 主进程启动；磁贴/小组件反馈刷新）。 */
    fun runFinishNotifier(): com.pyassist.trigger.manual.RunFinishNotifier

    /** 场景模式：HTTP /api/scenes 与 MCP list_scenes/run_scene 用。 */
    fun sceneDao(): com.pyassist.data.db.SceneDao
    fun sceneExecutor(): com.pyassist.scene.SceneExecutor

    /** 常驻问答：关注列表（WatchlistScheduler 到期巡查取数/判定回写，UI 页流观察用）。 */
    fun watchlistDao(): com.pyassist.data.db.WatchlistDao

    /** Watch 运行时原语：观察项（WatchScheduler 到期观察取数/判定回写，UI 页流观察用）。 */
    fun watchDao(): com.pyassist.data.db.WatchDao

    /** 人格卡（PersonaStore 读写 personas 表用）。 */
    fun personaDao(): com.pyassist.data.db.PersonaDao

    /** 全量备份（设置页「备份与恢复」/ 自动备份 Worker / vdbrebuild 重建前快照用）。 */
    fun fullBackupHelper(): com.pyassist.data.FullBackupHelper

    /** 内置 Ubuntu 环境（P0 spike：设置页「Ubuntu 环境」安装/运行测试/重置用）。 */
    fun ubuntuEnvManager(): com.pyassist.data.UbuntuEnvManager

    /** Ubuntu 内 MCP 服务托管代理（P2：设置页「Ubuntu 环境 → MCP 服务」安装/启动/停止用）。 */
    fun ubuntuMcpProxy(): com.pyassist.webide.UbuntuMcpProxy

    /** Ubuntu 行式终端会话（P3：终端页用；@Singleton 持有长活 bash，离开页面会话保留）。 */
    fun ubuntuTerminalSession(): com.pyassist.data.UbuntuTerminalSession

    /** upy worker 生命周期（设置页「embedding 后端」本地环境一键安装/状态查询用）。 */
    fun upyWorkerManager(): com.pyassist.data.UpyWorkerManager

    /** 常驻服务管家（工具页「服务管家」：upy supervisor 管理面——服务列表/启停/日志/预设安装用）。 */
    fun servicesManager(): com.pyassist.data.ServicesManager

    /** Docker 镜像直跑拉取管线（服务页「Docker 服务」区：skopeo/umoci 拉取/列表/删除用）。 */
    fun dockerImageManager(): com.pyassist.data.DockerImageManager

    /** Docker 镜像直跑运行时（服务页启停/日志 + Application 主进程冷启动 autostart 重拉用）。 */
    fun dockerRuntime(): com.pyassist.data.DockerRuntime

    /** 本地 LLM 托管（Ubuntu 工具页「本地 LLM」卡：llama.cpp 安装/模型管理/服务启停/设为引擎用）。 */
    fun llamaCppManager(): com.pyassist.data.LlamaCppManager

    /** 旧版仅脚本备份（恢复 8/23 前的旧格式 zip 走这里）。 */
    fun backupHelper(): com.pyassist.data.BackupHelper

    /** 工作区（脚本正文文件=真相源；Application 主进程启动对账 / 设置页迁移向导用）。 */
    fun workspaceManager(): com.pyassist.data.WorkspaceManager

    /** 工作区外部变更监听（P2：Application 主进程启动后挂 / 设置页换根后重挂用）。 */
    fun workspaceWatcher(): com.pyassist.data.WorkspaceWatcher

    /** WebApp 容器族对账/迁入（启动对账容器族 + 设置页「迁入」动作用）。 */
    fun webAppScriptSync(): com.pyassist.webapp.WebAppScriptSync

    /** 插件化运行时安装/登记/生命周期编排（工具页「插件」用）。 */
    fun pluginStore(): com.pyassist.data.PluginStore

    /** B3 任务队列：主进程调度引擎（JobOpsService 入队/取消/查询用；仅主进程实例跑调度循环）。 */
    fun jobQueue(): com.pyassist.engine.JobQueue
    fun jobDao(): com.pyassist.data.db.JobDao

    /** 小模型舰队军港（设置页「本地模型」：四族模型清单/下载/配额/试听用）。 */
    fun modelManager(): com.pyassist.data.ModelManager
}
