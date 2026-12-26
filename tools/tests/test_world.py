# test_world.py —— 世界模型 Entity 层（pyext/world.py）宿主用例。
# 覆盖：四类提取器（conversation/org 过滤/app dur_s 累计/place 网格）、游标增量不重复计数、
# full 重建幂等、muted 行计入会话（"静音是别烦我不是别记住"）。dspace 用 pyext.dspace.append
# 造真库（同 schema 同通道，非 mock）。
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyext import dspace, world  # noqa: E402

_TS = 1700000000000


def _notify(pkg, title, text="", muted=False, ts=None):
    dspace.append("notify", {"package": pkg, "title": title, "text": text, "muted": muted},
                  ts=ts or (_TS + dspace_now()))
    return _TS + dspace_now() - 1  # 占位（真实 ts 由 dspace 写入时生成）


def _app(pkg, dur_s):
    dspace.append("timeline", {"type": "app", "pkg": pkg, "start": 0, "end": dur_s * 1000, "dur_s": dur_s})


def _loc(lat_e6, lng_e6):
    dspace.append("timeline", {"type": "loc", "lat": lat_e6, "lng": lng_e6, "acc": 30})


def dspace_now():
    import time
    return int(time.time() * 1000) % 100000  # 同毫秒冲突规避用不上——测试内顺序追加 ts 单调


def _q(entity_id, key):
    db = __import__("sqlite3").connect(os.path.join(os.environ["HOME"], world.WORLD_DB))
    try:
        row = db.execute("SELECT value FROM entity_state WHERE entity_id=? AND key=?",
                         (entity_id, key)).fetchone()
        return int(row[0]) if row else 0
    finally:
        db.close()


def _entity(entity_id):
    db = __import__("sqlite3").connect(os.path.join(os.environ["HOME"], world.WORLD_DB))
    try:
        return db.execute("SELECT type,name FROM entities WHERE entity_id=?", (entity_id,)).fetchone()
    finally:
        db.close()


class TestWorldExtractors(unittest.TestCase):

    def test_conversation_extract_and_accumulate(self):
        _notify("com.tencent.mm", "张三", "合同发你了")
        _notify("com.tencent.mm", "张三", "收到吗")
        world.backfill()
        self.assertEqual(_entity("conversation:张三"), ("conversation", "张三"))
        self.assertEqual(_q("conversation:张三", "msg_count"), 2)
        import sqlite3
        db = sqlite3.connect(os.path.join(os.environ["HOME"], world.WORLD_DB))
        last_text = db.execute("SELECT value FROM entity_state WHERE entity_id=? AND key='last_text'",
                               ("conversation:张三",)).fetchone()[0]
        db.close()
        self.assertEqual(last_text, "收到吗")   # 后写覆盖：last_text=最新一条

    def test_org_noise_filter(self):
        _notify("com.android.mms", "中国联通", "流量提醒")
        _notify("com.android.mms", "10691954515027100024", "营销")
        _notify("com.android.mms", '"短信"正在运行', "")
        _notify("com.android.mms", "", "")
        world.backfill()
        self.assertIsNotNone(_entity("org:中国联通"))
        self.assertIsNone(_entity("org:10691954515027100024"))   # 纯数字营销号过滤
        self.assertIsNone(_entity("org:\"短信\"正在运行"))          # ROM 噪声过滤

    def test_app_dur_s_accumulate(self):
        _app("com.tencent.mm", 60)
        _app("com.tencent.mm", 90)
        world.backfill()
        self.assertEqual(_entity("app:com.tencent.mm"), ("app", "com.tencent.mm"))
        self.assertEqual(_q("app:com.tencent.mm", "dur_s"), 150)
        self.assertEqual(_q("app:com.tencent.mm", "open_count"), 2)

    def test_place_grid_cluster(self):
        _loc(39904200, 116407400)      # ~39.904, 116.407（北京天安门）
        _loc(39904210, 116407390)      # 同格（3 位小数内）
        _loc(39909000, 116417000)      # 远处，另一格
        world.backfill()
        import sqlite3
        db = sqlite3.connect(os.path.join(os.environ["HOME"], world.WORLD_DB))
        n = db.execute("SELECT COUNT(*) FROM entities WHERE type='place'").fetchone()[0]
        v = db.execute("SELECT s.value FROM entities e JOIN entity_state s ON s.entity_id=e.entity_id "
                       "AND s.key='visits' WHERE e.entity_id='place:39.904,116.407'").fetchone()
        db.close()
        self.assertEqual(n, 2)
        self.assertEqual(int(v[0]), 2)   # 近邻两行归同格

    def test_muted_still_counts(self):
        _notify("com.tencent.mm", "静音群", "x", muted=True)
        world.backfill()
        self.assertIsNotNone(_entity("conversation:静音群"))   # 静音是别烦我，不是别记住

    def test_cursor_incremental_no_double_count(self):
        _app("com.a", 10)
        world.backfill()
        _app("com.a", 20)
        world.backfill()
        self.assertEqual(_q("app:com.a", "dur_s"), 30)   # 增量只处理新行，不重复计数

    def test_full_rebuild_idempotent(self):
        _notify("com.tencent.mm", "张三", "x")
        _app("com.b", 5)
        world.backfill()
        s1 = world.stats()
        world.backfill(full=True)
        s2 = world.stats()
        self.assertEqual(s1["by_type"], s2["by_type"])
        self.assertEqual(len(s1["top_conversations"]), len(s2["top_conversations"]))


    def test_world_state_aggregates(self):
        _notify("com.tencent.mm", "张三", "x")
        _app("com.b", 120)
        world.backfill()
        from pyext import statestore
        statestore.put_json("mind_now", {"updated_at": 1, "now": "测试",
                                         "attention": ["事项A"], "open_loops": [{"t": 1}]})
        st = world.world_state()
        self.assertTrue(st["ok"])
        self.assertEqual(st["recent_chats"][0]["name"], "张三")
        self.assertEqual(st["apps_top"][0]["minutes"], 2)
        self.assertEqual(st["attention"], ["事项A"])
        self.assertEqual(st["open_loops"], [{"t": 1}])
        self.assertNotIn("battery", st)   # 宿主无桥：电量缺省不炸


if __name__ == "__main__":
    unittest.main()
