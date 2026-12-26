# pyext/shell.py —— Shell 命令执行：运行 shell 命令、获取输出
# ⚠️ 安全提示：不要执行用户输入的未过滤命令，防止命令注入
import subprocess
import os

_HOME = os.environ.get("HOME", ".")


def run(cmd, timeout=30, cwd=None):
    """执行 shell 命令，返回 {"ok": bool, "code": int, "stdout": str, "stderr": str}

    Args:
        cmd: 命令字符串或列表
        timeout: 超时秒数（默认 30）
        cwd: 工作目录（默认 workspace）

    Returns:
        {"ok": True, "code": 0, "stdout": "...", "stderr": "..."} 或
        {"ok": False, "code": 1, "stdout": "", "stderr": "错误信息"}
    """
    work_dir = cwd or _HOME
    try:
        result = subprocess.run(
            cmd,
            shell=isinstance(cmd, str),
            capture_output=True,
            text=True,
            timeout=timeout,
            cwd=work_dir
        )
        return {
            "ok": result.returncode == 0,
            "code": result.returncode,
            "stdout": result.stdout,
            "stderr": result.stderr
        }
    except subprocess.TimeoutExpired:
        return {"ok": False, "code": -1, "stdout": "", "stderr": f"命令超时（{timeout}s）"}
    except Exception as e:
        return {"ok": False, "code": -1, "stdout": "", "stderr": str(e)}


def run_bg(cmd, cwd=None):
    """后台执行命令（不等待完成），返回进程对象

    Args:
        cmd: 命令字符串或列表
        cwd: 工作目录

    Returns:
        subprocess.Popen 对象（可通过 .pid 获取进程 ID）
    """
    work_dir = cwd or _HOME
    try:
        proc = subprocess.Popen(
            cmd,
            shell=isinstance(cmd, str),
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            cwd=work_dir
        )
        return proc
    except Exception:
        return None


def output(cmd, timeout=30, cwd=None):
    """执行命令并只返回 stdout（简化用法）；失败返回 None"""
    result = run(cmd, timeout, cwd)
    return result["stdout"] if result["ok"] else None


def which(name):
    """查找命令路径；未找到返回 None"""
    result = run(f"which {name}", timeout=5)
    return result["stdout"].strip() if result["ok"] else None


def pidof(name):
    """查找进程 PID 列表（按名称）"""
    result = run(f"pidof {name}", timeout=5)
    if result["ok"] and result["stdout"].strip():
        return [int(p) for p in result["stdout"].strip().split()]
    return []


def kill(pid, signal=15):
    """发送信号给进程（默认 SIGTERM=15）"""
    result = run(f"kill -{signal} {pid}", timeout=5)
    return result["ok"]
