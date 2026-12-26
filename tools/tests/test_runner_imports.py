# test_runner_imports.py —— 脚本同目录模块导入保障（血泪回归：容器 import cards 曾被
# PyPI 的 cards 2.0.0 遮蔽——ensure_imports 不认同目录模块误装 + runner 不把脚本目录进 sys.path）。
# 覆盖：① ensure_imports_for_file 对同目录 .py / 子包跳过 pip；② runner.run_script 执行期
# 同目录可 import 且结束后 sys.path 复原（:py 解释器长驻，泄漏会跨脚本污染）。
import os
import sys
import tempfile
import textwrap
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

import pip_manager  # noqa: E402
import runner  # noqa: E402


class TestSiblingImports(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp(prefix="pyassist-runner-")
        # 主脚本 import helper（同目录 .py）与 pkg（同目录子包）与 definitely_missing_mod（真空缺）
        self._write("main.py", "import helper\nimport pkg\nimport definitely_missing_mod\n")
        self._write("helper.py", "MARKER = 'sibling-ok'\n")
        self._write("pkg/__init__.py", "MARKER = 'pkg-ok'\n")

    def _write(self, rel, code):
        path = os.path.join(self.dir, rel)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w", encoding="utf-8") as f:
            f.write(code)
        return path

    def test_siblings_skip_pip(self):
        """同目录 .py / 子包视为已满足：不进 pip 安装列表（真缺口仍照常安装）。"""
        state = {"fixed": False}

        def fake_can_import(n):
            # 缺口包首查 False（触发安装），安装后 True（验证通过）；同目录模块根本走不到这
            return n != "definitely_missing_mod" or state["fixed"]

        def fake_install(pkg, target):
            state["fixed"] = True
            return True, ""

        with mock.patch.object(pip_manager, "install", side_effect=fake_install) as inst, \
                mock.patch.object(pip_manager, "can_import", side_effect=fake_can_import):
            ok, installed, failed = pip_manager.ensure_imports_for_file(os.path.join(self.dir, "main.py"))
        self.assertTrue(ok)
        # 只装了真缺口；helper/pkg 没进 pip
        self.assertEqual(["definitely_missing_mod"], installed)
        self.assertEqual(1, inst.call_count)
        self.assertEqual("definitely_missing_mod", inst.call_args[0][0])

    def test_runner_executes_with_sibling_path(self):
        """run_script 执行期可 import 同目录模块，且结束后 sys.path 不残留脚本目录。"""
        main = self._write("entry.py", textwrap.dedent("""
            import helper
            print('RESULT=' + helper.MARKER)
        """))
        before = list(sys.path)
        import contextlib
        import io
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            ok, err = runner.run_script(main, "{}", log_id=0)
        self.assertTrue(ok, err)
        self.assertIn("RESULT=sibling-ok", buf.getvalue())
        self.assertEqual(before, sys.path)  # 路径复原，不泄漏

    def test_runner_sibling_shadows_sitepackage(self):
        """同名 pip 包存在时本地模块优先（sys.path 首位语义）。"""
        self._write("cards.py", "MARKER = 'local-cards'\n")
        main = self._write("entry2.py", "import cards\nprint('RESULT=' + cards.MARKER)\n")
        import contextlib
        import io
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            ok, err = runner.run_script(main, "{}", log_id=0)
        self.assertTrue(ok, err)
        self.assertIn("RESULT=local-cards", buf.getvalue())

    def test_runner_no_stale_sibling_cache(self):
        """改了 sibling 模块再跑，必须拿到新版本（长驻解释器 sys.modules 缓存清理）。"""
        sibling = self._write("helper2.py", "MARKER = 'v1'\n")
        main = self._write("entry3.py", "import helper2\nprint('RESULT=' + helper2.MARKER)\n")
        import contextlib
        import io
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            ok, err = runner.run_script(main, "{}", log_id=0)
        self.assertTrue(ok, err)
        self.assertIn("RESULT=v1", buf.getvalue())
        # 改 sibling 后再跑：应读到 v2 而不是缓存的 v1
        # （等 1.1s：.pyc 字节码按 mtime 秒级失效，同秒重写会被当成未变——纯测试竞态）
        import time as _t
        _t.sleep(1.1)
        self._write("helper2.py", "MARKER = 'v2'\n")
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            ok, err = runner.run_script(main, "{}", log_id=0)
        self.assertTrue(ok, err)
        self.assertIn("RESULT=v2", buf.getvalue())


class TestExitCodeOutcome(unittest.TestCase):
    """sys.exit 语义契约：非零整数退出码 = 失败；裸退出/退出 0/带文案退出 = 成功（codegen 文档约定）。"""

    def setUp(self):
        self.dir = tempfile.mkdtemp(prefix="pyassist-runner-exit-")

    def _run(self, body):
        path = os.path.join(self.dir, "s.py")
        with open(path, "w", encoding="utf-8") as f:
            f.write("import sys\n" + body + "\n")
        import contextlib
        import io
        with contextlib.redirect_stdout(io.StringIO()):
            return runner.run_script(path, "{}", log_id=0)

    def test_nonzero_exit_is_failure(self):
        ok, err = self._run("sys.exit(1)")
        self.assertFalse(ok)
        self.assertIn("退出码 1", err)

    def test_other_nonzero_code_is_failure(self):
        ok, err = self._run("raise SystemExit(42)")
        self.assertFalse(ok)
        self.assertIn("42", err)

    def test_bare_systemexit_is_success(self):
        self.assertEqual((True, ""), self._run("raise SystemExit"))

    def test_exit_zero_and_none_are_success(self):
        self.assertEqual((True, ""), self._run("sys.exit(0)"))
        self.assertEqual((True, ""), self._run("sys.exit()"))
        self.assertEqual((True, ""), self._run("sys.exit(None)"))

    def test_message_exit_stays_success(self):
        # util.locked 的「锁未过期，本次退出」是良性跳过，不能变 FAILED
        self.assertEqual((True, ""), self._run("raise SystemExit('锁未过期，本次退出')"))

    def test_bool_exit_codes_not_treated_as_int_failure(self):
        # bool 是 int 子类：sys.exit(False)=0 成功；sys.exit(True) 在 CPython 里码为 1，但脚本里这是笔误级写法，
        # 这里钉住「bool 不按整数码判失败」的现状，避免把良性布尔退出误报失败
        self.assertEqual((True, ""), self._run("sys.exit(False)"))
        self.assertEqual((True, ""), self._run("sys.exit(True)"))


if __name__ == "__main__":
    unittest.main()
