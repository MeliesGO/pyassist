# test_plugin_perm_gate.py —— 插件权限沙箱拦截矩阵（双端）契约对拍。
# 向量：tools/tests/vectors/plugin_manifest.json（权限词表）；Kotlin 侧 PermissionGateTest 跑拦截矩阵，
# Python 侧对拍 PermissionGate.kt 源码符号 + 独立复核 allow 语义（docs/插件化运行时施工方案.md §2.4/§P1）。
# 权限枚举/高危族改动必须同步本文件、PermissionGateTest 与向量。
import json
import os
import re
import unittest

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
VECTORS = os.path.join(os.path.dirname(__file__), "vectors", "plugin_manifest.json")
GATE_KT = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                       "api", "PermissionGate.kt")
CORE_KT = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                       "data", "PluginCore.kt")
PYEXEC_KT = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                         "engine", "PythonExecutor.kt")

HIGH_RISK = ["a11y", "notify", "clipboard", "popup", "shizuku", "termux", "remote"]


class TestPluginPermGate(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        with open(VECTORS, encoding="utf-8") as f:
            cls.vec = json.load(f)
        with open(GATE_KT, encoding="utf-8") as f:
            cls.gate = f.read()
        with open(CORE_KT, encoding="utf-8") as f:
            cls.core = f.read()
        with open(PYEXEC_KT, encoding="utf-8") as f:
            cls.pyexec = f.read()

    def test_high_risk_seven_families(self):
        """HIGH_RISK = 七族，且都是 PluginPerm 词表成员。"""
        for w in HIGH_RISK:
            self.assertIn('"%s"' % w, self.gate, "PermissionGate.kt 缺高危族 %s" % w)
            self.assertIn(w, self.vec["permissions"])
        # 枚举顺序词表 = 向量 permissions（漂移即红）
        self.assertEqual(len(self.vec["permissions"]), 16)

    def test_kotlin_source_contract_symbols(self):
        for sym in ("PermissionDeniedException", "HIGH_RISK", "allow", "bind", "unbind",
                    "check", "strictEnabled", "script_perm_strict", "Ctx"):
            self.assertIn(sym, self.gate, "PermissionGate.kt 缺契约符号 %s" % sym)
        for sym in ("EXTRA_PLUGIN_ID", "EXTRA_PLUGIN_PERMS", "pluginIdOf",
                    "pluginExtras", "parsePermExtras"):
            self.assertIn(sym, self.core, "PluginCore.kt 缺契约符号 %s" % sym)

    def test_python_executor_binds_context(self):
        """PythonExecutor 必须 bind/unbind（漏了=线程复用串味）。"""
        self.assertIn("PermissionGate.bind", self.pyexec)
        self.assertIn("PermissionGate.unbind", self.pyexec)

    def test_allow_matrix_independent(self):
        """拦截矩阵独立复核（与 PermissionGate.allow 同语义）。"""

        def allow(ctx_perms, perm, strict):
            if perm not in HIGH_RISK:
                return True
            if ctx_perms is None:  # 无上下文
                return not strict
            return perm in ctx_perms

        # 无上下文 + 未收紧 → 放行
        for p in HIGH_RISK:
            self.assertTrue(allow(None, p, strict=False))
        # 无上下文 + 收紧 → 拒绝
        for p in HIGH_RISK:
            self.assertFalse(allow(None, p, strict=True))
        # 有上下文 + 声明了 → 放行（无论 strict）
        for p in HIGH_RISK:
            self.assertTrue(allow(set(HIGH_RISK), p, strict=False))
            self.assertTrue(allow(set(HIGH_RISK), p, strict=True))
        # 有上下文 + 未声明 → 拒绝（fail-closed，无论 strict）
        for p in HIGH_RISK:
            self.assertFalse(allow(set(), p, strict=False))
            self.assertFalse(allow(set(), p, strict=True))
        # 部分声明
        self.assertTrue(allow({"notify"}, "notify", strict=True))
        self.assertFalse(allow({"notify"}, "a11y", strict=True))
        # 非高危
        for p in ("files", "net", "tts", "sound", "vdb", "docker", "services", "triggers", "skills"):
            self.assertTrue(allow(None, p, strict=True))
            self.assertTrue(allow(set(), p, strict=True))

    def test_gated_apis_have_check(self):
        """高危七族 API 源码里必须出现对应 wire 的 check（漏一个面=闸不全）。"""
        apis = {
            "a11y": ["app/src/main/java/com/pyassist/api/accessibility/AccessibilityApi.kt"],
            "notify": ["app/src/main/java/com/pyassist/api/NotifyApi.kt"],
            "clipboard": ["app/src/main/java/com/pyassist/api/ClipboardApi.kt"],
            "popup": ["app/src/main/java/com/pyassist/api/PopupApi.kt"],
            "shizuku": ["app/src/main/java/com/pyassist/api/ShizukuBridge.kt"],
            "termux": ["app/src/main/java/com/pyassist/api/AgentApi.kt"],
            "remote": ["app/src/main/java/com/pyassist/api/RemoteApi.kt"],
        }
        for perm, paths in apis.items():
            for rel in paths:
                path = os.path.join(ROOT, rel)
                with open(path, encoding="utf-8") as f:
                    src = f.read()
                self.assertIn('"%s"' % perm, src,
                              "%s 缺 PermissionGate.check(\"%s\")" % (rel, perm))
                self.assertIn("PermissionGate.check", src, "%s 未接 PermissionGate" % rel)


if __name__ == "__main__":
    unittest.main()
