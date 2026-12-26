# 微信播报 + 语音内联回复（phone-only 模板组）

> 注：本组只有手机端脚本（无 pc_*）——通知内联回复是手机独有能力，桌面端无对应面。
> 目录约定仍遵循仓根 `scripts/README.md`：一组一文件夹、README 带部署步骤与排错表。

## 场景

微信通知到达（典型连蓝牙耳机/开车场景）→ 手机播报发送人与内容 → 语音问你是否回复 →
说了内容 → 复述确认 → 确认即内联回复（微信通知的「回复」动作，不打开 App）。

## 部署步骤

1. PyAssist → 脚本页 → 新建脚本 → 粘贴 `phone_wechat_reply.py` 全文 → 保存
2. 触发器：新建「通知」触发器，包名 `com.tencent.mm`；建议加条件（蓝牙耳机连接/屏幕关闭）
3. 前置授权：设置 → 权限与授权 → 通知监听（已授权）；语音唤醒服务运行中（语音问答依赖它）
4. 触发一次微信消息验证：播报 → 问「要回复吗」→ 说内容 → 复述确认 → 说「发送」→ 发出

## 排错表

| 现象 | 排查 |
|---|---|
| 播完不收尾、不问回复 | 该通知无内联回复动作（replyIndex=-1）：微信版本/通知形态不含「回复」按钮 |
| 问了但回复没发出 | 看运行日志 notify_ops.reply 的 error；通知可能已消失（key 失效），重发一条再试 |
| 语音无应答 | 语音唤醒服务未运行；`voice.ask` 超时默认 12s |
| 误发了消息 | 复述确认环节说「不/取消」即可中止；确认词表见脚本 `_CONFIRM_WORDS` |

## 契约依赖

- extras `key` / `replyIndex`：`tools/tests/vectors/notify_event.json`（NotifyListenerService 到达通道注入）
- 回复通道：`pyassist/notify_ops.py`（→ AgentApi → NotifyOpsService → NotifyActions）
