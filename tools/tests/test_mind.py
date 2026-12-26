# test_mind.py —— 持续心智 P0 规则版契约测试（docs/心智进化三件套施工方案.md §一）。
# 覆盖：增量游标（边界+1ms 防重读/推进）/ 规则压缩（通知折叠/验证码剔除/事实提取/失败焦点/
# 动作 top3）/ mind_now 形状与上限 / 零增量空转 / 摘要链 / now_line 新鲜度 /
# nightops mind 阶段点亮（不再"未就绪"）/ mindctx S1 注入契约。
import json
import os
import sys
import tempfile
import time
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")


class MindTestBase(unittest.TestCase):
    """HOME 存取对称 + dspace 落在 tmp HOME（dspace 单例按 sys.modules 重置重建）。"""

    def setUp(self):
        self._old_home = os.environ.get("HOME")
        self.tmp = tempfile.mkdtemp(prefix="mind_")
        os.environ["HOME"] = self.tmp
        for m in list(sys.modules):
            if m.endswith(("mind", "dspace", "memdb", "nightops", "situation", "goals")):
                del sys.modules[m]
        from pyext import mind, dspace
        self.mind = mind
        self.dspace = dspace
        self.now = time.time()

    def tearDown(self):
        if self._old_home is not None:
            os.environ["HOME"] = self._old_home

    def _seed(self, space, rows):
        for r in rows:
            self.dspace.append(space, {k: v for k, v in r.items() if k != "ts"}, ts=r["ts"])

    def _state(self):
        from pyext import statestore
        return statestore.get_json("mind_state", default={})


class TestCompress(MindTestBase):
    """规则压缩（纯函数）。"""

    def _deltas(self):
        t = lambda h: (self.now - h * 3600) * 1000  # noqa: E731
        return {
            "notify": [
                {"ts": t(1), "package": "com.cainiao", "title": "菜鸟驿站", "text": "取件码 735021"},
                {"ts": t(2), "package": "com.cainiao", "title": "菜鸟驿站", "text": "取件码 735021"},
                {"ts": t(3), "package": "com.bank", "title": "招商银行", "text": "账单 ¥399.00"},
                {"ts": t(4), "package": "com.sms", "title": "短信", "text": "验证码 483920"},
            ],
            "runs": [
                {"ts": t(1), "status": "success", "name": "天气脚本"},
                {"ts": t(2), "status": "failed", "name": "盯价脚本"},
                {"ts": t(3), "status": "failed", "name": "盯价脚本"},
            ],
            "actions": [{"ts": t(1), "tool": "run_script"}, {"ts": t(2), "tool": "run_script"},
                        {"ts": t(3), "tool": "get_script"}],
            "screen": [{"ts": t(1), "pkg": "com.taobao"}, {"ts": t(2), "pkg": "com.wechat"}],
            "triggers": [{"ts": t(1)}],
        }

    def test_notify_folded_and_otp_excluded(self):
        mn = self.mind.compress(self._deltas(), "在家", now=self.now)
        st = mn["stats"]
        self.assertEqual(4, st["notify_n"])
        self.assertEqual(3, st["notify_titles"], "同标题折叠计数")
        joined = json.dumps(mn, ensure_ascii=False)
        self.assertNotIn("483920", joined, "验证码绝不进世界模型")

    def test_attention_facts_and_failures(self):
        mn = self.mind.compress(self._deltas(), "在家", now=self.now)
        att = " ".join(mn["attention"])
        self.assertIn("735021", att)
        self.assertIn("2 个任务失败", att)
        self.assertIn("盯价", att)
        self.assertLessEqual(len(mn["attention"]), self.mind._ATTENTION_CAP)

    def test_tools_and_shape(self):
        mn = self.mind.compress(self._deltas(), "在家", now=self.now)
        self.assertEqual(["run_script", "get_script"], mn["stats"]["top_tools"])
        self.assertEqual(2, mn["stats"]["screen_pkgs"])
        self.assertEqual(mn["now"], "在家")
        self.assertLessEqual(len(json.dumps(mn, ensure_ascii=False)), 800 + 200, "世界模型保持紧凑")


class TestDailyBatch(MindTestBase):

    def _seed(self, space, rows):
        for r in rows:
            self.dspace.append(space, {k: v for k, v in r.items() if k != "ts"}, ts=r["ts"])

    def test_batch_writes_mind_now_and_advances_cursor(self):
        self._seed("notify", [{"ts": self.now * 1000, "package": "com.cainiao",
                               "title": "菜鸟驿站", "text": "取件码 2468"}])
        r = self.mind.daily_batch(now=self.now)
        self.assertFalse(r["empty"])
        mn = self.mind.load_now()
        self.assertIsNotNone(mn)
        self.assertIn("2468", json.dumps(mn, ensure_ascii=False))
        state = self._state()
        self.assertGreater(state["cursors"]["notify"], 0)
        # 摘要链一条
        lines = self.mind._load_jsonl("mind_digests.jsonl")
        self.assertEqual(1, len(lines))

    def test_empty_delta_is_quiet_and_keeps_freshness(self):
        self._seed("notify", [{"ts": self.now * 1000, "package": "com.cainiao",
                               "title": "菜鸟驿站", "text": "取件码 2468"}])
        self.mind.daily_batch(now=self.now)
        first = self.mind.load_now()
        r2 = self.mind.daily_batch(now=self.now + 60)
        self.assertTrue(r2["empty"])
        state = self._state()
        self.assertEqual(1, state["quiet_batches"])
        self.assertEqual(first, self.mind.load_now(), "空转不重写 mind_now（新鲜度保持）")

    def test_cursor_prevents_reread(self):
        self._seed("runs", [{"ts": self.now * 1000, "status": "failed", "name": "X"}])
        self.mind.daily_batch(now=self.now)
        r2 = self.mind.daily_batch(now=self.now + 60)
        self.assertTrue(r2["empty"], "游标推进后旧行不得重读")

    def test_now_line_freshness(self):
        self._seed("notify", [{"ts": self.now * 1000, "package": "com.cainiao",
                               "title": "菜鸟驿站", "text": "取件码 2468"}])
        self.mind.daily_batch(now=self.now)
        self.assertIn("2468", self.mind.now_line(now=self.now + 60))
        self.assertEqual("", self.mind.now_line(now=self.now + 3 * 3600), "超龄回落空串")


class TestIntegration(MindTestBase):

    def test_nightops_mind_stage_lit(self):
        # mind 模块就绪：nightops 派发器不再把它当"未就绪"
        from pyext import nightops
        fn = nightops._handler("mind")
        self.assertIsNotNone(fn, "nightops 的 mind 阶段应已点亮")

    def test_mindctx_injects_recent(self):
        from pyext import mind as _m  # noqa: F401
        self._seed("notify", [{"ts": self.now * 1000, "package": "com.cainiao",
                               "title": "菜鸟驿站", "text": "取件码 2468"}])
        self.mind.daily_batch(now=self.now)
        from pyext import mindctx
        block = mindctx.situation_block(now=self.now + 60)
        self.assertIn("近况", block)
        self.assertIn("2468", block, "S1 必须注入 mind_now 的关注项（零延迟上下文）")

    def test_mindctx_falls_back_when_stale(self):
        from pyext import mindctx
        # 无 mind_now：不注入近况，但环境块照常
        block = mindctx.situation_block(now=self.now)
        self.assertTrue(isinstance(block, str))


if __name__ == "__main__":
    unittest.main()


class TestParseDigest(MindTestBase):
    """M2 契约向量：LLM 原始输出 → 解析归一化（tools/tests/vectors/mind_digest.json）。"""

    def test_vector_cases(self):
        import json
        with open(os.path.join(os.path.dirname(__file__), "vectors", "mind_digest.json"),
                  encoding="utf-8") as f:
            vec = json.load(f)
        for case in vec["cases"]:
            got = self.mind._parse_digest(case["raw"])
            expect = case["expect"]
            if expect is None:
                self.assertIsNone(got, "%s 应判 None" % case["name"])
            else:
                self.assertIsNotNone(got, "%s 应解析成功" % case["name"])
                if "now" in expect:
                    self.assertEqual(expect["now"], got["now"][:len(expect["now"])], case["name"])
                if "attention" in expect:
                    self.assertEqual(expect["attention"], got["attention"], case["name"])
                if "facts" in expect:
                    self.assertEqual(expect["facts"], got["facts"], case["name"])

    def test_now_length_capped(self):
        got = self.mind._parse_digest('{"now":"' + "长" * 200 + '","attention":[]}')
        self.assertIsNotNone(got)
        self.assertLessEqual(len(got["now"]), 120)


class TestDailyBatchLlm(MindTestBase):
    """M2 端点策略与 fail-open（mock 网络/服务/充电）。"""

    def _seed(self, space, rows):
        for r in rows:
            self.dspace.append(space, {k: v for k, v in r.items() if k != "ts"}, ts=r["ts"])

    def test_rides_existing_server(self):
        self._seed("notify", [{"ts": self.now * 1000, "package": "com.cainiao",
                               "title": "菜鸟驿站", "text": "取件码 2468"}])
        llm = {"now": "在家，有快递待取", "attention": ["取件码 2468"], "facts": ["取件码 2468"]}
        with mock.patch.object(self.mind, "_server_healthy", return_value=True), \
             mock.patch.object(self.mind, "_server_model", return_value="Qwen3-4B"), \
             mock.patch.object(self.mind, "_llm_chat_digest", return_value=llm), \
             mock.patch.object(self.mind, "_charging", return_value=False):
            r = self.mind.daily_batch(now=self.now)
        self.assertEqual("llm", r["via"], "服务已运行 → 搭便车消化")
        mn = self.mind.load_now()
        self.assertEqual("在家，有快递待取", mn["now"], "LLM 摘要覆盖规则 now")
        self.assertEqual(["取件码 2468"], mn["attention"])

    def test_fail_open_to_rule(self):
        self._seed("notify", [{"ts": self.now * 1000, "package": "com.cainiao",
                               "title": "菜鸟驿站", "text": "取件码 2468"}])
        with mock.patch.object(self.mind, "_server_healthy", return_value=True), \
             mock.patch.object(self.mind, "_server_model", return_value="m"), \
             mock.patch.object(self.mind, "_llm_chat_digest", side_effect=RuntimeError("连不上")):
            r = self.mind.daily_batch(now=self.now)
        self.assertEqual("rule", r["via"], "LLM 失败 → fail-open 规则压缩，绝不丢批")
        mn = self.mind.load_now()
        self.assertIn("2468", json.dumps(mn, ensure_ascii=False), "规则压缩兜底仍产出")
        state = self._state()
        self.assertEqual([0], state["digest_health"]["recent"], "坏批记账")

    def test_no_server_no_charging_pure_rule(self):
        self._seed("notify", [{"ts": self.now * 1000, "package": "com.cainiao",
                               "title": "菜鸟驿站", "text": "取件码 2468"}])
        with mock.patch.object(self.mind, "_server_healthy", return_value=False), \
             mock.patch.object(self.mind, "_charging", return_value=False), \
             mock.patch.object(self.mind, "_temp_server_up") as up:
            r = self.mind.daily_batch(now=self.now)
        self.assertEqual("rule", r["via"])
        up.assert_not_called(), "非充电不临时拉起（功耗闸）"

    def test_charging_spawns_temp_server_and_tears_down(self):
        self._seed("notify", [{"ts": self.now * 1000, "package": "com.cainiao",
                               "title": "菜鸟驿站", "text": "取件码 2468"}])
        llm = {"now": "在家", "attention": ["取件码 2468"], "facts": []}
        with mock.patch.object(self.mind, "_server_healthy", side_effect=[False, True]), \
             mock.patch.object(self.mind, "_charging", return_value=True), \
             mock.patch.object(self.mind, "_temp_server_up", return_value=True) as up, \
             mock.patch.object(self.mind, "_temp_server_down") as down, \
             mock.patch.object(self.mind, "_server_model", return_value="m"), \
             mock.patch.object(self.mind, "_llm_chat_digest", return_value=llm), \
             mock.patch("pyext.routing.resolve",
                        return_value={"fn": "mind_digest", "tier": "local_big", "source": "override"}):
            # 路由强制 local_big：4B 临时拉起语义（小档默认走 tinyllm 11436，不经此路径）
            r = self.mind.daily_batch(now=self.now)
        self.assertEqual("llm", r["via"])
        up.assert_called_once()
        down.assert_called_once(), "临时服务测完必拆（设备恢复原状）"

    def test_digest_chain_records_via(self):
        self._seed("notify", [{"ts": self.now * 1000, "package": "com.cainiao",
                               "title": "菜鸟驿站", "text": "取件码 2468"}])
        llm = {"now": "在家", "attention": ["取件码 2468"], "facts": ["取件码 2468"]}
        with mock.patch.object(self.mind, "_server_healthy", return_value=True), \
             mock.patch.object(self.mind, "_server_model", return_value="m"), \
             mock.patch.object(self.mind, "_llm_chat_digest", return_value=llm):
            self.mind.daily_batch(now=self.now)
        lines = self.mind._load_jsonl("mind_digests.jsonl")
        self.assertEqual("llm", lines[-1]["via"])
        self.assertEqual(["取件码 2468"], lines[-1]["facts"], "事实要素进摘要链（供语义沉淀）")


class TestThrottle(MindTestBase):
    """M4：LLM 资格节流。"""

    def _seed_one(self):
        self._seed("notify", [{"ts": self.now * 1000, "package": "com.cainiao",
                               "title": "菜鸟驿站", "text": "取件码 2468"}])

    def test_tiny_delta_without_facts_throttled(self):
        # 增量 1 条且无事实要素（非取件/账单/日程）→ 不值得烧 LLM → rule_throttled
        self._seed("notify", [{"ts": self.now * 1000, "package": "com.wechat",
                               "title": "微信", "text": "赞了你的动态"}])
        with mock.patch.object(self.mind, "_server_healthy", return_value=True), \
             mock.patch.object(self.mind, "_llm_digest") as dg:
            r = self.mind.daily_batch(now=self.now)
        self.assertEqual("rule_throttled", r["via"])
        dg.assert_not_called()

    def test_facts_present_upgrades_to_llm(self):
        self._seed_one()
        llm = {"now": "在家", "attention": ["取件码 2468"], "facts": []}
        with mock.patch.object(self.mind, "_server_healthy", return_value=True), \
             mock.patch.object(self.mind, "_server_model", return_value="m"), \
             mock.patch.object(self.mind, "_llm_chat_digest", return_value=llm):
            r = self.mind.daily_batch(now=self.now)
        self.assertEqual("llm", r["via"], "有事实要素 → 升级 LLM")

    def test_quiet_streak_forces_throttle(self):
        # 连续空转 ≥3 批（状态残留）→ 即使服务在也走规则
        self._seed_one()
        from pyext import statestore
        state = {"cursors": {}, "quiet_batches": 3}
        statestore.put_json("mind_state", state)
        with mock.patch.object(self.mind, "_server_healthy", return_value=True), \
             mock.patch.object(self.mind, "_llm_digest") as dg:
            r = self.mind.daily_batch(now=self.now)
        self.assertEqual("rule_throttled", r["via"])
        dg.assert_not_called()


class TestDistill(MindTestBase):
    """M5：摘要语义沉淀（>7 天 → vdb agent 空间）。"""

    def _seed_chain(self, n_old, n_new=1):
        lines = [{"ts": (self.now - 8 * 86400 + i) * 1000, "via": "rule",
                  "summary": "旧摘要%d" % i} for i in range(n_old)]
        lines.append({"ts": self.now * 1000, "via": "rule", "summary": "新摘要"})
        with open(os.path.join(self.tmp, "mind_digests.jsonl"), "w", encoding="utf-8") as f:
            for l in lines:
                f.write(json.dumps(l, ensure_ascii=False) + "\n")

    def test_distills_old_entries_to_agent_space(self):
        self._seed_chain(4)
        from pyext import memdb as _memdb_mod
        with mock.patch.object(_memdb_mod.db().__class__, "remember",
                               return_value={"ok": True}) as rem:
            r = self.mind.distill_old(now=self.now)
        vdb_remember_calls = rem.call_args_list
        self.assertEqual(4, r["distilled"])
        self.assertTrue(vdb_remember_calls, "必须写 memdb")
        call = vdb_remember_calls[0]
        kind = call.args[0] if call.args else call.kwargs.get("kind")
        self.assertEqual("mind", kind, "蒸馏写 memdb kind=mind（D4 召回通道）")
        lines = [json.loads(l) for l in
                 open(os.path.join(self.tmp, "mind_digests.jsonl"), encoding="utf-8")]
        distilled = [l for l in lines if l.get("distilled")]
        self.assertEqual(4, len(distilled), "沉淀后打标记防重复")
        fresh = [l for l in lines if "distilled" not in l]
        self.assertEqual(1, len(fresh), "新鲜摘要不动")

    def test_unavailable_vdb_skips_silently(self):
        self._seed_chain(4)
        r = self.mind.distill_old(now=self.now)   # memdb 直写：无 vdb 可用性门槛
        self.assertEqual(4, r["distilled"], "memdb 路径不受 vdb 状态影响")

    def test_below_min_batch_noop(self):
        self._seed_chain(2)
        from pyext import memdb as _mm
        with mock.patch.object(_mm.db().__class__, "remember") as rem:
            r = self.mind.distill_old(now=self.now)
        self.assertEqual(0, r["distilled"], "攒不够 3 条不写")


class TestDigestChainIntegrity(MindTestBase):
    """摘要链 JSONL 完整性（真机验证抓出的覆写丢失 bug 回归）。"""

    def test_chain_accumulates_across_batches(self):
        self._seed("notify", [{"ts": self.now * 1000, "package": "com.cainiao",
                               "title": "菜鸟驿站", "text": "取件码 2468"}])
        self.mind.daily_batch(now=self.now)
        self._seed("notify", [{"ts": (self.now + 60) * 1000, "package": "com.cainiao",
                               "title": "菜鸟驿站", "text": "取件码 1357"}])
        self.mind.daily_batch(now=self.now + 60)
        chain = self.mind._load_jsonl("mind_digests.jsonl")
        self.assertEqual(2, len(chain), "两批 → 摘要链必须累积 2 条（json.load 读 JSONL 会静默覆写）")

    def test_corrupt_line_skipped(self):
        with open(os.path.join(self.tmp, "mind_digests.jsonl"), "w", encoding="utf-8") as f:
            f.write('{"ts": 1, "summary": "好行"}\n')
            f.write("坏行不是json\n")
        self.assertEqual(1, len(self.mind._load_jsonl("mind_digests.jsonl")), "坏行跳过")
