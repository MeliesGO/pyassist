# test_timemachine.py —— pyext/timemachine.py（个人时光机索引器）+ agent 工具 timemachine_search 宿主用例。
# 覆盖：合并窗口（同 pkg ≤5 分钟连续行归并 / 超窗切分 / 换包切分 / 空行跳过很多过滤、首尾 ts）/
# 切块边界（≤500、换行优先、句号次之、无切口硬切）/ pk 日期前缀生成与重入幂等 /
# tm_ 前缀超龄判定（纯函数）/ main() 全流程（mock vdb+dspace：游标推进、remember 契约、
# set_quota、双裁、vdb 不可用降级不炸）/ agent 工具（注册进 memory 组、days/pkg 过滤、
# content 截 200 加时间前缀、bind 类异常文案、只查不索引）。桌面可跑（不依赖 zvec native）。
import io
import json
import os
import re
import sys
import tempfile
import time
import types
import unittest
from contextlib import redirect_stdout
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
sys.path.insert(0, os.path.dirname(__file__))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

import pyassist  # noqa: E402
from pyext import agent, timemachine  # noqa: E402

NOW = 1_800_000_000.0          # 固定基准时刻（秒）
NOW_MS = int(NOW * 1000)
MIN = 60 * 1000
DAY = 86400


def _row(rid, pkg, text, ts):
    return {"id": rid, "pkg": pkg, "text": text, "ts": ts}


def _tm_pk(days_ago, base=None):
    """造 tm_ 前缀 pk：base 缺省固定 NOW（纯函数用例基准）；main 流程双裁用例显式传
    time.time()（_trim 内部按真实 now 算 cutoff，必须同基准）。"""
    base = NOW if base is None else base
    return "tm_" + time.strftime("%Y%m%d", time.localtime(base - days_ago * DAY)) + "_abcdef0123456789"


class TestMergeDocs(unittest.TestCase):
    """合并窗口：同 pkg 且与上一条间隔 ≤5 分钟的连续行归一个文档（ts_start/ts_end 取首尾）。"""

    def test_same_pkg_within_gap_merges(self):
        docs = timemachine._merge_docs([
            _row(1, "com.a", "第一段", NOW_MS),
            _row(2, "com.a", "第二段", NOW_MS + 4 * MIN),
            _row(3, "com.a", "第三段", NOW_MS + 5 * MIN),   # 恰 5 分钟仍并入（≤）
        ])
        self.assertEqual(1, len(docs))
        self.assertEqual("第一段\n第二段\n第三段", docs[0]["text"])
        self.assertEqual(NOW_MS, docs[0]["ts_start"])
        self.assertEqual(NOW_MS + 5 * MIN, docs[0]["ts_end"])
        self.assertEqual(3, docs[0]["last_id"])

    def test_gap_over_5min_splits(self):
        docs = timemachine._merge_docs([
            _row(1, "com.a", "前", NOW_MS),
            _row(2, "com.a", "后", NOW_MS + 5 * MIN + 1),   # 超窗 → 新文档
        ])
        self.assertEqual(2, len(docs))
        self.assertEqual(["前", "后"], [d["text"] for d in docs])

    def test_different_pkg_splits(self):
        docs = timemachine._merge_docs([
            _row(1, "com.a", "甲应用", NOW_MS),
            _row(2, "com.b", "乙应用", NOW_MS + 1 * MIN),   # 换包即断链
            _row(3, "com.a", "回到甲", NOW_MS + 2 * MIN),   # 不回头并（只与上一条比）
        ])
        self.assertEqual(3, len(docs))

    def test_empty_text_skipped_without_breaking_chain(self):
        docs = timemachine._merge_docs([
            _row(1, "com.a", "有内容", NOW_MS),
            _row(2, "com.a", "  ", NOW_MS + 1 * MIN),       # 空文本行跳过
            _row(3, "com.a", "续上", NOW_MS + 2 * MIN),
        ])
        self.assertEqual(1, len(docs))
        self.assertEqual("有内容\n续上", docs[0]["text"])
        self.assertEqual(3, docs[0]["last_id"])

    def test_ts_regression_breaks_chain(self):
        docs = timemachine._merge_docs([
            _row(1, "com.a", "新的", NOW_MS + 3 * MIN),
            _row(2, "com.a", "旧的", NOW_MS),               # ts 倒序（负间隔）→ 断链
        ])
        self.assertEqual(2, len(docs))


class TestChunkText(unittest.TestCase):
    """切块边界：每块 ≤500；切口尽量落换行（符丢弃）/句号（留块尾）；无切口硬切。"""

    def test_short_text_single_chunk(self):
        self.assertEqual(["短文本"], timemachine._chunk_text("短文本"))
        self.assertEqual(["x" * 500], timemachine._chunk_text("x" * 500))  # 恰 500 不再切
        self.assertEqual([], timemachine._chunk_text("   "))

    def test_breaks_at_newline(self):
        text = "甲" * 490 + "\n" + "乙" * 100
        chunks = timemachine._chunk_text(text)
        self.assertEqual(["甲" * 490, "乙" * 100], chunks)
        self.assertTrue(all(len(c) <= 500 for c in chunks))

    def test_breaks_at_period_when_no_newline(self):
        text = "甲" * 480 + "。" + "乙" * 100
        chunks = timemachine._chunk_text(text)
        self.assertEqual("甲" * 480 + "。", chunks[0])      # 句号留在块尾
        self.assertEqual("乙" * 100, chunks[1])

    def test_hard_cut_without_separator(self):
        chunks = timemachine._chunk_text("甲" * 1200)
        self.assertEqual([500, 500, 200], [len(c) for c in chunks])
        self.assertEqual("甲" * 1200, "".join(chunks))      # 硬切不丢内容

    def test_separator_too_early_falls_back_to_hard_cut(self):
        text = "乙\n" + "甲" * 600                          # 换行在位置 1（<250），不取
        chunks = timemachine._chunk_text(text)
        self.assertEqual(500, len(chunks[0]))
        self.assertTrue(all(len(c) <= 500 for c in chunks))


class TestPkAndExpiry(unittest.TestCase):
    """pk 日期前缀生成（重入幂等）与 tm_ 前缀超龄判定。"""

    def test_pk_shape_and_date_prefix(self):
        pk = timemachine._pk("块文本", "com.a", NOW_MS)
        self.assertTrue(re.fullmatch(r"tm_\d{8}_[0-9a-f]{16}", pk), pk)
        day = time.strftime("%Y%m%d", time.localtime(NOW))
        self.assertTrue(pk.startswith("tm_" + day + "_"), pk)

    def test_pk_deterministic_per_chunk(self):
        a = timemachine._pk("同文", "com.a", NOW_MS)
        b = timemachine._pk("同文", "com.a", NOW_MS)
        c = timemachine._pk("不同文", "com.a", NOW_MS)
        d = timemachine._pk("同文", "com.b", NOW_MS)
        self.assertEqual(a, b, "同 块文本+pkg+ts_start 必须同 pk（重跑原地覆盖）")
        self.assertNotEqual(a, c)
        self.assertNotEqual(a, d)

    def test_expired_pks_by_date_prefix(self):
        entries = [
            {"pk": _tm_pk(15)},                  # 超龄（>14 天）→ 裁
            {"pk": _tm_pk(14)},                  # 边界日（cutoff 当日）→ 留
            {"pk": _tm_pk(1)},                   # 新 → 留
            {"pk": "obs_20200101"},              # 非 tm_ 形态 → 不动
            {"pk": "tm_latest"},                 # 无日期段 → 不动
            {"pk": ""},
        ]
        out = timemachine._expired_pks(entries, NOW)
        self.assertEqual([_tm_pk(15)], out)


class TestMainFlow(unittest.TestCase):
    """main() 全流程（vdb/dspace 全 mock）：游标推进、remember 契约、set_quota、双裁、降级。"""

    def _patch(self, rows, scan_entries=None):
        """桩 timemachine.vdb / timemachine.dspace：_db() 返回罐装行，delete 记调用。"""
        mv = mock.Mock()
        mv.available.return_value = True
        mv.remember.side_effect = lambda content, kind=None, meta=None, space=None, pk=None, **kw: \
            {"ok": True, "pk": pk}
        mv.scan.return_value = scan_entries if scan_entries is not None else []
        mv.forget.side_effect = lambda pks, space=None: len(pks)
        conn = mock.Mock()
        conn.execute.return_value = [
            (r["id"], r["ts"], json.dumps({"pkg": r["pkg"], "text": r["text"], "hash": "h"},
                                          ensure_ascii=False))
            for r in rows]
        md = mock.Mock()
        md._db.return_value = conn
        md.delete.return_value = 7
        return mock.patch.object(timemachine, "vdb", mv), mv, \
            mock.patch.object(timemachine, "dspace", md), md

    def _run(self):
        buf = io.StringIO()
        with redirect_stdout(buf):
            timemachine.main()
        return buf.getvalue()

    def setUp(self):
        try:
            os.remove(timemachine._state_path())     # 每例全新游标
        except OSError:
            pass

    def test_index_writes_chunks_and_advances_cursor(self):
        rows = [
            _row(1, "com.a", "第一段", NOW_MS),
            _row(2, "com.a", "第二段", NOW_MS + 1 * MIN),   # 与 1 合并
            _row(3, "com.b", "乙应用", NOW_MS + 2 * MIN),   # 换包独立文档
        ]
        expired = _tm_pk(20, time.time())            # 与 main 内 _trim 的真实 now 同基准
        pv, mv, pd, md = self._patch(rows, scan_entries=[{"pk": expired}])
        with pv, pd:
            out = self._run()
        # 写入 2 块（文档1=第一段\n第二段、文档2=乙应用）；契约逐参钉死
        self.assertEqual(2, mv.remember.call_count)
        c1 = mv.remember.call_args_list[0]
        self.assertEqual("第一段\n第二段", c1[0][0])
        self.assertEqual("screen", c1[1]["kind"])
        self.assertEqual("shared:timemachine", c1[1]["space"])
        self.assertTrue(c1[1]["pk"].startswith("tm_"), c1[1]["pk"])
        self.assertEqual({"pkg": "com.a", "ts_start": NOW_MS, "ts_end": NOW_MS + 1 * MIN},
                         c1[1]["meta"])
        mv.set_quota.assert_called_once_with("shared:timemachine", 5000, "evict_lru")
        # 游标推进到最后完整文档（id=3）
        self.assertEqual(3, timemachine._cursor_get())
        # 双裁：dspace 14 天 + vdb 超龄 tm_ 前缀
        md.delete.assert_called_once_with("screen", before="-14d")
        mv.forget.assert_called_once_with([expired], space="shared:timemachine")
        self.assertIn("[timemachine] 索引 2 块 / 裁 8 条（dspace 7 + vdb 1）", out)

    def test_second_run_no_new_rows_writes_nothing(self):
        pv, mv, pd, _md = self._patch([_row(9, "com.a", "唯一行", NOW_MS)])
        with pv, pd:
            self._run()
        self.assertEqual(9, timemachine._cursor_get())
        pv2, mv2, pd2, _md2 = self._patch([])              # 游标后无新行
        with pv2, pd2:
            out = self._run()
        mv2.remember.assert_not_called()
        self.assertIn("[timemachine] 索引 0 块", out)

    def test_vdb_unavailable_skips_index_but_still_trims(self):
        pv, mv, pd, md = self._patch([_row(1, "com.a", "内容", NOW_MS)])
        mv.available.return_value = False
        with pv, pd:
            out = self._run()
        mv.remember.assert_not_called()
        mv.set_quota.assert_not_called()
        md.delete.assert_called_once_with("screen", before="-14d")  # dspace 裁不跟着死
        self.assertIn("跳过索引段", out)

    def test_index_exception_keeps_cursor_and_does_not_crash(self):
        pv, mv, pd, _md = self._patch([_row(5, "com.a", "内容", NOW_MS)])
        mv.remember.side_effect = RuntimeError("zvec 写入失败")
        with pv, pd:
            out = self._run()                              # 不炸主流程
        self.assertEqual(0, timemachine._cursor_get(), "异常文档不得越过（下轮续跑）")
        self.assertIn("索引段异常", out)

    def test_all_empty_batch_advances_cursor(self):
        """整批无可索引文本：游标照样越过（否则空行堆积会饿死其后的新行）。"""
        pv, mv, pd, _md = self._patch([
            _row(1, "com.a", "", NOW_MS),
            _row(2, "com.a", "   ", NOW_MS + MIN),
        ])
        with pv, pd:
            out = self._run()
        mv.remember.assert_not_called()
        self.assertEqual(2, timemachine._cursor_get())
        self.assertIn("[timemachine] 索引 0 块", out)

    # ─── 飞轮 P3：高价值块补写 agent 私有空间 ───

    def test_high_value_pure_rules(self):
        self.assertTrue(timemachine.high_value("订单金额 ¥399.00 已支付"))
        self.assertTrue(timemachine.high_value("明天 14:30 开会"))
        self.assertTrue(timemachine.high_value("2026年10月1日 放假"))
        self.assertTrue(timemachine.high_value("您的取件码 735021"))
        self.assertFalse(timemachine.high_value("今天天气不错心情很好"))
        self.assertFalse(timemachine.high_value(""))

    def test_index_copies_high_value_chunk_to_memdb(self):
        # P3 真机修正：agent 私有记忆走 memdb（D4 召回通道）——VectorDbApi agent 空间
        # upsert 全败（zvec INTERNAL_ERROR 8），已弃用该写法
        rows = [_row(1, "com.a", "您的包裹已到，取件码 735021，请及时领取", NOW_MS)]
        pv, mv, pd, _md = self._patch(rows)
        from pyext import memdb as _memdb_mod
        with pv, pd, mock.patch.object(_memdb_mod.db().__class__, "remember",
                                       return_value={"ok": True}) as mrem:
            out = self._run()
        mrem.assert_called()
        args, kwargs = mrem.call_args
        self.assertEqual("screen_hv", args[0] if args else kwargs.get("kind"))
        self.assertIn("735021", args[1] if len(args) > 1 else "")
        self.assertIn("索引 1 块", out)

    def test_index_plain_chunk_not_copied(self):
        rows = [_row(1, "com.a", "今天天气不错心情很好", NOW_MS)]
        pv, mv, pd, _md = self._patch(rows)
        from pyext import memdb as _memdb_mod
        with pv, pd, mock.patch.object(_memdb_mod.db().__class__, "remember",
                                       return_value={"ok": True}) as mrem:
            self._run()
        calls = [c for c in mrem.call_args_list
                 if (c.args[0] if c.args else c.kwargs.get("kind")) == "screen_hv"]
        self.assertEqual([], calls, "普通块不进私有记忆")

    def test_agent_space_write_failure_does_not_break_indexing(self):
        rows = [_row(1, "com.a", "取件码 735021", NOW_MS)]
        pv, mv, pd, _md = self._patch(rows)
        from pyext import memdb as _memdb_mod
        with pv, pd, mock.patch.object(_memdb_mod.db().__class__, "remember",
                                       side_effect=RuntimeError("私有记忆写失败")):
            out = self._run()
        self.assertIn("索引 1 块", out, "私有记忆写失败只降级，主索引照常")
        self.assertEqual(1, timemachine._cursor_get(), "游标照常推进")
        self.assertFalse(timemachine._AGENT_COPY_STATE["ok"], "本轮熔断生效（首败即停）")


class TestTimemachineSearchTool(unittest.TestCase):
    """agent 工具 timemachine_search：注册形态 + 过滤/截断/异常文案（fake pyassist.vdb，照
    test_agent_wave2.test_vdb_save_space_required 打桩法）。"""

    def _fake_vdb(self, items=None, exc=None):
        fake = types.ModuleType("pyassist.vdb")
        fake.available = lambda: True
        fake.calls = []
        fake.remember = mock.Mock()                        # 只查不索引铁证用

        def _recall(query, space=None, topk=5, **kw):
            fake.calls.append({"query": query, "space": space, "topk": topk})
            if exc is not None:
                raise exc
            return list(items or [])
        fake.recall_fused = _recall
        return fake

    def _call(self, args, fake):
        old = getattr(pyassist, "vdb", None)
        pyassist.vdb = fake
        try:
            return agent._ti_timemachine_search(args)
        finally:
            if old is not None:
                pyassist.vdb = old
            else:
                del pyassist.vdb

    def test_registered_in_memory_group_not_core(self):
        self.assertIn("timemachine_search", agent._DISPATCH)
        self.assertIn("timemachine_search", agent._TOOL_GROUPS["memory"][1])
        self.assertNotIn("timemachine_search", agent._CORE_TOOLS)
        self.assertNotIn("timemachine_search", agent._DANGER_LEVEL, "只读检索免确认")

    def test_days_and_pkg_filter_and_content_shape(self):
        long_text = "屏" * 300
        now_ms = int(time.time() * 1000)         # 过滤基准是真实当前时刻
        items = [
            {"pk": "tm_a", "score": 0.9, "kind": "screen", "content": long_text,
             "meta": {"pkg": "com.tencent.mm", "ts_start": now_ms - 1 * DAY * 1000,
                      "ts_end": now_ms - 1 * DAY * 1000 + MIN}},
            {"pk": "tm_b", "score": 0.8, "kind": "screen", "content": "十天前的",
             "meta": {"pkg": "com.tencent.mm", "ts_start": now_ms - 10 * DAY * 1000}},
            {"pk": "tm_c", "score": 0.7, "kind": "screen", "content": "别的应用",
             "meta": {"pkg": "com.alibaba.android.rimet", "ts_start": now_ms - 1 * DAY * 1000}},
        ]
        fake = self._fake_vdb(items)
        r = self._call({"query": "微信聊天记录"}, fake)
        self.assertTrue(r["ok"], r)
        self.assertEqual(2, r["count"], "10 天前的超窗滤掉；未传 pkg 时各包近 7 天条目都保留")
        self.assertEqual("tm_a", r["items"][0]["pk"])
        self.assertEqual("tm_c", r["items"][1]["pk"])
        self.assertEqual("shared:timemachine", fake.calls[0]["space"])
        self.assertEqual(8, fake.calls[0]["topk"])
        it = r["items"][0]
        m = re.match(r"^\[(\d{2}-\d{2} \d{2}:\d{2}) · com\.tencent\.mm\] (.*)$", it["content"])
        self.assertTrue(m, it["content"])
        self.assertEqual(long_text[:200], m.group(2), "content 截 200 字符后拼前缀")
        # pkg 过滤单独验证
        r2 = self._call({"query": "看过什么", "pkg": "com.alibaba.android.rimet"}, fake)
        self.assertEqual(1, r2["count"])
        self.assertEqual("com.alibaba.android.rimet", r2["items"][0]["pkg"])
        fake.remember.assert_not_called()                  # 只查不索引（索引归 internal 通道）

    def test_bind_error_returns_not_initialized(self):
        fake = self._fake_vdb(exc=RuntimeError("space shared:timemachine 未绑定 bind 后端"))
        r = self._call({"query": "x"}, fake)
        self.assertEqual({"ok": False, "error": "时光机尚未积累数据或索引未建"}, r)

    def test_other_error_returns_generic_failure(self):
        fake = self._fake_vdb(exc=RuntimeError("磁盘只读"))
        r = self._call({"query": "x"}, fake)
        self.assertFalse(r["ok"])
        self.assertIn("时光机检索失败", r["error"])


if __name__ == "__main__":
    unittest.main()
