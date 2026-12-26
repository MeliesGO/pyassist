# test_dstore.py —— pyext/dstore.py（脚本专属存储）宿主用例：
# 脚本 id 解析序（__script_id extras > __main__ basename > misc）/ P0 名字文件向数字 id 迁移接续 /
# 非脚本上下文回落不炸。
import json
import os
import sys
import tempfile
import types
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyassist import _bridge  # noqa: E402
from pyext import dstore  # noqa: E402


class DstoreCase(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp(prefix="dstore-test-")
        self._home = os.environ.get("HOME")
        os.environ["HOME"] = self.dir
        self.fake_main = types.SimpleNamespace(__file__="/ws/scripts/每日一句.py")
        self._patcher = mock.patch.dict(sys.modules, {"__main__": self.fake_main})
        self._patcher.start()

    def tearDown(self):
        self._patcher.stop()
        if self._home is not None:
            os.environ["HOME"] = self._home


class TestScriptId(DstoreCase):
    def test_extras_id_wins_over_basename(self):
        with mock.patch.object(_bridge, "extras", return_value={"__script_id": 77}):
            self.assertEqual("77", dstore._script_id())

    def test_basename_fallback_when_no_extras(self):
        with mock.patch.object(_bridge, "extras", return_value={}):
            self.assertEqual("每日一句", dstore._script_id())
        with mock.patch.object(_bridge, "extras", return_value={"__script_id": 0}):
            self.assertEqual("每日一句", dstore._script_id())

    def test_misc_when_nothing_available(self):
        with mock.patch.object(_bridge, "extras", side_effect=RuntimeError("无桥")), \
                mock.patch.dict(sys.modules, {"__main__": types.SimpleNamespace()}):
            self.assertEqual("misc", dstore._script_id())


class TestMigration(DstoreCase):
    def test_name_file_migrates_to_numeric_id(self):
        d = os.path.join(self.dir, "scriptdata")
        os.makedirs(d)
        legacy = os.path.join(d, "每日一句.json")
        with open(legacy, "w", encoding="utf-8") as f:
            json.dump({"last_run": "2026-09-01"}, f)
        with mock.patch.object(_bridge, "extras", return_value={"__script_id": 77}):
            target = dstore._file()
        self.assertTrue(target.endswith(os.path.join("scriptdata", "77.json")))
        self.assertFalse(os.path.isfile(legacy), "旧名字文件应被改名接续")
        with open(target, encoding="utf-8") as f:
            self.assertEqual("2026-09-01", json.load(f)["last_run"])

    def test_no_migration_when_id_file_exists(self):
        d = os.path.join(self.dir, "scriptdata")
        os.makedirs(d)
        for name, val in (("每日一句.json", "old"), ("77.json", "new")):
            with open(os.path.join(d, name), "w", encoding="utf-8") as f:
                json.dump({"v": val}, f)
        with mock.patch.object(_bridge, "extras", return_value={"__script_id": 77}):
            target = dstore._file()
        self.assertTrue(os.path.isfile(os.path.join(d, "每日一句.json")), "id 文件在则不迁移")
        with open(target, encoding="utf-8") as f:
            self.assertEqual("new", json.load(f)["v"])

    def test_write_lands_in_numeric_id_file(self):
        with mock.patch.object(_bridge, "extras", return_value={"__script_id": 88}):
            dstore.set("k", [1, 2])
            self.assertTrue(os.path.isfile(os.path.join(self.dir, "scriptdata", "88.json")))
            self.assertEqual([1, 2], dstore.get("k"))


if __name__ == "__main__":
    unittest.main()
