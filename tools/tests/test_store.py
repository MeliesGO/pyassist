# test_store.py —— pyext/store.py（KV 持久化）宿主用例：
# mtime 失效缓存——外部（主进程设置页）改写后长驻进程读到新值；自己的 set 不再拿陈旧快照回写冲掉外部变更。
import json
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

from pyext import store  # noqa: E402


class StoreCase(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp(prefix="store-test-")
        self._cwd = os.getcwd()
        os.chdir(self.dir)
        store._cache = None
        store._cache_mtime = -2

    def tearDown(self):
        os.chdir(self._cwd)
        store._cache = None
        store._cache_mtime = -2

    def _external_write(self, data):
        """模拟主进程设置页（EmbeddingBackendStore）原子改写。"""
        with open("pyext_store.json", "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False)
        # 保证 mtime 前进（同秒粒度 FS 也能判出变化）
        st = os.stat("pyext_store.json")
        os.utime("pyext_store.json", (st.st_atime, st.st_mtime + 2))


class TestMtimeInvalidation(StoreCase):
    def test_external_change_visible_after_reload(self):
        store.set("embedding_backend", "local")
        self.assertEqual("local", store.get("embedding_backend"))
        self._external_write({"embedding_backend": "cloud", "other": 1})
        self.assertEqual("cloud", store.get("embedding_backend"), "外部改写必须被读到（#11）")
        self.assertEqual(1, store.get("other"))

    def test_set_does_not_rollback_external_change(self):
        """#11 主案：缓存加载 → 外部改写 → 本进程 set 别的键 → 外部键不得被陈旧快照冲掉。"""
        store.set("a", 1)                      # 缓存落 {a:1}
        self._external_write({"a": 1, "embedding_backend": "cloud"})   # UI 改了 backend
        store.set("b", 2)                      # 本进程又写别的键
        with open("pyext_store.json", encoding="utf-8") as f:
            disk = json.load(f)
        self.assertEqual("cloud", disk["embedding_backend"], "外部变更不得被陈旧快照回滚")
        self.assertEqual(2, disk["b"])

    def test_own_write_not_misread_as_external(self):
        store.set("x", 1)
        store.set("y", 2)                      # 连续写不应触发整文件重载（性能语义）
        self.assertEqual({"x": 1, "y": 2}, {k: store.get(k) for k in ("x", "y")})

    def test_missing_file_starts_empty(self):
        self.assertIsNone(store.get("ghost"))
        store.set("k", "v")
        self.assertEqual("v", store.get("k"))


if __name__ == "__main__":
    unittest.main()
