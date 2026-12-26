# test_module_manifest.py —— pyext 模块清单一致性（docs/核心链路加固方案.md 衍生）。
# 背景：Chaquopy 16 把 App 源码编成 .pyc 装进 app.imy，设备端 os.listdir(pyext 目录) 直接
# FileNotFoundError，E6 代码生成校验曾在真机因此崩溃。修复=目录扫描优先 + PYEXT_MODULES 静态兜底。
# 本文件防止静态清单与真实目录漂移（新增/删除 pyext 模块不改 PYEXT_MODULES 会红）。
import os
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

import pyext  # noqa: E402
from pyext import apiinfo, codecheck  # noqa: E402

HOST_DIR = os.path.dirname(os.path.abspath(pyext.__file__))
HOST_MODULES = {f[:-3] for f in os.listdir(HOST_DIR) if f.endswith(".py") and not f.startswith("_")}


class TestModuleManifest(unittest.TestCase):
    def test_static_list_matches_host_dir(self):
        """漂移守卫：PYEXT_MODULES 必须与 pyext/ 目录真实 .py 集合一致。"""
        self.assertEqual(set(apiinfo.PYEXT_MODULES), HOST_MODULES,
                         "PYEXT_MODULES 与 pyext/ 目录漂移：请同步 apiinfo.PYEXT_MODULES")

    def test_dynamic_scan_wins_on_host(self):
        self.assertEqual(HOST_MODULES, apiinfo.pyext_module_names())

    def test_device_fallback_when_listdir_fails(self):
        """模拟设备端（目录不可读）：回落静态清单。"""
        with mock.patch("os.listdir", side_effect=FileNotFoundError("no such dir")):
            names = apiinfo.pyext_module_names()
        self.assertEqual(set(apiinfo.PYEXT_MODULES), names)

    def test_manifest_builds_with_fallback(self):
        """模拟设备端：manifest() 不再崩溃，且能索引到 pyext 模块。"""
        apiinfo._MANIFEST = None
        try:
            with mock.patch("os.listdir", side_effect=FileNotFoundError("no such dir")):
                m = apiinfo.manifest()
        finally:
            apiinfo._MANIFEST = None
        self.assertTrue(any(k.startswith("pyext.") for k in m), "manifest 应包含 pyext 模块")

    def test_codecheck_under_device_condition(self):
        """E6 事故回归：模拟设备端目录不可读，codecheck.validate 全路径不崩且判定正确。"""
        with mock.patch("os.listdir", side_effect=FileNotFoundError("no such dir")):
            self.assertEqual([], codecheck.validate("from pyext import store\nfrom pyassist import notify"))
            errs = codecheck.validate("from pyext import nosuchmod")
            self.assertTrue(any("nosuchmod" in e for e in errs), errs)
            errs = codecheck.validate("import notify")
            self.assertTrue(any("from pyassist import notify" in e for e in errs), errs)

    def test_codecheck_syntax_error(self):
        errs = codecheck.validate("def broken(:\n")
        self.assertTrue(errs and "语法错误" in errs[0])


if __name__ == "__main__":
    unittest.main()
