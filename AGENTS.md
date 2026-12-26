# PyAssist 项目规则（AI 必须遵守）

## 项目定义
Android 平台的 Python 自动化工具：在手机上编写、后台运行 Python 脚本，并通过触发器（手动/定时/事件）唤起脚本。自用侧载，不上架应用市场，可使用无障碍、通知监听等受限能力。

## 技术栈（已锁定，未经批准不得更换）
- Kotlin + Jetpack Compose + MVVM，禁止 XML 布局、禁止 ViewBinding、禁止 Java
- 依赖注入：Hilt
- 数据库：Room
- Python 引擎：Chaquopy（com.chaquo.python Gradle 插件）
- 代码编辑器组件：sora-editor
- 序列化：kotlinx-serialization-json（触发器 config 一律 JSON 字符串存储）
- 禁止引入：React Native、Flutter、Kivy、任何跨端方案
- 例外（用户 2026-09 批准）：**面板内容层**允许 Web 技术——WebApp 容器体系（`com.pyassist.webapp` 包）用
  WebView + Preact/htm（assets/webapp_shell 内置内核，离线可用）运行 React 形态前端，npm 依赖经
  jsdelivr +esm 缓存到 filesDir/webpkgs/；JS 逻辑层引擎 = 无头 WebView（engine/JsRunner.kt，
  ExecutionBus 按 .js 后缀分流）。App 本体仍是纯 Kotlin+Compose，此例外不扩大到其他层。
  约束：bridge（__PyAssistNative）只对虚拟域 webapp.local 本地页注入，远程页一律无桥；
  能力一律走 manifest.permissions 白名单 + 用户授权（WebAppPerms）

## 版本纪律
- 依赖版本以 `app/build.gradle.kts` 中现有锁定版本为准
- 仅当构建报错明确指向版本不存在/不兼容时，可向上对齐到最近稳定版，且必须在回复中声明"变更了哪个依赖：旧版本 → 新版本 → 原因"
- 禁止为了修 bug 修改 build 脚本中与问题无关的配置
- **zvec native 库（2026-09 起，用户批准）**：向量库引擎 = 阿里 zvec v0.7.0 C API（Apache-2.0），
  `app/src/main/jniLibs/arm64-v8a/libzvec_c_api.so`（29MB，.gitignore 不入库）——构建前从
  github.com/alibaba/zvec/releases 下载 zvec-sdk-android-arm64.zip 解压 lib/ 放入；仅 arm64，
  其余 ABI 运行时 `ZvecEngine.available=false` 自动降级 pyext/memdb SQLite。JNI shim 在
  `app/src/main/cpp/`（CMake 只编 arm64-v8a）。升级 zvec 版本必须重新跑真机自检（logcat ZvecSelfTest）
  并确认 collection 格式兼容（有 Rebuild Required 前科）
- **空间→embedding 后端绑定（2026-09-18 起）**：语义空间（webapp:/shared:）首次语义写入时把实际生效
  后端（backend+model+dims+库目录）记入 `filesDir/vdb_space_bind.json`（pyext/embedder 与 VectorDbApi
  双进程同构读写）；查询/写入严格走绑定后端（不可用→清晰报错，不静默用错后端），全局默认切换只影响
  新建空间。不同维度按维度分库 `zvec_vdb_sem_d<dims>`（目录名自描述），老库 `zvec_vdb_sem` 维度钉在
  绑定文件 libs 里；重建出口=向量记忆页逐空间「重建」（internal:vdbrebuild + extras vdb_space）

## 线程纪律（违反 = 崩溃，最高优先级）
- 所有 Chaquopy 调用（Python.start 之后的一切 py.* 操作）必须在非主线程执行
- Python 回调 Kotlin 的接口实现里，禁止直接操作 UI，必须切回主线程或走 StateFlow/Handler
- Python 脚本一律在独立进程 `:py` 的 PythonService 中执行
- **WebView 进程纪律**：WebView 数据目录锁同一时刻只允许一个进程持有——`:py` 进程内建任何 WebView 必须先 `WebView.setDataDirectorySuffix("py_preview")`（一次性，见 webapp/WebAppPreview.kt），否则主进程再开 webapp 全部 FATAL（2026-09-09 真机事故）；主进程 WebView 保持默认目录

## 代码规范
- 遵循现有包结构（Kotlin 代码位于 `app/src/main/java/com/pyassist/` 对应子包），新增文件放入对应包
- UI 一律走 ui/theme/Glass.kt 液态玻璃组件（LiquidTopBar 顶栏/ContentCard 内容卡/ContentSection 组卡/LiquidSegmented 分段/LiquidTabBar 底栏/LiquidFab 与 LiquidGlassFab 主按钮/LiquidInputBar 输入栏胶囊/GlassTextField 文本框（textStyle 恒钉 bodyLarge、placeholder 非斜体单行省略）/liquidGlass）与 MaterialTheme 语义色，禁止页面写死颜色值；全局极光底由 PyAssistTheme 铺设；底栏材质引擎为 backdrop（io.github.kyant0，vibrancy+blur+lens 折射），采样边界在 PyNavHost（layerBackdrop 包极光+NavHost，浮层在层外 drawBackdrop）
- **三层模型材质纪律**（细则以 Glass.kt 头注为准）：功能层（导航/顶栏/弹窗/菜单/FAB/搜索框/输入栏/抽屉/chips）用真玻璃 drawBackdrop 组件（LiquidTopBar/GlassDialog/GlassDropdownMenu/GlassModalBottomSheet/LiquidGlassFab/LiquidSegmented/GlassChip/glassDrawerMaterial）；内容层走**编辑式平面**（2026-12-21 起，用户批准的去圆角卡重构）：ContentSection=无壳平面分组（行落环境底 + 通栏发丝分割线 + ContentSectionHeader 过线标题带细线），ContentCard=独立对象平面实底 + 发丝边 + 6dp 小圆角（无投影），HeroCard=开放排版头区（无壳无底，展示字 + kicker 短线 + 数据条），LeadingIconBadge=裸图标无方盒；内容层**禁止 drawBackdrop/blur/lens**、禁止投影与渐变圆角卡壳，同质多行收 ContentSection 禁一行一卡，HeroCard 仅限每屏≤2 处；背景层（极光）直接托内容；新页面只准从这三组选件，功能层禁止裸 M3 组件（Card/TopAppBar/FAB/AlertDialog 等）；材质参数只能在 Glass.kt 维护，页面不得自调 drawBackdrop 另起炉灶
- **画布类工具面归属**（2026-09-29 起，WorkflowEditor 主题化收口）：画布/节点/连线/网格等自绘工具面不走玻璃组件，整套调色板收口在 ui/theme/CanvasTokens.kt（CanvasPalette 深浅双板，深色=GitHub Dark 钉死值、浅色=暖白低饱和套装，文字级 token AAA），页面一律 `CanvasTokens.current()`（按 LocalLiquidIsDark）取色，编辑器内禁止 Color(0x..) 字面量；运行状态色仍走 StatusColors
- **默认字号收口**（2026-09-29 起，全局 14sp 偏差的根治）：material3 的 MaterialTheme 不提供 LocalTextStyle，PyAssistTheme 已注入 `LocalTextStyle = bodyLarge`（16sp）——不设 style 的裸 Text()/TextField 默认即 16sp；需要小字必须显式指定 labelSmall/bodySmall，禁止依赖平台默认 14sp（历史事故：AI 输入框占位 16sp/输入 14sp 不一致）
- 每个公共类写 KDoc 一句话说明职责
- 与 Chaquopy/Python 互操作相关的函数必须写注释说明调用方向（Kotlin→Python 还是 Python→Kotlin）
- 字符串资源硬编码中文即可（自用 app，不做 i18n）

## 工作方式
- 每次只完成当前 Step 范围内的文件，禁止提前创建后续 Step 的文件（空壳占位也不行）
- 完工后输出：① 新增/修改文件清单 ② 对照验收标准的自检结果 ③ 若有偏离文档之处，逐条说明
- 遇到文档未覆盖的决策点，选最简单方案并在回复中标注"⚠️ 文档外决策"
- 改动核心链路（ExecutionBus 协议、语音助手行协议、意图契约、pyext/openai_llm 请求层）必须同步增改 tools/tests 与 app/src/test 的用例；双端契约改动必须同步 tools/tests/vectors 测试向量；回归入口 tools/check.sh
- **改动 agent.py 主循环 / 工具网关（_tool_gateway/_exec_tool）/ SYSTEM_PROMPT 必须过 tools/agent_sim 行为回放**（mock-LLM 场景断言：熔断/弹窗/轮次/沉淀 meta；check.sh 第三节，失败即红）；改动桥返回形状（AgentApi.kt）时先对账 tools/agent_sim/simlib.py 的 FakeAgentApi/FakePopup 再跑，别留过时的桩
- **无头 agent 调用必须走 `VoiceWakeService.assistantConfigJson(ctx, silent=true)` 构造 voice_config，禁止裸传 `{"silent":true}`**——裸传会回落已失效的内置 MiMo 缺省端点（401），定时技能/反思/目标推进/通知摘要/MCP run_task 等 internal:assistant 通道全部必败；正确先例 ReflectionScheduler.kt，源码契约守卫 tools/tests/test_headless_agent_config.py

## 工作区模型（产物归工作区 P0+P1+P2）
- **脚本正文真相源 = 文件**：`<ws>/scripts/<名称>.py|js`（中文/空格名原样，重名 `-2` 递增），文件头身份行 `# @uuid <uuid>`（JS 用 `// @uuid`）；Room scripts 表退化为索引（customPath 记绝对路径），正文读写一律以磁盘文件为准
- 目录布局：`<ws>/scripts/`（脚本正文）/ `<ws>/webapps/`（WebApp 工程：一容器一目录，manifest.json+index.js+src/+py/+assets/）/ `<ws>/workflows/`（工作流：`<名称>.workflow.json` 一文件一个）/ `<ws>/nodes/`（自定义节点 .py，身份行同脚本规则）/ `<ws>/panels/`（面板定义：`<面板名>/panel.json`+本地脚本，P2 起）/ `<ws>/artifacts/`（AI 产物：`outbox/<logId>/`，P2 起新产出落点）/ `<ws>/services/`（常驻服务：upy supervisor 定义 `<名>.json`+`logs/<名>.log`，工作区可见=用户可改；Docker 镜像直跑服务定义在 `services/docker/<名>.json`、日志 `logs/docker-<名>.log`，镜像 rootfs 本体在 filesDir/ubuntu/docker/<safeName>/ 不进工作区）/ `<ws>/shared/`、`<ws>/config.json`（既有）；工作区根默认 `files/workspace`，可自定义（prefs `workspace_root`，如 `/sdcard/Documents/PyAssist`；或 prefs `workspace_root_uri` SAF tree uri），管理归 data/WorkspaceManager.kt
- **三族索引与身份**：WebApp 容器 manifest.json 含 `uuid` 字段（稳定身份，appId=目录名；对账凭 uuid 跟随外部目录改名，改键范围=scripts 登记行/触发器 targetPath/panel_state/授权/置顶/墓碑）；workflows 表 filePath 记文件绝对路径、graphJson 列退化为保存时镜像（执行/编辑一律 WorkflowRepository.readGraph 以文件为准）；nodes 表 uuid+scriptPath 索引。旧位置只读兼容：files/webapps（未迁入容器原地可用）、files/nodes/{id}.py、库内工作流（filePath 空）——设置页「工作区位置 → 迁入 WebApp/工作流/节点」一次性搬运
- **reconcile（启动对账，仅主进程 IO 线程，幂等）**：扫 `<ws>/scripts` 顶层 .py/.js（只读首两行取身份行）——新文件登记索引（无头补写）、外部重命名跟随（同 uuid 更新 name+customPath）、文件失踪行保留不删；webapp 登记行（webappId 非空）一律不动。P1 扩到三族：workflows（新 .workflow.json 登记行、已登记文件被外部改过→同步 graphJson 镜像、失踪保留）、nodes（同脚本三态语义）、webapps 归 WebAppScriptSync.reconcileContainers（manifest.uuid 补写 + 改名跟随 + 全量重登记）。P2 起三族扫描/补写经 **WorkspaceIo 门面**（File/SAF 两通道透明，见下）
- **SAF 自选目录（P2）**：设置页「自选目录…」OpenDocumentTree + takePersistableUriPermission 持久授权；能映射绝对路径的树（SafRootMapper：`primary:` → /storage/emulated/0、其他卷 → /storage/<卷名>，Documents/Download 下一般可映射）转记 `workspace_root` 走既有 migrateTo File 通道；映射不了的记 `workspace_root_uri`，三族经 SafWorkspaceIo（DocumentsContract 直读写，不引 DocumentFile 依赖）兜底——登记行 customPath 记伪路径 `/saf/<族>/<名>`（**脚本不可执行**，仅浏览/对账/编辑，选择时已明示；webapps/panels/artifacts/Python cwd 仍落默认根）。启动 rootHealth() 检测权限收回/不可达 → 临时回落默认根 + toast（配置保留，不崩）
- **FileObserver 实时感知（P2）**：WorkspaceWatcher（仅主进程）对当前根 scripts/workflows/nodes 三顶层目录挂 FileObserver（不递归，电量友好），外部增删改 → ReconcileDebounce 防抖 1.5s 合并 → 复用 reconcile()（幂等）；根切换后 restart() 重挂；SAF 兜底根无本地目录自动跳过
- **DocumentsProvider（P2）**：WorkspaceDocumentsProvider（authorities=`com.pyassist.workspace.documents`，卷名「PyAssist 工作区」）把当前根暴露给系统文件选择器/文档 UI（Android 11+ 默认可浏览）；documentId=相对根路径，读写（create/rename/delete 支持）走同一 File 落盘路径，FileObserver/reconcile 自然感知
- **面板定义（P2）**：真相源 = `<ws>/panels/<面板名>/`（panel.json+本地脚本目录自包含）；扫描根改道 PanelDirs（新根优先 + 旧 filesDir/scripts 同名遮蔽合并扫描），新建/AI 写面板/WebIDE 写 panel.json 一律落新根；旧位置存量由 WorkspaceManager.adoptLegacyPanels 启动迁入（同名冲突保留旧位不丢数据），未迁的合并扫描仍可见；卡级小组件绑定/深链的存量绝对路径经 PanelDirs.resolvePanelFile 按目录名兜底自愈；面板状态 filesDir/panel_state 不动（按目录名键）；scriptsDirPath() 只剩旧格式脚本正文语义，别再当面板根用
- **artifacts 归位（P2）**：runner 新产出写 `<ws>/artifacts/outbox/<logId>/`（cwd=<ws> 相对 `artifacts/outbox/<logId>`）；读取方（HTTP 产物回传 + /api/files/download outbox/ 前缀、MCP formatRunlog/artifact resource/artifactLinks、ProcessTextActivity result.text）一律走 ArtifactRoots 解析链——新根 → `<ws>/outbox/<logId>`（P0/P1 时代）→ `files/workspace/outbox/<logId>`（P0 前）逐层只读兜底；存量 outbox 不搬
- **工作区根对外同步**：WorkspaceManager 换根/对账时写 `filesDir/workspace_root.json` 标记；PythonExecutor 的 cwd 与 pyext/workspace.py（ws_* 工具链）、agent.py `_webapps_dir()`（create/scaffold/write 落 `<ws>/webapps`）读它跟随，缺省回落 files/workspace。migrateTo() 切根覆盖三族：目录随根搬（panels/artifacts 等顶层目录同搬），库内绝对路径（webapp customPath/nodes.scriptPath/workflows.filePath）批量改前缀（rebasePath）；SAF 根恢复默认只摘 `workspace_root_uri` 配置再对账（无文件可搬）
- 旧格式行（customPath 空）仍读 `files/scripts/{id}.py|js`（只读兼容，不再写入）；`files/scripts/` 同时是**未迁面板目录**的只读兼容位（与工作区 scripts 是两回事，别混）
- **备份**：FullBackupCore 三族（webapps/nodes/workflows）与 workspace 类目本体（config.json/shared/panels 等）采集都从当前工作区根优先（旧 filesDir 位置合并兜底、顶层去重），zip 内路径恒 `files/<族>/…` 与 `files/workspace/…`（包内结构不变）；恢复时两类都落当前工作区根（P0 缺口已修），旧位置一并清空；产物目录（outbox/ 与 artifacts/outbox/）恒排除且恢复时保留
- **旧位置残留清扫（P3）**：设置页「工作区位置 → 清理旧位置残留」（有残留才可见）：只删三族已迁出副本（判定纯函数 data/WorkspaceCleanup.kt，未迁出/孤儿/杂散不动）
- 不进工作区：向量库 / panel_state / npm 缓存（filesDir/webpkgs）/ 运行日志
