#!/usr/bin/env python3
# upy_supervisor.py —— 常驻服务 supervisor（upy worker 的服务管理角色模块，不另起守护进程）。
# 由 upy_worker.py 同目录 import（/root/upy_supervisor.py），管理面只经 worker 的 127.0.0.1:8899
# /call func=svc_* 暴露（worker 绑回环，proot 共享 net ns，局域网天然到不了——管理面只在 app 内部）。
#
# 服务定义（真相源 = 工作区文件，用户可直接改）：/root/shared/services/<name>.json
#   {"name","cmd","workdir","env":{},"autostart":bool,"restart":"no|on-failure|always",
#    "host":"127.0.0.1|0.0.0.0","bins":["/root/shared/..."]}
# 日志：/root/shared/services/logs/<name>.log（1MB 轮转，旧档 <name>.log.1 只留一档）。
# 崩溃自动重启：指数退避 1s→2s→…→60s 封顶；连续崩溃 >5 次进 failed 态（运行满 STABLE_S 才清零连击）。
# noexec 契约：工作区（/root/shared = Android 共享存储挂载）内核层 noexec、chmod 无效——
#   命令位落在 /root/shared 的定义在保存/启动时被 noexec_risk 拦下（解释器调用 python3 x.py 不算，
#   脚本只是被读）；要跑工作区里的二进制，写进定义 bins 字段，启动时登台进 rootfs STAGE_ROOT。
# 双端契约：常量与 Kotlin ServiceSupervisorCore 一致（BACKOFF/MAX_RESTARTS/LOG_MAX/状态字/SHARED_MOUNT/STAGE_ROOT）。
import hashlib
import json
import os
import re
import shutil
import signal
import subprocess
import sys
import threading
import time

SERVICES_DIR = os.environ.get("UPY_SVC_DIR", "/root/shared/services")   # 测试用 env 覆盖
LOG_DIR_NAME = "logs"
LOG_MAX_BYTES = 1024 * 1024      # 单服务单文件 1MB 轮转
BACKOFF_BASE_S = 1.0             # 指数退避基数（第 n 次连击 = BASE * 2^(n-1)）
BACKOFF_MAX_S = 60.0             # 退避封顶
MAX_RESTARTS = 5                 # 连续崩溃重启上限，超过进 failed
STABLE_S = 10.0                  # 运行满此时长才清零连击计数（防快崩快起刷计数）
NAME_RE = re.compile(r"^[A-Za-z0-9_-]{1,32}$")
RESTART_POLICIES = ("no", "on-failure", "always")
HOSTS = ("127.0.0.1", "0.0.0.0")   # host 只能二选一；默认回环，对外须用户显式写 0.0.0.0
DEFAULT_WORKDIR = "/root/shared"
SHARED_MOUNT = "/root/shared"     # 工作区挂载点（noexec 区；双端契约：与 ServiceSupervisorCore.SHARED_MOUNT 一致）
# bins 登台区根（rootfs ext4 可执行；双端契约：与 ServiceSupervisorCore.STAGE_ROOT 一致；测试用 env 覆盖）
STAGE_ROOT = os.environ.get("UPY_STAGE_ROOT", "/usr/local/pyassist-bin")
STATE_RUNNING = "running"
STATE_STOPPED = "stopped"
STATE_WAITING = "waiting"        # 退避等待下次重拉起
STATE_FAILED = "failed"          # 连崩超限，放弃自动重启（可手动 start 复活）
STATE_DEF_ERROR = "def_error"    # 定义文件解析失败（用户手改 JSON 出错可见）

_BASE_ENV = {
    "HOME": "/root",
    "TERM": "dumb",
    "PATH": "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
}

_CMD_WRAPPERS = ("nohup", "exec", "timeout", "nice", "setsid", "command")
_ASSIGN_RE = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*=")

NOEXEC_HINT = ("——工作区是 noexec 挂载（Android 共享存储内核层限制，chmod 无效）："
               "二进制请写进定义 bins 字段登台进 rootfs，或改用解释器调用（python3/bash 等读文件形态）")


def noexec_risk(cmd, workdir=DEFAULT_WORKDIR):
    """cmd 里"命令位"的可执行引用解析后落在 noexec 区（/root/shared）→ 返回风险文案；否则 None。
    规则（与 Kotlin ServiceSupervisorCore.noexecRisk 双端同规）：
    按 &&/||/;/|/换行切段，每段跳过 VAR=x 赋值与 nohup/exec 等包装器后取首 token（命令位）；
    命令位无 /（裸名走 PATH，PATH 不含工作区）不查；含 / 的按 workdir 词法解析，落进 /root/shared/ 即风险。
    解释器调用（python3 x.py）天然不算——命令位是 /usr 里的解释器，脚本只是被读。
    启发式兜底非安全边界：花括号组/timeout 时长参数等形态可能漏判（宁漏勿错拦）。"""
    for seg in re.split(r"&&|\|\||[;|\n]", cmd):
        tokens = seg.strip().split()
        i = 0
        while i < len(tokens) and (_ASSIGN_RE.match(tokens[i]) or tokens[i] in _CMD_WRAPPERS):
            i += 1
        if i >= len(tokens):
            continue
        exe = tokens[i]
        if "/" not in exe:
            continue
        if exe.startswith("/"):
            resolved = os.path.normpath(exe)
        else:
            resolved = os.path.normpath(os.path.join(workdir, exe))
        if resolved == SHARED_MOUNT or resolved.startswith(SHARED_MOUNT + "/"):
            return "命令「%s」落在 noexec 区 %s %s" % (exe, SHARED_MOUNT, NOEXEC_HINT)
    return None


def _sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def log(msg):
    """supervisor 自身日志只走 stderr（与 worker 同通道，stdout 保持协议干净）。"""
    print("[sup] %s" % msg, file=sys.stderr, flush=True)


def backoff_delay(consecutive):
    """第 consecutive 次连击（1 起）的重起退避秒数：1,2,4,8,16,32,60,60…"""
    return min(BACKOFF_BASE_S * (2 ** max(0, consecutive - 1)), BACKOFF_MAX_S)


def should_give_up(consecutive):
    """连击是否已超上限（> MAX_RESTARTS → failed）。"""
    return consecutive > MAX_RESTARTS


def parse_service_def(obj):
    """校验+归一化服务定义（dict → 规范化 dict）；非法抛 ValueError（中文原因，协议层直回）。
    缺省：workdir=/root/shared、env={}、autostart=False、restart=on-failure、host=127.0.0.1、bins=[]。
    noexec 闸：命令位落 /root/shared 的定义在此即拒（老定义文件加载时同规 → def_error 上浮）。"""
    if not isinstance(obj, dict):
        raise ValueError("服务定义必须是 JSON 对象")
    name = obj.get("name")
    if not isinstance(name, str) or not NAME_RE.match(name):
        raise ValueError("name 须为 1-32 位字母/数字/_/-（收到 %r）" % (name,))
    cmd = obj.get("cmd")
    if not isinstance(cmd, str) or not cmd.strip():
        raise ValueError("cmd 不能为空")
    workdir = obj.get("workdir") or DEFAULT_WORKDIR
    if not isinstance(workdir, str) or not workdir.startswith("/"):
        raise ValueError("workdir 须为 proot 内绝对路径（如 /root/shared）")
    env = obj.get("env") or {}
    if not isinstance(env, dict) or any(not isinstance(k, str) or not isinstance(v, str) for k, v in env.items()):
        raise ValueError("env 须为 字符串→字符串 的对象")
    restart = obj.get("restart") or "on-failure"
    if restart not in RESTART_POLICIES:
        raise ValueError("restart 须为 %s 之一" % "/".join(RESTART_POLICIES))
    host = obj.get("host") or "127.0.0.1"
    if host not in HOSTS:
        raise ValueError("host 只支持 127.0.0.1（默认）或 0.0.0.0（显式对外）")
    bins = obj.get("bins") or []
    if not isinstance(bins, list) or any(
            not isinstance(b, str) or not b.startswith(SHARED_MOUNT + "/") or ".." in b.split("/")
            for b in bins):
        raise ValueError("bins 须为 %s/ 开头的绝对路径数组（工作区二进制登台进 rootfs 执行）" % SHARED_MOUNT)
    risk = noexec_risk(cmd, workdir)
    if risk:
        raise ValueError(risk)
    return {
        "name": name,
        "cmd": cmd,
        "workdir": workdir,
        "env": dict(env),
        "autostart": bool(obj.get("autostart", False)),
        "restart": restart,
        "host": host,
        "bins": list(bins),
    }


def tail_lines(path, n):
    """读日志文件尾 n 行（文件最大 1MB+，全量读代价可控；缺失返回 []）。"""
    try:
        with open(path, "rb") as f:
            data = f.read()
    except OSError:
        return []
    lines = data.decode("utf-8", errors="replace").splitlines()
    return lines[-n:] if n > 0 else lines


class LogWriter:
    """单服务日志写入器：追加写，写前超 1MB 先轮转（name.log → name.log.1 覆盖旧档，只留一档）。"""

    def __init__(self, path, max_bytes=LOG_MAX_BYTES):
        self.path = path
        self.max_bytes = max_bytes
        self._lock = threading.Lock()
        os.makedirs(os.path.dirname(path), exist_ok=True)
        self._fp = open(path, "ab")

    def write(self, data):
        if not data:
            return
        with self._lock:
            try:
                size = os.path.getsize(self.path)
            except OSError:
                size = 0
            if size > 0 and size + len(data) > self.max_bytes:
                self._fp.close()
                os.replace(self.path, self.path + ".1")   # 覆盖旧档
                self._fp = open(self.path, "ab")
            self._fp.write(data)
            self._fp.flush()

    def close(self):
        with self._lock:
            try:
                self._fp.close()
            except Exception:
                pass


class _Runtime:
    """单服务运行态（定义 + 进程 + 计数；全部字段只经 Supervisor 锁内读写）。"""

    def __init__(self, defn):
        self.defn = defn
        self.state = STATE_STOPPED
        self.proc = None
        self.pid = None
        self.started_at = 0.0
        self.consecutive = 0          # 连击（连续崩溃重启次数）
        self.total_restarts = 0       # 累计自动重启次数（手动 start 不清）
        self.last_exit_code = None
        self.next_start_at = 0.0      # waiting 态下次拉起时刻
        self.stop_requested = False   # 显式停止标记（退出后不再拉起）
        self.writer = None

    def status(self):
        now = time.time()
        return {
            "name": self.defn["name"],
            "state": self.state,
            "pid": self.pid if self.state == STATE_RUNNING else None,
            "uptime_s": int(now - self.started_at) if self.state == STATE_RUNNING else 0,
            "consecutive_restarts": self.consecutive,
            "total_restarts": self.total_restarts,
            "last_exit_code": self.last_exit_code,
            "next_retry_in_s": max(0, int(self.next_start_at - now)) if self.state == STATE_WAITING else 0,
            "autostart": self.defn["autostart"],
            "restart": self.defn["restart"],
            "host": self.defn["host"],
            "cmd": self.defn["cmd"],
            "workdir": self.defn["workdir"],
            "bins": list(self.defn.get("bins") or []),
            "log_file": "services/%s/%s.log" % (LOG_DIR_NAME, self.defn["name"]),
        }


class Supervisor:
    """服务 supervisor 本体：定义目录扫描（每次 list 重扫，外部手改即生效）+ 监控线程（退出收割/退避重起）。
    [monitor_interval] 测试可调小加速；不 mkdir 定义目录（缺目录 = 无服务，落笔才建）。"""

    def __init__(self, services_dir=None, monitor_interval=0.5):
        self.services_dir = services_dir or SERVICES_DIR
        self.log_dir = os.path.join(self.services_dir, LOG_DIR_NAME)
        self._interval = monitor_interval
        self._lock = threading.RLock()   # 可重入：svc_stop/svc_remove 锁内调 svc_status
        self._runtimes = {}            # name → _Runtime（有运行态的才在；纯定义不进表）
        self._closed = False
        self._monitor = threading.Thread(target=self._monitor_loop, name="sup-monitor", daemon=True)
        self._monitor.start()

    # ─── 定义层 ───

    def _def_path(self, name):
        return os.path.join(self.services_dir, name + ".json")

    def _load_defs(self):
        """扫定义目录：name → (defn|None, error|None)；坏文件不跳过——以 def_error 形态上浮可见。"""
        defs = {}
        try:
            names = sorted(os.listdir(self.services_dir))
        except OSError:
            return defs
        for fn in names:
            if not fn.endswith(".json"):
                continue
            name = fn[:-5]
            try:
                with open(os.path.join(self.services_dir, fn), encoding="utf-8") as f:
                    defn = parse_service_def(json.load(f))
                if defn["name"] != name:
                    raise ValueError("文件名 %s 与定义 name %s 不一致" % (fn, defn["name"]))
                defs[name] = (defn, None)
            except Exception as e:
                defs[name] = (None, "%s: %s" % (type(e).__name__, e))
        return defs

    def _runtime_for(self, defn):
        rt = self._runtimes.get(defn["name"])
        if rt is None:
            rt = _Runtime(defn)
            self._runtimes[defn["name"]] = rt
        else:
            rt.defn = defn   # 定义漂移跟随（运行中进程不换，下次 start 生效）
        return rt

    # ─── 进程拉起 ───

    def _stage_bins_locked(self, defn):
        """bins 登台（锁内）：工作区(noexec) → STAGE_ROOT/<服务名>/（rootfs ext4 可执行区）；
        sha256 对拍内容未变跳过拷贝；清掉不在本次 bins 里的过期副本（旧版二进制在 PATH 最前会被
        误执行——以为删了实际还在跑，2026-09 普查低危 #L5）；返回 env 注入（PATH 前缀 + PYASSIST_SVC_BINDIR）。
        源缺失抛 ValueError——svc_start 直回给调用方；监控重拉路径捕获进 failed（不进无限重试）。"""
        dest = os.path.join(STAGE_ROOT, defn["name"])
        os.makedirs(dest, exist_ok=True)
        keep = set()
        for src in defn["bins"]:
            if not os.path.isfile(src):
                raise ValueError("bins 登台失败：%s 不存在或不是文件" % src)
            dst = os.path.join(dest, os.path.basename(src))
            keep.add(os.path.basename(src))
            if not (os.path.isfile(dst) and _sha256(src) == _sha256(dst)):
                shutil.copyfile(src, dst)
                log("%s 已登台 %s → %s" % (defn["name"], src, dst))
            os.chmod(dst, 0o755)
        for stale in os.listdir(dest):
            if stale not in keep:
                try:
                    os.remove(os.path.join(dest, stale))
                    log("%s 清理过期登台副本 %s" % (defn["name"], stale))
                except OSError:
                    pass
        return {"PATH": dest + ":" + _BASE_ENV["PATH"], "PYASSIST_SVC_BINDIR": dest}

    def _spawn_locked(self, rt):
        """锁内拉起服务进程（bash -lc，独立会话组便于整组信号）；日志泵线程挂 LogWriter。
        定义带 bins 时先登台（工作区 noexec——二进制只有拷进 rootfs 才 exec 得起来），失败抛 ValueError。"""
        defn = rt.defn
        env = dict(_BASE_ENV)
        env["PYASSIST_SVC_HOST"] = defn["host"]   # 约定注入；二进制实际绑定以自身配置为准
        if defn.get("bins"):
            env.update(self._stage_bins_locked(defn))
        env.update(defn["env"])
        writer = LogWriter(os.path.join(self.log_dir, defn["name"] + ".log"))
        proc = subprocess.Popen(
            ["/bin/bash", "-lc", defn["cmd"]],
            cwd=defn["workdir"], env=env,
            stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
            start_new_session=True)
        rt.writer = writer
        rt.proc = proc
        rt.pid = proc.pid
        rt.started_at = time.time()
        rt.state = STATE_RUNNING
        threading.Thread(
            target=self._pump, args=(proc, writer), name="sup-log-%s" % defn["name"], daemon=True
        ).start()
        log("%s 已拉起（pid=%d）：%s" % (defn["name"], proc.pid, defn["cmd"]))

    @staticmethod
    def _pump(proc, writer):
        """stdout/stderr 合并流 → 日志文件（EOF 结束；轮转在 LogWriter 内）。"""
        try:
            while True:
                chunk = proc.stdout.readline()
                if not chunk:
                    break
                writer.write(chunk)
        except Exception as e:
            log("日志泵异常：%s" % e)
        finally:
            writer.close()

    # ─── 监控（退出收割 + 退避重起） ───

    def _monitor_loop(self):
        while not self._closed:
            try:
                self._monitor_tick()
            except Exception as e:
                log("监控循环异常：%s" % e)
            time.sleep(self._interval)

    def _monitor_tick(self):
        now = time.time()
        with self._lock:
            for rt in self._runtimes.values():
                if rt.state == STATE_WAITING and now >= rt.next_start_at:
                    try:
                        self._spawn_locked(rt)
                    except Exception as e:
                        log("%s 重拉失败：%s" % (rt.defn["name"], e))
                        rt.state = STATE_FAILED
                    continue
                if rt.state != STATE_RUNNING or rt.proc is None:
                    continue
                code = rt.proc.poll()
                if code is None:
                    continue
                rt.last_exit_code = code
                uptime = now - rt.started_at
                if uptime >= STABLE_S:
                    rt.consecutive = 0          # 稳定运行过 → 不算连击
                rt.proc = None
                rt.pid = None
                if rt.stop_requested:
                    rt.state = STATE_STOPPED
                    rt.stop_requested = False
                    log("%s 已停止（退出码 %s）" % (rt.defn["name"], code))
                    continue
                policy = rt.defn["restart"]
                if policy == "no" or (policy == "on-failure" and code == 0):
                    rt.state = STATE_STOPPED
                    log("%s 退出（码 %s，策略 %s 不重起）" % (rt.defn["name"], code, policy))
                    continue
                rt.consecutive += 1
                if should_give_up(rt.consecutive):
                    rt.state = STATE_FAILED
                    log("%s 连崩 %d 次超限 → failed" % (rt.defn["name"], rt.consecutive))
                else:
                    rt.total_restarts += 1     # 只记真实执行的重拉
                    rt.state = STATE_WAITING
                    rt.next_start_at = now + backoff_delay(rt.consecutive)
                    log("%s 崩溃（码 %s），%.1fs 后第 %d 次重起" % (
                        rt.defn["name"], code, rt.next_start_at - now, rt.consecutive))

    # ─── 管理面（worker /call func=svc_* 直达，全锁内） ───

    def svc_list(self):
        """全部服务状态（含 def_error 坏定义；有运行态的以运行态为准）。"""
        with self._lock:
            out = []
            for name, (defn, err) in self._load_defs().items():
                rt = self._runtimes.get(name)
                if rt is not None:
                    st = rt.status()
                    if err:
                        st["def_error"] = err   # 磁盘定义已坏但进程还活着：状态如实 + 定义错误捎带
                    out.append(st)
                elif err:
                    out.append({"name": name, "state": STATE_DEF_ERROR, "def_error": err,
                                "pid": None, "uptime_s": 0, "consecutive_restarts": 0,
                                "total_restarts": 0, "last_exit_code": None, "next_retry_in_s": 0})
                else:
                    st = _Runtime(defn).status()
                    st["state"] = STATE_STOPPED
                    out.append(st)
            return {"services": out, "services_dir": self.services_dir}

    def svc_status(self, name):
        with self._lock:
            defs = self._load_defs()
            if name not in defs:
                raise KeyError("未知服务「%s」" % name)
            defn, err = defs[name]
            rt = self._runtimes.get(name)
            if rt:
                return rt.status()
            if err:
                raise ValueError("定义错误：%s" % err)
            st = _Runtime(defn).status()
            st["state"] = STATE_STOPPED
            return st

    def svc_start(self, name):
        """手动启动（幂等；清 failed/连击计数；定义每次从磁盘重读——手改即生效）。"""
        with self._lock:
            defs = self._load_defs()
            if name not in defs:
                raise KeyError("未知服务「%s」（先 svc_save 或检查 %s/%s.json）" % (name, self.services_dir, name))
            defn, err = defs[name]
            if err:
                raise ValueError("定义错误：%s" % err)
            rt = self._runtime_for(defn)
            if rt.state == STATE_RUNNING:
                return rt.status()
            if not os.path.isdir(defn["workdir"]):
                raise ValueError("工作目录不存在：%s" % defn["workdir"])
            rt.consecutive = 0
            rt.stop_requested = False
            self._spawn_locked(rt)
            return rt.status()

    def svc_stop(self, name):
        """显式停止（整进程组 SIGTERM → 3s 内不退补 SIGKILL）；收为 stopped 且不再拉起。
        waiting（退避待重拉）态同视为停：取消定时重起。幂等。"""
        with self._lock:
            rt = self._runtimes.get(name)
            if rt is not None and rt.state == STATE_WAITING:
                rt.state = STATE_STOPPED
                rt.next_start_at = 0.0
                rt.consecutive = 0
                log("%s 退避重起已取消（显式停止）" % rt.defn["name"])
                return rt.status()
            if rt is None or rt.state != STATE_RUNNING or rt.proc is None:
                return self.svc_status(name)
            rt.stop_requested = True
            try:
                os.killpg(rt.proc.pid, signal.SIGTERM)
            except Exception:
                rt.proc.terminate()
            deadline = time.time() + 3.0
            while time.time() < deadline and rt.proc.poll() is None:
                time.sleep(0.05)
            code = rt.proc.poll()
            if code is None:
                try:
                    os.killpg(rt.proc.pid, signal.SIGKILL)
                except Exception:
                    rt.proc.kill()
                code = rt.proc.poll()
            rt.last_exit_code = code
            rt.proc = None
            rt.pid = None
            rt.stop_requested = False
            rt.consecutive = 0
            rt.state = STATE_STOPPED
            log("%s 已停止（退出码 %s）" % (rt.defn["name"], code))
            return rt.status()

    def svc_restart(self, name):
        """重启 = 停（若在跑）+ 起。"""
        self.svc_stop(name)
        return self.svc_start(name)

    def svc_tail_log(self, name, lines=200):
        """日志尾 N 行（默认 200）。"""
        lines = max(1, min(int(lines), 1000))
        path = os.path.join(self.log_dir, name + ".log")
        return {"name": name, "lines": tail_lines(path, lines), "log_file": path}

    def svc_save(self, definition):
        """新建/更新服务定义（校验 → 落盘 <name>.json；运行中进程不动，下次 start 生效）。"""
        defn = parse_service_def(definition)
        with self._lock:
            os.makedirs(self.services_dir, exist_ok=True)
            os.makedirs(self.log_dir, exist_ok=True)
            tmp = self._def_path(defn["name"]) + ".tmp"
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump(defn, f, ensure_ascii=False, indent=2)
            os.replace(tmp, self._def_path(defn["name"]))
            rt = self._runtimes.get(defn["name"])
            if rt:
                rt.defn = defn
            return {"saved": defn["name"], "autostart": defn["autostart"]}

    def svc_remove(self, name):
        """删除服务：若在跑先停，删定义文件+登台目录（#L5）；日志保留（用户可手清）。"""
        self.svc_stop(name)
        with self._lock:
            try:
                os.remove(self._def_path(name))
            except FileNotFoundError:
                raise KeyError("未知服务「%s」" % name)
            self._runtimes.pop(name, None)
            shutil.rmtree(os.path.join(STAGE_ROOT, name), ignore_errors=True)   # 登台副本随服务走
            return {"removed": name}

    def start_autostart(self):
        """worker 启动时拉起全部 autostart 服务（逐个 try，单个失败不拖垮其余）。"""
        with self._lock:
            defs = self._load_defs()
            todo = [d for d, e in defs.values() if d and d["autostart"]]
        for defn in todo:
            try:
                self.svc_start(defn["name"])
            except Exception as e:
                log("autostart %s 失败：%s" % (defn["name"], e))

    def shutdown(self):
        """监控线程停 + 全部服务停（测试用；worker 里不调用——随进程同生死）。"""
        self._closed = True
        for name in list(self._runtimes):
            try:
                self.svc_stop(name)
            except Exception:
                pass
