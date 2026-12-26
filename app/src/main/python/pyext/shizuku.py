# pyext/shizuku.py —— Shizuku shell 级命令执行（uid 2000）：cmd/input/settings/appops/pm 类无需 root
# 调用方向：Python → Kotlin ShizukuApi（PyAssistBridge.shizuku）→ ShizukuBridge → Shizuku.newProcess
# 完全可选能力：Shizuku 未安装/未启动/未授权/开关未开时返回结构化错误与可操作引导文案，不抛异常。
# 安全：脚本调用开关默认关（工具 → Shizuku 打开「允许脚本使用 Shizuku」），授权+开关双闸门；
# 每次调用在 Kotlin 侧落审计日志（filesDir/logs/shizuku_audit.log）。
import json

from pyassist import _bridge

# 与 Kotlin ShizukuBridge.stateName 对拍（桥 JSON 协议字段，改需双端同步）
STATES = ("not_installed", "not_running", "not_authorized", "ready")

_MAX_TIMEOUT = 600  # 与 Kotlin MAX_TIMEOUT_MS 一致（10 分钟）


def _sz():
    """Kotlin 侧 ShizukuApi 桥对象（Python → Kotlin）；桥缺席抛异常，由调用方归一。"""
    return _bridge.get_bridge().shizuku


def _err(msg, state=None):
    """统一错误形态（与 pyext.shell.run 同族键位，便于脚本同一套处理）。"""
    r = {"ok": False, "code": -1, "stdout": "", "stderr": msg, "error": msg}
    if state:
        r["state"] = state
    return r


def _state_dict():
    """桥状态查询 → dict；桥缺席/异常返回 None。"""
    try:
        raw = _sz().state()
        d = json.loads(raw) if raw else None
        return d if isinstance(d, dict) and d.get("ok") else None
    except Exception:
        return None


def state():
    """Shizuku 状态详单：{"state": "not_installed|not_running|not_authorized|ready",
    "enabled": bool（脚本调用开关）, "uid": int（2000=adb/0=root，未就绪为 -1）, "version": int, "sui": bool}；
    桥不可用（不在 PyAssist 内运行/旧版无此桥）返回 {"state": "bridge_missing", "enabled": False}"""
    d = _state_dict()
    if d is None:
        return {"state": "bridge_missing", "enabled": False, "uid": -1, "version": -1, "sui": False}
    return d


def available():
    """脚本可否立即执行：服务就绪 + 已授权 + 脚本开关开。False 时用 state() 拿原因与引导。"""
    d = _state_dict()
    return bool(d and d.get("state") == "ready" and d.get("enabled"))


def authorized():
    """Shizuku 侧授权是否已授予（服务在线前提下）；桥缺席/未运行一律 False。"""
    d = _state_dict()
    return bool(d and d.get("state") == "ready")


def run(cmd, timeout=30):
    """以 Shizuku shell（uid 2000）身份执行命令（sh -c 包装），同步等结果。

    Args:
        cmd: shell 命令字符串（限 8192 字符；大输入请落文件后在命令里引用路径）
        timeout: 超时秒数（默认 30，钳 1..600；超时进程被强杀，带回已收集的部分输出）

    Returns:
        {"ok": True, "code": 退出码, "stdout": str, "stderr": str, "truncated": bool（单边超 256KB 截断）} 或
        {"ok": False, "code": -1, "stdout": "", "stderr": 可操作引导文案, "error": 同左, "state": 状态词}
        注意：ok=True 仅代表执行链路成功，命令本身失败看 code（shell 失败是数据）。
    """
    cmd = (cmd or "").strip() if isinstance(cmd, str) else ""
    if not cmd:
        return _err("命令为空")
    try:
        timeout = int(timeout)
    except (TypeError, ValueError):
        timeout = 30
    timeout = max(1, min(timeout, _MAX_TIMEOUT))
    try:
        raw = _sz().run(cmd, timeout)
    except Exception as e:
        return _err("Shizuku 桥不可用（%s）——脚本须在 PyAssist 内运行且 App 版本支持 Shizuku" % e)
    try:
        r = json.loads(raw) if raw else None
    except ValueError:
        r = None
    if not isinstance(r, dict):
        return _err("Shizuku 桥返回不可解析")
    if not r.get("ok"):
        msg = r.get("error") or "Shizuku 执行失败"
        out = _err(msg, r.get("state"))
        if r.get("stdout"):
            out["stdout"] = r["stdout"]
        if r.get("stderr") and r.get("stderr") != msg:
            out["stderr"] = "%s\n%s" % (msg, r["stderr"])
        if r.get("timeout"):
            out["timeout"] = True
        return out
    return {
        "ok": True,
        "code": int(r.get("exitCode", -1)),
        "stdout": r.get("stdout") or "",
        "stderr": r.get("stderr") or "",
        "truncated": bool(r.get("truncated")),
    }


def output(cmd, timeout=30):
    """执行命令并只返回 stdout（简化用法）；失败/不可用返回 None"""
    r = run(cmd, timeout)
    return r["stdout"] if r.get("ok") and r.get("code") == 0 else None
