# codegen.py —— 语音编程（Step 19）：用 LLM 把自然语言需求生成可直接运行的 pyassist 脚本。
# 调用方向：Python → OpenAI 兼容 API（缺省 MiMo 云端）或本机 Ollama（与意图解析同一套后端配置）。
#
# 用法：
#   from pyext import codegen
#   r = codegen.generate_script("每30分钟提醒我喝水", provider="ollama")
#   # r = {"name":"喝水提醒","description":"每30分钟语音提醒喝水","code":"...",
#   #      "trigger":{"type":"cron","cron":"*/30 * * * *"} 或 {"type":"none"}}
#   # 失败：{"error": "原因"}
import json
import urllib.request
import urllib.error

from . import openai_llm
from .openai_llm import _extract_json, _record_usage

_TIMEOUT_MIMO = 180  # 云端推理模型（Kimi K 系列/mimo-v2.5）生成长代码慢，60s 实测不够
_TIMEOUT_OLLAMA = 180  # 本地小模型生成整段代码慢

# pyassist/pyext 能力速查（喂给模型的最小上下文；新能力要同步这里）
CHEATSHEET = """运行环境：Android 手机 PyAssist（Chaquopy Python 3.11），脚本在后台独立进程中执行。
硬约束：
- 没有终端、没有用户交互——禁用 input()，不要写需要 stdin 的逻辑
- 单次执行上限 5 分钟，超时强杀（状态 TIMEOUT）；确需长跑（轨迹记录/监控/采集类）在脚本头写一行
  `# long-run` 注释声明长任务——不受 5 分钟限制，用户可在通知栏「全部停止」或日志页随时停止；
  长任务里要有可观测输出（panel.set/log），别写无人知晓的死循环
- 工作目录是 App 的 workspace 私有目录，相对路径读写的是这里
- 网络请求一律加 timeout（手机网络不稳定）
- 反馈渠道只有 notify()（系统通知）和 toast()（Toast 提示）
- 传给 notify/toast/tts.speak 的文本参数本层会自动 str() 规范化，任何对象都可传，但别依赖非字符串语义
- 自顶向下顺序执行即可，脚本跑完自然结束
- 未捕获异常会把完整 traceback 写进日志并记 FAILED——不要自己包大 try/except 吞异常
- raise SystemExit 是正常退出（日志记 SUCCESS）

正确 API 调用（注意函数签名，不要发明不存在的方法）：
```python
from pyassist import notify, toast, clipboard, tts, device, intent_extra, voice, accessibility

# 系统通知（不是 notify.send()！）
notify(title="标题", text="正文", id=1001)   # id 相同会覆盖旧通知
toast("短提示")

# 剪贴板
s = clipboard.get()                          # 返回 str
clipboard.set("内容")

# TTS 朗读（阻塞到说完）
ok = tts.speak("朗读这段")

# MiMo 语音播报（联网合成，音色/风格可调）
ok = voice.speak("专注时间结束", voice="茉莉", style="温柔、平静的语气")
# voice: 冰糖/茉莉/苏打/白桦/Mia/Chloe/Milo/Dean

# 设备
device.vibrate(200)                          # 震动毫秒
info = device.battery()                      # {"level": 85, "charging": True}

# 触发上下文
args = intent_extra()                        # 本次触发上下文 dict

# 无障碍（需授权，未授权返回 None/False）
lines = accessibility.screen_text()          # list[str] | None
ok = accessibility.click(x, y)               # bool
accessibility.back()
```

pyext 增强库（开箱即用）：
```python
from pyext import store, logx, http, a11y, util, dstore, gesture, system, media, dev, comm, bt, popup, voice

# store：KV 持久化（跨次运行保留）
store.set("counter", store.get("counter", 0) + 1)
store.delete("key")                          # 删除（不存在无副作用）
store.keys()                                 # 全部 key 列表
store.clear()                                # 清空全部

# logx：分级日志
log = logx.get("tag"); log.i("信息"); log.w("警告"); log.e("错误")

# http：requests 封装，默认超时+重试
r = http.get("https://...", retries=2, timeout=10)
r = http.post("https://...", data={"k": "v"}, retries=2, timeout=10)   # 其余 kwargs 透传 requests
r.json(); r.text
path = http.download(url, "file.zip")

# dstore：脚本专属结构化存储（App「数据」页可见）
dstore.set("last_status", "运行正常")
dstore.append("pickups", {"code": "A123"})
dstore.get("last_status"); dstore.keys()

# a11y：无障碍高阶（需授权）
a11y.has_text("WLAN"); a11y.click_text("确定")
node = a11y.wait_text("确定", timeout=10)     # 返回节点 dict；超时/未授权返回 None
nodes = a11y.nodes()                         # 全部文本节点 [{"t":文本,"b":[l,t,r,b]}]；未授权返回 []
n = a11y.find("设置", contains=True)          # 第一个匹配节点 dict；找不到 None
path = a11y.dump()                           # 节点列表写入 workspace 文件，返回绝对路径；未授权 None

# gesture：手势（需无障碍授权）
gesture.tap(x, y); gesture.swipe(x1, y1, x2, y2)
gesture.scroll_down(); gesture.scroll_up()   # 内容向下/向上滚一屏
gesture.long_press(x, y, hold_ms=800)        # 绝对像素坐标长按；未授权返回 False
gesture.input_text("文本")

# system：全局操作
system.home(); system.launch("包名"); system.open_url("url")
pkg = system.current_app()
system.recents(); system.notifications(); system.quick_settings()   # 打开最近任务/通知栏/快捷设置；未授权 False
system.lock_screen()                         # 锁屏；未授权 False
system.share_text("文本")                    # 系统分享面板；无接收方 False
system.set_alarm(7, 30, label="起床")        # 经时钟 App 设闹钟（24 小时制）；失败 False

# media：媒体控制（播放控制需通知监听授权）
media.play_pause(); media.set_volume(20)
media.next(); media.previous()               # 下一曲/上一曲；无活跃媒体会话返回 False
media.volume_up(); media.volume_down()       # 音量加减一格（显示系统音量条）
v = media.get_volume(); mv = media.get_max_volume()

# dev：设备信息
w, h = dev.screen_size(); ssid = dev.wifi_ssid()
dev.set_brightness(128); loc = dev.location()

# gps：定位增强（需定位权限；location/track 会阻塞等待，注意 5 分钟脚本上限）
from pyext import gps
loc = gps.location(timeout=20, min_accuracy=30)   # 新鲜定位（精度≤30米才要；超时回退缓存）
loc = gps.last()                                   # 最近缓存定位（秒回，可能 None）
d = gps.distance(39.9042, 116.4074, 39.9100, 116.4130)   # 两点球面距离（米）
pts = gps.track(every=10, seconds=60)              # 轨迹采样（60 秒内每 10 秒一点）
total = gps.total_distance(pts)                    # 轨迹总长（米）
inside = gps.within_radius(loc, 39.9042, 116.4074, 500)  # 半径判定（地理围栏简版）
rm = dev.ringer_mode()                       # 0 静音 / 1 震动 / 2 响铃
dev.set_ringer_mode(2)                       # 设置铃声模式；失败（如 DND 限制）False
b = dev.brightness()                         # 系统亮度 0-255；读不到 -1

# comm：通信（需运行时权限）
comm.send_sms("10086", "查询余额"); comm.call("10086")

# bt：蓝牙（需权限，失败返回 []/{}/None）
bt.paired(); bt.connected(); bt.scan(timeout=5)
# GATT 读写（BLE 设备收发闭环；连接失败/超时按各函数约定返回）
svcs = bt.services("AA:BB:CC:DD:EE:FF")      # 服务发现：{service_uuid: [char_uuid, ...]}；失败 {}
data = bt.read(mac, service_uuid, char_uuid)             # 读特征值 bytes；失败 None
s = bt.read_text(mac, service_uuid, char_uuid)           # 读并解码 str；失败 None
data = bt.wait_notify(mac, service_uuid, char_uuid, timeout=15)  # 订阅通知等首条数据；超时 None
ok = bt.write(mac, service_uuid, char_uuid, b"\\x01\\x02")       # 写 bytes；免回应写 with_response=False 更快
ok = bt.write_text(mac, service_uuid, char_uuid, "hello")        # 编码后写文本（BLE 串口类设备）；成功 True
bt.write_chunked(mac, service_uuid, char_uuid, "很长的一句话...", chunk=60)  # 长文本自动分包（不断字）

# popup：全局弹窗（需悬浮窗权限）
popup.show("标题", "正文", timeout=5)
ans = popup.ask("输入", hint="提示", default="默认值")
ok = popup.confirm("确认", "确定执行吗？")    # True 确定 / False 取消 / None 超时或无权限
choice = popup.choose("选一个", ["A", "B"])   # 返回所选项；超时/无权限 None
popup.update(text="更新后的正文")             # 原位更新当前卡片；空串表示该项不动
popup.dismiss()                              # 立即关闭当前弹窗（新 show 会替换旧卡）

# local_tts：离线合成（模型未下载时 is_ready() False，speak 返回 False 可回退 voice.speak）
from pyext import local_tts
ok = local_tts.speak("本地播报")             # 阻塞播完；True 成功 / False 失败

# util：工具
@util.notify_error(title="脚本出错")   # 异常时发通知
with util.locked("backup"):            # 运行锁防重入
    ...
cfg = util.config({"city": "Beijing"}) # config.json 合并默认值

# fileops：文件操作（相对路径基于 workspace）
from pyext import fileops
fileops.exists("data.txt"); fileops.is_file("data.txt"); fileops.is_dir("logs")
content = fileops.read("config.json")           # 读文本，不存在返回 None
data = fileops.read_bytes("image.png")          # 读二进制
fileops.write("log.txt", "内容")                 # 写文本
fileops.write("log.txt", "追加", append=True)    # 追加
fileops.delete("temp.txt")                      # 删除文件/目录
fileops.copy("a.txt", "backup/a.txt")           # 复制
fileops.move("old.txt", "new.txt")              # 移动/重命名
fileops.mkdir("data/cache")                     # 创建目录
files = fileops.list_dir(".", "*.py")           # 列目录（通配符过滤）
# [{"name": "script.py", "is_dir": false, "size": 1234}, ...]
fileops.size("data.txt")                        # 文件大小（字节）
fileops.mtime("data.txt")                       # 修改时间（epoch 秒）

# shell：执行 Shell 命令
from pyext import shell
result = shell.run("ls -la")                    # {"ok": True, "code": 0, "stdout": "...", "stderr": ""}
output = shell.output("date +%Y-%m-%d")        # 只返回 stdout
proc = shell.run_bg("sleep 60 &")              # 后台执行
path = shell.which("python3")                   # 查找命令路径
pids = shell.pidof("com.pyassist")             # 查找进程 PID
shell.kill(12345)                               # 发送 SIGTERM

# calendar：日历操作（需 READ_CALENDAR/WRITE_CALENDAR 权限）
from pyext import calendar
events = calendar.today_events()                # 今天的事件
events = calendar.list_events(days=7)           # 未来 7 天事件
calendar.add_event(title="开会", dtstart_ms=..., location="会议室A")

# mimo_tts：自定义音色 TTS（voicedesign 模型）
from pyext import mimo_tts
mimo_tts.speak_voicedesign("你好呀", "可爱小女孩，嗲嗲的，甜甜的")
```

产物与面板状态（跨端/面板场景用）：
```python
from pyassist import result, panel

# result：产物回传（跨端调用 /call wait、运行日志下载页可见；非执行上下文返回 False）
result.file("out.png")                       # 登记文件产物（只取文件名拷入 outbox）
result.image("chart.png")                    # 图片产物（语义别名）
result.text("一行结果文本")                   # 短文本结果（响应 result_text 字段回传，上限 4KB）

# panel：面板状态回流（仅面板卡片触发的执行有效；手动跑/cron 调用是无害 no-op 返回 False）
panel.set("light_desk", "true")              # 写状态键（值转字符串存；开关语义写 "true"/"false"），卡片状态随之显示
panel.get("light_desk", default="off")       # 读上次写的状态（本机快照）
panel.log("已开启台灯")                       # 追加一行到面板输出卡（全面板共享，保留尾部 50 行）

# 面板私有数据层（4.0）：结构化 JSON、不刷卡面，本面板下所有脚本共享，配额 256KB/面板
panel.data_set("history", [12.5, 13.1])      # 存任意可 JSON 序列化值（列表/对象/数字）
panel.data_get("history", default=[])        # 读回原类型（不是字符串！）
panel.data_append("history", 13.8)           # 追加进列表键（超 500 条自动丢最旧，喂趋势图用）
panel.data_delete("history"); panel.data_keys()
# 存储选择：卡面显示→panel.set/get；面板私有数据→panel.data_*；全局跨面板→store；单脚本→dstore
```

跨脚本事件总线（进阶）：
```python
# pybus（顶层模块）：脚本间事件/共享状态/管道。发事件：from pybus import Bus; Bus.send("topic", data)
# 订阅侧脚本挂 PY_EVENT 触发器（config: {"topic":"主题"}），intent_extra() 里取 event_topic/event_data
```

触发上下文（intent_extra() 取值）：
- trigger="manual_run"：手动运行
- trigger="schedule"：cron 定时
- trigger="event"：系统事件（event=power_connected/screen_on/headset_plug 等）
- trigger="notification"：通知监听（package/title/text）
- trigger="share"：分享菜单（text/path）
- trigger="py_event"：内部事件（event_topic/event_data）

写被触发的脚本时，先校验 trigger 再干活：
```python
from pyassist import intent_extra
if intent_extra().get("event") != "power_connected":
    raise SystemExit   # 不是目标事件直接退出
```

节点脚本规范（工作流节点用）：
- 必须定义 run(inputs, config, ctx) 函数
- inputs: dict，输入端口的值（由上游节点连线传入）
- config: dict，节点配置项的值（用户在节点配置面板设置）
- ctx: WorkflowContext，工作流上下文
  - ctx.variables: dict，读写工作流变量
  - ctx.node_outputs: dict，读其他节点输出
  - ctx.get_var(key, default): 读变量
  - ctx.set_var(key, value): 写变量
- 返回值必须是 dict，key 对应输出端口 id
- 禁止 while True 循环，节点只做单次执行"""


def _build_context_section(context):
    """构建上下文信息段，注入 system prompt 让 AI 感知用户环境。"""
    if not context:
        return ""

    sections = []

    # 已有脚本
    scripts = context.get("scripts") or []
    if scripts:
        lines = []
        for s in scripts[:20]:  # 最多 20 个，避免 prompt 过长
            desc = (s.get("description") or "").strip()
            lines.append(f"- {s['name']}（id={s['id']}）{': ' + desc if desc else ''}")
        sections.append("用户已有脚本：\n" + "\n".join(lines))

    # 已有工作流
    workflows = context.get("workflows") or []
    if workflows:
        lines = [f"- {w['name']}（id={w['id']}）" for w in workflows[:10]]
        sections.append("用户已有工作流：\n" + "\n".join(lines))

    # 已安装包
    packages = context.get("packages") or []
    if packages:
        pkg_names = [p["name"] for p in packages[:30]]
        sections.append("已安装 Python 包：" + "、".join(pkg_names))

    # 设备状态
    device = context.get("device") or {}
    if device:
        parts = []
        if "battery" in device:
            parts.append(f"电量{device['battery']}%")
        if "charging" in device:
            parts.append("充电中" if device["charging"] else "未充电")
        if "ssid" in device and device["ssid"]:
            parts.append(f"WiFi: {device['ssid']}")
        if parts:
            sections.append("当前设备状态：" + "，".join(parts))

    if not sections:
        return ""

    return "\n\n【用户环境信息】\n" + "\n\n".join(sections) + "\n"


def generate_script(requirement, provider="openai", api_key=None, ollama_url=None, ollama_model=None, context=None, openai_base_url=None, openai_model=None, timeout_sec=None):
    """把自然语言需求生成脚本（上下文感知）。

    Args:
        requirement: 用户需求原文（如「写一个每30分钟提醒我喝水的脚本」）
        provider: openai | ollama（旧值 mimo 兼容，按 openai 处理）
        api_key: MiMo API Key（None 用内置）
        ollama_url / ollama_model: Ollama 后端配置（None 用默认）
        context: 上下文信息 dict（可选），包含：
            - scripts: 已有脚本列表 [{"id": int, "name": str, "description": str}]
            - workflows: 已有工作流列表 [{"id": int, "name": str}]
            - packages: 已安装包列表 [{"name": str, "version": str}]
            - device: 设备信息 {"battery": int, "charging": bool, "ssid": str}

    Returns:
        成功 {"name","description","code","trigger":{"type":"cron","cron":"..."} 或 {"type":"none"}}
        失败 {"error": "中文原因"}
    """
    requirement = (requirement or "").strip()
    if not requirement:
        return {"error": "需求为空"}

    # 构建上下文信息
    context_section = _build_context_section(context)

    system_prompt = """你是 PyAssist 脚本生成器。根据用户需求写一个可直接运行的 Python 脚本。

%s
%s

只输出 JSON（禁止 markdown 围栏和解释）：
{"name":"脚本名（中文，2-8字）","description":"一句话功能描述","code":"完整Python代码","trigger":{"type":"cron","cron":"分 时 日 月 周"}}

规则：
- code 必须完整可运行，禁止 TODO/占位/省略；用到的每个模块都必须显式 import（如 from pyassist import notify, tts）
- 需求涉及长时间运行（持续记录/监控/采集/等待）→ 脚本第一行写 `# long-run` 注释（长任务模式），并配 panel.set/log 让用户看到进展
- 优先用上面列的内置 API，不要发明不存在的接口
- 脚本只写「单次要执行的动作」：禁止 while True 循环、禁止长时间 sleep；周期触发完全由 trigger.cron 表达
- 需求提到「每天/每隔/定时/每 N 分钟」等周期 → trigger 必须给标准 5 段 cron（如 每30分钟="*/30 * * * *"、每天8点="0 8 * * *"）；没提周期 → trigger 为 {"type":"none"}
- 兼容 Python 3.11：f-string 内不要嵌套同名引号
- name 不含「脚本」二字；description 一句话说清干什么
- 如果用户需求与已有脚本类似，可以参考已有脚本的实现思路
- 如果需求可以用已有脚本组合实现，建议用户使用工作流

常见错误（必须避免）：
- ❌ notify.send("标题","内容") → ✅ notify(title="标题", text="内容")
- ❌ input() → ✅ 禁止使用，没有用户交互
- ❌ while True → ✅ 禁止，脚本只写单次执行
- ❌ requests.get(url) 没有 timeout → ✅ requests.get(url, timeout=10)
- ❌ open("/sdcard/...") → ✅ open("相对路径")，工作目录是 workspace

示例（照着这个格式与质量输出）：
需求：每30分钟提醒我喝水
输出：{"name":"喝水提醒","description":"每30分钟提醒喝水","code":"from pyassist import notify, tts\\nnotify(title=\"喝水提醒\", text=\"该喝水啦\")\\ntts.speak(\"该喝水啦\")","trigger":{"type":"cron","cron":"*/30 * * * *"}}

需求：获取当前天气并通知
输出：{"name":"天气播报","description":"获取当前天气并发送通知","code":"import requests\\nfrom pyassist import notify\\n\\nr = requests.get(\"https://wttr.in/?format=j1\", timeout=10)\\ndata = r.json()\\ncurrent = data[\"current_condition\"][0]\\ntemp = current[\"temp_C\"]\\ndesc = current[\"weatherDesc\"][0][\"value\"]\\nnotify(title=\"天气播报\", text=f\"当前温度{temp}°C，{desc}\")","trigger":{"type":"none"}}""" % (CHEATSHEET, context_section)

    messages = [
        {"role": "system", "content": system_prompt},
        {"role": "user", "content": requirement},
    ]
    # 本地小模型输出不稳定，解析/校验失败自动重试一次
    last_err = "未知错误"
    for attempt in (1, 2):
        content, err = _chat(messages, provider, api_key, ollama_url, ollama_model, openai_base_url, openai_model,
                             timeout_sec=timeout_sec)
        if err:
            return {"error": err}
        result, perr = _parse_output(content)
        if perr is None:
            return result
        last_err = perr
        print("[codegen] 第 %d 次生成不合格（%s）%s" % (attempt, perr, "，重试" if attempt == 1 else "，放弃"))
    return {"error": last_err}


def _parse_output(content):
    """解析模型输出。返回 (result_dict, None) 或 (None, 错误描述)。"""
    parsed = _extract_json(content)
    if parsed is None:
        # E4：解析失败留痕（重试后仍失败时日志里有原始输出可离线定位）
        print("[codegen] 输出非 JSON，原始头部: %s" % (content or "")[:200].replace("\n", " "))
        return None, "模型没按格式输出，换个说法再试"
    name = (parsed.get("name") or "").strip() if isinstance(parsed.get("name"), str) else ""
    code = _coerce_code(parsed.get("code"))
    if not name or not code:
        return None, "模型输出缺 name/code 字段"
    # 语法校验：生成代码必须能编译（不执行）
    try:
        compile(code, name, "exec")
    except SyntaxError as e:
        return None, "生成的代码有语法错误（第%s行），请重试" % e.lineno
    # E6：静态校验（import 目标存在性 / API 误用），失败带行号重试
    from . import codecheck
    errs = codecheck.validate(code)
    if errs:
        print("[codegen] 静态校验未通过: %s" % "；".join(errs[:3]))
        return None, "代码静态校验未通过：%s，请修正后重试" % "；".join(errs[:3])
    trigger = parsed.get("trigger") if isinstance(parsed.get("trigger"), dict) else None
    # 小模型常把 trigger 塞进 code 对象里（{"code":{"trigger":{...},"code":"..."}），捞回来
    if trigger is None and isinstance(parsed.get("code"), dict):
        t2 = parsed["code"].get("trigger")
        if isinstance(t2, dict):
            trigger = t2
    if trigger is None:
        trigger = {"type": "none"}
    if trigger.get("type") == "cron":
        cron = (trigger.get("cron") or "").strip()
        if not _valid_cron(cron):
            trigger = {"type": "none"}
        else:
            trigger = {"type": "cron", "cron": cron}
    else:
        trigger = {"type": "none"}
    return {
        "name": name,
        "description": (parsed.get("description") or "").strip() if isinstance(parsed.get("description"), str) else "",
        "code": code,
        "trigger": trigger,
    }, None


def _coerce_code(raw):
    """小模型可能把 code 输出成对象（{"python": "..."}）或其他怪结构，尽力抠出代码字符串。"""
    if isinstance(raw, str):
        return raw.strip()
    if isinstance(raw, dict):
        for key in ("code", "python", "content", "script"):
            v = raw.get(key)
            if isinstance(v, str) and v.strip():
                return v.strip()
        # 单值对象：取唯一的字符串值
        strs = [v for v in raw.values() if isinstance(v, str) and v.strip()]
        if len(strs) == 1:
            return strs[0].strip()
    return ""


def _valid_cron(expr):
    """校验 5 段 cron 表达式。优先 croniter（设备上有）；没有 croniter 退化为字段数+字符集+数值范围检查。"""
    if not expr:
        return False
    try:
        from croniter import croniter
        return croniter.is_valid(expr)
    except ImportError:
        parts = expr.split()
        if len(parts) != 5:
            return False
        import re
        # 分/时/日/月/周 各自的合法取值范围
        ranges = [(0, 59), (0, 23), (1, 31), (1, 12), (0, 7)]
        for part, (lo, hi) in zip(parts, ranges):
            if not re.fullmatch(r"[\d*,/\-\?LW#]+", part):
                return False
            # 对纯数字端点做范围校验（覆盖 */n、A-B、A-B/n、逗号列表；L/W/? 等非数字跳过）
            for token in re.split(r"[,/]", part):
                for endpoint in token.split("-"):
                    if endpoint.isdigit() and not (lo <= int(endpoint) <= hi):
                        return False
        return True
    except Exception:
        return False


def _chat(messages, provider, api_key, ollama_url, ollama_model, openai_base_url=None, openai_model=None,
          timeout_sec=None):
    """双后端 chat 调用。返回 (content, error)，二者必有一为 None。
    timeout_sec: 请求超时秒数（设置页「请求超时」），None/<=0 用内置默认。"""
    if provider == "ollama":
        from . import ollama_llm
        url = (ollama_url or ollama_llm.DEFAULT_URL).rstrip("/") + "/api/chat"
        payload = json.dumps({
            "model": ollama_model or ollama_llm.DEFAULT_MODEL,
            "messages": messages,
            "stream": False,
            "format": "json",
            "options": {"temperature": 0.2},
        }).encode("utf-8")
        req = urllib.request.Request(url, data=payload, method="POST",
                                     headers={"Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(req, timeout=timeout_sec or _TIMEOUT_OLLAMA) as resp:
                result = json.loads(resp.read().decode("utf-8"))
            return result["message"]["content"], None
        except urllib.error.URLError as e:
            return None, "连不上本地大模型：%s" % getattr(e, "reason", e)
        except Exception as e:
            return None, "本地大模型请求失败：%s" % e
    # OpenAI 兼容云端：openai_base_url 非空=自定义平台（DeepSeek/通义/OpenAI 等），缺省内置 MiMo 端点
    use_model = openai_model or openai_llm.DEFAULT_MODEL
    url = openai_llm.chat_url(openai_base_url)
    try:
        with openai_llm.post_chat(url, {
            "model": use_model,
            "messages": messages,
            "temperature": 0.2,
            # 长代码生成必须显式给输出上限：不显式给时服务端按默认上限把 code JSON 拦腰截断
            "max_tokens": openai_llm.resolve_max_tokens(),
        }, openai_llm.auth_headers(api_key, openai_base_url), timeout_sec or _TIMEOUT_MIMO) as resp:
            result = json.loads(resp.read().decode("utf-8"))
        _record_usage(result.get("usage"), use_model)  # P3 用量统计
        choice = (result.get("choices") or [{}])[0]
        if choice.get("finish_reason") == "length":
            return None, "模型输出超 max_tokens 上限被截断（需求拆小一点，或调大 agent_max_tokens）"
        return choice["message"]["content"], None
    except urllib.error.HTTPError as e:
        return None, openai_llm.http_err_detail(e)
    except Exception as e:
        return None, "大模型请求失败：%s" % e


def generate_node(requirement, category="通用", provider="openai", api_key=None, ollama_url=None, ollama_model=None, openai_base_url=None, openai_model=None, timeout_sec=None):
    """把自然语言需求生成工作流节点。

    Args:
        requirement: 用户需求原文（如「做一个天气查询节点」）
        category: 节点分类（如「网络」「系统」「工具」）
        provider: openai | ollama（旧值 mimo 兼容，按 openai 处理）
        api_key: MiMo API Key（None 用内置）
        ollama_url / ollama_model: Ollama 后端配置（None 用默认）

    Returns:
        成功 {"name","description","category","code","manifest":{"id","name","category","description","nodeType","ports":{"inputs":[],"outputs":[]}}}
        失败 {"error": "中文原因"}
    """
    requirement = (requirement or "").strip()
    if not requirement:
        return {"error": "需求为空"}

    system_prompt = """你是 PyAssist 工作流节点生成器。根据用户需求写一个可直接运行的 Python 节点脚本。

%s

节点脚本规范：
- 必须定义 run(inputs, config, ctx) 函数
- inputs: dict，输入端口的值（由上游节点连线传入）
- config: dict，节点配置项的值（用户在节点配置面板设置）
- ctx: WorkflowContext，工作流上下文（ctx.variables 读写变量，ctx.node_outputs 读其他节点输出）
- 返回值必须是 dict，key 对应输出端口 id

只输出 JSON（禁止 markdown 围栏和解释）：
{"name":"节点名（中文，2-8字）","description":"一句话功能描述","category":"分类","node_type":"action","code":"完整Python代码","manifest":{"id":"node_xxx","name":"节点名","category":"分类","description":"描述","nodeType":"action","ports":{"inputs":[{"id":"输入端口id","label":"显示名","type":"string","required":true}],"outputs":[{"id":"输出端口id","label":"显示名","type":"string"}]}}}

规则：
- code 必须完整可运行，禁止 TODO/占位/省略
- 优先用 pyassist/pyext 内置 API，不要发明不存在的接口
- 节点只做「单次执行的动作」，禁止 while True 循环
- manifest.ports.inputs 的 id 必须和 run() 函数参数名一致（除 inputs/config/ctx 外）
- manifest.ports.outputs 的 id 必须和 run() 返回 dict 的 key 一致
- node_type 一般为 "action"；如果是数据处理/转换节点，用 "data"
- manifest.id 格式为 "node_{函数名}"（英文小写下划线）
- 兼容 Python 3.11
- 网络请求一律加 timeout=10
- 禁止 input()，节点没有用户交互

常见错误（必须避免）：
- ❌ notify.send("标题","内容") → ✅ notify(title="标题", text="内容")
- ❌ requests.get(url) 没有 timeout → ✅ requests.get(url, timeout=10)
- ❌ while True → ✅ 禁止，节点只做单次执行

示例：
需求：做一个查询城市天气的节点
输出：
{"name":"天气查询","description":"查询指定城市的当前天气","category":"网络","node_type":"action","code":"import requests\\n\\ndef run(inputs, config, ctx):\\n    city = inputs.get(\"city\", \"北京\")\\n    try:\\n        r = requests.get(f\"https://wttr.in/{city}?format=j1\", timeout=10)\\n        data = r.json()\\n        current = data[\"current_condition\"][0]\\n        return {\\n            \"city\": city,\\n            \"temp\": current[\"temp_C\"],\\n            \"desc\": current[\"weatherDesc\"][0][\"value\"],\\n            \"humidity\": current[\"humidity\"]\\n        }\\n    except Exception as e:\\n        return {\"city\": city, \"temp\": \"\", \"desc\": str(e), \"humidity\": \"\"}","manifest":{"id":"node_weather","name":"天气查询","category":"网络","description":"查询指定城市的当前天气","nodeType":"action","ports":{"inputs":[{"id":"city","label":"城市名","type":"string","required":false}],"outputs":[{"id":"city","label":"城市","type":"string"},{"id":"temp","label":"温度","type":"string"},{"id":"desc","label":"天气描述","type":"string"},{"id":"humidity","label":"湿度","type":"string"}]}}}""" % CHEATSHEET

    messages = [
        {"role": "system", "content": system_prompt},
        {"role": "user", "content": "分类：%s\n需求：%s" % (category, requirement)},
    ]
    last_err = "未知错误"
    for attempt in (1, 2):
        content, err = _chat(messages, provider, api_key, ollama_url, ollama_model, openai_base_url, openai_model,
                             timeout_sec=timeout_sec)
        if err:
            return {"error": err}
        result, perr = _parse_node_output(content)
        if perr is None:
            return result
        last_err = perr
        print("[codegen] 第 %d 次节点生成不合格（%s）%s" % (attempt, perr, "，重试" if attempt == 1 else "，放弃"))
    return {"error": last_err}


def _parse_node_output(content):
    """解析节点生成模型输出。返回 (result_dict, None) 或 (None, 错误描述)。"""
    parsed = _extract_json(content)
    if parsed is None:
        return None, "模型没按格式输出，换个说法再试"
    name = (parsed.get("name") or "").strip() if isinstance(parsed.get("name"), str) else ""
    code = _coerce_code(parsed.get("code"))
    if not name or not code:
        return None, "模型输出缺 name/code 字段"
    # 语法校验
    try:
        compile(code, name, "exec")
    except SyntaxError as e:
        return None, "生成的代码有语法错误（第%s行），请重试" % e.lineno
    # 校验必须有 run 函数
    if "def run(" not in code:
        return None, "生成的代码缺少 run(inputs, config, ctx) 函数"
    # 校验 manifest
    manifest = parsed.get("manifest")
    if not isinstance(manifest, dict):
        return None, "模型输出缺 manifest 字段"
    if not manifest.get("id") or not manifest.get("name"):
        return None, "manifest 缺少 id/name"
    ports = manifest.get("ports") or {}
    if not isinstance(ports.get("outputs"), list) or len(ports["outputs"]) == 0:
        return None, "manifest 缺少输出端口"
    return {
        "name": name,
        "description": (parsed.get("description") or "").strip(),
        "category": (parsed.get("category") or "通用").strip(),
        "node_type": (parsed.get("node_type") or "action").strip(),
        "code": code,
        "manifest": manifest,
    }, None


# ─── 面板生成（AI 写面板） ───

# 面板图标键（与 PanelIcons.all 对齐；新图标要同步这里）
PANEL_ICON_KEYS = ("bulb power sun moon palette sliders tune bolt home speaker music tv camera "
                   "fan snow flame thermo drop leaf plug lock blinds car paw weather rain bell "
                   "clock chart sparkle robot antenna phone play refresh star heart wrench grid "
                   "ac heater washer fridge oven coffee vacuum purifier humidifier kettle "
                   "door motion smoke shield key siren lamp ceiling battery solar ev "
                   "pause prev next volume mic cast headphones gamepad "
                   "sleep movie dinner workout clean "
                   "calendar timer history settings warning check link globe message image "
                   "location wifi server bed bath garage")

# 卡片类型白名单（与 PanelModel 的 CardSpec2 @SerialName 对齐）
PANEL_CARD_TYPES = ("toggle", "slider", "segmented", "action", "scene", "status", "output", "web", "custom", "composite")
# 组合卡原语词表（与 Kotlin PanelModel.PrimitiveNode 对齐；新原语要同步这里）
PRIMITIVE_TYPES = {"row", "column", "spacer", "text", "badge", "icon", "progress", "sparkline", "divider",
                   "toggle", "slider", "segmented", "select", "button", "actionrow", "gauge", "image", "textfield",
                   "stepper", "box", "link", "kv", "list"}
LAYOUT_PRIMITIVES = {"row", "column", "box"}

PANEL_SCHEMA = """面板定义 JSON（panel.json，type 是卡片判别字段）：
{"name":"面板名","icon":"图标键","columns":2,"sections":[{"title":"分区名","cards":[卡片...]}]}

卡片类型与字段（id 英文小写下划线、面板内唯一；label 中文显示名）：
- toggle 开关卡：{"type":"toggle","id":"light_desk","label":"台灯","icon":"bulb","script":"脚本名","fixed":{"action":"toggle"},"binding":"开关值写入的参数名","stateKey":"状态键"}
- slider 滑条卡：{"type":"slider","id":"bright","label":"亮度","icon":"sun","script":"脚本名","fixed":{"action":"brightness"},"binding":"数值参数名","min":0,"max":100,"step":1,"unit":"%","stateKey":"状态键"}
- segmented 档位卡：{"type":"segmented","id":"mode","label":"色温","icon":"palette","script":"脚本名","fixed":{},"binding":"档位参数名","options":["冷白","暖黄"],"stateKey":"状态键"}
- action 动作卡：{"type":"action","id":"say_hi","label":"问好","icon":"speaker","script":"脚本名","fixed":{"text":"你好"},"confirm":"可选：执行前确认文案"}
- scene 场景卡（一串脚本顺序执行）：{"type":"scene","id":"home","label":"回家模式","icon":"home","confirm":"","steps":[{"label":"开灯","script":"脚本名","fixed":{}},{"label":"播报","script":"脚本名","fixed":{}}]}
- status 状态卡（只读展示）：{"type":"status","id":"temp","label":"温度","icon":"thermo","stateKey":"room_temp","stateScript":"可选：查询脚本名","unit":"°C"}
- output 输出卡（展示脚本 panel.log 的日志，一个面板最多一张）：{"type":"output","id":"out","label":"输出","icon":""}
- web 网页卡（内嵌 WebView 展示网页，如本地 dashboard/Home Assistant）：{"type":"web","id":"dash","label":"仪表盘","icon":"globe","url":"http://192.168.1.10:8123","height":220}（url 仅 http/https，height 可选默认 220）

组合卡（composite，4.0 高级卡型，需要图表/显隐/嵌入控件时用）：
{"type":"composite","id":...,"label":...,"icon":...,"span":1~3,"accent":"语义色token","visible":"表达式","tree":[原语...]}
可用原语（type 判别）：
- 布局：{"type":"row","children":[...],"gap":8}、{"type":"column","children":[...]}、{"type":"box","children":[...],"color":"surface"}（嵌套 ≤3 层、总节点 ≤40）
- 展示：{"type":"text","value":"室温 $temp °C","size":"label|body|title","bold":bool,"color":"token"}、{"type":"badge","text":"$wind","color":"token"}、{"type":"icon","name":"fan","size":22,"color":"token"}、{"type":"progress","key":"bright","max":100,"unit":"%"}、{"type":"sparkline","key":"hist","height":48,"color":"token","key2":"对比序列","threshold":阈值,"labels":true}（key 的状态值=逗号分隔数字，由脚本维护；key2/threshold/labels 可选）、{"type":"kv","keys":["温度","湿度"]}（键值对清单，键名即行标签）、{"type":"list","key":"hist","max":5}（历史记录，key=panel.data_append 的列表键）、{"type":"divider"}
- 输入：{"type":"toggle","label":...,"binding":...,"script":...,"fixed":{...},"stateKey":...}、slider（含 min/max/step/unit）、segmented（含 options）——语义同同名卡片；{"type":"select","label":...,"binding":...,"stateKey":...,"options":[...],"script": 可选}（下拉选择，选项 >4 个时用它替代 segmented）
- 动作：{"type":"button","label":...,"icon":...,"script":...,"fixed":{...},"confirm":...}、{"type":"actionrow","actions":[{icon,label,script,fixed}...]}、{"type":"link","label":...,"icon":"link","url":"https://..."}（跳网页，或改用 "panel":"目标面板目录名" 跳另一面板，url/panel 二选一）
- 仪表：{"type":"gauge","key":...,"max":...,"unit":...,"color":"token"}；图片：{"type":"image","src":"workspace 相对路径（支持 $键 引用）","height":160,"script": 可选（点按执行，如重新抓拍）}；文本输入：{"type":"textfield","label":...,"binding":...,"stateKey":...,"script": 可选,"numeric":true,"min":0,"max":100,"unit":"°C"}（numeric=数字输入，min<max 时钳值域）；步进：{"type":"stepper","key":...,"min":...,"max":...,"step":...,"unit":...}
visible 表达式："$key == '值'"、支持 &&/||/!/>/</!=，$键 引用面板状态（开关写 true/false 字符串，表达式写 $power == 'true'）。
脚本引用规则（严格遵守）：
- 卡片的 script/stateScript/steps[].script 一律填【脚本名】，不带 .py 后缀
- 引用用户已有脚本：用清单里的现成脚本名
- 需要新脚本：脚本名必须出现在输出的 scripts 数组里，且 scripts 里给出完整代码

面板脚本编写要点（在 CHEATSHEET 之上追加）：
- 脚本用 intent_extra() 读卡片传入的参数（binding 指定的键 / fixed 的固定键值）
- 有 stateKey 的卡：脚本执行后调 pyassist.panel.set("状态键", "当前值") 回写状态，卡片才会显示对的状态
  写法：import pyassist; pyassist.panel.set("light_desk", "true")（开关语义写 "true"/"false" 字符串，UI 兼容 on/off/1/0）
- pyassist.panel.log("一行日志") 追加到 output 卡
- 面板上下文之外（手动跑/cron）调 panel API 是无害 no-op，不用判空"""


def generate_panel(requirement, scripts=None, provider="openai", api_key=None, ollama_url=None, ollama_model=None, openai_base_url=None, openai_model=None, timeout_sec=None):
    """把自然语言需求生成控制面板（面板2.0：panel.json + 卡片引用的新脚本）。

    Args:
        requirement: 用户需求原文（如「做一个智能灯面板，能开关台灯和调亮度」）
        scripts: 已有脚本清单 [{"id","name","description"}]，供引用/避免重名
        provider/api_key/ollama_*: 同 generate_script

    Returns:
        成功 {"name","icon","columns","sections":[...],"scripts":[{"name","description","code"}]}
        失败 {"error": "中文原因"}
    """
    requirement = (requirement or "").strip()
    if not requirement:
        return {"error": "需求为空"}

    existing = [s.get("name", "") for s in (scripts or []) if s.get("name")]
    existing_lines = "、".join(existing) if existing else "无"

    system_prompt = """你是 PyAssist 面板生成器。根据用户需求生成「智能家居式控制面板」定义和卡片引用的新脚本。

%s

%s

图标键（icon 字段只能从这里选）：%s

用户已有脚本（可直接引用其名字）：%s

只输出 JSON（禁止 markdown 围栏和解释）：
{"name":"面板名","icon":"home","columns":2,"sections":[...],"scripts":[{"name":"脚本名","description":"一句话","code":"完整Python代码"}]}

规则：
- 面板尽量贴合需求组织分区（sections），一个分区放同类卡
- 没有新脚本时 scripts 输出 []；脚本 code 必须完整可运行，禁止 TODO/占位
- 开关/滑条/档位卡的脚本必须用 pyassist.panel.set() 回写 stateKey 对应的状态
- 兼容 Python 3.11：f-string 内不要嵌套同名引号""" % (CHEATSHEET, PANEL_SCHEMA, PANEL_ICON_KEYS, existing_lines)

    messages = [
        {"role": "system", "content": system_prompt},
        {"role": "user", "content": requirement},
    ]
    last_err = "未知错误"
    for attempt in (1, 2):
        content, err = _chat(messages, provider, api_key, ollama_url, ollama_model, openai_base_url, openai_model,
                             timeout_sec=timeout_sec)
        if err:
            return {"error": err}
        result, perr = _parse_panel_output(content, set(existing))
        if perr is None:
            return result
        last_err = perr
        print("[codegen] 第 %d 次面板生成不合格（%s）%s" % (attempt, perr, "，重试" if attempt == 1 else "，放弃"))
    return {"error": last_err}


def _parse_panel_output(content, existing_names):
    """解析面板生成输出。existing_names=已有脚本名集合（校验引用用）。
    返回 (result_dict, None) 或 (None, 错误描述)。"""
    parsed = _extract_json(content)
    if parsed is None:
        return None, "模型没按格式输出，换个说法再试"
    name = (parsed.get("name") or "").strip() if isinstance(parsed.get("name"), str) else ""
    if not name:
        return None, "模型输出缺面板名 name"
    sections = parsed.get("sections")
    if not isinstance(sections, list):
        return None, "模型输出缺 sections 数组"

    # 新脚本：校验 name/code + 语法编译
    new_scripts = []
    new_names = set()
    raw_scripts = parsed.get("scripts")
    if raw_scripts is None:
        raw_scripts = []
    if not isinstance(raw_scripts, list):
        return None, "scripts 字段必须是数组"
    for i, s in enumerate(raw_scripts):
        if not isinstance(s, dict):
            return None, "scripts[%d] 不是对象" % i
        sname = (s.get("name") or "").strip() if isinstance(s.get("name"), str) else ""
        scode = _coerce_code(s.get("code"))
        if not sname or not scode:
            return None, "scripts[%d] 缺 name/code" % i
        try:
            compile(scode, sname, "exec")
        except SyntaxError as e:
            return None, "脚本「%s」代码有语法错误（第%s行），请重试" % (sname, e.lineno)
        new_names.add(sname)
        new_scripts.append({
            "name": sname,
            "description": (s.get("description") or "").strip() if isinstance(s.get("description"), str) else "",
            "code": scode,
        })

    # 卡片校验：type 白名单 + 引用闭环（新脚本 ∪ 已有脚本 ∪ @库引用）
    card_count = 0
    ref_errs = []

    def _check_ref(ref, where):
        if not isinstance(ref, str) or not ref.strip():
            ref_errs.append("%s 缺脚本引用" % where)
        elif not ref.startswith("@") and ref not in new_names and ref not in existing_names:
            ref_errs.append("%s 引用了不存在的脚本「%s」" % (where, ref))

    def _check_card(c, where):
        nonlocal card_count
        if not isinstance(c, dict):
            ref_errs.append("%s 不是对象" % where)
            return
        ctype = c.get("type")
        if ctype not in PANEL_CARD_TYPES:
            ref_errs.append("%s 的 type「%s」非法" % (where, ctype))
            return
        card_count += 1
        if ctype == "output":
            return
        if ctype == "web":
            url = c.get("url")
            if not isinstance(url, str) or not url.startswith(("http://", "https://")):
                ref_errs.append("%s 网页卡 url 必须以 http(s):// 开头" % where)
            return
        if ctype == "status":
            if c.get("stateScript"):
                _check_ref(c["stateScript"], "%s.stateScript" % where)
            return
        if ctype == "scene":
            steps = c.get("steps")
            if not isinstance(steps, list) or not steps:
                ref_errs.append("%s 场景卡缺 steps" % where)
            else:
                for j, st in enumerate(steps):
                    _check_ref((st or {}).get("script"), "%s.steps[%d]" % (where, j))
            return
        # 组合卡（4.0 R1）：原语树结构 + 树内脚本引用闭环
        if ctype == "composite":
            tree = c.get("tree")
            if not isinstance(tree, list) or not tree:
                ref_errs.append("%s 原语树为空" % where)
                return
            count = [0]

            def walk_comp(nodes, depth):
                if depth > 3:
                    ref_errs.append("%s 原语树嵌套超过 3 层" % where)
                    return
                for nd in nodes:
                    count[0] += 1
                    if count[0] > 40:
                        ref_errs.append("%s 原语节点超过 40 个" % where)
                        return
                    if not isinstance(nd, dict):
                        ref_errs.append("%s 原语节点不是对象" % where)
                        continue
                    t = nd.get("type")
                    if t not in PRIMITIVE_TYPES:
                        ref_errs.append("%s 未知原语类型 %s" % (where, t))
                        continue
                    if t in LAYOUT_PRIMITIVES:
                        walk_comp(nd.get("children") or [], depth + 1)
                    if t in ("toggle", "slider", "segmented", "select", "button", "image"):
                        s = nd.get("script")
                        if isinstance(s, str) and s and not s.startswith("@") \
                                and s not in new_names and s not in existing_names:
                            ref_errs.append("%s.%s 引用了不存在的脚本「%s」" % (where, t, s))
                    if t == "actionrow":
                        for a in nd.get("actions") or []:
                            s = (a or {}).get("script")
                            if isinstance(s, str) and s and not s.startswith("@") \
                                    and s not in new_names and s not in existing_names:
                                ref_errs.append("%s.actionrow 引用了不存在的脚本「%s」" % (where, s))

            walk_comp(tree, 1)
            return
        # custom 卡没有顶层 script 字段（动作在 actions/tap 上），跳过主引用检查
        if ctype != "custom":
            _check_ref(c.get("script"), where)
        else:
            # custom 卡的 actions/tap 引用要查
            for j, a in enumerate(c.get("actions") or []):
                _check_ref((a or {}).get("script"), "%s.actions[%d]" % (where, j))
            tap = c.get("tap")
            if isinstance(tap, dict) and tap.get("script"):
                _check_ref(tap.get("script"), "%s.tap" % where)

    for si, sec in enumerate(sections):
        cards = (sec or {}).get("cards")
        if not isinstance(cards, list):
            return None, "sections[%d] 缺 cards 数组" % si
        for ci, card in enumerate(cards):
            _check_card(card, "卡[%d.%d]" % (si, ci))

    if card_count == 0:
        return None, "面板一张卡片都没有"
    if ref_errs:
        return None, "；".join(ref_errs[:3])

    icon = (parsed.get("icon") or "").strip()
    if icon not in PANEL_ICON_KEYS.split():
        icon = "home"
    columns = parsed.get("columns")
    columns = columns if isinstance(columns, int) and columns in (1, 2, 3) else 2

    return {
        "name": name,
        "icon": icon,
        "columns": columns,
        "sections": sections,
        "scripts": new_scripts,
    }, None
