# test_plugin_manifest_contract.py —— 插件 manifest 权限/命名/版本契约（双端）对拍。
# 向量：tools/tests/vectors/plugin_manifest.json；Kotlin 侧 PluginCoreTest 逐案跑校验，
# Python 侧对拍向量 ↔ PluginCore.kt 源码符号（权限枚举/常量/规则漂移即红）+ 独立实现复核 id/版本规则。
# manifest/权限枚举改动必须同步本文件、PluginCoreTest 与向量（docs/插件化运行时施工方案.md §四）。
import json
import os
import re
import unittest

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
VECTORS = os.path.join(os.path.dirname(__file__), "vectors", "plugin_manifest.json")
CORE_KT = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                       "data", "PluginCore.kt")


class TestPluginManifestVector(unittest.TestCase):
    """契约向量 ↔ PluginCore.kt 源码对拍 + 规则独立复核。"""

    @classmethod
    def setUpClass(cls):
        with open(VECTORS, encoding="utf-8") as f:
            cls.vec = json.load(f)
        with open(CORE_KT, encoding="utf-8") as f:
            cls.kt_src = f.read()

    def test_constants_match_kotlin(self):
        c = self.vec["constants"]
        self.assertIn("const val DB_VERSION = %d" % c["DB_VERSION"], self.kt_src)
        self.assertIn('const val NAME_SEP = "%s"' % c["NAME_SEP"], self.kt_src)
        self.assertIn(c["PLUGIN_ID_RE"], self.kt_src)
        # VERSION_RE 在 Kotlin 源码里是转义形式（\\.），比对特征子串即可
        self.assertIn("(0|[1-9][0-9]*)", self.kt_src)
        self.assertIn("val VERSION_RE", self.kt_src)

    def test_permissions_match_kotlin_enum(self):
        """向量权限表 = PluginPerm 枚举 wire 值（顺序即声明序）。"""
        for w in self.vec["permissions"]:
            self.assertIn('"%s"' % w, self.kt_src, "PluginCore.kt 缺权限 %s" % w)
        # 枚举常量名也别丢（A11Y→a11y 这类）
        for w in self.vec["permissions"]:
            const = w.upper().replace("A11Y", "A11Y")
            # a11y → A11Y 特例；其余全大写
            const = "A11Y" if w == "a11y" else w.upper()
            self.assertIn("%s(\"%s\"" % (const, w), self.kt_src,
                          "权限枚举常量漂移：%s" % w)

    def test_id_cases_regex(self):
        """id 形态独立复核（与 PluginCore.validateId 同规则）。"""
        rx = re.compile(self.vec["constants"]["PLUGIN_ID_RE"])
        for case in self.vec["id_cases"]:
            got = bool(rx.match(case["id"])) and 1 <= len(case["id"]) <= 48
            self.assertEqual(bool(case["ok"]), got,
                             "id 案不合（%s）：%r" % (case.get("why"), case["id"]))

    def test_version_cases_numeric(self):
        """版本比较独立复核（数值三段，非字符串序）。"""
        for case in self.vec["version_cases"]:
            a = tuple(int(x) for x in case["a"].split("."))
            b = tuple(int(x) for x in case["b"].split("."))
            cmp = (a > b) - (a < b)
            self.assertEqual(case["cmp"], cmp,
                             "版本案不合（%s）：%s vs %s" % (case.get("why"), case["a"], case["b"]))

    def test_version_invalid_forms(self):
        rx = re.compile(self.vec["constants"]["VERSION_RE"])
        for v in self.vec["version_invalid"]:
            self.assertIsNone(rx.match(v), "版本「%s」应非法" % v)

    def test_manifest_minimal_fields(self):
        """最小 manifest 三字段齐全（id/name/version）。"""
        m = self.vec["manifest_minimal"]
        for k in ("id", "name", "version"):
            self.assertIn(k, m)
            self.assertTrue(m[k])

    def test_manifest_valid_shape(self):
        m = self.vec["manifest_valid"]
        self.assertRegex(m["version"], self.vec["constants"]["VERSION_RE"])
        self.assertLessEqual(m["minApp"], self.vec["constants"]["DB_VERSION"])
        for p in m["permissions"]:
            self.assertIn(p, self.vec["permissions"])
        for s in m.get("services", []):
            self.assertIn(s["kind"], ("upy", "docker"))
            self.assertTrue(s["file"])

    def test_safe_rel_path_cases(self):
        """相对路径规则独立复核。"""
        for case in self.vec["safe_rel_path"]:
            p = case["p"]
            ok = bool(p) and not p.startswith("/") and not p.startswith("\\") \
                and ".." not in p.replace("\\", "/").split("/")
            self.assertEqual(bool(case["ok"]), ok, "路径案不合：%r" % p)

    def test_pack_name_format(self):
        for case in self.vec["pack_name"]:
            self.assertEqual("%s-%s.pypack" % (case["id"], case["version"]), case["name"])

    def test_kotlin_source_has_contract_symbols(self):
        """Kotlin 侧对拍：核心符号都在（缺了就是契约漂移）。"""
        for sym in ("PLUGIN_ID_RE", "VERSION_RE", "NAME_SEP", "PluginPerm",
                    "parseManifest", "validateDir", "validateId", "compareVersion",
                    "serviceKeyName", "qualifiedName", "packName",
                    "FaceRefs", "PluginRecord", "registryToJson"):
            self.assertIn(sym, self.kt_src, "PluginCore.kt 缺契约符号 %s" % sym)
        self.assertIn("const val DB_VERSION = %d" % self.vec["constants"]["DB_VERSION"],
                      self.kt_src)


if __name__ == "__main__":
    unittest.main()
