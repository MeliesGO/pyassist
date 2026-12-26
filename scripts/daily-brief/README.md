# 每日简报（双端联动组）

**场景**：每晚 9 点，手机收集当天天气和自身电量 → 电脑用 Pillow 生成一张深色简报卡（PNG）
→ 卡片自动回传手机收件箱 → 手机语音播报摘要 + 弹系统通知。

```
手机 cron 触发 ──► 收集天气/电量 ──► remote.call_file 调电脑
                                        │ extras（城市/温度/电量…）
                                        ▼
                                  电脑 Pillow 画简报卡
                                  result.image + result.text
                                        │ 产物回传（≤256KB 内联）
                                        ▼
                        手机收件箱看图 + 语音播报 + 通知
```

**覆盖能力**：cron 触发、extras 传参、`@param` 声明、跨端调用（`remote.call_file`）、
产物回传（`result.image/text`）、收件箱、语音播报降级（系统 TTS → 网络合成）、dstore 数据页。

## 部署步骤

**电脑端（PyAssist-Desktop）**
1. 桌面端新建脚本「每日简报」，粘贴 `pc_daily_brief.py` 内容
2. 包管理安装 `pillow`
3. 「对外暴露」别名设为 `daily_brief`（**必须，手机按别名调用**）
4. （可选）确认系统有中文字体，否则卡片中文变方块：`fc-list :lang=zh`

**手机端（PyAssist App）**
1. 新建脚本「每日简报」，粘贴 `phone_daily_brief.py` 内容
2. 把顶部 `DEVICE` 改成你「设备管理」页里电脑的名字（如 `My-PC`）
3. 挂 cron 触发器：`0 21 * * *`
4. **先手动运行一次验证**：电脑在线时，日志应看到 `电脑响应 status=SUCCESS，产物 1 个`；
   然后去「设备管理 → 收件箱」看简报卡，手机同时语音播报

## 排错

| 现象 | 排查 |
|---|---|
| 「不在线，简报生成失败」通知 | 电脑端 App 未启动 / 不在同一局域网（或 Tailscale 组网）；手机端 DEVICE 名字与设备管理页不一致 |
| 电脑端日志报 `No module named 'PIL'` | 电脑端包管理没装 pillow |
| 卡片中文是方块 | 系统无中文字体：`sudo apt install fonts-noto-cjk` |
| 播报没声 | 系统 TTS 无引擎且网络不通（voice.say 需联网）；媒体音量被静音 |
