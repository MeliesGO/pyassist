# test_example_webapp.py —— 内置示例应用「3D 天气」资产守卫：
# manifest 可解析/入口与脚本文件齐全/weather.py 语法可编译/依赖版本 pin 形态正确。
import json
import os
import py_compile
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

from pyext import agent  # noqa: E402

ASSETS = os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "assets")
EXAMPLE = os.path.join(ASSETS, "webapp_examples", "weather3d")


class TestExampleWebApp(unittest.TestCase):
    def test_manifest_and_files(self):
        with open(os.path.join(EXAMPLE, "manifest.json"), encoding="utf-8") as f:
            m = json.load(f)
        self.assertEqual("htm", m["compat"])
        self.assertIn("run_script", m["permissions"])
        self.assertIn("state", m["permissions"])
        # npm 依赖必须 pin 精确版本（加载器不做 semver 解析）
        for name, ver in m["deps"].items():
            self.assertRegex(ver, r"^\d+\.\d+\.\d+$", "%s 未 pin 精确版本" % name)
        # 入口与声明的脚本文件齐全
        self.assertTrue(os.path.isfile(os.path.join(EXAMPLE, m["entry"])))
        self.assertTrue(os.path.isfile(os.path.join(EXAMPLE, "py", "weather.py")))
        self.assertTrue(os.path.isfile(os.path.join(EXAMPLE, "logic", "format.js")))

    def test_weather_py_compiles(self):
        # Python 取数脚本语法守卫（守护示例质量：示例坏了=用户第一印象坏了）
        with tempfile.TemporaryDirectory() as td:
            py_compile.compile(os.path.join(EXAMPLE, "py", "weather.py"),
                               cfile=os.path.join(td, "w.pyc"), doraise=True)

    def test_format_js_references_state_contract(self):
        # JS 格式化脚本与 Python 侧的状态键契约：weather_raw 入、weather_days 出
        js = open(os.path.join(EXAMPLE, "logic", "format.js"), encoding="utf-8").read()
        self.assertIn("weather_raw", js)
        self.assertIn("weather_days", js)


class TestExampleNewArch(unittest.TestCase):
    """weather3d = WebApp 2.0 新架构示范（约定式多文件）：结构守卫 + 全树过落盘校验。"""

    def _all_files(self):
        files = {}
        for dp, _, fns in os.walk(EXAMPLE):
            for fn in fns:
                if fn == "manifest.json":
                    continue
                p = os.path.join(dp, fn)
                files[os.path.relpath(p, EXAMPLE)] = open(p, encoding="utf-8").read()
        return files

    def test_skeleton_structure(self):
        # 薄入口 + 路由表 + 两页 + 组件层 + store/api 收口
        for rel in ("index.js", "src/app.js", "src/store.js", "src/api.js", "src/theme.js",
                    "src/pages/Today.js", "src/pages/Week.js",
                    "src/components/SceneCanvas.js", "src/components/effects.js",
                    "src/components/fxParticles.js", "src/components/ThemeShell.js"):
            self.assertTrue(os.path.isfile(os.path.join(EXAMPLE, rel)), rel)
        entry = open(os.path.join(EXAMPLE, "index.js"), encoding="utf-8").read()
        self.assertLessEqual(len(entry.splitlines()), 30, "入口必须是薄壳（createApp 三行起步）")
        self.assertIn("createApp", entry)
        self.assertIn("from 'appkit'", entry)
        app_js = open(os.path.join(EXAMPLE, "src", "app.js"), encoding="utf-8").read()
        self.assertIn("'/'", app_js)
        self.assertIn("'/week'", app_js)
        # 页面走组件库与 appkit，不手写裸 htm 绑定
        for page in ("Today.js", "Week.js"):
            src = open(os.path.join(EXAMPLE, "src", "pages", page), encoding="utf-8").read()
            self.assertIn("from 'ui'", src, page)
            self.assertIn("from 'appkit'", src, page)
            self.assertIn("export default function", src, page)

    def test_file_size_budget(self):
        # 新架构纪律：单文件 ≤300 行（一页一文件、组件小而正交）
        for rel, content in self._all_files().items():
            if rel.endswith(".js"):
                self.assertLessEqual(len(content.splitlines()), 300, "%s 超 300 行" % rel)

    def test_whole_tree_passes_validate(self):
        # 全树过 create_webapp 同款落盘校验（相对 import 交叉检查/裸包 deps 核对/挂载护栏全过）
        with open(os.path.join(EXAMPLE, "manifest.json"), encoding="utf-8") as f:
            m = json.load(f)
        self.assertEqual([], agent._validate_webapp(m["name"], m, self._all_files()))

    def test_perf_discipline_kept(self):
        # three.js 避坑模式不丢：key=档位重建、dispose 清资源、闭包读本次挂载值
        scene = open(os.path.join(EXAMPLE, "src", "components", "SceneCanvas.js"), encoding="utf-8").read()
        self.assertIn("cancelAnimationFrame", scene)
        self.assertIn("fx.dispose()", scene)
        self.assertIn("renderer.dispose()", scene)
        today = open(os.path.join(EXAMPLE, "src", "pages", "Today.js"), encoding="utf-8").read()
        self.assertIn("key=${type + '_' + level.n}", today)
        effects = open(os.path.join(EXAMPLE, "src", "components", "effects.js"), encoding="utf-8").read()
        self.assertIn("dispose()", effects)


class TestBuiltinSkills(unittest.TestCase):
    """内置技能模板资产守卫（assets/skills/*.md，SKILL.md 格式）：frontmatter 合法 + 工具白名单已注册。"""

    SKILLS_DIR = os.path.join(ASSETS, "skills")

    def _parse_md(self, text):
        t = text.strip()
        if not t.startswith("---"):
            raise AssertionError("缺 frontmatter")
        end = t.index("\n---", 3)
        meta = {}
        for line in t[3:end].strip().splitlines():
            if ":" in line:
                k, v = line.split(":", 1)
                meta[k.strip()] = v.strip().strip("\"'")
        return meta, t[end + 4:].strip()

    def test_skill_templates_valid(self):
        files = [f for f in os.listdir(self.SKILLS_DIR) if f.endswith(".md")]
        self.assertGreaterEqual(len(files), 2, "内置技能模板不应少于两个")
        known_tools = set(agent._TOOL_LABELS.keys())
        for fname in files:
            with open(os.path.join(self.SKILLS_DIR, fname), encoding="utf-8") as f:
                meta, body = self._parse_md(f.read())
            self.assertTrue(meta.get("name"), fname)
            self.assertTrue(meta.get("trigger"), fname)
            self.assertTrue(meta.get("description"), fname)
            self.assertTrue(body, fname)
            tools = [t.strip() for t in meta.get("tools", "").split(",") if t.strip()]
            self.assertTrue(tools, fname)
            unknown = [t for t in tools if t not in known_tools]
            self.assertEqual([], unknown, "%s 白名单含未注册工具: %s" % (fname, unknown))


class TestLiquidGlass(unittest.TestCase):
    """液态玻璃设计系统守卫：liquid.css 核心 token 齐全 + 壳页已注入 + skill/prompt 已引导。"""

    CSS = os.path.join(ASSETS, "webapp_shell", "liquid.css")
    SRC = os.path.join(ASSETS, "..", "java", "com", "pyassist", "webapp")

    def test_liquid_css_tokens(self):
        self.assertTrue(os.path.isfile(self.CSS), "liquid.css 缺失")
        css = open(self.CSS, encoding="utf-8").read()
        for token in ("--lg-blur", "--lg-radius", "--lg-accent", ".lg-page", ".lg-glass",
                      ".lg-card", ".lg-btn", ".lg-btn-primary", ".lg-input", ".lg-hero",
                      ".lg-nav", "backdrop-filter", "prefers-color-scheme: light",
                      "prefers-reduced-motion"):
            self.assertIn(token, css, "liquid.css 缺 token：%s" % token)

    def test_shell_injects_css(self):
        loader = open(os.path.join(self.SRC, "WebAppLoader.kt"), encoding="utf-8").read()
        self.assertIn("/shell/liquid.css", loader, "壳页未注入 liquid.css")

    def test_template_and_skill_use_classes(self):
        store = open(os.path.join(self.SRC, "WebAppStore.kt"), encoding="utf-8").read()
        # WebApp 2.0 骨架：模板入口走 appkit createApp + 组件库 'ui'（lg-* 由组件封装，不再裸写类名）
        self.assertIn("from 'appkit'", store, "新建容器模板未用 appkit 骨架")
        self.assertIn("from 'ui'", store, "新建容器模板未用组件库")
        skill = open(os.path.join(ASSETS, "skills", "webapp_frontend.md"),
                     encoding="utf-8").read()
        self.assertIn("lg-page", skill, "webapp 技能未引导 lg-* 类")


if __name__ == "__main__":
    unittest.main()
