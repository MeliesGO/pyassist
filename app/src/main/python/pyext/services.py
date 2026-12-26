# pyext/services.py —— 常驻服务管家门面：upy supervisor 托管的 proot Ubuntu 常驻服务
# （定义/启停/日志/预设；服务定义真相源 = 工作区 services/<名>.json，用户可直改）。
# 调用方向：Python → Kotlin ServicesApi（PyAssistBridge.services）→ ServicesManager → upy worker svc_*。
# 完全可选能力：Ubuntu 未装 / worker 未起 / 桥缺席时返回结构化错误与可操作引导文案，不抛异常。
# 安全契约：服务进程跑在 proot 内、默认只听 127.0.0.1（对外须定义里显式 host 0.0.0.0）；
# 管理面只在本机回环（worker 8899），局域网到不了。
# noexec 契约：工作区（/root/shared）内核层 noexec——二进制要跑须 bins 登台（定义字段）或 stage_bin（一次性）。
import json
import os
import re
import shlex

from pyassist import _bridge

# 未就绪引导文案（与 agent 工具面/SYSTEM_PROMPT 同款措辞，改需三处同步）
GUIDE = "工具 → 服务管家（需先在「我的 → Ubuntu 环境」一键安装 Ubuntu 环境）"


def _svc():
    """Kotlin 侧 ServicesApi 桥对象（Python → Kotlin）；桥缺席抛异常，由 _call 归一。"""
    return _bridge.get_bridge().services


def _err(msg):
    """统一错误形态（与 pyext.shell/shizuku 同族键位）。"""
    return {"ok": False, "error": msg}


def _call(method, *args):
    """桥调用 + JSON 解析归一：桥缺席/异常/返回不可解析 → 结构化错误（不抛）。"""
    try:
        raw = getattr(_svc(), method)(*args)
    except Exception as e:
        return _err("服务桥不可用（%s）——%s" % (e, GUIDE))
    try:
        r = json.loads(raw) if raw else None
    except ValueError:
        r = None
    if not isinstance(r, dict):
        return _err("服务桥返回不可解析")
    return r


def ready():
    """管理面是否可用：{"ok": True} 或 {"ok": False, "error": 可操作引导文案}（不抛异常）"""
    return _call("ready")


def available():
    """可否立即管理/运行服务（False 时用 ready() 拿原因与引导）"""
    return bool(ready().get("ok"))


def list():
    """全部服务状态：{"ok": True, "services": [{name,state,pid,uptime_s,total_restarts,autostart,host,cmd,...}]}；
    state ∈ running/stopped/waiting(退避待重拉)/failed(连崩超限)/def_error(定义文件坏了)；失败语义同 ready()"""
    return _call("list")


def status(name):
    """单服务状态详单 {"ok": True, "service": {...}}；未知服务/未就绪 → {"ok": False, "error": ...}"""
    if not name:
        return _err("name 必填")
    return _call("status", str(name))


def start(name):
    """启动服务（幂等；failed 态手动复活也走这里）；{"ok": True} 或 {"ok": False, "error": ...}"""
    if not name:
        return _err("name 必填")
    return _call("start", str(name))


def stop(name):
    """显式停止（不再自动重拉；退避等待中的也取消）；{"ok": True} 或错误"""
    if not name:
        return _err("name 必填")
    return _call("stop", str(name))


def restart(name):
    """重启 = 停（若在跑/在等重拉）+ 起；{"ok": True} 或错误"""
    if not name:
        return _err("name 必填")
    return _call("restart", str(name))


def remove(name):
    """删除服务（运行中先停；定义文件删除，日志保留在工作区 services/logs/）；{"ok": True} 或错误"""
    if not name:
        return _err("name 必填")
    return _call("remove", str(name))


def tail_log(name, lines=200):
    """日志尾 N 行（默认 200，上限 1000；单服务日志 1MB 轮转）：{"ok": True, "lines": [...]} 或错误"""
    if not name:
        return _err("name 必填")
    try:
        lines = max(1, min(int(lines), 1000))
    except (TypeError, ValueError):
        lines = 200
    return _call("tailLog", str(name), lines)


def save(definition):
    """新建/更新服务定义（同名覆盖；运行中进程不动，下次 start 生效）：{"ok": True} 或 {"ok": False, "error": 校验原因}。
    definition = {"name","cmd","workdir"?,"env"?,"autostart"?,"restart"?,"host"?}——
    name 限 1-32 位字母/数字/_/-；workdir 默认 /root/shared（须 proot 内绝对路径）；
    restart ∈ no/on-failure(默认)/always；host 默认 127.0.0.1（对外须显式 0.0.0.0）"""
    if not isinstance(definition, dict):
        return _err("definition 必须是 dict（服务定义 JSON 对象）")
    return _call("save", json.dumps(definition, ensure_ascii=False))


def presets():
    """预设模板表（静态常量，不依赖环境就绪）：{"ok": True, "presets": [{id,name,desc,port,installable,def}]}；
    installable=False 的「通用一条命令」走 save() 直接登记。预设实体安装走 工具 → 服务管家 页面"""
    return _call("presets")


# ─── 二进制登台（noexec 补救：工作区 = Android 共享存储内核层 noexec，二进制只有落 rootfs 才能 exec） ───

# 登台区（双端契约：与 ServiceSupervisorCore.STAGE_ROOT / upy_supervisor.STAGE_ROOT 一致）
STAGE_ROOT = "/usr/local/pyassist-bin"

_BIN_NAME_RE = re.compile(r"^[A-Za-z0-9._-]{1,64}$")


def stage_bin(path, name=None):
    """一次性把单个文件从工作区拷进 rootfs 登台区（ext4 可执行区）→ {"ok","guest_path"}。
    工作区（/root/shared）是 noexec 挂载——chmod 无效，二进制只有落 rootfs 才 exec 得起来；下载的执行文件跑不了就用它。
    常驻服务请优先用服务定义的 bins 字段（svc_start 自动登台+PATH 注入）；本函数面向一次性/终端/手工场景。
    path 须为 /root/shared/ 开头的 proot 内绝对路径；name 缺省取文件名。经 pyext.ubuntu 在 proot 内 cp+chmod 实现。"""
    path = str(path or "").strip()
    if not path.startswith("/root/shared/"):
        return _err("path 须为 /root/shared/ 开头（工作区在 proot 内的挂载路径）")
    base = (name or "").strip() or os.path.basename(path)
    if not _BIN_NAME_RE.match(base):
        return _err("name 形态非法（字母/数字/./_/-，≤64 位）")
    dst = "%s/%s" % (STAGE_ROOT, base)
    from pyext import ubuntu   # 延迟 import：与 mcpc_admin.install 同款（避免模块级环）
    cmd = ("mkdir -p %s && [ -f %s ] && cp %s %s && chmod 755 %s && echo staged-ok"
           % (shlex.quote(STAGE_ROOT), shlex.quote(path), shlex.quote(path),
              shlex.quote(dst), shlex.quote(dst)))
    r = ubuntu.run(cmd, timeout=120)
    if not r or not r.get("ready"):
        return _err("Ubuntu 环境未就绪（先到 我的 → Ubuntu 环境 一键安装）")
    if r.get("exit_code") != 0:
        return _err("登台失败：源文件不存在或拷贝失败（退出码 %s）" % r.get("exit_code"))
    return {"ok": True, "guest_path": dst,
            "note": "已登台——常驻服务建议改用定义 bins 字段（启动自动登台+PATH 注入），一次性运行直接 %s" % dst}
