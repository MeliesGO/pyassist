# test_mindctx.py —— 心智上下文组装层（S1 环境 / S2b 画像 / S5 关系）契约测试。
# 覆盖：time_block 时段边界（23:29 vs 23:31）/ situation_block 组装·瞬时信号原文·预算·容错 /
# build() 三块汇总与独立容错 / relationship_block 陌生阶段空串。
import json
import os
import sys
import tempfile
import time
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))


def _ts(y, mo, d, h, mi):
    return time.mktime((y, mo, d, h, mi, 0, 0, 0, -1))


class TestMindCtx(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="mindctx_")
        os.environ["HOME"] = self.tmp
        for m in list(sys.modules):
            if m.endswith(("mindctx", "situation", "rapport", "profile")):
                del sys.modules[m]
        from pyext import mindctx
        self.mc = mindctx

    # ── time_block：时段边界 + 星期/工作日 ──
    def test_time_block_day_night_boundary(self):
        # 23:29 → 晚上；23:31 → 深夜（与 situation late_night 窗口对齐）
        t1 = _ts(2026, 9, 29, 23, 29)
        t2 = _ts(2026, 9, 29, 23, 31)
        self.assertIn("晚上", self.mc.time_block(t1))
        self.assertNotIn("深夜", self.mc.time_block(t1))
        self.assertIn("深夜", self.mc.time_block(t2))

    def test_time_block_segments(self):
        self.assertIn("凌晨", self.mc.time_block(_ts(2026, 9, 29, 5, 30)))
        self.assertIn("上午", self.mc.time_block(_ts(2026, 9, 29, 9, 0)))
        self.assertIn("中午", self.mc.time_block(_ts(2026, 9, 29, 12, 0)))
        self.assertIn("下午", self.mc.time_block(_ts(2026, 9, 29, 15, 0)))
        self.assertIn("晚上", self.mc.time_block(_ts(2026, 9, 29, 20, 0)))

    def test_time_block_weekday_and_weekend(self):
        # 2026-09-29 周二（工作日）；2026-10-03 周六（休息日）
        self.assertIn("周二", self.mc.time_block(_ts(2026, 9, 29, 12, 0)))
        self.assertIn("工作日", self.mc.time_block(_ts(2026, 9, 29, 12, 0)))
        self.assertIn("周六", self.mc.time_block(_ts(2026, 10, 3, 12, 0)))
        self.assertIn("休息日", self.mc.time_block(_ts(2026, 10, 3, 12, 0)))

    # ── situation_block：组装/容错/预算/瞬时信号原文 ──
    def test_situation_block_empty_state(self):
        self.assertEqual("", self.mc.situation_block(_ts(2026, 9, 29, 20, 0)))

    def test_situation_block_corrupt_json(self):
        with open(os.path.join(self.tmp, "situation_state.json"), "wb") as f:
            f.write(b"\xff\xfe not json")
        self.assertEqual("", self.mc.situation_block(_ts(2026, 9, 29, 20, 0)))

    def test_situation_block_assembly(self):
        from pyext import situation
        now = _ts(2026, 9, 29, 20, 0)
        situation.on_event("geofence_home", now=now)
        situation.on_event("power_connected", now=now)
        situation.on_event("notify_package", value="取件码 1234", now=now - 3600)
        line = self.mc.situation_block(now)
        self.assertTrue(line.startswith("环境感知（此刻）："), line)
        self.assertIn("周二", line)
        self.assertIn("晚上", line)
        self.assertIn("工作日", line)
        self.assertIn("在家", line)
        self.assertIn("充电中", line)
        # 瞬时信号带时间与 signal 原文
        self.assertIn("19:00", line)
        self.assertIn("取件码 1234", line)

    def test_situation_block_prio_cap_three_labels(self):
        from pyext import situation
        now = _ts(2026, 9, 29, 20, 0)
        for ev, val in (("geofence_home", None), ("power_connected", None),
                        ("headset_plug", None), ("wifi_connected", None),
                        ("screen_on", None)):
            situation.on_event(ev, val, now=now)
        line = self.mc.situation_block(now)
        # 持续型标签 ≤3 项（at_home/charging/headset_in 优先；wifi_on/screen_on 被截）
        self.assertIn("在家", line)
        self.assertIn("充电中", line)
        self.assertIn("插着耳机", line)
        self.assertNotIn("连着 WiFi", line)
        self.assertNotIn("屏幕亮着", line)

    def test_situation_block_budget_150(self):
        from pyext import situation
        now = _ts(2026, 9, 29, 20, 0)
        situation.on_event("notify_package", value="码" * 200, now=now)
        line = self.mc.situation_block(now)
        self.assertLessEqual(len(line), 150)
        self.assertTrue(line.startswith("环境感知（此刻）："))

    def test_situation_block_sms_signal(self):
        from pyext import situation
        now = _ts(2026, 9, 29, 20, 0)
        situation.on_event("sms_received", value="验证码 8888", now=now - 60)
        line = self.mc.situation_block(now)
        self.assertIn("收到短信", line)
        self.assertIn("验证码 8888", line)

    # ── relationship_block：陌生空串 / 有值一行 ──
    def test_relationship_block_stranger_empty(self):
        self.assertEqual("", self.mc.relationship_block(_ts(2026, 9, 29, 20, 0)))

    def test_relationship_block_known(self):
        from pyext import rapport
        t = _ts(2026, 9, 29, 20, 0)
        rapport.add_affection("thumbs_up", delta=20, now=t)
        line = self.mc.relationship_block(t)
        self.assertIn("认识", line)
        self.assertIn("20/50", line)

    # ── build()：三块汇总 + 画像读取 ──
    def test_build_three_blocks(self):
        from pyext import rapport, situation, profile
        t = _ts(2026, 9, 29, 20, 0)
        situation.on_event("geofence_home", now=t)
        rapport.add_affection("thumbs_up", delta=20, now=t)
        profile.write("TA 是谁：测试用户")
        out = self.mc.build("随便任务", now=t)
        self.assertEqual({"env", "relation", "profile"}, set(out))
        self.assertIn("在家", out["env"])
        self.assertIn("认识", out["relation"])
        self.assertIn("测试用户", out["profile"])

    def test_build_profile_missing(self):
        out = self.mc.build("", now=_ts(2026, 9, 29, 20, 0))
        self.assertEqual("", out["profile"])

    def test_build_env_missing_but_profile_ok(self):
        # situation 损坏不拖垮画像块（独立容错）
        from pyext import profile
        with open(os.path.join(self.tmp, "situation_state.json"), "wb") as f:
            f.write(b"garbage")
        profile.write("画像仍在")
        out = self.mc.build("", now=_ts(2026, 9, 29, 20, 0))
        self.assertEqual("", out["env"])
        self.assertIn("画像仍在", out["profile"])


if __name__ == "__main__":
    unittest.main()
