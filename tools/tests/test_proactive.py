# test_proactive.py —— 主动开口闸（眼色/配额/免打扰/已拒）契约测试。
# should_speak 矩阵 + compose 端到端 + persona_voice 渲染。
import os
import sys
import tempfile
import time
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))


def _setup(tmp):
    os.environ["HOME"] = tmp


class TestProactiveGate(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="proactive_")
        _setup(self.tmp)
        import importlib
        import sys
        for m in list(sys.modules):
            if m.endswith("proactive") or m.endswith("persona_voice") or m.endswith("situation"):
                del sys.modules[m]
        from pyext import proactive
        self.pr = proactive

    # ─── 配额 ───

    def test_quota_limits_speech(self):
        # 白天（12:00）非免打扰
        t = time.mktime((2026, 9, 26, 12, 0, 0, 0, 0, 0))
        for i in range(5):
            d = self.pr.should_speak("report_%d" % i, now=t)
            self.assertIsNotNone(d, "配额内应放行")
            self.pr.mark_spoken("report_%d" % i, now=t)
        # 第 6 个被拒
        d = self.pr.should_speak("report_6", now=t)
        self.assertIsNone(d, "超配额应拒绝")

    def test_silent_not_counted_quota(self):
        t = time.mktime((2026, 9, 26, 12, 0, 0, 0, 0, 0))
        # 勿扰中 → silent，不占配额
        d = self.pr.should_speak("report", situation={"dnd_on": {}}, now=t)
        self.assertIsNotNone(d)
        self.assertTrue(d["silent"])
        self.assertEqual(5, self.pr.quota_left(now=t))

    # ─── 免打扰 ───

    def test_quiet_hours_silent(self):
        # 23:00 免打扰
        t = time.mktime((2026, 9, 26, 23, 0, 0, 0, 0, 0))
        d = self.pr.should_speak("report", now=t)
        self.assertIsNotNone(d)
        self.assertTrue(d["silent"])

    def test_daytime_not_quiet(self):
        t = time.mktime((2026, 9, 26, 12, 0, 0, 0, 0, 0))
        d = self.pr.should_speak("report", now=t)
        self.assertIsNotNone(d)
        self.assertFalse(d["silent"])

    # ─── 已拒/已说 ───

    def test_rejected_scene_not_repeated(self):
        t = time.mktime((2026, 9, 26, 12, 0, 0, 0, 0, 0))
        self.pr.mark_rejected("nag", now=t)
        self.assertIsNone(self.pr.should_speak("nag", now=t))

    def test_already_spoken_not_repeated(self):
        t = time.mktime((2026, 9, 26, 12, 0, 0, 0, 0, 0))
        self.pr.mark_spoken("hello", now=t)
        self.assertIsNone(self.pr.should_speak("hello", now=t))

    def test_force_bypasses(self):
        t = time.mktime((2026, 9, 26, 12, 0, 0, 0, 0, 0))
        self.pr.mark_rejected("nag", now=t)
        d = self.pr.should_speak("nag", now=t, force=True)
        self.assertIsNotNone(d)

    # ─── 深夜眼色 ───

    def test_night_requires_window_and_screen(self):
        # 14:00 不是深夜
        t = time.mktime((2026, 9, 26, 14, 0, 0, 0, 0, 0))
        self.assertIsNone(self.pr.should_speak("night", situation={"screen_on": {}}, now=t))
        # 23:40 深夜 + 屏幕亮 → 放行
        t2 = time.mktime((2026, 9, 26, 23, 40, 0, 0, 0, 0))
        d = self.pr.should_speak("night", situation={"screen_on": {}}, now=t2)
        self.assertIsNotNone(d)

    def test_night_once_per_day(self):
        t = time.mktime((2026, 9, 26, 23, 40, 0, 0, 0, 0))
        d = self.pr.should_speak("night", situation={"screen_on": {}}, now=t)
        self.assertIsNotNone(d)
        self.pr.mark_night_said(now=t)
        self.assertIsNone(self.pr.should_speak("night", situation={"screen_on": {}}, now=t))

    def test_night_no_screen_no_speak(self):
        t = time.mktime((2026, 9, 26, 23, 40, 0, 0, 0, 0))
        self.assertIsNone(self.pr.should_speak("night", situation={}, now=t))

    # ─── 瞬时信号清零 ───

    def test_compose_clears_transient(self):
        t = time.mktime((2026, 9, 26, 12, 0, 0, 0, 0, 0))
        from pyext import situation as sit
        sit.on_event("notify_package", value="取件码 9527", now=t)
        r = self.pr.compose("got_package", payload={"code": "9527"},
                            situation=sit.snapshot(now=t), now=t)
        self.assertTrue(r["ok"])
        self.assertIn("9527", r["text"])
        self.assertFalse(sit.has("got_package"), "瞬时信号用完应清")


class TestPersonaVoice(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="voice_")
        _setup(self.tmp)
        import sys
        for m in list(sys.modules):
            if m.endswith("persona_voice"):
                del sys.modules[m]
        from pyext import persona_voice
        self.pv = persona_voice

    def test_morning_render_has_greet_and_care(self):
        body = self.pv.morning_body(tasks=["考公刷题", "回邮件"])
        text = self.pv.render(body, scene="morning", style="warm")
        self.assertIn("早安", text)
        self.assertIn("考公", text)

    def test_style_brief(self):
        text = self.pv.render("测试", scene="morning", style="brief")
        self.assertIn("早。", text)
        self.assertNotIn("呀", text)

    def test_style_playful(self):
        text = self.pv.render("测试", scene="morning", style="playful")
        self.assertIn("元气满满", text)

    def test_memory_bit_injected(self):
        text = self.pv.render("今天没事", scene="morning",
                              memory_bits=["他在备考公务员"])
        self.assertIn("备考", text)

    def test_context_line_injected(self):
        text = self.pv.render("今天没事", scene="evening",
                              context_line="在家；充电中")
        self.assertIn("在家", text)

    def test_no_context_no_noise(self):
        text = self.pv.render("今天没事", scene="remind")
        self.assertNotIn("（你现在", text)

    def test_length_cap(self):
        body = "很长" * 200
        text = self.pv.render(body, scene="report")
        self.assertLessEqual(len(text), 300)

    # ─── 人性化（去僵硬）─────────────────────────────────

    def test_morning_tail_not_night_care(self):
        # 早上不劝休息（旧版尾句是「注意休息呀」）
        text = self.pv.render("今天没事", scene="morning", style="warm")
        self.assertNotIn("注意休息", text)
        self.assertNotIn("（你现在", text)

    def test_remind_no_guardian_cliche(self):
        # 提醒不套「提醒你…注意安全」腔
        text = self.pv.render("电量不多了，要开省电吗？", scene="remind")
        self.assertNotIn("提醒你", text)
        self.assertNotIn("注意安全", text)
        self.assertIn("电量", text)

    def test_evening_context_natural(self):
        # 情境注入说人话，不用括号注释
        text = self.pv.render("今天推了推目标", scene="evening", context_line="在家；充电中")
        self.assertIn("在家", text)
        self.assertNotIn("（你现在", text)

    def test_morning_body_human(self):
        body = self.pv.morning_body(tasks=["考公刷题", "回邮件"])
        self.assertIn("考公", body)
        self.assertNotIn("件事要留意", body)  # 旧报表腔
        self.assertNotIn("待跟进", body)

    def test_nickname_in_morning(self):
        from pyext import perception
        perception.set_value("user_name", "小明")
        try:
            text = self.pv.render("今天没事", scene="morning", style="warm")
            self.assertIn("小明", text)
            self.assertIn("早安", text)
        finally:
            perception.set_value("user_name", "")


if __name__ == "__main__":
    unittest.main()


class TestSensoryScenes(unittest.TestCase):
    """感官 S2：事件驱动场景契约（到家/通知/电量/深夜）。"""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="sensory_")
        _setup(self.tmp)
        import sys
        for m in list(sys.modules):
            if any(m.endswith(x) for x in ("proactive", "persona_voice", "situation")):
                del sys.modules[m]
        from pyext import proactive
        self.pr = proactive

    def test_got_package_scene(self):
        t = time.mktime((2026, 9, 26, 12, 0, 0, 0, 0, 0))
        r = self.pr.compose("got_package", payload={"code": "9527"},
                            situation={}, now=t)
        self.assertTrue(r["ok"])
        self.assertIn("9527", r["text"])

    def test_home_report_scene(self):
        t = time.mktime((2026, 9, 26, 18, 0, 0, 0, 0, 0))
        r = self.pr.compose("report", payload={"what": "到家啦～今天有啥要我帮忙的吗？"},
                            situation={"at_home": {}}, now=t)
        self.assertTrue(r["ok"])
        self.assertIn("到家", r["text"])

    def test_battery_remind_scene(self):
        t = time.mktime((2026, 9, 26, 14, 0, 0, 0, 0, 0))
        r = self.pr.compose("remind", payload={"what": "电量不多了，需要我帮你开省电模式吗？"},
                            situation={"battery_low": {}}, now=t)
        self.assertTrue(r["ok"])
        self.assertIn("电量", r["text"])

    def test_night_scene_with_screen(self):
        t = time.mktime((2026, 9, 26, 23, 45, 0, 0, 0, 0))
        r = self.pr.compose("night", payload={"screen_long": True},
                            situation={"screen_on": {}}, now=t)
        self.assertTrue(r["ok"])
        self.assertIn("休息", r["text"])

    def test_quiet_got_package_still_silent(self):
        # 免打扰时段：取件码仍开口但 silent（不弹通知）
        t = time.mktime((2026, 9, 26, 23, 0, 0, 0, 0, 0))
        r = self.pr.compose("got_package", payload={"code": "1234"},
                            situation={}, now=t)
        self.assertTrue(r["ok"])
        self.assertTrue(r["silent"])


class TestCriticIntegration(unittest.TestCase):
    """S3 心智层：compose 出口过小模型审稿（fail-open；审掉→mark_rejected 且不占配额）。"""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="proactive_critic_")
        _setup(self.tmp)
        import sys
        for m in list(sys.modules):
            if any(m.endswith(x) for x in ("proactive", "persona_voice", "situation", "critic", "rapport")):
                del sys.modules[m]
        from pyext import proactive
        from pyext import critic
        self.pr = proactive
        self.critic = critic
        self._orig_chat = critic._chat

    def tearDown(self):
        self.critic._chat = self._orig_chat

    def _mock_llm(self, reply=None, error=None):
        def fake(messages, cfg, timeout):
            if error is not None:
                raise error
            return reply
        self.critic._chat = fake

    def test_rejected_marks_rejected_no_quota(self):
        # 审掉 → mark_rejected 且不占配额（mark_spoken 不调）
        t = time.mktime((2026, 9, 26, 12, 0, 0, 0, 0, 0))
        self._mock_llm(reply='{"speak": false, "text": ""}')
        r = self.pr.compose("report", payload={"what": "今天喝水了吗？"}, situation={}, now=t)
        self.assertFalse(r["ok"])
        self.assertEqual("critic 审掉", r["reason"])
        self.assertTrue(self.pr.was_rejected("report", now=t), "审掉须记 mark_rejected")
        self.assertEqual(5, self.pr.quota_left(now=t), "审掉不占配额")
        self.assertFalse(self.pr.already_spoken("report", now=t), "审掉不得 mark_spoken")

    def test_critic_down_template_text_passes(self):
        # critic 挂掉（断网/超时）→ 模板原文照常上屏（fail-open，行为同现状）
        t = time.mktime((2026, 9, 26, 12, 0, 0, 0, 0, 0))
        self._mock_llm(error=RuntimeError("network down"))
        r = self.pr.compose("report", payload={"what": "今天喝水了吗？"}, situation={}, now=t)
        self.assertTrue(r["ok"], "critic 挂掉不得阻塞开口")
        self.assertIn("喝水", r["text"], "fail-open 须用模板渲染原文上屏")
        self.assertEqual(4, self.pr.quota_left(now=t), "fail-open 放行照常占配额")

    def test_rewrite_used_when_passed(self):
        # critic 通过且改写 → 用审后 text 上屏
        t = time.mktime((2026, 9, 26, 12, 0, 0, 0, 0, 0))
        self._mock_llm(reply='{"speak": true, "text": "审后的一句话"}')
        r = self.pr.compose("report", payload={"what": "今天喝水了吗？"}, situation={}, now=t)
        self.assertTrue(r["ok"])
        self.assertEqual("审后的一句话", r["text"])

    def test_force_skips_critic(self):
        # force（用户显式触发）跳过审稿：即使 LLM 说审掉也照常发
        t = time.mktime((2026, 9, 26, 12, 0, 0, 0, 0, 0))
        called = []

        def fake(messages, cfg, timeout):
            called.append(1)
            return '{"speak": false, "text": ""}'
        self.critic._chat = fake
        r = self.pr.compose("report", payload={"what": "用户点名的提醒"}, situation={},
                            now=t, force=True)
        self.assertTrue(r["ok"])
        self.assertEqual([], called, "force 路径不应调 critic")

    def test_alert_scene_skips_critic(self):
        # 破窗紧急场景（battery_alert）跳过审稿：紧急事必须到
        t = time.mktime((2026, 9, 26, 12, 0, 0, 0, 0, 0))
        called = []

        def fake(messages, cfg, timeout):
            called.append(1)
            return '{"speak": false, "text": ""}'
        self.critic._chat = fake
        r = self.pr.compose("battery_alert", payload={"what": "电量只剩 3% 了，快充电！"},
                            situation={}, now=t)
        self.assertTrue(r["ok"])
        self.assertEqual([], called, "破窗场景不应调 critic")
