# PyAssist

[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)

**长在手机上的个人 AI 自主体**：在 Android 上编写、后台运行 Python 脚本，并由内置 agent 驱动——它有记忆、有眼睛（无障碍读屏）、有手（脚本/浏览器/录制泛化）、会主动找活干（模式挖掘/常驻问答/主动消息），还有一套**持续观察世界并在条件满足时自动行动**的 Watch 运行时。

自用侧载，不上架应用市场。

---

## 它和普通"手机助手"的区别

系统助手每次会话都是失忆的。PyAssist 的四环闭合成飞轮，越用越懂你：

```
感知（时光机屏幕文本 · 通知镜像 · 时间线 App 会话/位置）
  → 记忆（zvec 向量库分空间 · 知识库 · 经验手册 playbook · 每日反思蒸馏）
  → 行动（agent 114 工具 · Python/JS 脚本 · 工作流 · 面板 · WebApp · 真浏览器）
  → 主动（常驻问答 · 模式挖掘提议 · 主动消息 · Watch 命中提醒）
  → 反馈（采纳/忽略回流 · 赞/踩）→ 回到更准的记忆
```

三类信息被刻意分开，各有专属子系统：

- **Timeline** 记录"发生过什么"（dspace 事件账，追加式、可回放）
- **Memory** 记录"值得长期记住什么"（向量库 + 知识库 + 画像）
- **心智** 维持"现在什么状态"（mind_now 情境快照，每轮注入 agent——事件账之上的状态投影）

---

## AI 中枢（AI 页）

AI Tab 的落地面是**中枢列表**，不是聊天输入框——打开先看到"有哪些对话、能让我干什么"：

- **会话列表**：每行显示会话绑定的人格卡头像（可每会话锁定人格，未绑定跟随全局）、标题、最后一条消息预览、时间
- **微信式未读角标**：主动消息落到哪个会话，那个会话亮红点计数、浮到列表最顶；点开读过即清
- **长按会话**：重命名 / 删除（二次确认，消息一并清）
- **AI 功能入口**：Watch 观察 · 目标 · 常驻问答 · 智能任务 · 体设置 · MCP · 服务管家 · 插件 · 自治账本 · 能力目录
- **聊天页**（点会话进入）：流式对话 + 思维链（计划/工具/思考）+ 多模态输入（发图片/拍照/传文件）+ 人格卡 + 建议收件箱（提案一键采纳）

### 主动消息

无头任务/Watch 命中/反思/模式挖掘的成果直接写进对应会话（带"来自 · XXX"来源签），中枢列表自动置顶 + 角标提醒 + 分级通知（免打扰时段/App 前台只入库不弹窗）。

---

## Watch 运行时原语

**持续观察一个资源，条件满足时按语义自动行动**——与触发器（被动事件响应）互补的主动状态观察层。对 AI 说「帮我盯着…」即可创建。

### 六族观察器（`<kind>://<target>`）

| URI | 观察内容 | 方式 |
|---|---|---|
| `device://battery` `network` `screen` | 电量/充电、网络类型、亮屏 | 轮询 |
| `dspace://<空间名>` | 任意已采集数据空间的最新状态 | 轮询 |
| `file://ws/<目录>` | 工作区目录内文件变化 | **事件驱动**（inotify+防抖）+轮询兜底 |
| `file://<绝对路径>` | 共享存储目录（如 `/sdcard/Download`） | **事件驱动**+轮询兜底 |
| `notify://<包名\|all>` | 通知到达（pkg/title/text） | **事件驱动**（到达即评）+轮询兜底 |
| `web://<URL>` | 网页内容变化（无头 agent 打开页面判定） | 轮询（重判定） |
| `http://<接口>` | HTTP 端点状态 + JSON 顶层字段 | 轮询 |

### 三种触发语义 + 条件

- **becomes**：条件从 false 变 true 沿触发（数值跨越阈值用它）
- **remains**：条件连续成立 N 分钟才触发
- **changes**：观察键发生变化（`ts` 自动排除）
- 条件为 AND 谓词（eq/ne/gt/gte/lt/lte/contains/exists），支持 LLM 语义判定字段（fail-closed）

### 动作与安全

- 动作：**通知**（写聊天+角标）/ **跑脚本**（30 秒内验证执行结果）/ **跑工作流**
- 每条 Watch 自带策略：冷却分钟数、每日配额、静默
- 配置由 agent 经 `watch_create` 生成，桥面整条归一化校验（非法不落库）；script 动作的目标脚本未试跑会被产物闸拦下
- 观察历史落 dspace `watches` 空间 + 行内 evidence（可解释"为什么动了"）

---

## Agent 执行面（114 工具）

- **分级工具加载**：核心 26 常驻 + 17 领域组按需展开（脚本创作/触发器与 Watch/工作流/面板/WebApp/系统重操作/服务管家/通知操作/数据空间/跨设备/会话/自我进化/记忆/工作区维护/目标/任务队列/MCP 管理）
- **五道闸**：意图闸 / 危险分级确认（low 免·mid 任务内一次·high 每次弹）/ 轮次熔断 / 证据机检 / 产物验证闸（创建类产物必须试跑/截图验收，否则系统拦回）
- **断点续跑**：长任务超时自动换段接着干（计划+进度随续跑包跨段恢复，上限 20 段）
- **delegate**：子 agent 分身（只读/可写两级白名单，独立上下文跑子任务）
- **统一资源层**：`pyres://<kind>/<key>` 12 类资源统一寻址（工具组/核心工具/MCP/脚本/WebApp/工作流/面板/触发器/服务/记忆空间/设备/Watch），`capability_search` 全目录检索、`ur_resolve` 一跳调用指引、`ur_deps` 删前查引用
- **自我实验 Lab**：参数实验提案/shadow 双轨/人批采纳/永不回退（PARAMS 白名单结构性排除安全面）

## 感知与记忆

- **时光机**：无障碍采集屏幕文本（尾沿防抖/去重/黑名单/密码过滤）→ 向量索引 → "我上周在微信看过的那个地址"式情景回忆
- **通知中心**：通知镜像 + AI 摘要 + 高频噪音一键静音 + 静音规则 + agent 内联回复（微信/QQ 可不打开 App 直接回）
- **时间线**：App 使用会话 + 位置轨迹（15 分钟采集）
- **向量库**：阿里 zvec C API 分空间（agent/script/webapp/shared），本地 bge/云端/哈希三路嵌入，配额与重建
- **心智三件套**：dspace 增量（游标制）→ 规则压缩 → 本地小模型消化（M4 节流：亮屏 30 分钟批、空转自动降频）→ `mind_now.json` 当下情境（now/attention/open_loops）每轮注入 agent；>7 天摘要蒸馏沉淀语义层
- **记忆管道**：高价值通知/屏幕内容规则提取（+Forge 微模型兜底打分）→ 入库；每 3 天蒸馏去重

## 主动与进化

- **9+ 调度器**：早安/晚间汇报/深夜提醒/管家巡检/朋友回访/预见/追求复盘/目标推进/模式挖掘（每晚挖行为规律 → 建议收件箱一键采纳，带战绩反馈闭环）
- **常驻问答**：悬而未决的问题挂关注列表，定期开页面巡查，有答案主动说
- **NightOps 夜循环**：22:00 主批（实验→技能自生长→心智日批）+ 02:30 Forge 训练批
- **Forge 微模型工厂**：通知价值头等纯 Python SGD 微头，夜间训练、challenger F1 达标才晋升
- **算力路由**：六档 TIERS×13 功能路由表——local_big(Qwen3-4B)/local_small(Qwen3-0.6B 常驻)/micro(Forge 头)/rule/云端回落；路由控制台

## 内置环境与对外

- **proot Ubuntu 24.04**（aarch64）：apt/pip/Node 22，Chromium+Playwright 网页自动化，服务管家托管常驻进程（frpc/alist/自定义）
- **Docker(arm64)**：镜像 rootfs 直跑
- **MCP 双向**：客户端（外部+托管 MCP 工具并入 agent）+ 服务端（把脚本/能力暴露给外部 AI）
- **HTTP 触发服务**：`POST /run/<id>` = 脚本即 REST
- **跨设备**：桌面端/手表 AstroBox/互联（配对码+token），远程执行/文件/推送
- **全量备份**：AES-GCM 加密、恢复预检（低版本备份自动迁移）、自动备份每日 3:00 轮转 5 份
- **对外入口**：深链 `pyassist://`（run/ai/webapp/mining…）、HTTP API、MCP resources、DocumentsProvider（系统文件选择器可见工作区）、Tasker/分享接收/ProcessText

## 触发器全集（13 类型 + 31 事件）

- **手动 7 形态**：run/shortcut/widget×2/tile/share/floating/intent 深链
- **SCHEDULE**：cron + 农历定时 + WorkManager 省电双通道 + AlarmManager 精确单次
- **EVENT**：31 种系统事件（电源/屏幕/网络/蓝牙/应用/通信/系统状态/地理围栏/NFC）
- **NOTIFICATION**：包名+关键词+正则+removed 通路+限频
- **PY_EVENT**：脚本 emit_event 自定义事件（带 JSON 载荷）；**HTTP**；**SCENE** 场景模式
- 多条件门控（时间窗/充电/网络/电量/屏幕/蓝牙/工作日/**LLM 判定**）

## 数据与工作区模型

- **真相源 = 文件**：`<ws>/scripts|webapps|workflows|nodes|panels|services|artifacts|shared`，Room 只做索引；中文/空格名原样、uuid 身份行
- **reconcile**：启动/文件变化（FileObserver）幂等对账三族索引；SAF 自选根（可映射路径走 File，不可映射 SafWorkspaceIo 兜底）
- **DocumentsProvider**：工作区暴露给系统文件选择器
- **根迁移**：换根整体搬运 + 绝对路径批量改前缀；旧位置只读兼容与清扫
- **面板**：低代码卡片 IR，Kotlin+Web 双端同构渲染；**WebApp 2.0**：约定式多文件容器（Preact+htm+UIKit v2，零构建离线），AI 一次成型
- **数据面五通道**（契约）：extras（小载荷注入）· 工作区文件（大载荷真相源）· dspace（事件史）· PyBus（状态+信号）· 行协议（裁决回传，带测试向量）

## 安全模型

- **App 级**：运行时权限按需申请 + 权限总览页 + PermissionWatchdog 定期体检
- **Agent 级**：五道闸 + 工具危险三态确认 + AutonomyLedger 自治开销对账 + G6 产物闸 + 反思/夜间通道工具白名单收紧 + **确认链防旁路**（agent 入队的 extras 剥离免确认键；`services/` 定义目录对沙箱写面保留，必须走 svc_* 确认链）
- **插件级**：16 权限族首次安装逐项授权 + 执行身份沙箱 + 命名前缀隔离
- **WebApp 级**：10 权限首开授权；bridge 只注入本地虚拟域
- **Watch 级**：策略闸（冷却/每日配额/静默）+ 观察器沙箱（绝对路径白名单限共享存储根，canonical 拦软链逃逸）

---

## 技术栈与架构

Kotlin + Jetpack Compose + MVVM + Hilt + Room（v33）+ Chaquopy（Python）+ sora-editor + kotlinx-serialization + zvec（向量）+ Kyant LiquidGlass（液态玻璃 UI）+ WorkManager/AlarmManager 双通道调度

**双进程架构**：主进程（UI/调度/触发/Watch 运行时）+ `:py` 进程（Python 引擎/无障碍），经 ExecutionBus（Messenger）通信；Chaquopy 调用全部在非主线程；`:py` 内建 WebView 前置数据目录隔离。

**代码规模**：Kotlin 372 文件 · pyext 74 引擎模块 · agent 114 工具 · Compose 路由 64 个 · Python host 测试 1600+ 例

## 构建与测试

```bash
./gradlew :app:assembleDebug      # 构建 debug 包（依赖 zvec native 库，见下）
bash tools/check.sh               # 三节回归：Python host 测试 + Kotlin 单测 + agent 行为仿真
```

- **zvec native 库**：构建前从 github.com/alibaba/zvec/releases 下载 `zvec-sdk-android-arm64.zip` 解压 `lib/` 放入 `app/src/main/jniLibs/arm64-v8a/`（.gitignore 不入库）；仅 arm64，其余 ABI 运行时自动降级 SQLite
- **核心链路**（ExecutionBus 协议/语音助手行协议/意图契约/openai_llm 请求层/Watch 配置契约）改动必须同步 `tools/tests` 与 `tools/tests/vectors` 测试向量
- **agent.py 主循环/工具网关/确认链** 改动必须过 `tools/agent_sim` mock-LLM 行为回放（sim1-sim10）

## 目录结构

```
app/src/main/java/com/pyassist/   # Kotlin：ui/（Compose 页面）、engine/（执行总线+JobQueue）、
                                  # api/（Python 桥）、trigger/（触发器+Watch+条件）、
                                  # data/（Room/工作区/备份/自治账本）、webapp/、webide/（MCP/服务托管）
app/src/main/python/              # pyassist/（脚本 API 包）、pyext/（agent/记忆/感知/进化等 74 引擎模块）
app/src/main/assets/              # kws 唤醒词模型、示例脚本、upy supervisor、webapp_shell
tools/tests/                      # Python 契约与行为测试（1600+ 例）+ vectors/ 双端契约向量
tools/agent_sim/                  # agent 行为仿真回放（mock-LLM 场景 sim1-sim10）
build_gate/                       # 构建辅助脚本（FTS 修复/检视）
```

## 关键文档

| 文档 | 内容 |
|---|---|
| `AGENTS.md` | 项目架构规则、线程纪律、包结构约定与协作规范 |

## 维护纪律

- 新增平台级能力（基座/工具组/触发类型/权限）时同步更新 README 能力清单
- 字符串资源硬编码中文即可（自用 app，不做 i18n）
- 每个公共类一句话 KDoc；与 Chaquopy 互操作的函数必须注明调用方向
- 版本锁定：依赖版本锁定在 `app/build.gradle.kts` 中，升级需声明原因

## License

本项目基于 [Apache License 2.0](LICENSE) 开源。

第三方组件与模型遵循其各自许可证：
- Kotlin / Compose / Hilt / Room / Ktor / zvec / sherpa-onnx：Apache-2.0
- 代码编辑器组件 [sora-editor](https://github.com/Rosemoe/sora-editor)：**LGPL-2.1**（本项目仅以未修改的官方 Maven 二进制依赖引用；LGPL-2.1 允许与其他许可证的独立作品组合分发，二次分发修改版时请保留本声明并允许用户替换/重新链接该库）
- OCR 引擎（`app/libs/OcrLibrary-1.8.0-release.aar`）：源自 [RapidAI RapidOCR 系](https://github.com/RapidAI/RapidOcrAndroidOnnx)，Apache-2.0；OCR 模型来自 PaddleOCR（Apache-2.0）
- 唤醒词模型（`kws.tar.bz2`）：sherpa-onnx 官方预训练模型（基于 WenetSpeech 数据集）
