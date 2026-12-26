# simlib.py —— agent.py mock-LLM 行为仿真共用框架（仓库收编版，源起 /tmp/agent_sim）。
# 打桩套路复用 tools/tests/test_agent_wave2.py：桩 _chat_openai/_load_skills/memdb/apiinfo/mcpc/time.sleep；
# 桥走真 pyassist._bridge.set_bridge 注入假桥（popup/agent 两面），其余（workspace/codecheck/runner）全真。
#
# 桩与桥面对账纪律（2026-09-21 收编时对齐 S0-S3 后桥面）：
# - FakePopup 对齐 pyext/popup.py 契约：confirm 返回 "ok"/"cancel"/None；
#   confirmAllowAll 返回 "ok"/"ok_all"/"cancel"/None（三态，mid 级用）。
# - FakeAgentApi 对齐 app/src/main/java/com/pyassist/api/AgentApi.kt 返回形状
#   （Kotlin rpc 包装器统一补 ok=true）：createScript 带 uuid/name；updateScript 带 name/rollback_hint；
#   getScript 带 name/description/folder/code；updateScript 自动快照旧版进版本历史
#   （listScriptVersions/getScriptVersion，rollback_script 场景可用）；readLogs(logId, limit) 双模式
#   （logId<=0 列表 / >0 详情，名称列走 scriptDisplayName 三态语义：>0 查库 / <0 内置通道 / 0 工作区任务）。
# - FakeMcpAdmin 对齐 api/McpAdminApi.kt（mcp_admin 工具组桥）：register/remove/list/test 返回
#   {"ok",...} JSON 字符串；无剧本默认 benign 成功，场景可自行播种 servers/test_script。
# 桥面改动时先对账本文件再跑仿真，别留过时的桩。
import io
import json
import os
import sys
import tempfile
import time
from contextlib import redirect_stdout
from unittest import mock

_REPO_PY = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
PY_SRC = os.environ.get("SIM_PY_SRC", _REPO_PY)
if PY_SRC not in sys.path:
    sys.path.insert(0, PY_SRC)

os.environ.setdefault("HOME", tempfile.mkdtemp(prefix="pyassist-sim-boot-"))

from pyext import agent  # noqa: E402
from pyassist import _bridge  # noqa: E402


# ─── 假桥：popup.confirm/confirmAllowAll 按剧本应答；agent Room 面实现 createScript/updateScript 真实落盘 ───

class FakePopup:
    """剧本应答：True=允许一次 / "ok_all"=本次任务都允许 / False=拒绝 / None=超时。
    confirm（两态，high 级）与 confirmAllowAll（三态，mid 级）共用同一剧本队列。"""

    def __init__(self, script):
        self.script = list(script)
        self.calls = []

    def _next(self, channel, title, text, timeout):
        r = self.script.pop(0) if self.script else True
        self.calls.append({"channel": channel, "title": title, "text": text,
                           "timeout": timeout, "result": r})
        return r

    def confirm(self, title, text, timeout, ok, cancel):
        # 契约对齐 Kotlin：桥返回 "ok"/"cancel"/None（pyext.popup.confirm 做 r=="ok" 判定）
        r = self._next("confirm", title, text, timeout)
        return {True: "ok", False: "cancel", None: None}.get(r, "ok" if r == "ok_all" else r)

    def confirmAllowAll(self, title, text, timeout, ok, ok_all, cancel):
        # 三态契约：返回 "ok"/"ok_all"/"cancel"/None
        r = self._next("confirmAllowAll", title, text, timeout)
        return {True: "ok", False: "cancel", None: None}.get(r, r)


class FakeAgentApi:
    """bridge.agent 假实现：脚本正文真实落盘 $HOME/scripts/<id>.py（run_script 同进程直读），
    返回形状对齐 AgentApi.kt（rpc 包装器补 ok=true）。版本历史：updateScript 快照旧版（rollback 可用）。"""

    def __init__(self, home):
        self.home = home
        self.created = {}          # sid -> {name, code}
        self.versions = {}         # sid -> [{timestamp, content}] 最新在前
        self.logs = {}             # logId -> 预置运行日志（readLogs 详情模式用，场景可自行播种）
        self._next_id = 100

    # ── 内部 ──

    def _write(self, sid, code):
        d = os.path.join(self.home, "scripts")
        os.makedirs(d, exist_ok=True)
        with open(os.path.join(d, "%d.py" % sid), "w", encoding="utf-8") as f:
            f.write(code)

    def _display_name(self, sid):
        """scriptDisplayName 三态语义（listRunning/readLogs 共用）：>0 查库 / <0 内置通道 / 0 工作区任务。"""
        sid = int(sid)
        if sid > 0:
            return (self.created.get(sid) or {}).get("name") or "脚本%d" % sid
        if sid < 0:
            return "语音助手/agent 任务"
        return "agent 工作区任务"

    # ── 脚本面（对齐 AgentApi.kt 返回形状） ──

    def createScript(self, name, description, code, folder):
        sid = self._next_id
        self._next_id += 1
        self._write(sid, code)
        self.created[sid] = {"name": name, "description": description, "folder": folder, "code": code}
        return json.dumps({"ok": True, "id": sid, "uuid": "sim-uuid-%d" % sid, "name": name})

    def updateScript(self, sid, code):
        sid = int(sid)
        old_path = os.path.join(self.home, "scripts", "%d.py" % sid)
        if os.path.isfile(old_path):
            with open(old_path, encoding="utf-8") as f:
                old = f.read()
            self.versions.setdefault(sid, []).insert(0, {"timestamp": int(time.time() * 1000), "content": old})
        self._write(sid, code)
        meta = self.created.setdefault(sid, {"name": "", "description": "", "folder": ""})
        meta["code"] = code
        return json.dumps({"ok": True, "id": sid, "name": meta.get("name") or "",
                           "rollback_hint": "旧版已自动存入版本历史，回滚路径：rollback_script 工具 或 编辑器 → ⋮ → 版本历史"})

    def getScript(self, sid):
        sid = int(sid)
        path = os.path.join(self.home, "scripts", "%d.py" % sid)
        if not os.path.isfile(path):
            return json.dumps({"ok": False, "error": "脚本不存在 id=%d" % sid})
        with open(path, encoding="utf-8") as f:
            code = f.read()
        meta = self.created.get(sid, {})
        return json.dumps({"ok": True, "id": sid, "name": meta.get("name", ""),
                           "description": meta.get("description", ""), "folder": meta.get("folder", ""),
                           "code": code})

    def listScriptVersions(self, sid):
        sid = int(sid)
        if sid not in self.created and not os.path.isfile(os.path.join(self.home, "scripts", "%d.py" % sid)):
            return json.dumps({"ok": False, "error": "脚本不存在 id=%d" % sid})
        versions = [{"timestamp": v["timestamp"], "chars": len(v["content"]),
                     "preview": v["content"][:120]} for v in self.versions.get(sid, [])]
        return json.dumps({"ok": True, "id": sid,
                           "name": (self.created.get(sid) or {}).get("name", ""), "versions": versions})

    def getScriptVersion(self, sid, timestamp):
        sid = int(sid)
        for v in self.versions.get(sid, []):
            if int(v["timestamp"]) == int(timestamp):
                return json.dumps({"ok": True, "id": sid,
                                   "name": (self.created.get(sid) or {}).get("name", ""),
                                   "timestamp": v["timestamp"], "chars": len(v["content"]),
                                   "content": v["content"]})
        return json.dumps({"ok": False, "error": "历史版本不存在 timestamp=%s" % timestamp})

    def listScripts(self):
        return json.dumps({"ok": True, "scripts": []})

    def listEnabledSkills(self):
        return json.dumps({"ok": True, "skills": []})

    def recordSkillUse(self, name):
        """S4b 自主账本埋点桩（对齐 AgentApi.kt recordSkillUse；计数留痕供场景断言）。"""
        self.skill_uses = getattr(self, "skill_uses", [])
        self.skill_uses.append(str(name))
        return json.dumps({"ok": True})

    # ── 运行日志/执行面（S0 对账：readLogs 双模式） ──

    def readLogs(self, logId, limit):
        logId, limit = int(logId), int(limit)
        if logId > 0:
            l = self.logs.get(logId)
            if l is None:
                return json.dumps({"ok": False, "error": "日志不存在 id=%d" % logId})
            out = str(l.get("output") or "")
            tail = out[-4000:]
            return json.dumps({"ok": True, "id": logId, "scriptId": l.get("scriptId", 0),
                               "name": self._display_name(l.get("scriptId", 0)),
                               "status": l.get("status", ""), "triggerType": l.get("triggerType", ""),
                               "startedAt": l.get("startedAt", 0), "finishedAt": l.get("finishedAt", 0),
                               "total_chars": len(out), "truncated": len(tail) < len(out), "output": tail})
        rows = [{"id": k, "scriptId": v.get("scriptId", 0), "name": self._display_name(v.get("scriptId", 0)),
                 "status": v.get("status", ""), "triggerType": v.get("triggerType", ""),
                 "startedAt": v.get("startedAt", 0)}
                for k, v in sorted(self.logs.items(), reverse=True)[:max(1, min(limit, 50))]]
        return json.dumps({"ok": True, "logs": rows})

    def listRunning(self):
        return json.dumps({"ok": True, "running": []})

    def notifyDismiss(self, key):
        return json.dumps({"ok": True})


class FakeMcpAdmin:
    """bridge.mcpAdmin 假实现（对齐 api/McpAdminApi.kt 返回形状；mcp_admin 工具组场景用）。
    servers=注册表内存表；test_script=list 时按序应答 test 结果（默认成功）。"""

    def __init__(self):
        self.servers = {}          # name -> {"url", "token", "enabled"}
        self.test_script = []      # 元素= dict（test 一次应答）
        self.calls = []

    def register(self, name, url, token):
        self.calls.append(("register", name, url))
        if name in self.servers:
            return json.dumps({"ok": False, "error": "名称「%s」已存在" % name})
        self.servers[name] = {"url": url, "token": token or "", "enabled": True}
        return json.dumps({"ok": True, "name": name})

    def remove(self, name):
        self.calls.append(("remove", name))
        if name not in self.servers:
            return json.dumps({"ok": False, "error": "服务「%s」不存在（mcp_test/mcp_list 查已登记服务）" % name})
        self.servers.pop(name)
        return json.dumps({"ok": True, "note": "已从注册表移除"})

    def list(self):
        arr = [{"name": n, "url": s["url"], "enabled": s["enabled"], "managed": False}
               for n, s in self.servers.items()]
        return json.dumps({"ok": True, "servers": arr, "corrupted": False})

    def test(self, name):
        self.calls.append(("test", name))
        if self.test_script:
            return json.dumps(self.test_script.pop(0))
        if name not in self.servers:
            return json.dumps({"ok": False, "error": "服务「%s」不存在（mcp_list 查已登记服务）" % name})
        return json.dumps({"ok": True, "handshake": "连接成功：mock 1.0（协议 2025-11-25）",
                           "tools": [{"name": "echo", "description": "回声"}]})

    def prepareInstall(self, name, channel, pkg, startCmd, port):
        self.calls.append(("prepareInstall", name, pkg))
        return json.dumps({"ok": True, "name": name, "port": 8857,
                           "startCmd": startCmd or ("npx -y %s" % pkg),
                           "installCmd": "npm install -g %s" % pkg})

    def finishInstall(self, name):
        self.calls.append(("finishInstall", name))
        self.servers["ubuntu-" + name] = {"url": "http://127.0.0.1:8857/mcp", "token": "", "enabled": True}
        return json.dumps({"ok": True, "url": "http://127.0.0.1:8857/mcp", "service": "ubuntu-" + name})


class _Stub:
    """桥杂项面桩：任何方法调用 benign 成功（notify/toast/clipboard/tts/device…）。"""
    def __getattr__(self, name):
        def _f(*a, **kw):
            return True
        return _f


class FakeBridge:
    def __init__(self, home, popup_script=()):
        self.agent = FakeAgentApi(home)
        self.popup = FakePopup(popup_script)
        self.mcpAdmin = FakeMcpAdmin()
        self.toast = _Stub()
        self.clipboard = _Stub()
        self.tts = _Stub()
        self.device = _Stub()

    def getNotify(self):
        return _Stub()


def call(name, args, cid=None):
    """剧本一条工具调用。"""
    return {"id": cid, "name": name, "args_str": json.dumps(args, ensure_ascii=False)}


def round_tool(calls, content=""):
    return (content, calls, None)


def round_text(text):
    return (text, [], None)


def round_trunc(calls):
    return (None, calls, "TRUNCATED_LENGTH:16384")


class Timeline:
    def __init__(self):
        self.events = []

    def add(self, kind, **kw):
        self.events.append(dict({"kind": kind}, **kw))

    def count(self, kind, **flt):
        n = 0
        for e in self.events:
            if e["kind"] != kind:
                continue
            if all(e.get(k) == v for k, v in flt.items()):
                n += 1
        return n

    def dump(self):
        lines = []
        for i, e in enumerate(self.events, 1):
            k = e["kind"]
            rest = " | ".join("%s=%s" % (kk, vv) for kk, vv in e.items() if kk != "kind")
            lines.append("%2d. [%s] %s" % (i, k, rest))
        return "\n".join(lines)


def run_scenario(name, task, scripted, popup_script=(), run_kwargs=None, setup=None,
                 keep_full_last_round=False):
    """驱动 agent.run：scripted=每轮 LLM 剧本（(content,calls,err)/Exception/callable）。
    setup(home, bridge)：场景前置（落工作区文件/播种运行日志等），bridge 已注入可播种 FakeAgentApi.logs。
    返回 {timeline, final, stdout, bridge, home, rounds, rounds_msgs, remember_calls, ...}。"""
    home = tempfile.mkdtemp(prefix="pyassist-sim-%s-" % name)
    os.environ["HOME"] = home
    os.chdir(home)
    os.makedirs(os.path.join(home, "workspace"), exist_ok=True)
    bridge = FakeBridge(home, popup_script)
    _bridge.set_bridge(bridge)
    if setup:
        setup(home, bridge)
    tl = Timeline()
    state = {"round": 0, "last_messages": None, "rounds_msgs": {}}
    real_compress = agent._compress_context

    def spy_compress(messages, keep_last=12):
        before = agent._estimate_tokens(messages)
        changed = real_compress(messages, keep_last=keep_last)
        tl.add("compress", before_tokens=before, after_tokens=agent._estimate_tokens(messages),
               msgs=len(messages), entries_changed=changed)
        return changed

    def fake_chat(messages, api_key, on_delta, **kw):
        # P1 ACE reflector 通道：复盘调用（失败任务收尾后 1 次）不占剧本、不计轮次——
        # 固定回零产出（各场景主流程轮次断言不被复盘调用干扰；reflector 零产出路径顺带覆盖）。
        if messages and "你是 agent 的复盘员" in str(messages[0].get("content") or ""):
            tl.add("llm_reflect")
            return "{\"lessons\":[]}", [], None
        state["round"] += 1
        r = state["round"]
        snap = [dict(m) for m in messages]
        state["last_messages"] = snap
        state["rounds_msgs"][r] = snap
        est = agent._estimate_tokens(messages)
        tl.add("llm_round", round=r, msgs=len(messages), est_tokens=est)
        item = scripted[r - 1] if r - 1 < len(scripted) else AssertionError("剧本耗尽（第 %d 轮）" % r)
        if callable(item):
            item = item(snap)
        if isinstance(item, Exception):
            tl.add("llm_error", round=r, error=str(item)[:120])
            raise item
        content, calls, err = item
        # 自动补 call id
        for i, c in enumerate(calls or []):
            if not c.get("id"):
                c["id"] = "r%dc%d" % (r, i)
            tl.add("llm_tool_call", round=r, tool=c["name"],
                   args=(c["args_str"] or "")[:150].replace("\n", "⏎"),
                   args_chars=len(c["args_str"] or ""))
        if err:
            tl.add("llm_trunc" if err.startswith("TRUNCATED") else "llm_err", round=r, err=err[:80])
        elif not calls:
            tl.add("llm_text", round=r, chars=len(content or ""), text=(content or "")[:80].replace("\n", "⏎"))
        return content, calls, err

    patches = [
        mock.patch.object(agent, "_chat_openai", side_effect=fake_chat),
        mock.patch.object(agent, "_load_skills", return_value=[]),
        mock.patch.object(agent.memdb, "db"),
        mock.patch.object(agent.apiinfo, "index_text", return_value=""),
        mock.patch.object(agent.mcpc, "agent_tools", return_value=([], {})),
        mock.patch.object(agent.time, "sleep"),
        mock.patch.object(agent, "_compress_context", side_effect=spy_compress),
    ]
    for p in patches:
        p.start()
    try:
        agent.memdb.db.return_value.recall.return_value = []
        buf = io.StringIO()
        with redirect_stdout(buf):
            final = agent.run(task, **(run_kwargs or {}))
        remember_calls = list(agent.memdb.db.return_value.remember.call_args_list)
    finally:
        for p in reversed(patches):
            p.stop()
    out = buf.getvalue()
    pa_events = []
    for ln in out.splitlines():
        if ln.startswith("__PA__"):
            try:
                pa_events.append(json.loads(ln[len("__PA__"):]))
            except Exception:
                pass
    # 确认弹窗事件并入时间线（按发生序附在末尾统计；发生点在 popup.calls 序）
    for i, c in enumerate(bridge.popup.calls, 1):
        tl.add("confirm", seq=i, title=c["title"], text=c["text"][:100].replace("\n", "⏎"),
               result={True: "允许", False: "拒绝", None: "超时"}.get(c["result"], c["result"]))
    return {"timeline": tl, "final": final, "stdout": out, "pa_events": pa_events,
            "remember_calls": remember_calls,
            "bridge": bridge, "home": home, "rounds": state["round"],
            "rounds_msgs": state["rounds_msgs"],
            "last_messages": state["last_messages"] if keep_full_last_round else None}


def msg_summary(messages, full=False):
    """一轮 messages 的可读摘要（压缩痕迹/角色/长度）。"""
    lines = []
    for i, m in enumerate(messages):
        role = m.get("role")
        c = m.get("content")
        c = c if isinstance(c, str) else json.dumps(c, ensure_ascii=False)
        tcs = m.get("tool_calls") or []
        tag = ""
        if c.endswith("（早期结果已压缩）") or c.endswith("（早期内容已压缩）"):
            tag = " [已压缩]"
        if any((tc.get("function") or {}).get("arguments") == agent._ARGS_COMPRESSED for tc in tcs):
            tag += " [args已压缩]"
        tnames = ",".join((tc.get("function") or {}).get("name", "?") for tc in tcs)
        body = c if full else (c[:110].replace("\n", "⏎") + ("…" if len(c) > 110 else ""))
        lines.append("  %2d. %-9s len=%-6d%s%s %s" % (
            i, role, len(c), tag, (" tool_calls=[" + tnames + "]") if tcs else "", body))
    return "\n".join(lines)


# ─── 断言基建（收编后场景必须断言关键行为，不再人工判读时间线） ───

def breaker_count(res):
    """重复调用熔断次数（pa_events 里 tool_done 且 brief 含「熔断」）。"""
    return sum(1 for e in res["pa_events"]
               if e.get("kind") == "tool_done" and not e.get("ok") and "熔断" in str(e.get("brief", "")))


def g5_intercepts(res):
    """G5 计划收尾核验事件数（stdout 行：拦下收尾 + 拦满注最后通牒；与 /tmp 原版计数口径一致）。"""
    return sum(1 for ln in res["stdout"].splitlines() if "计划收尾核验" in ln)


def confirm_count(res):
    return res["timeline"].count("confirm")


def last_tool_content(res, round_no):
    """第 round_no 轮请求快照里最后一条 tool 消息 content（即上一轮工具调用的结果回喂）。"""
    tools = [m for m in res["rounds_msgs"].get(round_no, []) if m.get("role") == "tool"]
    return str(tools[-1].get("content", "")) if tools else ""


def round_contents(res, round_no, role=None):
    """第 round_no 轮请求快照里指定角色（None=全部）消息的 content 列表。"""
    return [str(m.get("content", "")) for m in res["rounds_msgs"].get(round_no, [])
            if role is None or m.get("role") == role]


def remember_metas(res):
    """经验沉淀 remember 调用的 meta 列表（memdb.db 是 mock，取 call_args 第 3 位）。"""
    metas = []
    for c in res["remember_calls"]:
        metas.append(c.args[2] if len(c.args) > 2 else c.kwargs.get("meta", {}))
    return metas


class Expect:
    """断言收集器：全部断言跑完一次报完；有失败 dump 相关场景时间线并 SystemExit(1)。"""

    def __init__(self, tag):
        self.tag = tag
        self.failures = []
        self._res = {}

    def watch(self, name, res):
        """登记场景结果（失败时用于 dump 时间线）。"""
        self._res[name] = res

    def check(self, cond, label, detail=""):
        if cond:
            print("  ✓ %s" % label)
        else:
            self.failures.append("%s%s" % (label, ("｜%s" % detail) if detail else ""))
            print("  ✗ %s %s" % (label, ("｜%s" % detail) if detail else ""))

    def eq(self, got, want, label):
        self.check(got == want, label, "期望 %r 实际 %r" % (want, got))

    def finish(self):
        if not self.failures:
            print("[%s] 全部断言通过" % self.tag)
            return
        print("\n[%s] %d 条断言失败：" % (self.tag, len(self.failures)))
        for f in self.failures:
            print("  ✗ %s" % f)
        for name, res in self._res.items():
            print("\n--- 场景%s 事件时间线（排障） ---" % name)
            print(res["timeline"].dump())
        raise SystemExit(1)
