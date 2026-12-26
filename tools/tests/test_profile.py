# test_profile.py —— 常驻用户画像（S2b）契约测试：读写/截断/损坏容错/原子写。
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))


class TestProfile(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="profile_")
        os.environ["HOME"] = self.tmp
        for m in list(sys.modules):
            if m.endswith("profile"):
                del sys.modules[m]
        from pyext import profile
        self.pf = profile

    def _file(self):
        return os.path.join(self.tmp, "agent_profile.md")

    def test_read_missing(self):
        self.assertEqual("", self.pf.read())

    def test_write_read_roundtrip(self):
        text = "TA 是谁：测试\n\nTA 在意什么：效率\n\n相处要点：话少"
        r = self.pf.write(text)
        self.assertTrue(r["ok"])
        self.assertEqual(len(text), r["chars"])
        self.assertFalse(r["truncated"])
        self.assertEqual(text, self.pf.read())

    def test_write_truncates_at_800(self):
        r = self.pf.write("字" * 900)
        self.assertTrue(r["ok"])
        self.assertTrue(r["truncated"])
        self.assertEqual(800, r["chars"])
        self.assertEqual(800, len(self.pf.read()))

    def test_write_empty_rejected(self):
        r = self.pf.write("   ")
        self.assertFalse(r["ok"])
        self.assertFalse(os.path.exists(self._file()))

    def test_read_corrupt_file(self):
        with open(self._file(), "wb") as f:
            f.write(b"\xff\xfe\x00 broken")
        self.assertEqual("", self.pf.read())

    def test_read_overlong_file_truncated(self):
        with open(self._file(), "w", encoding="utf-8") as f:
            f.write("长" * 1000)
        self.assertEqual(800, len(self.pf.read()))

    def test_atomic_write_no_tmp_left(self):
        self.pf.write("内容")
        self.assertFalse(os.path.exists(self._file() + ".tmp"))
        self.assertEqual("内容", open(self._file(), encoding="utf-8").read())

    def test_overwrite_replaces(self):
        self.pf.write("第一版")
        self.pf.write("第二版")
        self.assertEqual("第二版", self.pf.read())


if __name__ == "__main__":
    unittest.main()
