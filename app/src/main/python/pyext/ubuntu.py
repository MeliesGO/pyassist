# pyext/ubuntu.py —— 内置 proot Ubuntu 环境（P0 spike 已真机验证：proot + Ubuntu 24.04 rootfs 在 app 内跑通）。
# 调用方向：Python → Kotlin UbuntuApi（PyAssistBridge.ubuntu）→ UbuntuEnvManager（files/ubuntu + APK 内置 proot）。
#
# 环境的安装/重置在主进程设置页「Ubuntu 环境」完成；脚本侧只读复用：is_ready 探测 + run 执行 +
# apt_install 便捷封装。每次执行自动把当前工作区根挂载到 /root/shared（脚本产物可直接落工作区）。
# 注意：run 是同步阻塞调用（最长 timeout 秒），stdout/stderr 合并收集，返回尾部输出。
import json

from pyassist import _bridge


def _ubuntu():
    """Kotlin 侧 UbuntuApi 桥对象（Python → Kotlin）。"""
    return _bridge.get_bridge().ubuntu


def is_ready():
    """内置 Ubuntu 环境是否就绪（False = 未安装，去设置页「Ubuntu 环境」一键安装）"""
    try:
        return bool(_ubuntu().isReady())
    except Exception:
        return False


def run(cmd, timeout=300):
    """在 Ubuntu 环境执行 shell 命令（bash -lc，stdout/stderr 合并，超时强杀），
    返回 {"ready": True, "exit_code": int, "output": 尾部输出(截8192字符)}；
    环境未就绪返回 {"ready": False}；桥调用失败/返回不可解析返回 None"""
    try:
        raw = _ubuntu().run(str(cmd), int(timeout))
    except Exception:
        return None
    if not raw:
        return None
    try:
        return json.loads(raw)
    except ValueError:
        return None


def apt_install(packages, timeout=900):
    """便捷封装：apt-get install -y <packages>（str 或 list，空格拼接）；装成功（exit_code==0）返回 True，
    未就绪/执行失败/非零退出返回 False"""
    if isinstance(packages, (list, tuple)):
        packages = " ".join(str(p) for p in packages)
    r = run("apt-get install -y %s" % packages, timeout=timeout)
    return bool(r and r.get("ready") and r.get("exit_code") == 0)
