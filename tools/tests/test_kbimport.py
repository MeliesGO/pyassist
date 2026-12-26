# test_kbimport.py —— 知识库导入管道（pyext/kbimport.py，E）纯函数用例。
# 钉住：段落切分（短并长切）、doc_id/pk 确定性（zvec 主键字符集）、注册表读写、
# 批量写库（batch_upsert 分块 + meta 桥契约——逐段 remember 每段开合引擎，千段文档必超时被杀）。
import json
import os
import sys
import tempfile
import types
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-kb-")

from pyext import kbimport  # noqa: E402


class TestSplitParagraphs(unittest.TestCase):

    def test_blank_and_single_newlines_are_boundaries(self):
        # 三个短段落都低于 60 字合并阈值 → 依设计并成一段（政策库同款"短段并"）
        paras = kbimport.split_paragraphs("第一段话。\n\n第二段话。\n第三段话。")
        self.assertEqual(["第一段话。 第二段话。 第三段话。"], paras)
        # 各自超过阈值的段落保持独立
        long_p = "这是一段超过六十字的正文，用来验证段落独立性。" * 3
        paras2 = kbimport.split_paragraphs(long_p + "\n\n" + long_p)
        self.assertEqual(2, len(paras2))

    def test_short_paragraphs_merge_forward(self):
        text = "标题\n" + "这是一个比较长的段落，用来吃掉前面的短标题，长度超过六十字。" * 2
        paras = kbimport.split_paragraphs(text)
        self.assertEqual(1, len(paras))
        self.assertTrue(paras[0].startswith("标题 "))

    def test_long_paragraph_hard_split_by_sentence(self):
        sentence = "这是一句足够长的陈述句，用来撑段落长度。" * 6 + "。"
        text = sentence * 4  # 远超 400 字
        paras = kbimport.split_paragraphs(text)
        self.assertGreater(len(paras), 1)
        for p in paras:
            self.assertLessEqual(len(p), 400)
        # 无内容丢失
        self.assertEqual(len(text), sum(len(p) for p in paras) + 0 if False else len("".join(paras)) if False else sum(len(p) for p in paras))

    def test_no_punctuation_hard_cut(self):
        text = "字" * 1000
        paras = kbimport.split_paragraphs(text)
        self.assertEqual([400, 400, 200], [len(p) for p in paras])

    def test_empty_input(self):
        self.assertEqual([], kbimport.split_paragraphs(""))
        self.assertEqual([], kbimport.split_paragraphs("  \n\n  "))


class TestIds(unittest.TestCase):

    def test_doc_id_deterministic(self):
        a = kbimport.doc_id_of("二十大报告")
        b = kbimport.doc_id_of("二十大报告")
        self.assertEqual(a, b)
        self.assertEqual(12, len(a))

    def test_pk_charset_zvec_safe(self):
        pk = kbimport.pk_of(kbimport.doc_id_of("行测5000题"), 7)
        self.assertRegex(pk, r"^[A-Za-z0-9_]+$")
        self.assertTrue(pk.endswith("_s0007"))


class TestRegistry(unittest.TestCase):

    def test_register_update_unregister(self):
        docs = kbimport.register_doc("abc123", "文档A", "text", "shared:kb", "doc", 10, 5000)
        self.assertEqual(1, len(docs))
        # 同 id 覆盖（段数更新）
        docs = kbimport.register_doc("abc123", "文档A", "text", "shared:kb", "doc", 12, 6000)
        self.assertEqual(1, len(docs))
        self.assertEqual(12, docs[0]["segments"])
        docs = kbimport.unregister_doc("abc123")
        self.assertEqual([], docs)
        self.assertEqual([], kbimport.registry())


QB_TEXT = """第一章 资料分析
1. 2023 年某市 GDP 比上年增长 8.2%，增量为 340 亿元。问基期 GDP 约为多少？
A. 4146 亿元
B. 4200 亿元
C. 3800 亿元
D. 4500 亿元
【答案】A
【解析】基期量 = 增长量 ÷ 增长率 = 340 ÷ 8.2% ≈ 4146 亿元。
2. 下列关于增长率的比较，正确的是？
A. 甲大于乙
B. 乙大于甲
C. 甲乙相等
D. 无法判断
【答案】D
【解析】题干未给出基期量，无法直接比较。
3. 求年均增长率时，近似公式为 (1+r)^n≈1+nr，其中 n 指？
A. 月份数
B. 年数
C. 季度数
D. 天数
【答案】B
【解析】n 为间隔年数，注意与增长次数区分。
4. 「增长几倍」与「是几倍」的关系是？
A. 相等
B. 增长几倍 = 是几倍 - 1
C. 增长几倍 = 是几倍 + 1
D. 无关系
【答案】B
【解析】增长几倍 = 是几倍 - 1，列式前先判断问法。
5. 比较增速时，基期量接近可直接比较什么？
A. 现期量
B. 增长量
C. 比重
D. 平均数
【答案】B
【解析】基期接近时，增长量大的增长率必然更大。
"""


class TestQuestionSplit(unittest.TestCase):

    def test_five_questions_each_self_contained(self):
        units = kbimport.split_questions(QB_TEXT)
        self.assertEqual(5, len(units))
        for i, u in enumerate(units, start=1):
            self.assertEqual(i, u["q_no"])
            self.assertIn("【答案】", u["text"])
            self.assertIn("【解析】", u["text"])
        self.assertIn("A. 4146", units[0]["text"])
        self.assertIn("D. 无法判断", units[1]["text"])

    def test_preamble_dropped(self):
        # 题号前的章节标题不进任何题
        units = kbimport.split_questions(QB_TEXT)
        self.assertNotIn("第一章", units[0]["text"])

    def test_non_monotonic_numbers_inside_analysis_do_not_split(self):
        text = QB_TEXT.replace("【解析】基期量 = 增长量 ÷ 增长率 = 340 ÷ 8.2% ≈ 4146 亿元。",
                               "【解析】步骤：1. 先算基期 2. 再验证。基期量 ≈ 4146 亿元。")
        units = kbimport.split_questions(text)
        self.assertEqual(5, len(units))  # 解析里的「1. 2.」不另起题

    def test_detection(self):
        self.assertTrue(kbimport.looks_like_question_bank(QB_TEXT))
        self.assertFalse(kbimport.looks_like_question_bank("这是一篇普通文章。\n\n只有两段，没有题号。"))

    def test_long_question_hard_split_qno_only_first(self):
        long_q = "1. 题干：" + "这是一段很长的解析内容。" * 60 + "\n【答案】A\n"
        units = kbimport.split_questions(long_q)
        self.assertGreater(len(units), 1)
        self.assertEqual(1, units[0]["q_no"])
        self.assertIsNone(units[1]["q_no"])
        for u in units:
            self.assertLessEqual(len(u["text"]), 480)


class TestBatchImport(unittest.TestCase):
    """import_document 的批量写库路径：vdb 桥 mock，钉住分块粒度/pk 对齐/meta JSON 字符串契约。"""

    def _fake_vdb(self, calls):
        m = types.ModuleType("pyassist.vdb")
        m.available = lambda: True

        def batch_upsert(docs):
            calls.append(list(docs))
            return len(docs)

        m.batch_upsert = batch_upsert
        return m

    def _install_fake(self, fake):
        """sys.modules + 包属性双挂（与 test_vdb_adapter._install 同款：
        同进程前面有人 import 过真 vdb 时，from pyassist import vdb 只看包属性）。"""
        import pyassist
        self._old_mod = sys.modules.get("pyassist.vdb")
        self._old_attr = getattr(pyassist, "vdb", None)
        sys.modules["pyassist.vdb"] = fake
        pyassist.vdb = fake

    def _restore(self):
        import pyassist
        if self._old_mod is not None:
            sys.modules["pyassist.vdb"] = self._old_mod
        else:
            sys.modules.pop("pyassist.vdb", None)
        if self._old_attr is not None:
            pyassist.vdb = self._old_attr
        elif hasattr(pyassist, "vdb"):
            delattr(pyassist, "vdb")

    def test_chunked_deterministic_and_registry(self):
        calls = []
        self._install_fake(self._fake_vdb(calls))
        try:
            # 230 个独立长段（>60 字不合并、<400 字不硬切）→ 230 段
            text = "\n\n".join("第 %d 段，" % i + "内容足以超过六十字的段落正文。" * 4
                               for i in range(230))
            r = kbimport.import_document("批量导入测试", text, source="text", mode="paragraph")
        finally:
            self._restore()
        self.assertTrue(r["ok"], r)
        paras = kbimport.split_paragraphs(text)
        self.assertEqual(len(paras), r["segments"])
        # 分块：每批 ≤ 100，批数 = ceil(N/100)（3 批：100/100/30）
        self.assertEqual((len(paras) + 99) // 100, len(calls))
        for c in calls:
            self.assertLessEqual(len(c), 100)
        flat = [d for c in calls for d in c]
        self.assertEqual(len(paras), len(flat))
        doc_id = kbimport.doc_id_of("批量导入测试")
        for i, d in enumerate(flat):
            self.assertEqual(kbimport.pk_of(doc_id, i), d["pk"])  # pk 与序号确定性对齐
            meta = json.loads(d["meta"])  # meta 必须是 JSON 字符串（桥契约，同 memdb 迁移）
            self.assertEqual("批量导入测试", meta["doc_name"])
            self.assertEqual(i, meta["seg_idx"])
            self.assertEqual(256, len(d["vec"]))  # 测试 HOME 无云端配置 → 本地哈希 256 维
            self.assertLessEqual(len(d["content"]), 500)
        # 登记注册表（清理掉，避免污染同 HOME 的其他用例）
        docs = [d for d in kbimport.registry() if d["doc_id"] == doc_id]
        self.assertEqual(1, len(docs))
        self.assertEqual(len(paras), docs[0]["segments"])
        kbimport.unregister_doc(doc_id)

    def test_vdb_unavailable(self):
        m = types.ModuleType("pyassist.vdb")
        m.available = lambda: False
        self._install_fake(m)
        try:
            r = kbimport.import_document("x", "一些正文内容，足够成段的正文内容。" * 3, mode="paragraph")
        finally:
            self._restore()
        self.assertFalse(r["ok"])


if __name__ == "__main__":
    unittest.main()