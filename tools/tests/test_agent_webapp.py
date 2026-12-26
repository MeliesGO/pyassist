# test_agent_webapp.py —— P3 Agent WebApp 工具用例（create_webapp/write_webapp_file/run_webapp_script）。
# 覆盖：校验器（权限白名单/版本 pin/路径消毒/入口存在/大小上限/py 静态校验）、
# 落盘（重名加序号）、改文件（manifest 校验）、试跑（panel.set 状态契约）、危险闸登记。
import json
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

from pyext import agent  # noqa: E402

GOOD_MANIFEST = {"icon": "🌦", "permissions": ["run_script", "state"], "deps": {"three": "0.180.0"}}
GOOD_FILES = {
    "index.js": "import { h, render } from 'preact';\nrender(h('div', null, 'hi'), document.getElementById('root'));\n",
    "py/hello.py": "from pyassist import panel\nprint('hi')\npanel.set('k1', 'v1')\n",
}


def _ws_webapps(*parts):
    """新建容器落点（产物归工作区 P1：`<ws>/webapps`；无 workspace_root.json 标记时 ws=$HOME/workspace）。"""
    return os.path.join(os.environ["HOME"], "workspace", "webapps", *parts)


class TestWebAppValidate(unittest.TestCase):
    def test_valid_payload_passes(self):
        self.assertEqual([], agent._validate_webapp("天气", GOOD_MANIFEST, dict(GOOD_FILES)))

    def test_bad_permission_rejected(self):
        errs = agent._validate_webapp("x", {"permissions": ["run_script", "exec_shell"]}, dict(GOOD_FILES))
        self.assertTrue(any("exec_shell" in e for e in errs))

    def test_unpinned_dep_rejected(self):
        errs = agent._validate_webapp("x", {"deps": {"three": "^0.180"}}, dict(GOOD_FILES))
        self.assertTrue(any("three" in e and "pin" in e for e in errs))

    def test_entry_must_be_in_files(self):
        errs = agent._validate_webapp("x", {"entry": "main.js"}, dict(GOOD_FILES))
        self.assertTrue(any("main.js" in e for e in errs))

    def test_path_escape_and_ext_rejected(self):
        for bad in ("../evil.py", "a/../../evil.py", "evil.sh", "noext"):
            errs = agent._validate_webapp("x", {}, {"index.js": "x", bad: "x"})
            self.assertTrue(any("非法" in e for e in errs), bad)

    def test_bad_python_code_rejected(self):
        files = dict(GOOD_FILES)
        files["py/bad.py"] = "def broken(:\n"
        errs = agent._validate_webapp("x", {}, files)
        self.assertTrue(any("bad.py" in e for e in errs))

    def test_relpath_sanitize(self):
        self.assertIsNone(agent._sanitize_webapp_relpath("../x.py"))
        self.assertIsNone(agent._sanitize_webapp_relpath("x/y/../../z.py"))
        self.assertIsNone(agent._sanitize_webapp_relpath("x.exe"))
        self.assertEqual("a/b.py", agent._sanitize_webapp_relpath("a\\b.py"))
        self.assertEqual("manifest.json", agent._sanitize_webapp_relpath("/manifest.json"))

    def test_dangerous_gate_registered(self):
        # 分级确认（2c06a39 重构）：create_webapp/write_webapp_file 属 low 免确认
        # （沙箱写入 + codecheck/版本历史兜底），不在 _DANGER_LEVEL；
        # 执行面的 run_webapp_script 与 run_script 同级 mid，不漏闸门。
        for t in ("create_webapp", "write_webapp_file"):
            self.assertNotIn(t, agent._DANGER_LEVEL)
        self.assertEqual("mid", agent._DANGER_LEVEL.get("run_webapp_script"))
        self.assertEqual("mid", agent._DANGER_LEVEL.get("run_script"))

    def test_net_allow_validation(self):
        # 合法：* 或带点域名
        self.assertEqual([], agent._validate_webapp("x", {"net_allow": ["*"]}, dict(GOOD_FILES)))
        self.assertEqual([], agent._validate_webapp("x", {"net_allow": ["api.open-meteo.com"]}, dict(GOOD_FILES)))
        for bad in ("not-a-host", "http://x.com", "x com"):
            errs = agent._validate_webapp("x", {"net_allow": [bad]}, dict(GOOD_FILES))
            self.assertTrue(any("net_allow" in e for e in errs), bad)
        errs = agent._validate_webapp("x", {"net_allow": "x.com"}, dict(GOOD_FILES))
        self.assertTrue(any("数组" in e for e in errs))

    def test_js_sanity_checker(self):
        # 配对正常（含字符串/注释/模板干扰）→ 通过
        ok_code = "const s = \"}{[\"; // }}\n/* ( */ const t = `a${1+2}b`;\nif (s) { console.log(t); }\n"
        self.assertEqual([], agent._sanity_check_js(ok_code))
        # 明显不配对 → 报
        self.assertTrue(agent._sanity_check_js("function f() { if (x) { return 1; }"))
        self.assertTrue(agent._sanity_check_js("const a = '未闭合"))
        self.assertTrue(agent._sanity_check_js("/* 块注释没尾巴"))

    def test_htm_bind_without_import_rejected(self):
        """真机踩坑：模型漏写 import htm from 'htm' → 页面白屏（htm is not defined）。"""
        files = dict(GOOD_FILES)
        files["index.js"] = ("import { h, render } from 'preact';\n"
                             "const html = htm.bind(h);\n"
                             "render(html`<div>x</div>`, document.getElementById('root'));\n")
        errs = agent._validate_webapp("x", {}, files)
        self.assertTrue(any("htm" in e and "import" in e for e in errs))
        # 补上 import 后放行（单双引号皆可）
        files["index.js"] = "import htm from 'htm';\nimport { h, render } from 'preact';\nconst html = htm.bind(h);\n"
        self.assertEqual([], agent._validate_webapp("x", {}, files))
        files["index.js"] = 'import htm from "htm";\nconst html = htm.bind(h);\n'
        self.assertEqual([], agent._validate_webapp("x", {}, files))
        # 没用 htm.bind 的文件不误伤
        files["index.js"] = "import { h, render } from 'preact';\nrender(h('div',null,'x'),document.getElementById('root'));\n"
        self.assertEqual([], agent._validate_webapp("x", {}, files))


class TestWebAppDepGuards(unittest.TestCase):
    """依赖声明交叉核对 + 已知坏包守卫（真机踩坑：echarts +esm 重打包静默画不出）。"""

    def test_bare_echarts_rejected_with_hint(self):
        errs = agent._validate_webapp("x", {"deps": {"echarts": "5.6.0"}}, dict(GOOD_FILES))
        self.assertTrue(any("子路径" in e and "dist" in e for e in errs))

    def test_undeclared_import_rejected(self):
        files = dict(GOOD_FILES)
        files["index.js"] = "import { h, render } from 'preact';\nimport * as echarts from 'echarts';\nrender(h('div',null,'x'),document.getElementById('root'));\n"
        errs = agent._validate_webapp("x", {}, files)
        self.assertTrue(any("未声明依赖" in e and "echarts" in e for e in errs))

    def test_declared_subpath_import_passes(self):
        files = dict(GOOD_FILES)
        files["index.js"] = ("import { h, render } from 'preact';\n"
                             "import * as echarts from 'echarts/dist/echarts.esm.min.js';\n"
                             "import * as THREE from 'three';\n"
                             "render(h('div',null,'x'),document.getElementById('root'));\n")
        manifest = {"deps": {"three": "0.180.0", "echarts/dist/echarts.esm.min.js": "5.6.0"}}
        self.assertEqual([], agent._validate_webapp("x", manifest, files))

    def test_builtin_aliases_pass(self):
        files = dict(GOOD_FILES)
        files["index.js"] = ("import { h, render } from 'react';\nimport { useState } from 'preact/hooks';\n"
                             "import htm from 'htm';\nimport { renderIR } from 'primitive';\n"
                             "const x = import('react-dom/client');\nrender(h('div',null,'x'),document.getElementById('root'));\n")
        self.assertEqual([], agent._validate_webapp("x", {}, files))

    def test_relative_and_absolute_imports(self):
        # 相对/绝对路径都不算裸包依赖（不参与 deps 交叉核对）；绝对 /shell/ 路径直接放行，
        # 相对路径的存在性交叉检查见 TestRelativeImportCrossCheck
        files = dict(GOOD_FILES)
        files["index.js"] = ("import { h, render } from 'preact';\nimport './a.js';\nimport x from './logic/y.js';\n"
                             "import { z } from '/shell/appkit.js';\n"
                             "render(h('div',null,'x'),document.getElementById('root'));\n")
        files["a.js"] = "export {};\n"
        files["logic/y.js"] = "export const y = 1;\n"
        self.assertEqual([], agent._validate_webapp("x", {}, files))


class TestWebAppToolsOnHost(unittest.TestCase):
    """落盘/改写/试跑端到端（HOME 指向临时目录，与设备同构）。"""

    def setUp(self):
        self._home = os.environ.get("HOME")
        os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-webapp-test-")

    def tearDown(self):
        if self._home:
            os.environ["HOME"] = self._home

    def test_create_and_rerun_suffix(self):
        r1 = agent._ti_create_webapp({"name": "测试应用", "manifest": dict(GOOD_MANIFEST), "files": dict(GOOD_FILES)})
        self.assertTrue(r1.get("ok"), r1)
        appdir = _ws_webapps("测试应用")
        self.assertTrue(os.path.isfile(os.path.join(appdir, "manifest.json")))
        self.assertTrue(os.path.isfile(os.path.join(appdir, "py", "hello.py")))
        m = json.load(open(os.path.join(appdir, "manifest.json"), encoding="utf-8"))
        self.assertEqual("index.js", m["entry"])           # 缺省补齐
        self.assertEqual("htm", m["compat"])
        # 重名加序号
        r2 = agent._ti_create_webapp({"name": "测试应用", "manifest": dict(GOOD_MANIFEST), "files": dict(GOOD_FILES)})
        self.assertEqual("测试应用(2)", r2.get("appId"))

    def test_create_invalid_rejected_no_disk(self):
        r = agent._ti_create_webapp({"name": "坏应用", "manifest": {"permissions": ["root"]}, "files": dict(GOOD_FILES)})
        self.assertFalse(r.get("ok"))
        self.assertFalse(os.path.exists(_ws_webapps("坏应用")))

    def test_write_file_and_manifest_guard(self):
        agent._ti_create_webapp({"name": "测试应用", "manifest": dict(GOOD_MANIFEST), "files": dict(GOOD_FILES)})
        # 正常改
        r = agent._ti_write_webapp_file({"app": "测试应用", "path": "index.js", "content": "// v2\n"})
        self.assertTrue(r.get("ok"), r)
        # manifest 写坏 JSON 被拒
        r2 = agent._ti_write_webapp_file({"app": "测试应用", "path": "manifest.json", "content": "{oops"})
        self.assertFalse(r2.get("ok"))
        # manifest 非法权限被拒
        r3 = agent._ti_write_webapp_file({"app": "测试应用", "path": "manifest.json",
                                          "content": json.dumps({"permissions": ["root"]})})
        self.assertFalse(r3.get("ok"))
        # 坏 py 被静态校验打回
        r4 = agent._ti_write_webapp_file({"app": "测试应用", "path": "py/hello.py", "content": "def broken(:\n"})
        self.assertFalse(r4.get("ok"))

    def test_run_webapp_script_state_contract(self):
        agent._ti_create_webapp({"name": "测试应用", "manifest": dict(GOOD_MANIFEST), "files": dict(GOOD_FILES)})
        r = agent._ti_run_webapp_script({"app": "测试应用", "path": "py/hello.py"})
        self.assertTrue(r.get("ok"), r)
        self.assertIn("hi", r.get("output", ""))
        # 状态契约：panel.set 写到 webapp_<appId>（与 WebAppBridge 注入同一目录约定）
        state = os.path.join(os.environ["HOME"], "panel_state", "webapp_测试应用.json")
        self.assertTrue(os.path.isfile(state))
        values = json.load(open(state, encoding="utf-8"))["values"]
        self.assertEqual("v1", values.get("k1"))
        # JS 脚本明确拒绝并给指引
        r2 = agent._ti_run_webapp_script({"app": "测试应用", "path": "logic/x.js"})
        self.assertFalse(r2.get("ok"))

    def test_list_and_read_webapp_file(self):
        agent._ti_create_webapp({"name": "测试应用", "manifest": dict(GOOD_MANIFEST), "files": dict(GOOD_FILES)})
        r = agent._ti_list_webapps({})
        self.assertTrue(r.get("ok"))
        self.assertEqual(1, len(r["apps"]))
        self.assertEqual("测试应用", r["apps"][0]["appId"])
        self.assertIn("py/hello.py", r["apps"][0]["files"])
        # 读文件（尾部截断契约）
        rd = agent._ti_read_webapp_file({"app": "测试应用", "path": "py/hello.py"})
        self.assertTrue(rd.get("ok"))
        self.assertIn("panel.set", rd["content"])
        rd2 = agent._ti_read_webapp_file({"app": "测试应用", "path": "py/hello.py", "max_chars": 10})
        self.assertTrue(rd2.get("truncated"))
        self.assertFalse(agent._ti_read_webapp_file({"app": "测试应用", "path": "../x.py"}).get("ok"))


class TestScaffoldWebapp(unittest.TestCase):
    """WebApp 2.0 骨架生成（scaffold_webapp）：结构/manifest/路由表/页名 PascalCase。"""

    def setUp(self):
        self._home = os.environ.get("HOME")
        os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-scaffold-test-")

    def tearDown(self):
        if self._home:
            os.environ["HOME"] = self._home

    def test_structure_and_manifest(self):
        r = agent._ti_scaffold_webapp({"name": "记账", "pages": ["home", "data stats"]})
        self.assertTrue(r.get("ok"), r)
        appdir = _ws_webapps("记账")
        # 骨架文件集合齐全
        for rel in ("index.js", "src/app.js", "src/store.js", "src/api.js",
                    "src/pages/Home.js", "src/pages/DataStats.js", "py/README.md", "manifest.json"):
            self.assertTrue(os.path.isfile(os.path.join(appdir, rel)), rel)
        m = json.load(open(os.path.join(appdir, "manifest.json"), encoding="utf-8"))
        self.assertEqual("index.js", m["entry"])
        self.assertEqual("htm", m["compat"])
        # run_script/state 骨架自带（api.py/usePyState 必用，防首开授权遗漏）
        self.assertIn("run_script", m["permissions"])
        self.assertIn("state", m["permissions"])
        # 路由表：第一页 '/'，其余 '/<slug>'；页名转 PascalCase
        app_js = open(os.path.join(appdir, "src", "app.js"), encoding="utf-8").read()
        self.assertIn("'/': () => import('./pages/Home.js')", app_js)
        self.assertIn("'/data-stats': () => import('./pages/DataStats.js')", app_js)
        page = open(os.path.join(appdir, "src", "pages", "DataStats.js"), encoding="utf-8").read()
        self.assertIn("export default function DataStats()", page)
        self.assertIn("待填充", page)
        self.assertEqual([{"route": "/", "file": "src/pages/Home.js"},
                          {"route": "/data-stats", "file": "src/pages/DataStats.js"}], r["routes"])

    def test_duplicate_name_rejected(self):
        agent._ti_scaffold_webapp({"name": "记账", "pages": ["home"]})
        r = agent._ti_scaffold_webapp({"name": "记账", "pages": ["home"]})
        self.assertFalse(r.get("ok"))
        self.assertIn("同名", r["error"])

    def test_page_name_and_deps_validation(self):
        # 非 ASCII 页名拒收（文件名要走 URL，中文页名真机有编码风险）
        r = agent._ti_scaffold_webapp({"name": "x", "pages": ["统计"]})
        self.assertFalse(r.get("ok"))
        # 页名重复（PascalCase 后撞车）拒收
        r = agent._ti_scaffold_webapp({"name": "x", "pages": ["data view", "data-view"]})
        self.assertFalse(r.get("ok"))
        # 未 pin 的 deps 走 _validate_webapp 既有校验打回，且不落盘
        r = agent._ti_scaffold_webapp({"name": "坏", "pages": ["home"], "deps": {"three": "^0.1"}})
        self.assertFalse(r.get("ok"))
        self.assertFalse(os.path.exists(_ws_webapps("坏")))
        # 骨架不带 run_script/state 之外的权限时用户声明透传
        r = agent._ti_scaffold_webapp({"name": "y", "pages": ["home"], "permissions": ["toast"]})
        self.assertTrue(r.get("ok"), r)
        m = json.load(open(_ws_webapps("y", "manifest.json"), encoding="utf-8"))
        self.assertEqual(["run_script", "state", "toast"], m["permissions"])


class TestPatchWebappFile(unittest.TestCase):
    """patch_webapp_file 增量编辑：精确替换/锚点唯一性/改后校验。"""

    def setUp(self):
        self._home = os.environ.get("HOME")
        os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-patch-test-")
        agent._ti_scaffold_webapp({"name": "样例", "pages": ["home"]})

    def tearDown(self):
        if self._home:
            os.environ["HOME"] = self._home

    def _page(self):
        return _ws_webapps("样例", "src", "pages", "Home.js")

    def test_patch_ok(self):
        r = agent._ti_patch_webapp_file({"app": "样例", "path": "src/pages/Home.js",
                                         "edits": [{"old": "待填充", "new": "今日概览"}]})
        self.assertTrue(r.get("ok"), r)
        self.assertEqual(1, r["edits"])
        self.assertIn("今日概览", open(self._page(), encoding="utf-8").read())

    def test_patch_old_not_unique(self):
        r = agent._ti_patch_webapp_file({"app": "样例", "path": "src/pages/Home.js",
                                         "edits": [{"old": "import", "new": "x"}]})
        self.assertFalse(r.get("ok"))
        self.assertIn("不唯一", r["error"])

    def test_patch_old_empty_or_missing(self):
        r = agent._ti_patch_webapp_file({"app": "样例", "path": "src/pages/Home.js",
                                         "edits": [{"old": "", "new": "x"}]})
        self.assertFalse(r.get("ok"))
        self.assertIn("write_webapp_file", r["error"])   # 引导整文件重写
        r = agent._ti_patch_webapp_file({"app": "样例", "path": "src/pages/Home.js",
                                         "edits": [{"old": "不存在的内容", "new": "x"}]})
        self.assertFalse(r.get("ok"))
        self.assertIn("read_webapp_file", r["error"])    # 引导先读现状
        # 文件不存在 → 引导 write_webapp_file 新建
        r = agent._ti_patch_webapp_file({"app": "样例", "path": "src/pages/New.js",
                                         "edits": [{"old": "x", "new": "y"}]})
        self.assertFalse(r.get("ok"))
        self.assertIn("write_webapp_file", r["error"])

    def test_patch_result_must_pass_check(self):
        # 替换后 JS 失衡 → 打回且文件未被改坏
        before = open(self._page(), encoding="utf-8").read()
        r = agent._ti_patch_webapp_file({"app": "样例", "path": "src/pages/Home.js",
                                         "edits": [{"old": "function Home()", "new": "function Home(("}]})
        self.assertFalse(r.get("ok"))
        self.assertEqual(before, open(self._page(), encoding="utf-8").read())

    def test_danger_tier_low(self):
        # 与 write_webapp_file 同级 low（沙箱写入 + 校验兜底），不进 _DANGER_LEVEL
        for t in ("scaffold_webapp", "patch_webapp_file"):
            self.assertNotIn(t, agent._DANGER_LEVEL)


class TestRelativeImportCrossCheck(unittest.TestCase):
    """容器内相对路径 ESM import 存在性交叉检查（P1-d）。"""

    def test_relative_import_must_exist(self):
        files = {"index.js": "import { h, render } from 'preact';\nimport x from './nope.js';\nrender(h('div',null,'x'),document.getElementById('root'));\n"}
        errs = agent._validate_webapp("x", {}, files)
        self.assertTrue(any("不存在的文件" in e and "nope.js" in e for e in errs))

    def test_relative_import_exists_passes(self):
        files = {
            "index.js": "import { h, render } from 'preact';\nimport { x } from './src/util.js';\nrender(h('div',null,'x'),document.getElementById('root'));\n",
            "src/util.js": "export const x = 1;\n",
        }
        self.assertEqual([], agent._validate_webapp("x", {}, files))

    def test_relative_import_escape_rejected(self):
        files = {
            "index.js": "import { h, render } from 'preact';\nrender(h('div',null,'x'),document.getElementById('root'));\n",
            "src/app.js": "import x from '../outside.js';\nexport const routes = {};\n",
        }
        errs = agent._validate_webapp("x", {}, files)
        self.assertTrue(any("逃逸" in e or "不存在的文件" in e for e in errs))

    def test_appkit_ui_and_shell_absolute_pass(self):
        # 2.0 骨架三件套：appkit/ui 裸标识符与 /shell/ 绝对路径都放行
        files = {
            "index.js": "import { createApp } from 'appkit';\nimport { routes } from './src/app.js';\ncreateApp({ routes });\n",
            "src/app.js": "export const routes = { '/': () => import('./pages/Home.js') };\n",
            "src/pages/Home.js": ("import { html } from 'appkit';\nimport { Page, GlassCard } from 'ui';\n"
                                  "import { h } from '/shell/preact.js';\n"
                                  "export default function Home() { return html`<${Page}>x<//>`; }\n"),
        }
        self.assertEqual([], agent._validate_webapp("x", {}, files))

    def test_bare_mixed_with_relative(self):
        # 裸包混用：相对路径查存在性，裸包仍走 deps 交叉核对
        files = {
            "index.js": ("import { h, render } from 'preact';\nimport * as THREE from 'three';\n"
                         "import { x } from './util.js';\nrender(h('div',null,'x'),document.getElementById('root'));\n"),
            "util.js": "export const x = 1;\n",
        }
        errs = agent._validate_webapp("x", {}, files)   # three 未声明 → 打回
        self.assertTrue(any("未声明依赖" in e and "three" in e for e in errs))
        self.assertEqual([], agent._validate_webapp("x", {"deps": {"three": "0.180.0"}}, files))

    def test_mount_guard_entry_only(self):
        # 挂载护栏只管入口：页面模块 export default 组件（无 render）放行；入口不挂载仍打回
        page_only = {"index.js": "import { h, render } from 'preact';\nrender(h('div',null,'x'),document.getElementById('root'));\n",
                     "src/pages/Home.js": "export default function Home() { return `<div>x</div>`; }\n"}
        self.assertEqual([], agent._validate_webapp("x", {}, page_only))
        bad_entry = {"index.js": "export default function App() { return html`<div>x</div>`; }\n"}
        errs = agent._validate_webapp("x", {}, bad_entry)
        self.assertTrue(any("挂载" in e for e in errs))


class TestLegacyWebappsCompat(unittest.TestCase):
    """旧位置 filesDir/webapps 只读兼容（产物归工作区 P1）：未迁入容器原地可见可改可跑；
    新创建一律落 <ws>/webapps，重名检测跨两棵树。"""

    def setUp(self):
        self._home = os.environ.get("HOME")
        os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-legacy-test-")
        # 手摆一个旧位置容器（带 manifest 与 py 脚本）
        self.legacy_dir = os.path.join(os.environ["HOME"], "webapps", "旧应用")
        os.makedirs(os.path.join(self.legacy_dir, "py"))
        with open(os.path.join(self.legacy_dir, "manifest.json"), "w", encoding="utf-8") as f:
            json.dump({"name": "旧应用", "permissions": ["run_script", "state"]}, f)
        with open(os.path.join(self.legacy_dir, "py", "hello.py"), "w", encoding="utf-8") as f:
            f.write("print('old')\n")

    def tearDown(self):
        if self._home:
            os.environ["HOME"] = self._home

    def test_legacy_listed_and_readable(self):
        r = agent._ti_list_webapps({})
        self.assertEqual(1, len(r["apps"]))
        self.assertEqual("旧应用", r["apps"][0]["appId"])
        rd = agent._ti_read_webapp_file({"app": "旧应用", "path": "py/hello.py"})
        self.assertTrue(rd.get("ok"), rd)
        self.assertIn("old", rd["content"])

    def test_legacy_writable_in_place(self):
        r = agent._ti_write_webapp_file({"app": "旧应用", "path": "py/hello.py", "content": "print('v2')\n"})
        self.assertTrue(r.get("ok"), r)
        # 写在旧位置原地（迁入前单源），不在工作区另起副本
        self.assertIn("v2", open(os.path.join(self.legacy_dir, "py", "hello.py"), encoding="utf-8").read())
        self.assertFalse(os.path.exists(_ws_webapps("旧应用")))

    def test_create_lands_in_workspace_and_dedupes_across_roots(self):
        # 新建落 <ws>/webapps
        r = agent._ti_create_webapp({"name": "新应用", "manifest": dict(GOOD_MANIFEST), "files": dict(GOOD_FILES)})
        self.assertTrue(r.get("ok"), r)
        self.assertTrue(os.path.isdir(_ws_webapps("新应用")))
        # 与旧位置同名 → 加序号（appId 两棵树全局唯一）
        r2 = agent._ti_create_webapp({"name": "旧应用", "manifest": dict(GOOD_MANIFEST), "files": dict(GOOD_FILES)})
        self.assertEqual("旧应用(2)", r2.get("appId"))
        # 同名撞车时列表按工作区优先去重
        agent._ti_create_webapp({"name": "旧应用", "manifest": dict(GOOD_MANIFEST), "files": dict(GOOD_FILES)})
        apps = agent._ti_list_webapps({})["apps"]
        self.assertEqual(len({a["appId"] for a in apps}), len(apps))


class TestParseVerdict(unittest.TestCase):
    """verify_webapp 的视觉结论解析：宁严勿宽——不可解析/缺字段一律不通过。"""

    def test_wellformed_json(self):
        r = agent._parse_verdict('前面废话 {"pass":true,"problems":[],"summary":"正常渲染"} 后面废话')
        self.assertTrue(r["pass"])
        self.assertEqual([], r["problems"])
        self.assertEqual("正常渲染", r["summary"])

    def test_fail_with_problems(self):
        r = agent._parse_verdict('{"pass":false,"problems":["白屏","标题错位"],"summary":"首页空白"}')
        self.assertFalse(r["pass"])
        self.assertEqual(["白屏", "标题错位"], r["problems"])

    def test_garbage_is_rejected(self):
        self.assertFalse(agent._parse_verdict("完全没有 JSON")["pass"])
        self.assertFalse(agent._parse_verdict("")["pass"])
        self.assertFalse(agent._parse_verdict("{broken")["pass"])
        self.assertFalse(agent._parse_verdict('{"problems":"白屏"}')["pass"])  # 缺 pass 字段
        # problems 非数组时归一化，不炸
        r = agent._parse_verdict('{"pass":false,"problems":"白屏"}')
        self.assertEqual(["白屏"], r["problems"])


class TestHooksImportGate(unittest.TestCase):
    """P5 实测台头号失败类：页面用 useState/useEffect 不导入 → 渲染 ReferenceError 白屏
    （括号配对检查拦不住未定义标识符，node --check 也过）。落盘前校验器必须拦下并给修法；
    appkit 已转发 preact/hooks，从 appkit 或 preact/hooks 导入均放行。"""

    def _files(self, page_body):
        return {"index.js": "import { h, render } from 'preact';\nrender(h('div',null,'x'),document.getElementById('root'));\n",
                "src/pages/Timer.js": page_body}

    def test_hooks_without_import_rejected(self):
        errs = agent._validate_webapp("x", {}, self._files(
            "import { html } from 'appkit';\n"
            "export default function T() { const [s, setS] = useState(0); return html`<div>${s}</div>`; }\n"))
        self.assertTrue(any("useState" in e and "导入" in e and "appkit" in e for e in errs))

    def test_useeffect_without_import_rejected(self):
        errs = agent._validate_webapp("x", {}, self._files(
            "import { html, useState } from 'appkit';\n"
            "export default function T() { useEffect(() => {}, []); return html`<div/>`; }\n"))
        self.assertTrue(any("useEffect" in e and "导入" in e for e in errs))

    def test_hooks_from_appkit_passes(self):
        self.assertEqual([], agent._validate_webapp("x", {}, self._files(
            "import { html, useState, useEffect } from 'appkit';\n"
            "export default function T() { const [s] = useState(0); useEffect(() => {}, []); return html`<div>${s}</div>`; }\n")))

    def test_hooks_from_preact_hooks_passes(self):
        self.assertEqual([], agent._validate_webapp("x", {}, self._files(
            "import { html } from 'appkit';\nimport { useState } from 'preact/hooks';\n"
            "export default function T() { const [s] = useState(0); return html`<div>${s}</div>`; }\n")))

    def test_hook_in_comment_not_flagged(self):
        # 注释里的 useState( 不触发（宁可放过不可错杀）
        self.assertEqual([], agent._validate_webapp("x", {}, self._files(
            "import { html } from 'appkit';\n// useState(这里) 只是注释说明\n"
            "export default function T() { return html`<div>x</div>`; }\n")))

    def test_namespace_hook_usage_not_flagged(self):
        # P.useState( 命名空间形态不算裸用（负向断言排除成员访问）
        self.assertEqual([], agent._validate_webapp("x", {}, self._files(
            "import { h, render } from 'preact';\n"
            "render(h('div', null, String(P.useState(1))));\n")))

    def test_no_semicolon_import_style_passes(self):
        # ASI 无分号风格：import 语句不带分号也必须被识别（否则误报）
        self.assertEqual([], agent._validate_webapp("x", {}, self._files(
            "import { html, useState } from 'appkit'\n"
            "export default function T() { const [s] = useState(0); return html`<div>${s}</div>`; }\n")))


class TestReadWebappLog(unittest.TestCase):
    """P5：read_webapp_file 只读放行 .log（工具描述承诺读 logs/runtime.log 排障，
    此前扩展名白名单拒收、模型照做即被打回）；写入面仍拒绝 .log。"""

    def setUp(self):
        self._home = os.environ.get("HOME")
        os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-webapp-log-test-")
        agent._ti_create_webapp({"name": "排障应用", "manifest": dict(GOOD_MANIFEST),
                                 "files": dict(GOOD_FILES)})

    def tearDown(self):
        if self._home:
            os.environ["HOME"] = self._home

    def test_read_runtime_log_allowed(self):
        log_dir = os.path.join(_ws_webapps("排障应用"), "logs")
        os.makedirs(log_dir, exist_ok=True)
        with open(os.path.join(log_dir, "runtime.log"), "w", encoding="utf-8") as f:
            f.write("E: boom at line 3")
        rd = agent._ti_read_webapp_file({"app": "排障应用", "path": "logs/runtime.log"})
        self.assertTrue(rd.get("ok"))
        self.assertIn("boom", rd["content"])

    def test_write_log_still_rejected(self):
        w = agent._ti_write_webapp_file({"app": "排障应用", "path": "logs/x.log", "content": "y"})
        self.assertFalse(w.get("ok"))


class TestSkillTriggerRegex(unittest.TestCase):
    """P5：技能触发词支持 re: 前缀正则（自然口语变体此前命中不了——
    「做个番茄钟应用」不含「做个应用」子串，实测 6 例 3 例漏注入模板）。"""

    @classmethod
    def setUpClass(cls):
        # host 无桥：_load_skills 走离线兜底只返回内置技能（正好测内置表）
        cls.skills = agent._load_skills()

    def test_natural_phrasings_hit(self):
        for task in ("做个番茄钟应用：25分钟", "帮我做个待办清单应用", "做个图表应用",
                     "帮我做个天气卡片网页应用", "来个记账工具", "搭个看板页面"):
            s = agent._match_skill(task, self.skills)
            self.assertIsNotNone(s, task)
            self.assertEqual("WebApp 创作", s["name"], task)

    def test_non_webapp_tasks_not_hit(self):
        for task in ("明天天气怎么样", "把这段话记成笔记", "帮我查一下最近的快递"):
            self.assertIsNone(agent._match_skill(task, self.skills), task)

    def test_invalid_regex_falls_back_to_substring(self):
        s = {"name": "t", "triggerPhrase": "re:(bad["}
        # 非法正则回落子串匹配：字面「re:(bad[」本身命中
        self.assertIs(agent._match_skill("包含 re:(bad[ 字样", [s]), s)
        self.assertIsNone(agent._match_skill("普通任务", [s]))


if __name__ == "__main__":
    unittest.main()
