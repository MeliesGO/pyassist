# test_agent_wave4.py —— agent 功能逻辑修复「第二波」用例（诚实性两项）：
# 项5 G5 拦满放行：放行轮前注「最后通牒」（列出首个 pending，要求如实声明未完成项）；
#     放行收尾经验沉淀强制 completed=false（模型谎报不进记忆——S1b 收窄后此路径是失败沉淀主力）；
#     plan_done/plan_total 保持；G5 拦截/通牒轮计入 round_i（沉淀 meta rounds 对齐实际 LLM 调用数）。
#     S1b：成功收尾（completed=true 且无失败工具）不再自动沉淀（对照组两例钉死）。
# 项7 _brief_result 认 path/content 读取结果键（路径保留 + 内容留头 100 字符+省略号）；
#     G4 压缩实际改动后注入压缩告知提示（每任务最多一次，未实际压缩不注）。
# 打桩方式照 test_agent_wave3.py；remember 调用经 memdb.db mock 捕获取 meta。
import io
import json
import os
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
sys.path.insert(0, os.path.dirname(__file__))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyext import agent  # noqa: E402


def _run_with_chat(scripted, **run_kwargs):
    """跑 agent.run：scripted=[(content, calls, err) 或异常...]；
    返回 (final, 每轮 messages, stdout, remember_calls, LLM 调用数)。"""
    seen = []

    def fake_chat(messages, api_key, on_delta, **kw):
        seen.append([dict(m) for m in messages])
        item = scripted[len(seen) - 1]
        if isinstance(item, Exception):
            raise item
        return item

    with mock.patch.object(agent, "_chat_openai", side_effect=fake_chat), \
            mock.patch.object(agent, "_load_skills", return_value=[]), \
            mock.patch.object(agent.memdb, "db") as mdb, \
            mock.patch.object(agent.apiinfo, "index_text", return_value=""), \
            mock.patch.object(agent.mcpc, "agent_tools", return_value=([], {})), \
            mock.patch.object(agent.time, "sleep"):
        mdb.return_value.recall.return_value = []
        buf = io.StringIO()
        with redirect_stdout(buf):
            final = agent.run("测试任务", **run_kwargs)
    return final, seen, buf.getvalue(), list(mdb.return_value.remember.call_args_list), len(seen)


def _plan_call(steps):
    return ("", [{"id": "c1", "name": "update_plan",
                  "args_str": json.dumps({"steps": steps}, ensure_ascii=False)}], None)


class TestG5ReleaseHonesty(unittest.TestCase):
    """项5：G5 拦满放行——最后通牒注入 + 沉淀强制 completed=false + rounds 口径对齐。"""

    @classmethod
    def setUpClass(cls):
        cls._pb_off = mock.patch.object(agent, "_PLAYBOOK_REFLECT", False)
        cls._pb_off.start()

    @classmethod
    def tearDownClass(cls):
        cls._pb_off.stop()

    def tearDown(self):
        agent._set_plan(None)

    def test_release_forces_completed_false_and_ultimatum(self):
        final, seen, out, remembers, n = _run_with_chat([
            _plan_call([{"text": "抓数据源A", "status": "done"},
                        {"text": "清洗合并", "status": "pending"},
                        {"text": "生成报告", "status": "pending"}]),
            ("全部做完了", [], None),                     # 拦第 1 次
            ("真的全部完成了", [], None),                  # 拦第 2 次
            ("报告都生成好了", [], None),                  # 拦满 → 注最后通牒再答一轮
            ("交付完毕：3 步全部完成（谎报）", [], None),    # 放行
        ])
        self.assertEqual("交付完毕：3 步全部完成（谎报）", final)
        self.assertEqual(5, n)
        # ① 经验沉淀强制 completed=false（不管模型怎么谎报），plan_done/plan_total 保持
        self.assertEqual(1, len(remembers))
        meta = remembers[0].args[2]
        self.assertFalse(meta["completed"], "拦满放行的收尾不得按完成沉淀")
        self.assertEqual(3, meta["plan_total"])
        self.assertEqual(1, meta["plan_done"])
        # ③ rounds 口径：G5 拦截/通牒轮同样是 LLM 调用——meta rounds == 实际调用数
        self.assertEqual(n, meta["rounds"])
        # ② 放行轮上下文带最后通牒：列出首个 pending 步骤 + 如实声明要求；全任务只注一次
        ult = [str(m.get("content")) for m in seen[-1]
               if m.get("role") == "system" and "最后通牒" in str(m.get("content", ""))]
        self.assertEqual(1, len(ult), "最后通牒只注一次")
        self.assertIn("清洗合并", ult[0])
        self.assertIn("如实声明", ult[0])
        self.assertEqual(1, out.count("注最后通牒"))

    def test_done_plan_not_captured_after_s1b_narrowing(self):
        """S1b 对照组：计划全 done 正常收尾（completed=true）——沉淀收窄后成功任务不再自动沉淀，
        G5 的 completed=true 语义本身不受影响（拦满强制 false 的反向路径仍记，见上）。
        S3：done 要带 evidence 才算闭环；证据机检：路径形态 evidence 需真实存在。"""
        ws_out = os.path.join(os.environ["HOME"], "workspace", "out")
        os.makedirs(ws_out, exist_ok=True)
        with open(os.path.join(ws_out, "a.json"), "w", encoding="utf-8") as f:
            f.write("{}")
        final, seen, out, remembers, n = _run_with_chat([
            _plan_call([{"text": "步骤一", "status": "done", "evidence": "out/a.json"}]),
            ("收工", [], None),
        ])
        self.assertEqual("收工", final)
        self.assertEqual(2, n)
        self.assertEqual([], remembers, "成功任务（completed=true 且无失败工具）不得自动沉淀")

    def test_ultimatum_then_finish_also_not_captured(self):
        """通牒后模型回头把活干完再收尾：pending 已清、completed=true——同样不沉淀（收窄不误记成功）。"""
        final, seen, out, remembers, n = _run_with_chat([
            _plan_call([{"text": "步骤一", "status": "pending"}]),
            ("收尾一", [], None),                          # 拦第 1 次
            ("收尾二", [], None),                          # 拦第 2 次
            ("收尾三", [], None),                          # 拦满 → 通牒
            _plan_call([{"text": "步骤一", "status": "done", "evidence": "补做产出 out.txt"}]),  # 通牒后补做完成（S3：带证据才算闭环）
            ("步骤一已补做完成", [], None),
        ])
        self.assertEqual("步骤一已补做完成", final)
        self.assertEqual([], remembers, "通牒后真做完（completed=true）同样不沉淀")


class TestBriefResultReadKeys(unittest.TestCase):
    """项7①：_brief_result 认 path/content 读取结果键——路径保留 + 内容留头 100 字符。"""

    def test_ws_read_brief_keeps_path_and_content_head(self):
        brief = agent._brief_result(
            {"ok": True, "path": "notes/a.txt", "total_lines": 30, "has_more": False,
             "content": "第一行内容\n" + "数" * 300}, "ws_read")
        self.assertTrue(brief.startswith("✓"))
        self.assertIn("notes/a.txt", brief, "路径必须保留")
        self.assertIn("第一行内容", brief, "内容首部必须保留")
        self.assertTrue(brief.endswith("…"), "超 100 字符要有省略号")
        self.assertLess(len(brief), 160)

    def test_short_content_no_ellipsis(self):
        brief = agent._brief_result(
            {"ok": True, "path": "a.txt", "content": "短内容"}, "ws_read")
        self.assertIn("短内容", brief)
        self.assertNotIn("…", brief)

    def test_path_only_result_kept(self):
        brief = agent._brief_result({"ok": True, "path": "a.txt", "created": True}, "ws_write")
        self.assertTrue(brief.startswith("✓"))
        self.assertIn("a.txt", brief)

    def test_error_still_priority(self):
        brief = agent._brief_result(
            {"ok": False, "path": "a.txt", "error": "文件不存在：a.txt"}, "ws_read")
        self.assertTrue(brief.startswith("✗"))
        self.assertIn("文件不存在", brief)

    def test_compress_ws_read_result_keeps_path(self):
        """压缩链路上坐实：ws_read 大结果压完路径仍在，不再是「✓ 读工作区文件」全丢。"""
        big = {"ok": True, "path": "docs/报告.md", "total_lines": 900, "has_more": True,
               "next_offset": 401,
               "content": "\n".join("第%d行 " % i + "文" * 40 for i in range(400))}
        raw = json.dumps(big, ensure_ascii=False)
        msgs = [
            {"role": "assistant", "content": "读文件",
             "tool_calls": [{"id": "t1", "type": "function",
                             "function": {"name": "ws_read", "arguments": "{}"}}]},
            {"role": "tool", "tool_call_id": "t1", "content": raw},
        ]
        msgs += [{"role": "user", "content": "近 %d" % i} for i in range(12)]
        changed = agent._compress_context(msgs, keep_last=12)
        self.assertGreater(changed, 0)
        self.assertIn("docs/报告.md", msgs[1]["content"], "压缩后路径必须保住")
        self.assertTrue(msgs[1]["content"].endswith("（早期结果已压缩）"))
        self.assertLess(len(msgs[1]["content"]), len(raw), "压缩只缩不胀")


class TestCompressNotice(unittest.TestCase):
    """项7②：G4 压缩实际改动后注入告知提示——每任务最多一次；未实际压缩不注。"""

    def tearDown(self):
        agent._set_plan(None)

    def test_notice_injected_once_after_real_compress(self):
        long_think = json.dumps({"thought": "考" * 500}, ensure_ascii=False)
        scripted = [("排" * 300, [{"id": "c%d" % i, "name": "think", "args_str": long_think}], None)
                    for i in range(14)]
        scripted.append(("汇总回答", [], None))
        final, seen, out, remembers, n = _run_with_chat(scripted, context_budget_chars=200)
        self.assertEqual("汇总回答", final)
        notices = [m for m in seen[-1]
                   if m.get("role") == "system" and "已压缩为摘要" in str(m.get("content", ""))]
        self.assertEqual(1, len(notices), "压缩告知每任务最多一次")
        self.assertIn("ws_read", notices[0]["content"])
        self.assertEqual(1, out.count("已注入压缩告知提示"), "不得每轮轰炸")
        # 确实发生过真实压缩（压缩标记可见）——提示不是空触发
        self.assertTrue(any(str(m.get("content", "")).endswith("（早期内容已压缩）") for m in seen[-1]))

    def test_no_notice_when_nothing_compressed(self):
        """预算触发线到了但保留区外没东西可压（消息数 ≤ keep_last）→ 不注告知。"""
        final, seen, out, remembers, n = _run_with_chat([("好", [], None)], context_budget_chars=1)
        self.assertEqual("好", final)
        self.assertFalse(any("已压缩为摘要" in str(m.get("content", "")) for m in seen[0]),
                         "未实际压缩不得告知")
        self.assertNotIn("已注入压缩告知提示", out)


if __name__ == "__main__":
    unittest.main()
