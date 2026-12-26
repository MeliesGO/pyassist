# test_playbook.py —— pyext/playbook.py（ACE 操作手册）宿主用例。
# 覆盖：存储往返/损坏重建/宽容解析 / select 评分（零相关零成本、类别先验、新鲜度）/ touch 命中 /
# merge_ops（add 查重转 update、显式 update、deprecate、非法丢弃、上限淘汰）/ evict 龄+命中双条件 /
# format_injection 预算与命中回写。
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyext import agent  # noqa: E402
from pyext import playbook as pb  # noqa: E402

NOW = 1_800_000_000_000
DAY = 86400_000


def _entry(cat="pitfall", text="某端点拒 temperature 参数要去掉重试", hits=0,
           created=NOW - 10 * DAY, last_hit=NOW - 10 * DAY, src="reflect", eid=None):
    return {"id": eid or pb._new_id(), "cat": cat, "text": text, "hits": hits,
            "created": created, "last_hit": last_hit, "src": src}


class PbCase(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp(prefix="playbook-test-")
        self.path = os.path.join(self.dir, "agent_playbook.json")

    def _seed(self, entries):
        pb.save({"version": 1, "entries": entries}, self.path)


class TestStorage(PbCase):
    def test_missing_file_is_empty(self):
        self.assertEqual({"version": 1, "entries": []}, pb.load(self.path))

    def test_round_trip_and_corrupt_rebuild(self):
        e = _entry()
        self._seed([e])
        got = pb.load(self.path)
        self.assertEqual(1, len(got["entries"]))
        self.assertEqual(e["id"], got["entries"][0]["id"])
        # 损坏：备份成 .corrupt-* 后空表重建，不抛
        with open(self.path, "w", encoding="utf-8") as f:
            f.write("{broken[")
        got = pb.load(self.path)
        self.assertEqual([], got["entries"])
        self.assertTrue(any(n.startswith("agent_playbook.json.corrupt-") for n in os.listdir(self.dir)))

    def test_lenient_parse_drops_bad_entries(self):
        good = _entry(text="有效条目")
        self._seed([good, {"cat": "unknown_cat", "text": "x"}, {"cat": "pitfall", "text": ""}, "junk"])
        got = pb.load(self.path)
        self.assertEqual([good["id"]], [e["id"] for e in got["entries"]])


class TestSelect(PbCase):
    def test_zero_overlap_zero_cost(self):
        self._seed([_entry(text="某端点拒 temperature 参数要去掉重试")])
        self.assertEqual([], pb.select("给我讲个笑话", path=self.path, now=NOW))

    def test_overlap_selects_and_orders(self):
        a = _entry(text="某端点拒 temperature 参数要去掉重试", eid="pb_a")
        b = _entry(cat="strategy", text="装 MCP 先 mcp_search 找包再一站式安装", eid="pb_b")
        self._seed([a, b])
        got = pb.select("调用端点时报 temperature 参数错误", path=self.path, now=NOW)
        self.assertEqual(["pb_a"], [e["id"] for e in got])

    def test_pitfall_prior_breaks_tie(self):
        p = _entry(cat="pitfall", text="长任务要分段 checkpoint", hits=0, eid="pb_p")
        s = _entry(cat="strategy", text="长任务要分段 checkpoint 续跑", hits=0, eid="pb_s")
        self._seed([s, p])
        got = pb.select("分段 checkpoint 怎么用", path=self.path, now=NOW)
        self.assertEqual("pb_p", got[0]["id"], "同等重合下 pitfall 先验优先")


class TestTouch(PbCase):
    def test_touch_bumps_hits_and_last_hit(self):
        e = _entry(hits=1, last_hit=1000)
        self._seed([e])
        pb.touch([e["id"]], self.path)
        got = pb.load(self.path)["entries"][0]
        self.assertEqual(2, got["hits"])
        self.assertGreater(got["last_hit"], 1000)
        pb.touch(["pb_ghost"], self.path)   # 幽灵 id 不炸


class TestMergeOps(PbCase):
    def test_add_then_dedup_to_update(self):
        r1 = pb.merge_ops([{"action": "add", "cat": "pitfall",
                            "text": "某端点拒 temperature 参数要去掉重试"}], self.path, now=NOW)
        self.assertEqual({"added": 1, "updated": 0, "deprecated": 0, "dropped": 0}, r1)
        # 近同文本再 add → 转 update（不增条目，last_hit 刷新=救活）
        r2 = pb.merge_ops([{"action": "add", "cat": "pitfall",
                            "text": "某端点拒 temperature 参数，要去掉后重试才行"}], self.path, now=NOW + DAY)
        self.assertEqual(0, r2["added"])
        self.assertEqual(1, r2["updated"])
        entries = pb.load(self.path)["entries"]
        self.assertEqual(1, len(entries))
        self.assertEqual(NOW + DAY, entries[0]["last_hit"])

    def test_explicit_update_and_deprecate(self):
        e = _entry(text="旧表述", eid="pb_x")
        self._seed([e])
        r = pb.merge_ops([{"action": "update", "id": "pb_x", "cat": "pitfall", "text": "新表述更长更具体"}], self.path, now=NOW)
        self.assertEqual(1, r["updated"])
        self.assertEqual("新表述更长更具体", pb.load(self.path)["entries"][0]["text"])
        r = pb.merge_ops([{"action": "deprecate", "id": "pb_x"}], self.path, now=NOW)
        self.assertEqual(1, r["deprecated"])
        self.assertEqual([], pb.load(self.path)["entries"])

    def test_invalid_ops_dropped_and_op_cap(self):
        # 单次最多 3 条操作：前两条非法丢弃、第 3 条有效入册、第 4 条截流不进
        r = pb.merge_ops([
            {"action": "add", "cat": "bad_cat", "text": "x"},
            {"action": "add", "cat": "pitfall", "text": ""},
            {"action": "add", "cat": "strategy", "text": "装 MCP 先 mcp_search 找包再一站式安装"},
            {"action": "add", "cat": "strategy", "text": "被截流的第四条"},
        ], self.path, now=NOW)
        self.assertEqual(2, r["dropped"])
        self.assertEqual(1, r["added"])
        self.assertEqual(1, len(pb.load(self.path)["entries"]))
        r2 = pb.merge_ops([{"action": "add", "cat": "pitfall", "text": "坑位教训 %d 号" % i} for i in range(5)],
                          self.path, now=NOW)
        self.assertEqual(3, r2["added"])

    def test_per_cat_cap_evicts_low_hits(self):
        entries = [_entry(text="条目%d" % i, hits=0, eid="pb_%d" % i) for i in range(pb.MAX_PER_CAT)]
        entries.append(_entry(text="高命中条目", hits=9, eid="pb_hot"))
        self._seed(entries)
        pb.merge_ops([{"action": "add", "cat": "pitfall", "text": "全新条目触发上限"}], self.path, now=NOW)
        got = pb.load(self.path)["entries"]
        self.assertLessEqual(len([e for e in got if e["cat"] == "pitfall"]), pb.MAX_PER_CAT)
        self.assertIn("pb_hot", [e["id"] for e in got], "高命中条目不得被淘汰")


class TestEvict(PbCase):
    def test_age_and_hits_both_required(self):
        stale = _entry(text="久未命中低命中", hits=1, last_hit=NOW - 60 * DAY, eid="pb_stale")
        immune_hits = _entry(text="久未命中但高命中", hits=5, last_hit=NOW - 60 * DAY, eid="pb_immune")
        fresh = _entry(text="低命中但近期命中过", hits=0, last_hit=NOW - DAY, eid="pb_fresh")
        self._seed([stale, immune_hits, fresh])
        r = pb.evict(self.path, now=NOW)
        self.assertEqual({"scanned": 3, "evicted": 1, "kept": 2}, r)
        self.assertEqual({"pb_immune", "pb_fresh"}, {e["id"] for e in pb.load(self.path)["entries"]})


class TestFormatInjection(PbCase):
    def test_none_when_zero_overlap_and_touch_on_inject(self):
        e = _entry(text="某端点拒 temperature 参数要去掉重试", hits=0)
        self._seed([e])
        self.assertIsNone(pb.format_injection("今天天气怎么样", path=self.path))
        out = pb.format_injection("端点报 temperature 错误", path=self.path)
        self.assertIsNotNone(out)
        self.assertIn("操作手册", out)
        self.assertIn("[坑]", out)
        self.assertEqual(1, pb.load(self.path)["entries"][0]["hits"], "注入即记命中")

    def test_budget_caps_entries(self):
        entries = [_entry(text="某端点拒 temperature 参数要去掉重试 %d" % i, hits=10 - i,
                          eid="pb_%d" % i) for i in range(8)]
        self._seed(entries)
        out = pb.format_injection("temperature 参数错误", path=self.path, budget=100)
        self.assertIsNotNone(out)
        self.assertLess(len(out), 200, "预算收紧时条目数收敛")


class TestConcurrency(PbCase):
    """2026-09 普查 #6 修复：模块锁覆盖写面——并发 touch 不丢命中、并发 save 不产出截断正本。"""

    def test_concurrent_touch_no_lost_updates(self):
        import threading
        e = _entry(hits=0, eid="pb_race")
        self._seed([e])
        threads = [threading.Thread(target=lambda: [pb.touch(["pb_race"], self.path) for _ in range(10)])
                   for _ in range(10)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        self.assertEqual(100, pb.load(self.path)["entries"][0]["hits"], "并发 touch 不得丢更新")

    def test_concurrent_save_leaves_valid_json(self):
        import threading
        e = _entry()
        threads = [threading.Thread(target=lambda: pb.save({"version": 1, "entries": [e]}, self.path))
                   for _ in range(8)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        got = pb.load(self.path)   # 能正常解析（损坏会备份成 .corrupt-*）
        self.assertEqual(1, len(got["entries"]))
        self.assertFalse(any(".corrupt-" in n for n in os.listdir(self.dir)), "并发写不得产出损坏正本")
        self.assertFalse(any(".tmp." in n for n in os.listdir(self.dir)), "唯一 tmp 名不得残留")


class TestReflector(PbCase):
    """agent._playbook_reflect：失败任务 → 1 次 LLM 复盘 → merge_ops 入库；门槛与零产出诚实。"""

    def setUp(self):
        super().setUp()
        self._old_env = os.environ.get("PYASSIST_PLAYBOOK_PATH")
        os.environ["PYASSIST_PLAYBOOK_PATH"] = self.path

    def tearDown(self):
        if self._old_env is None:
            os.environ.pop("PYASSIST_PLAYBOOK_PATH", None)
        else:
            os.environ["PYASSIST_PLAYBOOK_PATH"] = self._old_env

    def _chat(self, reply):
        calls = []

        def chat(messages):
            calls.append(messages)
            return reply, [], None
        return chat, calls

    def test_success_task_no_reflect(self):
        chat, calls = self._chat("{}")
        agent._playbook_reflect("任务X", "完成了", True, [{"tool": "t", "ok": True}], chat)
        self.assertEqual([], calls, "成功任务不反思")

    def test_lessons_merged_into_playbook(self):
        chat, calls = self._chat('前言 {"lessons":[{"cat":"pitfall","text":"某端点拒 temperature 要去掉重试"},'
                                 '{"cat":"bad","text":"坏类别丢弃"}]} 尾巴')
        agent._playbook_reflect("调端点报错", "失败：invalid temperature", False,
                                [{"tool": "ws_run", "ok": False}], chat)
        self.assertEqual(1, len(calls))
        entries = pb.load(self.path)["entries"]
        self.assertEqual(1, len(entries))
        self.assertEqual("pitfall", entries[0]["cat"])
        self.assertIn("temperature", entries[0]["text"])

    def test_zero_lessons_and_bad_json_honest(self):
        chat, _ = self._chat('{"lessons":[]}')
        agent._playbook_reflect("任务X", "失败", False, [{"tool": "t", "ok": False}], chat)
        self.assertEqual([], pb.load(self.path)["entries"], "零产出不落条目")
        chat2, _ = self._chat("完全不是 JSON 的回复")
        agent._playbook_reflect("任务X", "失败", False, [{"tool": "t", "ok": False}], chat2)
        self.assertEqual([], pb.load(self.path)["entries"], "坏 JSON 不炸不落条目")

    def test_chat_failure_swallowed(self):
        def boom(_m):
            raise RuntimeError("网络挂了")
        agent._playbook_reflect("任务X", "失败", False, [{"tool": "t", "ok": False}], boom)  # 不抛

    def test_prompt_carries_existing_entries(self):
        self._seed([_entry(text="某端点拒 temperature 要去掉重试")])
        chat, calls = self._chat('{"lessons":[]}')
        agent._playbook_reflect("端点报 temperature 错", "失败", False, [{"tool": "t", "ok": False}], chat)
        self.assertIn("既有手册相关条目", calls[0][0]["content"])
        self.assertIn("temperature", calls[0][0]["content"])


if __name__ == "__main__":
    unittest.main()
