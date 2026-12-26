# test_companion.py —— 贴心朋友·回访（主动形态⑤）契约测试。
# 记录/到期/去重/催 2 次停/回访文本/待回访摘要。
import os
import sys
import tempfile
import time
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))


class TestCompanion(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="companion_")
        os.environ["HOME"] = self.tmp
        for m in list(sys.modules):
            if any(m.endswith(x) for x in ("companion", "persona_voice", "situation")):
                del sys.modules[m]
        from pyext import companion
        self.cp = companion

    def test_add_and_not_yet_due(self):
        t = 1000.0
        r = self.cp.add_followup("promise", "我想想那个功能", now=t)
        self.assertTrue(r["ok"])
        due = self.cp.due_followups(now=t + 3600)  # 1 小时后，还没到 2 天
        self.assertEqual(0, len(due))

    def test_due_after_delay(self):
        t = 1000.0
        self.cp.add_followup("promise", "那个功能", now=t)
        due = self.cp.due_followups(now=t + 3 * 86400)  # 3 天后，超过 2 天延迟
        self.assertEqual(1, len(due))
        self.assertEqual("那个功能", due[0]["text"])

    def test_task_kind_faster(self):
        t = 1000.0
        self.cp.add_followup("task", "修好的脚本", now=t)
        # 1 天后就该回访
        self.assertEqual(1, len(self.cp.due_followups(now=t + 86400 + 10)))

    def test_dedup_defers(self):
        t = 1000.0
        self.cp.add_followup("promise", "同一件事", now=t)
        r2 = self.cp.add_followup("promise", "同一件事", now=t + 100)
        self.assertEqual("deferred", r2["action"])
        items = self.cp.load()["items"]
        self.assertEqual(1, len(items))

    def test_mark_done(self):
        t = 1000.0
        self.cp.add_followup("promise", "解决了", now=t)
        self.assertTrue(self.cp.mark_done("解决了", now=t + 100))
        self.assertEqual(0, len(self.cp.due_followups(now=t + 3 * 86400)))

    def test_asked_twice_stops(self):
        t = 1000.0
        self.cp.add_followup("promise", "没回应的事", now=t)
        due = self.cp.due_followups(now=t + 3 * 86400)
        self.assertEqual(1, len(due))
        self.cp.mark_asked("没回应的事", now=t)
        self.cp.mark_asked("没回应的事", now=t)
        # 2 次后自动 done
        self.assertEqual(0, len(self.cp.due_followups(now=t + 30 * 86400)))

    def test_revisit_body_friend_tone(self):
        t = 1000.0
        self.cp.add_followup("promise", "学摄影", now=t)
        due = self.cp.due_followups(now=t + 3 * 86400)
        text = self.cp.compose_revisit(due[0], now=t)
        self.assertIsNotNone(text)
        self.assertIn("学摄影", text)
        self.assertIn("想得怎么样", text)

    def test_revisit_task_tone(self):
        t = 1000.0
        self.cp.add_followup("task", "定时备份", now=t)
        due = self.cp.due_followups(now=t + 86400 + 10)
        text = self.cp.compose_revisit(due[0], now=t)
        self.assertIn("定时备份", text)
        self.assertIn("还好用吗", text)

    def test_pending_summary(self):
        self.cp.add_followup("promise", "一件事A", now=1000.0)
        self.cp.add_followup("question", "一件事B", now=1000.0)
        s = self.cp.pending_summary(now=1000.0)
        self.assertIn("一件事A", s)
        self.assertNotIn("待跟进", s)  # 人性化：不再用「待跟进：」报表腔

    def test_empty_add_safe(self):
        r = self.cp.add_followup("promise", "")
        self.assertFalse(r["ok"])


class TestStanceModeling(unittest.TestCase):
    """姿态建模（主动形态研究 §二维度2）。"""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="stance_")
        os.environ["HOME"] = self.tmp
        for m in list(sys.modules):
            if m.endswith("persona_voice"):
                del sys.modules[m]
        from pyext import persona_voice
        self.pv = persona_voice

    def test_scene_default_stance(self):
        self.assertEqual("friend", self.pv._SCENE_STANCE["revisit"])
        self.assertEqual("butler", self.pv._SCENE_STANCE["report"])
        self.assertEqual("guardian", self.pv._SCENE_STANCE["remind"])

    def test_stance_resolves(self):
        self.assertEqual(1, self.pv._stance_for("report")["formality"])  # butler=formality 1
        self.assertEqual(0, self.pv._stance_for("revisit")["formality"])  # friend=formality 0
        # 显式覆盖
        self.assertEqual(1, self.pv._stance_for("revisit", stance="guardian")["formality"])

    def test_butler_close_injected(self):
        text = self.pv.render("搞定了", scene="report", stance="butler")
        self.assertIn("随时说", text)

    def test_revisit_no_butler_close(self):
        # 回访是朋友姿态，不加管家收尾
        text = self.pv.render("上次那个想得怎么样了", scene="revisit")
        self.assertNotIn("随时说", text)


if __name__ == "__main__":
    unittest.main()
