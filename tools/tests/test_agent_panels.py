# test_agent_panels.py —— agent.py 面板工具（F5）纯文件面主机用例。
# 覆盖：面板定位（目录名/显示名）、状态读写（锁+原子写协议）、toggle 主状态键词表。
import json
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyext import agent  # noqa: E402


class TestAgentPanels(unittest.TestCase):
    def setUp(self):
        self.home = tempfile.mkdtemp(prefix="pyassist-panel-")
        self._old_home = os.environ.get("HOME")
        os.environ["HOME"] = self.home
        # 造一个面板：scripts/客厅面板/panel.json（显示名「客厅」）
        pdir = os.path.join(self.home, "scripts", "客厅面板")
        os.makedirs(pdir, exist_ok=True)
        with open(os.path.join(pdir, "panel.json"), "w", encoding="utf-8") as f:
            json.dump({"name": "客厅", "sections": []}, f, ensure_ascii=False)

    def tearDown(self):
        if self._old_home:
            os.environ["HOME"] = self._old_home

    def test_find_panel_by_dir_and_display_name(self):
        self.assertEqual(agent._find_panel("客厅面板")[0], "客厅面板")
        self.assertEqual(agent._find_panel("客厅")[0], "客厅面板")
        self.assertIsNone(agent._find_panel("不存在"))

    def test_find_panel_workspace_root(self):
        """工作区新根 <cwd>/panels 的面板也能定位（2026-09 普查：旧实现只扫旧根 filesDir/scripts）。"""
        old_cwd = os.getcwd()
        ws = tempfile.mkdtemp(prefix="ws-panels-")
        pdir = os.path.join(ws, "panels", "卧室面板")
        os.makedirs(pdir)
        with open(os.path.join(pdir, "panel.json"), "w", encoding="utf-8") as f:
            json.dump({"name": "卧室", "sections": []}, f, ensure_ascii=False)
        try:
            os.chdir(ws)
            self.assertEqual(agent._find_panel("卧室面板")[0], "卧室面板")
            self.assertEqual(agent._find_panel("卧室")[0], "卧室面板")
            self.assertEqual(agent._find_panel("客厅面板")[0], "客厅面板", "旧根面板不受影响")
        finally:
            os.chdir(old_cwd)

    def test_state_roundtrip(self):
        r = agent._ti_get_panel_state({"panel": "客厅"})
        self.assertTrue(r["ok"])
        self.assertEqual(r["values"], {})
        w = agent._ti_set_panel_state({"panel": "客厅", "key": "temp", "value": "26.5"})
        self.assertTrue(w["ok"])
        r2 = agent._ti_get_panel_state({"panel": "客厅面板"})
        self.assertEqual(r2["values"], {"temp": "26.5"})
        # 快照文件物理存在且结构合规（panel.py 契约：values/log 键）
        with open(os.path.join(self.home, "panel_state", "客厅面板.json"), encoding="utf-8") as f:
            raw = json.load(f)
        self.assertEqual(raw["values"]["temp"], "26.5")
        self.assertIn("log", raw)

    def test_set_state_missing_panel_and_key(self):
        self.assertFalse(agent._ti_set_panel_state({"panel": "没有", "key": "k", "value": "v"})["ok"])
        self.assertFalse(agent._ti_set_panel_state({"panel": "客厅", "key": "", "value": "v"})["ok"])

    def test_on_words_match_kotlin(self):
        # 与 PanelState.isOn 词表一致（漂移守卫）
        self.assertEqual(agent._ON_WORDS, {"true", "on", "1", "yes"})


if __name__ == "__main__":
    unittest.main()
