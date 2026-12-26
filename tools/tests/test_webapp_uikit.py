# test_webapp_uikit.py —— WebApp 2.0 内核资产守卫（组件库 + appkit + importmap + 技能模板）：
# ① 组件目录漂移守卫：ui/*.js 每个导出组件名都必须出现在 agent.py 内置技能模板里（防组件加了模板没教）；
# ② ui/index.js 必须 re-export 全部 ui 模块（页面唯一入口 'ui' 不漏件）；
# ③ appkit.js 关键导出齐全（createStore/usePyState/createApp/api/html）且自包含（只用 importmap 已有 specifier）；
# ④ WebAppLoader 壳页 importmap 已映射 appkit/ui 两条。
import os
import re
import sys
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

from pyext import agent  # noqa: E402

ASSETS = os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "assets")
UI_DIR = os.path.join(ASSETS, "webapp_shell", "ui")
SHELL_DIR = os.path.join(ASSETS, "webapp_shell")
LOADER = os.path.join(ASSETS, "..", "java", "com", "pyassist", "webapp", "WebAppLoader.kt")

_EXPORT_RE = re.compile(r"^export\s+(?:async\s+)?(?:function|class|const|let|var)\s+([A-Za-z_$][\w$]*)", re.M)


def _ui_modules():
    return sorted(f for f in os.listdir(UI_DIR) if f.endswith(".js") and f != "index.js")


def _module_exports(fname):
    with open(os.path.join(UI_DIR, fname), encoding="utf-8") as f:
        return set(_EXPORT_RE.findall(f.read()))


def _skill_template():
    for s in agent._BUILTIN_SKILLS:
        if s.get("name") == "WebApp 创作":
            return s["promptTemplate"]
    raise AssertionError("内置技能「WebApp 创作」不存在")


class TestUiKitDriftGuard(unittest.TestCase):
    """组件加了/改了名，技能模板必须同步教——否则 AI 还在按旧目录写页面。"""

    def test_every_component_taught_in_skill(self):
        tpl = _skill_template()
        self.assertGreaterEqual(len(_ui_modules()), 6, "ui 模块不应少于 6 个")
        missing = []
        for mod in _ui_modules():
            for name in _module_exports(mod):
                if name not in tpl:
                    missing.append("%s:%s" % (mod, name))
        self.assertEqual([], missing, "技能模板缺组件教学：%s" % missing)

    def test_index_reexports_all_modules(self):
        with open(os.path.join(UI_DIR, "index.js"), encoding="utf-8") as f:
            index = f.read()
        for mod in _ui_modules():
            self.assertIn("export * from './%s'" % mod, index, "ui/index.js 漏 re-export %s" % mod)

    def test_component_count_and_jsdoc(self):
        # 每个组件都要有 JSDoc（@param 是 AI 的主要参考）——导出数与文档块数粗对齐
        for mod in _ui_modules():
            with open(os.path.join(UI_DIR, mod), encoding="utf-8") as f:
                src = f.read()
            n_exports = len(_module_exports(mod))
            n_docs = src.count("@param") + len(re.findall(r"@returns?", src))
            self.assertGreaterEqual(n_docs, n_exports, "%s 的 JSDoc 覆盖不足（%d 导出 vs %d 文档标记）" % (mod, n_exports, n_docs))


class TestAppkitAsset(unittest.TestCase):
    """appkit.js 内核资产守卫。"""

    def setUp(self):
        with open(os.path.join(SHELL_DIR, "appkit.js"), encoding="utf-8") as f:
            self.src = f.read()

    def test_key_exports(self):
        for name in ("html", "createStore", "usePyState", "createApp", "api"):
            self.assertTrue(_EXPORT_RE.search(self.src) and name in _EXPORT_RE.findall(self.src)
                            or re.search(r"export (?:const|function) %s\b" % name, self.src),
                            "appkit.js 缺导出：%s" % name)

    def test_self_contained_imports(self):
        # 自包含纪律：只允许 importmap 已有 specifier（preact/htm）与 /shell 站内相对路径，不引入外部包
        specs = set()
        for line in self.src.splitlines():
            s = line.strip()
            if s.startswith(("*", "//", "/*")):   # 跳过 JSDoc/行注释（头注释里有用法示例 import）
                continue
            m = re.search(r"""from\s+['"]([^'"]+)['"]""", s)
            if m:
                specs.add(m.group(1))
        for s in specs:
            if s.startswith("."):
                self.assertTrue(s.startswith("./ui/"), "appkit 只允许依赖 ui/：%s" % s)
            else:
                self.assertIn(s, {"preact", "preact/hooks", "htm"}, "appkit 引入未映射 specifier：%s" % s)

    def test_appkit_facade_result_convention(self):
        # 与桥 {"result":...} 结构化返回约定同契约（Kotlin parseResultLine 先例）
        self.assertIn('"result"', self.src)
        self.assertIn("runScript", self.src)


class TestUikitV2Assets(unittest.TestCase):
    """v2 三层 token 与主题资产守卫：语义层齐全、4 主题预设、图标键量、canvas 助手存在。"""

    CSS = os.path.join(SHELL_DIR, "liquid.css")
    ICONS = os.path.join(UI_DIR, "icons.js")

    def test_liquid_v2_semantic_tokens(self):
        css = open(self.CSS, encoding="utf-8").read()
        for token in ("--lg-hue", "--lg-surface", "--lg-surface-2", "--lg-surface-3", "--lg-pop-bg",
                      "--lg-text-1", "--lg-text-2", "--lg-text-3", "--lg-primary", "--lg-outline",
                      "--lg-glass-filter", "--lg-bar-bg", "--lg-ease-spring", "--lg-fs-display",
                      # v1 兼容别名必须保留（存量页面引用）
                      "--lg-blur", "--lg-accent", "--lg-glass-border"):
            self.assertIn(token, css, "liquid.css v2 缺 token：%s" % token)

    def test_liquid_v2_theme_presets(self):
        css = open(self.CSS, encoding="utf-8").read()
        # glass-dark = :root 缺省（壳不写属性）；其余三个有显式选择器；plain/warm 有暗态
        for sel in ('html[data-lg-theme="glass-light"]', 'html[data-lg-theme="plain"]',
                    'html[data-lg-theme="warm"]', 'html[data-lg-theme="plain"][data-lg-mode="dark"]',
                    'html[data-lg-theme="warm"][data-lg-mode="dark"]'):
            self.assertIn(sel, css, "liquid.css v2 缺主题选择器：%s" % sel)
        self.assertIn(":root:not([data-lg-theme])", css, "v1 无属性浅色兼容块缺失")

    def test_icons_key_coverage(self):
        src = open(self.ICONS, encoding="utf-8").read()
        n = len(re.findall(r"^\s+'[a-z][a-z0-9-]*':", src, re.M))
        self.assertGreaterEqual(n, 50, "图标键数不足 50：%d" % n)
        self.assertIn("dangerouslySetInnerHTML", src, "Icon 应走内联 SVG")
        # 不再导出 ICON_KEYS（模板教学面收敛为 Icon 一个）
        self.assertNotIn("export const ICON_KEYS", src)


class TestUikitLint(unittest.TestCase):
    """_webapp_uikit_lint 阈值执法：style>8 / #hex>2 告警，干净页零告警。"""

    def _run_lint(self, files):
        import tempfile
        with tempfile.TemporaryDirectory() as td:
            pages = os.path.join(td, "src", "pages")
            os.makedirs(pages)
            for name, body in files.items():
                with open(os.path.join(pages, name), "w", encoding="utf-8") as f:
                    f.write(body)
            orig = agent._webapp_appdir
            agent._webapp_appdir = lambda app: td
            try:
                return agent._webapp_uikit_lint("x")
            finally:
                agent._webapp_appdir = orig

    def test_thresholds(self):
        bad = "x\n" + 'style="margin:2px"' * 9
        ugly = 'var(--lg-text-1); background:#fff; border:1px solid #333; outline:#56789a'
        clean = "html`<${AppShell}><${Btn} onClick=${go}>go<//><//>`"
        r = self._run_lint({"A.js": bad, "B.js": ugly, "C.js": clean})
        self.assertEqual(9, r["pages"]["A.js"]["style"])
        self.assertEqual(3, r["pages"]["B.js"]["hex"])
        self.assertTrue(any("A.js" in w for w in r["warnings"]))
        self.assertTrue(any("B.js" in w for w in r["warnings"]))
        self.assertFalse(any("C.js" in w for w in r["warnings"]))

    def test_empty_app_no_warnings(self):
        r = self._run_lint({})
        self.assertEqual([], r["warnings"])
        self.assertEqual({}, r["pages"])


class TestShellImportmap(unittest.TestCase):
    """壳页 importmap 必须映射 2.0 内核两条（ui 子目录文件经 /shell/ 拦截器服务，无需改拦截器）。"""

    def test_appkit_ui_mapped(self):
        loader = open(LOADER, encoding="utf-8").read()
        self.assertIn('"/shell/appkit.js"', loader)
        self.assertIn('"/shell/ui/index.js"', loader)


if __name__ == "__main__":
    unittest.main()
