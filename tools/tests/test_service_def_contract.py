# test_service_def_contract.py —— 服务定义 noexec/bins 契约（双端）对拍。
# 向量：tools/tests/vectors/service_def.json；Python 侧直跑 upy_supervisor.noexec_risk 逐案对拍，Kotlin 侧源码对拍常量与函数名（漂移即红）。
import importlib.util
import json
import os
import re
import unittest

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
VECTORS = os.path.join(os.path.dirname(__file__), "vectors", "service_def.json")
SUPERVISOR_PY = os.path.join(ROOT, "app", "src", "main", "assets", "upy", "upy_supervisor.py")
CORE_KT = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                       "data", "ServiceSupervisorCore.kt")

_spec = importlib.util.spec_from_file_location("upy_supervisor", SUPERVISOR_PY)
sup = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(sup)


class TestServiceDefVector(unittest.TestCase):
    """契约向量逐案对拍 Python 实现 + Kotlin 源码对拍（字段名/常量漂移即红）。"""

    @classmethod
    def setUpClass(cls):
        with open(VECTORS, encoding="utf-8") as f:
            cls.vec = json.load(f)
        with open(CORE_KT, encoding="utf-8") as f:
            cls.kt_src = f.read()

    def test_constants_match_python(self):
        """向量常量 = Python 模块常量。"""
        c = self.vec["constants"]
        self.assertEqual(c["SHARED_MOUNT"], sup.SHARED_MOUNT)
        self.assertEqual(c["DEFAULT_WORKDIR"], sup.DEFAULT_WORKDIR)
        self.assertTrue(sup.STAGE_ROOT.endswith("pyassist-bin"))   # 测试 env 可覆盖，词尾不变

    def test_kotlin_source_has_contract(self):
        """Kotlin 侧对拍：常量/字段/函数名都在（缺了就是契约漂移）。"""
        for sym in ("SHARED_MOUNT", "STAGE_ROOT", "noexecRisk", "bins", "NOEXEC_HINT"):
            self.assertIn(sym, self.kt_src, "Kotlin 侧缺契约符号 %s" % sym)
        c = self.vec["constants"]
        self.assertIn('"%s"' % c["SHARED_MOUNT"], self.kt_src)
        self.assertIn('"%s"' % c["STAGE_ROOT"], self.kt_src)

    def test_noexec_cases_python(self):
        """逐案跑 Python noexec_risk：风险命中与否须与向量一致。"""
        for case in self.vec["noexec_cases"]:
            got = sup.noexec_risk(case["cmd"], case["workdir"])
            self.assertEqual(bool(case["risk"]), bool(got),
                             "向量案不合（%s）：cmd=%r got=%r" % (case["why"], case["cmd"], got))
            if case["risk"]:
                self.assertIn("noexec", got)

    def test_bins_rules_python(self):
        """bins 规则：前缀必须是工作区挂载点，禁含 .. 上跳。"""
        rule = self.vec["bins_rules"]
        for bad in ("/usr/local/x", "/root/shared/../x"):
            with self.assertRaises(ValueError, msg="bins 应拒 %s" % bad):
                sup.parse_service_def({"name": "a", "cmd": "sleep 1", "bins": [bad]})
        ok = sup.parse_service_def({"name": "a", "cmd": "sleep 1",
                                    "bins": [rule["must_start_with"] + "services/bin/x"]})
        self.assertEqual([rule["must_start_with"] + "services/bin/x"], ok["bins"])


if __name__ == "__main__":
    unittest.main()
