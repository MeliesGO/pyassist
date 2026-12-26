---
name: pyassist-scripting
description: 为 PyAssist（Android 手机 Python 自动化工具）编写、修改、调试 Python 脚本时使用的环境说明与 API 参考
type: prompt
whenToUse: 用户要求编写、修改或调试将在 PyAssist App 内运行的 Python 脚本，或询问 pyassist API、触发器上下文、脚本运行环境相关问题时
---

# PyAssist 脚本编写指南

你要写的 Python 脚本将在 **PyAssist**（一个 Android  App，Chaquopy CPython 3.11）中运行，不是在普通电脑/服务器上。先读完本指南再动笔，下面的约束都是真机实测过的。

## 一、运行环境（硬约束）

- **解释器**：CPython 3.11（Chaquopy），脚本在 App 的后台独立进程中执行，**没有终端、没有用户交互**——禁用 `input()`，不要写需要 stdin 的逻辑
- **输出**：`print()` 和异常 traceback 实时进入 App 的运行日志页。调试就靠 print；脚本结束（成功/失败/超时/被停止）状态也进日志
- **超时**：单次执行上限 **5 分钟**，超时强杀（状态 TIMEOUT）。脚本必须能在 5 分钟内跑完；长循环务必能自己退出
- **工作目录**：相对路径读写的是 App 的 workspace 私有目录（持久化，如 `open("inbox.txt", "a")` 是推荐用法）。不要写 `/sdcard` 等绝对路径（无存储权限）
- **可用包**：
  - 预装：`requests`、`beautifulsoup4`、`croniter`（+ stdlib 全部）
  - 运行时安装：用户在"包管理"页可装**纯 Python 包**（如 `fake-useragent`、`webdav3`）；**numpy/pandas 等含 C 扩展的主流库也可以**——安装器会自动改用 Chaquopy 官方 Android 预编译 wheel（chaquo.com/pypi-13.1，原生依赖库已由引擎预载）。 Chaquopy 仓库没有的小众原生库仍不可用
  - 用了非预装包时，在交付说明里提醒用户去包管理页安装
- **网络**：可用（requests 记得加 `timeout=`，手机网络不稳定）
- **反馈渠道**：脚本无法弹窗，给用户的反馈只能走 `notify()`（系统通知）和 `toast()`

## 二、pyassist API（`from pyassist import ...`）

```python
from pyassist import notify, toast, clipboard, tts, device, intent_extra, accessibility

notify(title="标题", text="正文", id=1001)   # 发系统通知；id 相同会覆盖旧通知
toast("短提示")                               # Android Toast
s = clipboard.get()                          # 读剪贴板，返回 str（可能为空串）
clipboard.set("内容")
ok = tts.speak("朗读这段")                    # 阻塞到说完；设备无 TTS 引擎时返回 False（不崩）
device.vibrate(200)                          # 震动，毫秒
info = device.battery()                      # {"level": 85, "charging": True}
args = intent_extra()                        # 本次触发上下文 dict，手动运行时为 {}
```

**无障碍**（需用户在设置页开启无障碍服务，未开启时 `screen_text()` 返回 `None`，不会抛异常）：

```python
lines = accessibility.screen_text()   # 当前前台界面的全部文本，list[str] | None
ok = accessibility.click(x, y)        # 屏幕绝对像素坐标点击，返回 bool
accessibility.back()                  # 全局返回
```

## 三、pyext 增强库（`from pyext import ...`，App 内置，开箱即用）

在 pyassist 之上封装的高阶工具包，写脚本时优先用它而不是重新造轮子：

```python
from pyext import store, logx, http, a11y, util

# store：KV 持久化（workspace/pyext_store.json，跨次运行保留）
store.set("counter", store.get("counter", 0) + 1)

# logx：分级日志，e 级自动落 workspace/logs/error.log
log = logx.get("tag"); log.i("信息"); log.w("警告"); log.e("错误")

# http：requests 封装，默认超时+重试
r = http.get("https://...", retries=2, timeout=10)
path = http.download(url, "file.zip")

# a11y：无障碍高阶（需无障碍授权，未授权 nodes() 返回 []）
if a11y.has_text("WLAN"):
    a11y.click_text("WLAN")          # 按文本找节点并点其中心
node = a11y.wait_text("确定", timeout=10)  # 轮询等待出现
a11y.dump()                          # 当前界面节点树存 workspace/screen_nodes.txt

# util
@util.notify_error(title="备份脚本")   # 异常时发通知再抛（日志仍有 traceback）
with util.locked("backup"):           # 运行锁：上次执行未结束/600s 内重入则静默退出
    ...
cfg = util.config({"city": "Beijing"})  # workspace/config.json 合并默认值，用户可手改

# dstore：脚本专属结构化存储（App 底部导航「数据」页可视化，不用翻日志）
dstore.set("last_status", "运行正常")          # 写键值（自动记录写入时间）
dstore.append("pickups", {"code": "A123"})     # 追加到列表（收集型场景，默认截断 1000 条）
dstore.get("last_status"); dstore.keys(); dstore.delete("k"); dstore.clear()

# gesture：手势（需无障碍授权，未授权返回 False）
gesture.tap(x, y); gesture.long_press(x, y, hold_ms=800)
gesture.swipe(x1, y1, x2, y2, duration_ms=300)
gesture.scroll_down(); gesture.scroll_up()
gesture.input_text("文本")            # 向当前焦点输入框注入文本（先 click_text 点输入框）

# system：全局操作与 App 控制
system.home(); system.recents(); system.notifications(); system.lock_screen()
system.launch("com.android.settings")  # 拉起 App（包名）
system.open_url("https://..."); system.share_text("分享内容")
pkg = system.current_app()            # 当前前台 App 包名（无障碍未授权为 ""）
system.set_alarm(7, 30, "起床")

# media：媒体与音量（播放控制需通知监听授权）
media.play_pause(); media.next(); media.previous()
media.volume_up(); media.volume_down(); media.set_volume(20)
v = media.get_volume(); mx = media.get_max_volume()

# dev：设备信息
w, h = dev.screen_size()
ssid = dev.wifi_ssid()                # 需定位权限，无权限 ""
dev.set_brightness(128)               # 需"写入系统设置"权限（设置页可跳）
loc = dev.location()                  # 需定位权限 → {"lat","lng","provider"} | None
dev.set_ringer_mode(2)                # 0静音/1震动/2响铃

# comm：通信（需运行时权限，设置页"扩展权限"可申请；返回 "ok" 或 "no_permission"/错误串）
comm.send_sms("10086", "查询余额")
comm.call("10086")                    # 直接拨号，慎用

# bt：蓝牙（需蓝牙运行时权限，设置页可申请；失败统一返回 []/{}/None 不抛异常）
bt.is_enabled()
bt.paired()                           # 已配对设备 [{"name","mac","type"}]，type=CLASSIC/BLE/DUAL
bt.connected()                        # 已连接设备 [{"name","mac","profile","battery"}]（battery 恒 -1，系统 API 限制）
bt.scan(timeout=5)                    # 扫描附近 BLE 设备 [{"name","mac","rssi"}]
bt.services(mac, timeout=10)          # 连接并发现 GATT 服务 → {service_uuid: [char_uuid,...]}
data = bt.read(mac, service, char)    # 读特征值 → bytes | None
name = bt.read_text(mac, "00001800-0000-1000-8000-00805f9b34fb",
                    "00002a00-0000-1000-8000-00805f9b34fb")          # 读设备名（文本便捷版）
val = bt.wait_notify(mac, service, char, timeout=15)  # 订阅并等一条通知（温湿度计等传感器数据）

# voice：语音合成发声（百度翻译 TTS 公共接口 + 本地播放，不需要系统 TTS 引擎；首次合成需联网，分段有缓存）
ok = voice.say("你好，我是 PyAssist")        # spd 1-9 可调语速，越大越慢
# 推荐写法（系统引擎优先、网络合成兜底）：
if not tts.speak(msg):
    voice.say(msg)

# popup：全局弹窗（悬浮窗卡片，任何 App 上方都能弹；需悬浮窗权限，设置页"悬浮球"行可开）
ok = popup.show("标题", "正文", timeout=5)   # timeout 秒自动关；0=常驻直到点卡片关闭；无权限返回 False
popup.show("📦 取件码", code, timeout=0,
           buttons=[("复制", "copy", code),           # copy：复制 arg 到剪贴板
                    ("再提醒", "run", "15", {"when": "1h"}),  # run：运行脚本 id=arg，extras 合并第四参
                    ("关闭", "dismiss", "")])
ans = popup.ask("几分钟后提醒？", hint="1-4", default="3", timeout=60)  # 弹输入框阻塞等输入；取消/超时返回 None
popup.dismiss()                              # 立即关闭（同时只有一张，重复 show 自动替换）
```

## 四、触发上下文（`intent_extra()` 的取值）

脚本可被多种触发器唤起，用 `intent_extra()` 判断来源。**写被触发的脚本时，先校验 trigger/event 再干活**：

| trigger 值 | 来源 | extra 里额外的字段 |
|---|---|---|
| `manual_run` | App 里手动点运行 | 无 |
| `shortcut` / `widget` / `tile` / `floating` | 桌面快捷方式 / 小组件 / 磁贴 / 悬浮球 | 无 |
| `share` | 系统分享菜单 | `type`：`text`/`image`。文本：`text`=分享来的文本/链接；图片：`path`=已存到 workspace/shared 的图片绝对路径（`open(path, "rb")` 自行读取）、`mime`=图片类型 |
| `schedule` | cron 定时 | 无 |
| `event` | 系统事件 | `event`：`power_connected`/`power_disconnected`/`screen_on`/`screen_off`/`headset_plug`/`network_change`；网络事件另有 `transport`：`wifi`/`cellular` |
| `notification` | 通知监听 | `package`：来源 App 包名；`title`、`text`：通知标题/正文；`postTime`：毫秒时间戳字符串 |

模式示例（事件触发型脚本的标准开头）：

```python
from pyassist import intent_extra
if intent_extra().get("event") != "power_connected":
    raise SystemExit   # 不是目标事件直接退出，日志里不留失败记录
```

## 五、编写规范（交付给用户的脚本必须遵守）

1. 自顶向下顺序执行即可，脚本跑完自然结束；`raise SystemExit` 是正常退出（日志记 SUCCESS）
2. 未捕获异常会把完整 traceback 写进日志并记 FAILED——**不要**自己包大 try/except 吞异常，让它炸出来反而好排查
3. 网络请求一律 `requests.get(url, timeout=10)`
4. 循环等待类逻辑必须 `time.sleep()`，且总时长 << 5 分钟
5. 通知 id：同一用途用固定 id（覆盖旧通知），不同用途错开 id
6. 需要持久化的数据写 workspace 相对路径文件（JSON/文本均可），不要依赖全局变量（每次执行都是新解释器状态）

## 六、内置示例（App 列表页菜单"导入示例"可得，可直接参考/改造）

- **每日天气播报**：requests 取 wttr.in + notify + tts（cron `0 7 * * *`）
- **剪贴板收集器**：share 触发，把分享文本追加到 inbox.txt
- **充电自动备份**：power_connected 触发，webdav3 上传文件（需先在包管理装 `webdav3`）
- **取件码提取**：notification 触发，正则从快递通知提取取件码 → notify + 写剪贴板
- **屏幕文字速存**：accessibility.screen_text() → 写剪贴板

## 七、交付脚本时的说明模板

写完脚本后，用两三句话告诉用户：
1. 这段脚本怎么用——手动运行，还是要配哪种触发器（cron 表达式 / 事件类型 / 通知关键词 / 分享菜单）
2. 有没有需要在"包管理"页额外安装的纯 Python 包
3. 需要用户改的地方（城市、账号、Webhook 等常量集中放在脚本顶部）
