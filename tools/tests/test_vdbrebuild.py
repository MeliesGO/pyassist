# test_vdbrebuild.py —— 语义重建（pyext/vdbrebuild.py）双库源合并契约用例。
# 血泪锚点（2026-09-09）：sem-only 原始数据必须进重建源，任何路径不得整库清空语义库。
# 止血锚点（2026-11）：目标库打不开 ≠ 必然可删——lock 竞争必须中止，删除前必须 rename 备份。
import os
import shutil
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

from pyext import vdbrebuild  # noqa: E402


def _e(pk, space, content="x"):
    return {"pk": pk, "space": space, "kind": "doc", "content": content, "meta": "", "hits": 0, "updated_at": 1}


class TestMergeSources(unittest.TestCase):

    def test_sem_only_originals_are_first_class(self):
        # sem 独有的政策库/知识库条目必须进源（旧逻辑只读 main → 它们被清空全灭）
        targets = vdbrebuild._merge_sources(
            main_entries=[_e("agent1", "agent")],
            sem_entries=[_e("kb_1", "shared:kb"), _e("p_1", "webapp:政策库")],
        )
        pks = {e["pk"] for e in targets}
        self.assertEqual({"kb_1", "p_1"}, pks)  # agent 空间不属于重建面

    def test_sem_wins_over_main_duplicate(self):
        sem_v = _e("dup", "shared:x", content="sem 原版")
        main_v = _e("dup", "shared:x", content="main 兜底副本")
        targets = vdbrebuild._merge_sources([main_v], [sem_v])
        self.assertEqual(1, len(targets))
        self.assertEqual("sem 原版", targets[0]["content"])

    def test_main_fills_gaps(self):
        targets = vdbrebuild._merge_sources(
            main_entries=[_e("m1", "shared:a"), _e("m2", "webapp:b"), _e("a1", "agent")],
            sem_entries=[_e("s1", "shared:c")],
        )
        pks = {e["pk"] for e in targets}
        self.assertEqual({"m1", "m2", "s1"}, pks)


class TestPrepareDst(unittest.TestCase):
    """_prepare_dst 止血契约：lock 中止 / 其他错误 rename 备份 / 能开不动。"""

    def _fake_vdb(self, side_effect=None):
        vdb = mock.Mock()
        if side_effect is not None:
            vdb._v().rawScan.side_effect = side_effect
        return vdb

    def test_lock_error_aborts_without_touching_dir(self):
        # lock 竞争是多进程正常态——删库=灭掉健康数据（2026-11 研究 P0）
        vdb = self._fake_vdb(RuntimeError("zvec open failed: While lock file ..."))
        with tempfile.TemporaryDirectory() as home:
            dst = os.path.join(home, "zvec_vdb_sem_d1024")
            os.makedirs(dst)
            with mock.patch.dict(os.environ, {"HOME": home}):
                self.assertFalse(vdbrebuild._prepare_dst("zvec_vdb_sem_d1024", vdb))
            self.assertTrue(os.path.isdir(dst))          # 原库原样保留
            vdb.invalidate_cache.assert_not_called()

    def test_other_error_renames_to_prevrebuild_not_rmtree(self):
        # open 失败≠必然维度不兼容：必须留 .prevrebuild 备份可人工抢救，不裸删
        vdb = self._fake_vdb(RuntimeError("open: 8 recovery delete store failed"))
        with tempfile.TemporaryDirectory() as home:
            dst = os.path.join(home, "zvec_vdb_sem_d1024")
            os.makedirs(dst)
            with open(os.path.join(dst, "data.bin"), "w") as f:
                f.write("x")
            with mock.patch.dict(os.environ, {"HOME": home}):
                self.assertTrue(vdbrebuild._prepare_dst("zvec_vdb_sem_d1024", vdb))
            self.assertFalse(os.path.exists(dst))
            self.assertTrue(os.path.exists(dst + ".prevrebuild"))
            self.assertTrue(os.path.exists(os.path.join(dst + ".prevrebuild", "data.bin")))
            vdb.invalidate_cache.assert_called_once()

    def test_prevrebuild_name_increments_on_collision(self):
        vdb = self._fake_vdb(RuntimeError("corrupt manifest"))
        with tempfile.TemporaryDirectory() as home:
            dst = os.path.join(home, "zvec_vdb_sem_d1024")
            os.makedirs(dst)
            os.makedirs(dst + ".prevrebuild")   # 已有 1 份 < 上限 → 允许再备份一次
            with mock.patch.dict(os.environ, {"HOME": home}):
                self.assertTrue(vdbrebuild._prepare_dst("zvec_vdb_sem_d1024", vdb))
            self.assertTrue(os.path.exists(dst + ".prevrebuild.1"))

    def test_prevrebuild_cap_aborts_without_touching_dir(self):
        # 已有上限份备份 → 再 rebuild 只堆套娃，必须中止且原库不动
        vdb = self._fake_vdb(RuntimeError("open: 8 recovery delete store failed"))
        with tempfile.TemporaryDirectory() as home:
            dst = os.path.join(home, "zvec_vdb_sem_d1024")
            os.makedirs(dst)
            os.makedirs(dst + ".prevrebuild")
            os.makedirs(dst + ".prevrebuild.1")  # 已达 _MAX_PREVREBUILD=2
            with mock.patch.dict(os.environ, {"HOME": home}):
                self.assertFalse(vdbrebuild._prepare_dst("zvec_vdb_sem_d1024", vdb))
            self.assertTrue(os.path.isdir(dst))
            self.assertFalse(os.path.exists(dst + ".prevrebuild.2"))
            vdb.invalidate_cache.assert_not_called()

    def test_open_ok_leaves_untouched(self):
        vdb = self._fake_vdb()   # rawScan 不抛
        with tempfile.TemporaryDirectory() as home:
            dst = os.path.join(home, "zvec_vdb_sem_d1024")
            os.makedirs(dst)
            with mock.patch.dict(os.environ, {"HOME": home}):
                self.assertTrue(vdbrebuild._prepare_dst("zvec_vdb_sem_d1024", vdb))
            self.assertTrue(os.path.isdir(dst))
            self.assertFalse(os.path.exists(dst + ".prevrebuild"))
            vdb.invalidate_cache.assert_not_called()


if __name__ == "__main__":
    unittest.main()
