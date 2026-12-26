# run_webapp_e2e.py —— agent 写 WebApp 一次成功率实测台（真 LLM 全链路）。
# 用法：
#   python3 run_webapp_e2e.py            # 跑全部用例（每用例独立子进程 + 独立沙箱 HOME）
#   python3 run_webapp_e2e.py --case 2   # 只跑第 2 个
#   python3 run_webapp_e2e.py --stub     # 不打真 LLM，只跑产物静态检查（调试用）
# 环境：local.properties 的 mimo.default.api.key；node 用于 JS 真语法验收（node --check）。
# 注意：每用例是真实多轮 LLM 调用（有耗时与 token 消耗），不要当单元测试跑。
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.join(HERE, "..", "..")
PYROOT = os.path.join(ROOT, "app", "src", "main", "python")

# 用例：自然口语（一半刻意不含触发词字面量，测技能注入命中率）
CASES = [
    {"id": 1, "task": "做个番茄钟应用：25分钟专注、5分钟休息，能开始、暂停、重置，页面显示倒计时"},
    {"id": 2, "task": "做个应用：番茄钟，25分钟专注5分钟休息，能开始暂停重置，显示倒计时"},
    {"id": 3, "task": "帮我做个待办清单应用：添加、完成、删除，数据要能保存，重开应用不丢"},
    {"id": 4, "task": "做个天气卡片网页应用：显示今天的温度和天气文字，数据从 api.open-meteo.com 取（默认北京）"},
    {"id": 5, "task": "做个图表应用：最近7天的步数柱状图，数据先用随机假数据"},
    {"id": 6, "task": "做个习惯打卡小组件页面：7个习惯每天打卡，显示每个的连续天数"},
]

_UI_COMPONENTS = ["Page", "PageCard", "GlassCard", "SectionTitle", "Stack", "Row", "Grid",
                  "Btn", "IconBtn", "Badge", "Chip", "Field", "Input", "TextArea", "Select",
                  "Switch", "Slider", "Stepper", "StatTile", "ListItem", "KVRow", "EmptyState",
                  "Progress", "Spark", "Loading", "ErrorCard", "ErrorBoundary", "TopBar",
                  "Segmented", "TabBar"]


def load_key():
    props = os.path.join(ROOT, "local.properties")
    try:
        with open(props, encoding="utf-8") as f:
            for line in f:
                if line.startswith("mimo.default.api.key="):
                    return line.split("=", 1)[1].strip()
    except FileNotFoundError:
        pass
    return None


class FakeBridge:
    """host 桩：替 Kotlin 桥回答 agent 的 bridge.agent.* 调用。"""

    def listEnabledSkills(self):
        return json.dumps({"skills": []})

    def listScripts(self):
        return json.dumps({"scripts": []})

    def webappPreview(self, app, route):
        # ok=True + 空 shot → verify_webapp 走 vision_error 降级分支（不计失败），评测链路干净收口
        return json.dumps({"ok": True, "title": "host-stub", "console": [], "problems": [], "shot": ""})

    def __getattr__(self, name):
        def _stub(*_a, **_k):
            return json.dumps({"ok": True, "note": "host 实测桩：%s 模拟成功" % name})
        return _stub


def node_check_js(files_root):
    """容器 JS 真语法验收：拷贝到带 type:module 的临时目录逐个 node --check。返回 {relpath: err}。"""
    fails = {}
    tmp = tempfile.mkdtemp(prefix="wae-node-")
    try:
        with open(os.path.join(tmp, "package.json"), "w") as f:
            json.dump({"type": "module"}, f)
        idx = 0
        for dirpath, _dirs, names in os.walk(files_root):
            for n in names:
                if not n.endswith((".js", ".jsx", ".mjs")):
                    continue
                src = os.path.join(dirpath, n)
                rel = os.path.relpath(src, files_root)
                idx += 1
                dst = os.path.join(tmp, "f%03d.js" % idx)
                shutil.copyfile(src, dst)
                r = subprocess.run(["node", "--check", dst], capture_output=True, text=True, timeout=30)
                if r.returncode != 0:
                    m = re.search(r"f\d+\.js:(\d+)", r.stderr or "")
                    line = ("第%s行 " % m.group(1)) if m else ""
                    detail = (r.stderr or r.stdout).strip().splitlines()
                    fails[rel] = line + (detail[0] if detail else "语法错误")[:160]
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
    return fails


def py_check(files_root):
    import py_compile
    fails = {}
    for dirpath, _dirs, names in os.walk(files_root):
        for n in names:
            if not n.endswith(".py"):
                continue
            src = os.path.join(dirpath, n)
            rel = os.path.relpath(src, files_root)
            try:
                py_compile.compile(src, cfile=os.devnull, doraise=True)
            except py_compile.PyCompileError as e:
                fails[rel] = str(e).splitlines()[-1][:160] if str(e) else "py 语法错误"
    return fails


def lint_container(app_dir):
    """运行时坏味道静态扫（真机白屏主因：标识符未导入/权限未声明/直接 runScript）。"""
    found = []
    manifest = {}
    try:
        with open(os.path.join(app_dir, "manifest.json"), encoding="utf-8") as f:
            manifest = json.load(f)
    except Exception as e:
        return ["manifest.json 解析失败: %s" % e]
    perms = set(manifest.get("permissions") or [])
    py_by_perm = {"toast": "toast", "notify": "notify", "vibrate": "vibrate",
                  "clipboard": "clipboard", "runScript": "run_script"}
    pages = []
    for dirpath, _dirs, names in os.walk(app_dir):
        for n in names:
            if n.endswith((".js", ".jsx", ".mjs")):
                pages.append(os.path.join(dirpath, n))
    for p in pages:
        rel = os.path.relpath(p, app_dir)
        try:
            code = open(p, encoding="utf-8").read()
        except Exception:
            continue
        imports = "\n".join(l for l in code.splitlines() if l.strip().startswith("import "))
        # 剔除行注释再扫用法（骨架模板注释里就有 store.use 字样，不清注释必误报）
        body = re.sub(r"//[^\n]*", "", code)
        hooks_ok = re.search(
            r"import\s+[^;\n]*(useState|useEffect|useRef|useMemo|useCallback)[^;\n]*"
            r"from\s+['\"](appkit|preact/hooks)['\"]", imports)
        if re.search(r"\bhtml`", body) and "html" not in imports:
            found.append("%s: 用了 html`` 但没从 appkit 导入 html" % rel)
        if re.search(r"\busePyState\s*\(", body) and "usePyState" not in imports:
            found.append("%s: 用了 usePyState 但没导入" % rel)
        if re.search(r"\buseState\s*\(", body) and not hooks_ok:
            found.append("%s: 用了 useState 但没从 appkit/preact/hooks 导入" % rel)
        for comp in _UI_COMPONENTS:
            if re.search(r"<\$\{%s\}" % comp, body) and comp not in imports:
                found.append("%s: 模板用了 <%s> 但没从 ui 导入" % (rel, comp))
        for method, perm in py_by_perm.items():
            if re.search(r"PyAssist\.%s\s*\(" % method, body) and perm not in perms:
                found.append("%s: 调 PyAssist.%s 但 manifest.permissions 未声明 %s" % (rel, method, perm))
        if re.search(r"PyAssist\.runScript\s*\(", body):
            found.append("%s: 页面直接调 PyAssist.runScript（规则禁止，应走 src/api.js 收口）" % rel)
        if rel != "src/store.js" and re.search(r"\bstore\.(use|set)\s*\(", body) \
                and not re.search(r"from ['\"][./]*store(\.js)?['\"]", imports):
            found.append("%s: 用了 store 但没从 store.js 导入" % rel)
    return found


def run_case(case):
    """单用例子进程入口：真实 agent.run 全链路 + 产物验收。"""
    home = tempfile.mkdtemp(prefix="wae-home-")
    os.environ["HOME"] = home
    sys.path.insert(0, PYROOT)
    from pyext import agent  # noqa: E402

    api_key = load_key()
    if not api_key:
        print(json.dumps({"id": case["id"], "fatal": "no api key"}))
        return

    calls = []

    def rec(name, args_str, allowed, ext):
        t0 = time.time()
        result = agent._exec_tool_orig(name, args_str, allowed, ext)
        calls.append({"tool": name, "args": (args_str or "")[:400],
                      "ok": bool(result.get("ok")) if isinstance(result, dict) else False,
                      "err": (result.get("error") or "")[:220] if isinstance(result, dict) else "",
                      "ms": int((time.time() - t0) * 1000)})
        return result

    agent._exec_tool_orig = agent._exec_tool
    agent._exec_tool = rec
    agent._agent_api = lambda: FakeBridge()

    skill_hit = bool(agent._match_skill(case["task"], agent._load_skills()))
    t0 = time.time()
    final = ""
    try:
        final = agent.run(case["task"], api_key=api_key, timeout_sec=150, max_rounds=18,
                          context_budget_chars=40000)
    except Exception as e:
        final = "EXC: %s" % e
    dur = int(time.time() - t0)

    apps_root = os.path.join(home, "workspace", "webapps")
    apps = sorted(os.listdir(apps_root)) if os.path.isdir(apps_root) else []
    report = {"id": case["id"], "task": case["task"], "skill_hit": skill_hit,
              "dur_s": dur, "rounds_tools": len(calls), "apps": apps, "final": (final or "")[:200]}
    wc = wf = 0
    for name in ("create_webapp", "scaffold_webapp"):
        wc += sum(1 for c in calls if c["tool"] == name)
        wf += sum(1 for c in calls if c["tool"] == name and not c["ok"])
    report["create_calls"] = wc
    report["create_rejects"] = wf
    report["verify_called"] = any(c["tool"] == "verify_webapp" for c in calls)
    rejects = [c["err"] for c in calls if not c["ok"]]
    report["first_reject"] = rejects[0] if rejects else ""
    report["tool_hist"] = {t: sum(1 for c in calls if c["tool"] == t)
                           for t in sorted({c["tool"] for c in calls})}
    for app in apps:
        d = os.path.join(apps_root, app)
        report.setdefault("node_fail", {}).update(node_check_js(d))
        report.setdefault("py_fail", {}).update(py_check(d))
        report.setdefault("lint", []).extend("%s/%s" % (app, x) for x in lint_container(d))
    report["pass"] = bool(apps) and not report.get("node_fail") and not report.get("py_fail") \
        and not report.get("lint") and report["create_rejects"] == 0
    # delivered = 最终产物干净可用（允许中途被校验器打回后自修复）；pass = 严格一次写成
    report["delivered"] = bool(apps) and not report.get("node_fail") \
        and not report.get("py_fail") and not report.get("lint")
    with open(os.path.join(home, "..", "wae_case_%d.json" % case["id"]), "w") as f:
        json.dump({k: v for k, v in report.items() if k != "final"}, f, ensure_ascii=False, indent=1)
    print(json.dumps(report, ensure_ascii=False))


def main():
    if "--case" in sys.argv:
        i = int(sys.argv[sys.argv.index("--case") + 1])
        run_case(CASES[i - 1])
        return
    results = []
    for c in CASES:
        print("== case %d: %s" % (c["id"], c["task"][:40]), flush=True)
        r = subprocess.run([sys.executable, os.path.abspath(__file__), "--case", str(c["id"])],
                           capture_output=True, text=True, timeout=1500, cwd=ROOT)
        line = [l for l in r.stdout.splitlines() if l.startswith("{")]
        if line:
            try:
                results.append(json.loads(line[-1]))
            except Exception:
                results.append({"id": c["id"], "fatal": r.stderr[-300:]})
        else:
            results.append({"id": c["id"], "fatal": (r.stderr or r.stdout)[-300:]})
    ok = sum(1 for x in results if x.get("pass"))
    skill = sum(1 for x in results if x.get("skill_hit"))
    print("\n===== 汇总 =====")
    print(json.dumps({"total": len(results), "pass": ok, "skill_hit": skill}, ensure_ascii=False))
    for x in results:
        print("#%s pass=%s skill=%s dur=%ss rejects=%s verify=%s nodefail=%d pyfail=%d lint=%d %s" % (
            x.get("id"), x.get("pass"), x.get("skill_hit"), x.get("dur_s"),
            x.get("create_rejects"), x.get("verify_called"),
            len(x.get("node_fail") or {}), len(x.get("py_fail") or {}),
            len(x.get("lint") or []), (x.get("fatal") or x.get("first_reject") or "")[:120]))
        for k in ("node_fail", "py_fail", "lint"):
            for kk, vv in (x.get(k) or {}).items():
                print("   [%s] %s: %s" % (k, kk, vv))
            for vv in (x.get(k) or []) if isinstance(x.get(k), list) else []:
                print("   [lint] %s" % vv)


if __name__ == "__main__":
    main()
