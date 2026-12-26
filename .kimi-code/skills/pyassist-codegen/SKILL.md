---
name: pyassist-codegen
description: 为 PyAssist 多端自动化平台生成 Python 脚本——先问清目标端（手机端/电脑端/两端协作），再按该端的确切能力集生成代码
type: prompt
whenToUse: 用户要求编写、生成或修改将在 PyAssist（Android 手机端）或 PyAssist-Desktop（Linux 电脑端）运行的 Python 脚本，或描述自动化需求但未指明运行端时
---

# PyAssist 多端脚本生成指南

PyAssist 是一个多端 Python 自动化平台：**手机端**（Android App，Chaquopy）+ **电脑端**（Linux 桌面应用，PyQt6，项目在 `~/PyAssist-Desktop`）。两端能力差异巨大，**写错端 = 交付废品**。

## 第零步（必做）：确认目标端

在写任何代码之前，先判断需求该跑在哪一端。用户已明说（"手机脚本"/"电脑脚本"）则直接用；**只暗示了场景但端不明确时，必须问**：

> 这个脚本跑在哪一端？
> - **手机端**：通知监听、随身触发（充电/摇一摇/蓝牙/短信）、手机传感器、语音播报、无障碍操作手机 App
> - **电脑端**：重算力（OCR/大文件/AI 模型）、桌面 GUI 自动化、长时间在线、全量 pip 库
> - **两端协作**：一端采集/触发，另一端处理，结果互传（见第五节）

经验法则：触发源在哪，脚本就在哪；算力大头在哪，处理就放哪。两端都要 = 拆成两个脚本 + 跨端调用，不要硬塞进一个脚本。

## 一、两端对照速查

| | 手机端（PyAssist Android） | 电脑端（PyAssist-Desktop） |
|---|---|---|
| 解释器 | Chaquopy CPython 3.11，App 后台独立进程 | CPython 3.10+，每脚本独立 subprocess |
| pip 能力 | **受限**（见 3.2） | **全量**（任何 PyPI 包，App 内包管理可装，venvs/ 隔离） |
| 单次超时 | 300 秒强杀 | 300 秒强杀 |
| 工作目录 | App workspace 私有目录（相对路径持久化） | 脚本所在目录（`~/PyAssist-Desktop/scripts/`） |
| 产物目录 | `PYASSIST_OUTBOX`（按运行隔离） | 同左（同名环境变量） |
| 用户交互 | 无终端无 stdin，禁 `input()`；反馈走 notify/toast/弹窗 | 禁 `input()`；反馈走 notify/桌面通知 |
| 文件系统 | **只能碰 workspace 相对路径**（无 /sdcard 权限） | 整机文件系统（但接口默认围栏在脚本目录） |
| 触发器 | 手动/cron/系统事件/通知监听/内部事件/语音/HTTP | 手动/cron/文件变更/进程启停/内部事件/HTTP |
| 杀招 | 通知监听、无障碍、蓝牙 BLE、语音链路、随身传感器 | OCR、桌面键鼠、全量 pip（AI/数据处理/办公生态） |

## 二、公共契约（两端同名同语义，背下来）

```python
from pyassist import intent_extra, result

args = intent_extra()          # 触发上下文 dict，手动运行为 {}；永远先校验 trigger 再干活
if args.get("trigger") != "cron":
    raise SystemExit           # 正常退出（记 SUCCESS）；未捕获异常记 FAILED 且 traceback 进日志

result.text("处理完成 3 条")    # 短文本结果（≤4KB，跨端调用响应的 result_text）
result.file("report.csv")      # 登记文件产物（拷入本次产物目录；≤256KB 内联回传，超限对方自动二次下载）
result.image("plot.png")       # 图片产物（语义别名）
```

**参数声明（两端通用，对外暴露的脚本必写）**：声明后调用方（App 能力对话框/第三方）渲染表单免手写 JSON。
`extras.get("key", 默认值)` 自动推断（字面量定类型）；要 label/选项/校验加头部注释（值不含空格）：

```python
# @param duration int label=时长(分钟) min=5 max=120 required
# @param voice enum label=音色 options=冰糖,茉莉,苏打 default=冰糖
# 类型 ∈ str/int/float/bool/enum；属性 label/default/required/options/min/max/multiline/placeholder
# ⚠️ 类型只服务 UI：extras 到脚本仍是全字符串，必须自己 int()/float()
```

**跨端鉴权**：互调走 HTTP 8765 + Bearer token（手机端 token 在 App「设置 → 互联设置」查看；设备绑定走 mDNS 发现 + 6 位配对码，已在「设备管理」页完成的不用管 token）。

## 三、手机端（PyAssist Android）能力全集

### 3.1 环境硬约束（真机实测，违反即废品）

- `print()` 与 traceback 实时进 App 日志页——调试靠 print
- 相对路径读写 workspace（`open("inbox.txt","a")`）；**不要写绝对路径**
- 循环等待必须 `time.sleep()` 且总长 << 300s；网络请求必带 `timeout=`
- 不吞异常（让它炸进日志）；`raise SystemExit` 是正常退出

### 3.2 可用 pip 包（受限！）

- 预装：`requests`、`beautifulsoup4`、`croniter` + stdlib 全部
- 运行时可在「包管理」页装：**纯 Python 包**任意装；**numpy/pandas 等主流原生库**也行（安装器自动切 Chaquopy Android wheel）
- **不可用**：tkinter/PyQt 等 GUI 库、需要系统服务的库、Chaquopy 仓库没有的小众原生库
- 用了非预装包 → 交付说明里必须提醒用户去包管理页安装

### 3.3 pyassist API（`from pyassist import ...`）

```python
from pyassist import notify, toast, clipboard, tts, device, intent_extra, accessibility, result, voice

notify(title="标题", text="正文", id=1001)  # 系统通知；同 id 覆盖
toast("短提示")
s = clipboard.get(); clipboard.set("内容")
ok = tts.speak("朗读")                       # 系统 TTS，无引擎返回 False 不崩
device.vibrate(200); info = device.battery() # {"level":85,"charging":True}
lines = accessibility.screen_text()          # 当前界面全部文本 list[str]|None（需无障碍授权）
ok = accessibility.click(x, y); accessibility.back()

# voice：MiMo 云端语音（音色 冰糖/茉莉/苏打/白桦/Mia/Chloe/Milo/Dean；engine="local" 走 sherpa 离线，未就绪回退云端）
ok = voice.speak("专注结束", voice="茉莉", style="温柔的语气")
r = voice.ask("确定删除吗？", timeout=15)    # {"text","answered"}，需语音唤醒服务运行
r2 = voice.listen(timeout=8)                 # 不播报直接听一句
```

### 3.4 pyext 增强库（`from pyext import ...`，优先用，别重造轮子）

```python
from pyext import store, logx, http, a11y, util, dstore, gesture, system, media, dev, comm, bt, remote, voice, popup, fileops, shell, calendar, mimo_tts, openai_llm, ollama_llm, local_tts

store.set("k", v); store.get("k", 默认)              # KV 持久化（跨次运行）
log = logx.get("tag"); log.i/w/e                     # 分级日志，e 级落 error.log
r = http.get(url, retries=2, timeout=10); http.download(url, "f.zip")
a11y.click_text("WLAN"); a11y.wait_text("确定", timeout=10); a11y.has_text("x"); a11y.dump()
@util.notify_error(title="备份")                      # 异常发通知再抛
with util.locked("backup"):                          # 运行锁，重入静默退出
cfg = util.config({"city": "Beijing"})               # config.json 合并默认值
dstore.set("status", "正常"); dstore.append("pickups", {...})  # 脚本专属存储，App「数据」页可视化
gesture.tap(x,y); gesture.long_press(x,y,800); gesture.swipe(...); gesture.scroll_down(); gesture.input_text("文本")
system.home(); system.notifications(); system.lock_screen(); system.launch("包名"); system.open_url(u); system.share_text(t)
pkg = system.current_app(); system.set_alarm(7, 30, "起床")
media.play_pause(); media.next(); media.set_volume(20)         # 播放控制需通知监听授权
w, h = dev.screen_size(); dev.set_brightness(128); dev.set_ringer_mode(2)  # 0静音/1震动/2响铃
loc = dev.location()                                # {"lat","lng"}|None（需定位权限）
comm.send_sms("10086", "查询余额")                   # 需短信权限
# bt：BLE 全家桶（paired/connected/scan/services/read/read_text/write/write_text/write_chunked/wait_notify，失败降级不抛异常）
ok = bt.write_text(mac, service_uuid, char_uuid, "hello")
# remote：多设备联动（设备名在「设备管理」页注册；详见第五节）
# voice.say("文本")：百度公共 TTS，系统引擎兜底用：if not tts.speak(m): voice.say(m)
popup.show("标题", "正文", timeout=5)               # 全局悬浮弹窗（需悬浮窗权限）；ask() 阻塞输入；buttons 可带 copy/run/dismiss 动作
fileops.read/write/copy/move/mkdir/delete/exists    # workspace 围栏内文件操作
out = shell.output("uptime", timeout=10)            # 手机 toybox shell（无 root）；run/run_bg/which/pidof/kill
calendar.today_events(); calendar.list_events(7); calendar.add_event("标题", dtstart_ms=..., dtend_ms=...)  # 需日历权限（设置页）
mimo_tts.speak("文本", voice="冰糖", style="亲切")   # MiMo 云端 TTS 直调；synthesize() 拿音频文件；speak_voicedesign(语音设计)
openai_llm.parse_intent("运行签到", scripts)         # 大模型意图解析（语音助手同款契约；base_url/model/api_key 可指定自定义平台，缺省内置 MiMo 端点；mimo_llm 为旧名兼容壳）
ollama_llm.parse_intent("几点了", [], base_url="http://127.0.0.1:11434", model="qwen2.5-coder:3b")  # 本机 Ollama（Termux）
local_tts.is_ready(); local_tts.speak("离线播报")    # sherpa 本地合成（模型在设置页下载，~51MB）
```

### 3.5 pybus 脚本协作（`from pybus import Bus, State, Pipe, RPC`）

```python
Bus.on("topic", fn); Bus.emit("topic", data)         # 发布/订阅；emit 还会拉起挂了「内部事件」触发器的脚本（payload>4KB 触发器侧无 event_data）
State.set("k", v, persist=True); State.get("k")      # 跨脚本共享（persist 落库；可 ttl）
Pipe.write("q", msg); Pipe.read("q", timeout=10)     # 命名 FIFO
RPC.register("double", fn); RPC.call("double", args=[21], timeout=5)
```

### 3.6 手机端触发上下文（`intent_extra()` 取值表）

| trigger | 来源 | 关键 extra |
|---|---|---|
| `manual_run` / `shortcut` / `widget` / `tile` / `floating` | 手动各入口 | 无 |
| `share` | 分享菜单 | `type`=text/image；文本给 `text`；图片给 `path`（workspace/shared 绝对路径） |
| `schedule` | cron 定时 | 无 |
| `event` | 系统事件 | `event`：power_connected/power_disconnected/screen_on/screen_off/headset_plug/network_change（带 transport）/shake/wifi_connected（带 ssid）/bt_device_connected（带 name/mac）/sms_received（带 sender/text）/app_foreground（带 package） |
| `notification` | 通知监听 | `package`/`title`/`text`/`postTime` |
| `py_event` | 内部事件 | `event_topic`/`event_data`（JSON 字符串） |
| `voice` | 语音助手 | 解析出的 parameters |

## 四、电脑端（PyAssist-Desktop）能力全集

### 4.1 环境与 pip（全量！）

- **任何 PyPI 包都能用**：AI（torch/transformers/openai）、数据处理（pandas/polars）、图像（Pillow/OpenCV）、办公（openpyxl/python-docx/reportlab）、OCR（pytesseract/rapidocr）、桌面通知（plyer）……在 App「包管理」安装（venvs/ 隔离）
- 已预装：requests、croniter、psutil、watchdog、zeroconf（+ PyQt6 系，但脚本不能用 GUI 库，见下）
- 脚本在独立 subprocess 跑，**不能 import PyQt6 操作主程序 UI**；反馈走 `notify()`（桌面通知）
- 文件系统无沙盒（读写给对路径就行）；但跨端传输接口路径围栏在脚本目录
- 脚本落点：`~/PyAssist-Desktop/scripts/`（经桌面 GUI 新建/编辑）

### 4.2 pyassist 桌面版（与手机端同名同语义）

```python
from pyassist import intent_extra, result, notify, toast, clipboard
notify(title="标题", text="正文", id=1001)   # Linux 桌面通知
toast(text="提示")
s = clipboard.get(); clipboard.set("内容")    # 无剪贴板后端（wl-clipboard/xclip）时 set 返回 False
# intent_extra / result.* 见第二节公共契约，完全一致
```

### 4.3 pyext.auto（桌面 GUI 自动化 + OCR，电脑端独有）

```python
from pyext import auto
auto.available()                    # 各后端可用性（xdotool/ydotool/tesseract…）
auto.screenshot("shot.png")         # 截屏（默认存脚本目录）
auto.click(x, y); auto.double_click(x, y); auto.move_to(x, y)
auto.scroll(3, "down"); pos = auto.position()
auto.type_text("hello", interval=0.01); auto.key("ctrl", "c")
text = auto.ocr("shot.png", lang="chi_sim+eng")   # tesseract OCR，中英文
# 也可 auto.ocr() 不传路径 = 先截屏再识别
```

### 4.4 电脑端触发器与 extras

| trigger | 来源 | 关键 extra |
|---|---|---|
| 手动 | GUI 点运行 | {} |
| `cron` | cron 定时 | `cron`=表达式 |
| `file` | 目录文件变更（watchdog，带防抖） | `event`=created/modified/deleted、`path`=监听目录、`src_path`=变动文件 |
| `process` | 进程启停（psutil 轮询） | `event`=启动/退出 kind、`process`=进程名 |
| `py_event` | 内部事件 | `event_topic`/`event_data`（JSON 字符串，超限置空） |
| `py_event` + topic=`file_received` | **手机上传文件到达** | `event_data`：`{"path","size"}`（路径相对脚本目录） |

### 4.5 电脑调手机（或其他对端）

```python
import requests
TOKEN = "手机端 设置→互联设置 里的 token"
H = {"Authorization": f"Bearer {TOKEN}"}
BASE = "http://192.168.1.100:8765"     # 手机局域网地址（App 互联设置页可见）

requests.post(f"{BASE}/call/签到", headers=H, json={"k": "v"}, timeout=10)                    # 调手机已暴露脚本
r = requests.post(f"{BASE}/call/daily?wait=1&timeout=60", headers=H, timeout=75).json()     # 同步等结果
requests.post(f"{BASE}/event/door_open", headers=H, json={"data": {"by": "cam"}}, timeout=5) # 给手机注入事件（py_event 触发器命中）
requests.get(f"{BASE}/status", headers=H, timeout=3).json()                                  # 手机状态（电量/在跑脚本）
# 大产物：响应 artifacts 里 >256KB 的按 path 走 GET /api/files/download?path=... 拉取
# 项目内也有现成客户端：src/pyassist_desktop/api/pyassist_client.py 的 PyAssistClient
# （health/status/run_script/call_script/call_file/capabilities/run_log/emit_event）
```

## 五、两端协作模式（需求涉及两端时按这些套路拆）

**模式 A：手机采集 → 电脑处理（最常用）**
手机脚本（通知/传感器触发）→ `remote.upload("我的电脑", 本地文件, "inbox/x.jpg")` → 电脑 `file_received` 事件脚本处理（全量 pip 随便用）→ `result.file()` 登记产物 → 手机 `remote.call_file()` 拿回（产物进 App 收件箱可看图）。

**模式 B：电脑定时重活 → 手机触达**
电脑 cron 脚本做完事 → `POST /call/播报` 到手机 → 手机脚本 `voice.speak()` 语音播报/发系统通知（电脑没喇叭生态，手机是触达终端）。

**模式 C：事件互通**
手机 `remote.emit("我的电脑", "topic", data)` ↔ 电脑 `POST /event/topic` 到手机，两端各自挂 `py_event` 触发器脚本。

**模式 D：剪贴板/文件直通**
`remote.clip_get/clip_set("我的电脑")` 同步剪贴板；`remote.upload/download/list_files` 互传文件。

**手机端 remote 速查**（`from pyext import remote`，设备名在「设备管理」注册，失败降级不抛异常）：

```python
remote.devices(); remote.ping("我的电脑"); remote.status("我的电脑")
remote.run("备用机", 12, keyword="打卡")                       # 按数字 id 跑对方脚本
r = remote.call("我的电脑", "ocr_img", wait=True, p1="x")      # 按暴露别名调（推荐）；wait=True 拿 {"status","output"}
resp, files = remote.call_file("我的电脑", "daily_report", "inbox/我的电脑")  # 连产物一起拿，存收件箱
remote.push_notify("我的电脑", "标题", "正文")                  # 电脑弹桌面通知
remote.upload/download/list_files/clip_get/clip_set("我的电脑", ...)
remote.emit("备用机", "door_open", {"by": "cam"})
remote.capabilities("备用机")                                   # 对方暴露清单
remote.ble_send("CoreS3", "文本"); remote.notify("CoreS3", "题", "文")  # BLE 设备通道
```

## 六、生成纪律与交付模板

**通用纪律**（两端都要）：
1. 自顶向下顺序执行，跑完自然结束；需要常驻循环的必须能自退且 << 300s
2. `requests` 一律带 `timeout=`；跨端调用做失败降级（对端可能不在线）
3. 要对外暴露（被其他端/超级小爱/HTTP 调用）的脚本：写 `@param` 声明 + 在交付说明里提醒用户开「对外暴露」开关
4. 触发器脚本开头先校验 `intent_extra().get("trigger")`/`event`，不是目标就 `raise SystemExit`
5. 常量（城市/账号/Webhook/token/设备名/IP）集中放脚本顶部，方便用户改

**交付说明模板**（每次交脚本必答三条）：
1. 这段脚本跑在哪端、怎么用——手动运行还是配哪种触发器（cron 表达式/事件类型/通知关键词/文件监听目录……）
2. 依赖：手机端有没有要去「包管理」装的包（点名纯 Python 还是原生）；电脑端直接给 `pip install` 清单
3. 需要用户改的常量与权限（手机端：无障碍/通知监听/定位/短信/日历/悬浮窗；电脑端：剪贴板后端、xdotool/tesseract 等系统工具）
