# PyAssist 双端联动脚本模板组

本目录存放**双端联动场景脚本**：每个场景一个文件夹，手机端（PyAssist Android）与
电脑端（PyAssist-Desktop）脚本为一组，附部署说明。

## 目录结构约定

```
scripts/
└── <场景名>/
    ├── README.md          # 场景说明 + 部署步骤 + 排错表
    ├── phone_*.py         # 手机端脚本（粘贴进 PyAssist App）
    └── pc_*.py            # 电脑端脚本（粘贴进 PyAssist-Desktop）
```

## 场景索引

| 场景 | 链路 | 覆盖能力 |
|---|---|---|
| [daily-brief](daily-brief/)（每日简报） | 手机采集 → 电脑生成图卡 → 回传播报 | cron、跨端调用、产物回传、收件箱、语音播报 |
| [clipboard-sync](clipboard-sync/)（剪贴板互推） | 任一端复制 → 轮询发现 → 推送到对端（防回环） | cron 轮询、剪贴板、跨端调用、KV 持久化 |

## 使用通则

- **两端脚本不通用**：`phone_*.py` 只能在手机 App 跑，`pc_*.py` 只能在桌面端跑（API 表面不同，别放错端）
- 顶部常量（设备名/城市/token 等）先按自己环境改，再运行
- 跨端调用前提：两端在同一局域网（或 Tailscale 组网）且已在「设备管理」页完成配对绑定
- 写新场景时遵循同一约定：一组一文件夹、README 必带部署步骤与排错表
- 能力参考：`docs/pyassist-codegen-SKILL.md`（双端 API 全集与协作模式 A~D）
