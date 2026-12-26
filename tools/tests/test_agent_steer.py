# test_agent_steer.py —— 副驾驶（任务中途插话纠偏）用例。
# Kotlin 契约：AiChatViewModel.steer() 追加写 filesDir/steer_voice.txt（一行一条）；
# Python 侧 agent 主循环每轮读完即删，注入为最高优先级 user 消息（【用户中途纠偏】前缀+纪律句）。
# 覆盖：① _steer_take 读取即删/缺失零开销/空文件清除；② 路径解析（checkpoint env 上级=filesDir）；
# ③ run() 集成——任务前已写/执行中途写入两种注入时机、headless 无头任务不读、delegate 子代理不读。
# 打桩照 test_agent_wave2.py（mock _chat_openai 等；think/文本回合无需桥）。
import io
import json
import os
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ.setdefault("HOME", tempfile.mkdtemp(prefix="pyassist-test-"))

from pyext import agent  # noqa: E402


def _tool(name, args, cid="c1"):
    return ("", [{"id": cid, "name": name, "args_str": json.dumps(args, ensure_ascii=False)}], None)


def _text(t):
    return (t, [], None)


class _SteerCase(unittest.TestCase):
    """每个用例独立 checkpoint 目录 env（steer 文件=其上级目录下的 steer_voice.txt）。"""

    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        os.environ["PYASSIST_CHECKPOINT_DIR"] = os.path.join(self.tmp, "checkpoints")
        self.steer = os.path.join(self.tmp, "steer_voice.txt")

    def tearDown(self):
        os.environ.pop("PYASSIST_CHECKPOINT_DIR", None)

    def _write_steer(self, text):
        with open(self.steer, "w", encoding="utf-8") as f:
            f.write(text)

    def _run(self, scripted, **kw):
        seen = []

        def fake_chat(messages, api_key, on_delta, **kw2):
            seen.append([dict(m) for m in messages])
            item = scripted[len(seen) - 1]
            if callable(item):
                item = item(seen)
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
                final = agent.run("测试任务", **kw)
        return final, seen, buf.getvalue()


class TestSteerTake(_SteerCase):
    """_steer_take：读取即删、缺失/空文件静默。"""

    def test_path_resolution(self):
        # filesDir 由 checkpoint 目录（filesDir/checkpoints）向上推一级
        self.assertEqual(self.steer, agent._steer_path())

    def test_missing_file_returns_none(self):
        self.assertIsNone(agent._steer_take())

    def test_read_then_delete(self):
        self._write_steer("先别删旧数据\n")
        self.assertEqual("先别删旧数据", agent._steer_take())
        self.assertFalse(os.path.exists(self.steer))     # 读完即删
        self.assertIsNone(agent._steer_take())            # 第二轮不再重复注入

    def test_empty_file_cleared(self):
        self._write_steer("   \n")
        self.assertIsNone(agent._steer_take())
        self.assertFalse(os.path.exists(self.steer))     # 空文件也清掉（防下轮再读）

    def test_env_missing_fallback_no_crash(self):
        os.environ.pop("PYASSIST_CHECKPOINT_DIR", None)
        cwd = os.getcwd()
        os.chdir(self.tmp)   # 干净目录验证回落语义：cwd/.checkpoints 下无文件 → None
        try:
            self.assertIsNone(agent._steer_take())           # cwd 回落语义，缺失静默
            # 读取方不建目录（无 _dir() 的 makedirs 副作用）
            self.assertFalse(os.path.isdir(os.path.join(self.tmp, ".checkpoints")))
        finally:
            os.chdir(cwd)


class TestSteerInject(_SteerCase):
    """run() 集成：注入时机/形态与两类不读门禁。"""

    def test_inject_before_first_call(self):
        """任务开始前已写的纠偏：首轮 LLM 调用即带上。"""
        self._write_steer("别动生产脚本，只改测试的")
        final, seen, out = self._run([_text("好的，按你说的只改测试脚本")])
        users = [str(m.get("content") or "") for m in seen[0] if m.get("role") == "user"]
        steer_msgs = [c for c in users if c.startswith("【用户中途纠偏】")]
        self.assertEqual(1, len(steer_msgs))
        self.assertIn("别动生产脚本，只改测试的", steer_msgs[0])
        self.assertIn("优先级高于原计划", steer_msgs[0])       # 纪律句随行
        self.assertIn("完成后照常收尾", steer_msgs[0])
        self.assertIn("[agent] 副驾驶纠偏注入 12 字", out)
        self.assertFalse(os.path.exists(self.steer))           # 注入后即删

    def test_mid_task_inject_between_tool_rounds(self):
        """执行中途写入（首轮工具调用后用户插话）：第二轮 LLM 调用前拾取注入。"""

        def r1(_seen):
            self._write_steer("先保持现状，别改代码")   # 模拟首轮执行中用户插话
            return _tool("think", {"thought": "盘点现状"})

        final, seen, out = self._run([r1, _text("收到，保持现状，已核对无改动")])
        self.assertEqual(2, len(seen))
        users_r2 = [str(m.get("content") or "") for m in seen[1] if m.get("role") == "user"]
        self.assertTrue(any(c.startswith("【用户中途纠偏】先保持现状") for c in users_r2),
                        "第二轮应带中途纠偏：%s" % users_r2)
        self.assertIn("副驾驶纠偏注入", out)

    def test_headless_never_reads(self):
        """无头任务（headless=True）：读都不读——文件原样保留，无注入无日志。"""
        self._write_steer("无头任务没人听的话")
        final, seen, out = self._run([_tool("think", {"thought": "干活"}),
                                      _text("做完了")], headless=True)
        users = [str(m.get("content") or "") for r in seen for m in r if m.get("role") == "user"]
        self.assertFalse(any("用户中途纠偏" in c for c in users))
        self.assertNotIn("副驾驶", out)
        self.assertTrue(os.path.isfile(self.steer))            # 文件未被读取/删除

    def test_delegate_child_never_reads(self):
        """delegate 子代理线程（depth>0）不读：纠偏归主代理吸收。"""
        self._write_steer("子代理别听这条")
        agent._DELEGATE_TLS.depth = 1
        try:
            final, seen, out = self._run([_text("子代理结论")])
        finally:
            agent._DELEGATE_TLS.depth = 0
        users = [str(m.get("content") or "") for m in seen[0] if m.get("role") == "user"]
        self.assertFalse(any("用户中途纠偏" in c for c in users))
        self.assertTrue(os.path.isfile(self.steer))

    def test_no_file_zero_noise(self):
        """无 steer 文件：正常收尾，无任何副驾驶日志（零开销静默）。"""
        final, seen, out = self._run([_text("直接回答")])
        self.assertEqual("直接回答", final)
        self.assertNotIn("副驾驶", out)


if __name__ == "__main__":
    unittest.main()
