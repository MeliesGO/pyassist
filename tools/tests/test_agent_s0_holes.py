# test_agent_s0_holes.py —— 总评审 S0 批四项补洞用例。
# 项1 留痕补洞：create_agent_trigger/memory_forget/vdb_forget/call_device/emit_event/download_file/
#     run_panel_card/ensure_imports/notify 九个写类动作入 _JOURNAL_TOOLS（机主问「替我做了什么」可追）；
# 项2 create_trigger 补 cron 全量校验（cron_helper.validate = croniter + 农历表，create_skill E2 同款），
#     非法报错不落库；lunar: 前缀豁免（lunar_helper 分流）；EVENT 类无 cron 不受影响；
# 项3 分级错位修正：download_file high→mid（只读对端+写本机 downloads 可逆）、
#     goal_create/goal_archive low→mid（创建=每日自主烧 token 执行面；归档=停引擎无反向出口）、
#     toggle_trigger 维持 high 不动；mid 确认走三态通道且任务内缓存；
# 项4 read_logs 幽灵变真工具：核心常驻 + _DELEGATE_TOOLS 只读底座 + low 免确认不留痕；
#     桥调用形态 readLogs(logId, limit)（logId<=0 列表 / >0 详情）；Kotlin 侧源码契约漂移即红。
import os
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
sys.path.insert(0, os.path.dirname(__file__))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

import cron_helper  # noqa: E402
from pyext import agent, popup  # noqa: E402

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
AGENT_API = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist", "api", "AgentApi.kt")


def _read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


# ─── 项 1：行动留痕补洞 ───

class TestJournalHoles(unittest.TestCase):
    """九个此前不留痕的写类/外发类动作全部入册；只读工具不被误伤。"""

    def test_new_tools_journaled(self):
        for t in ("create_agent_trigger",  # 持久自动化（实时触发器）
                  "memory_forget", "vdb_forget",  # 两个 high 删除面
                  "call_device", "emit_event", "download_file",  # 远程三面
                  "run_panel_card",  # set_panel_state 在册它不在，自相矛盾修复
                  "ensure_imports",  # install_package 在册它不在（同安装面）
                  "notify"):  # 外发收不回，至少留痕
            self.assertIn(t, agent._JOURNAL_TOOLS, t)

    def test_readonly_still_not_journaled(self):
        for t in ("list_triggers", "get_panel_state", "list_remote_files",
                  "memory_search", "vdb_search", "notify_list", "read_logs"):
            self.assertNotIn(t, agent._JOURNAL_TOOLS, t)


# ─── 项 2：create_trigger cron 质量门 ───

class TestCreateTriggerCronGate(unittest.TestCase):
    """SCHEDULE 的 cron 在 bridge 调用前全量校验；lunar 豁免；非 SCHEDULE 不拦。"""

    def _call(self, typ, config):
        with mock.patch.object(agent, "_bridge_tool") as br:
            br.return_value = {"ok": True, "id": 1}
            r = agent._ti_create_trigger({"script_id": 3, "type": typ, "config": config})
        return r, br

    def test_invalid_cron_rejected_before_bridge(self):
        # 乱文本：croniter 判非法（host 无 croniter 时 _try 兜底同样判非法）
        r, br = self._call("SCHEDULE", {"cron": "不是 cron"})
        self.assertFalse(r["ok"], r)
        self.assertIn("cron 非法", r["error"])
        br.assert_not_called()

    def test_invalid_lunar_rejected_before_bridge(self):
        # 农历越界（13 月/40 日）：lunar_helper.validate 判非法（create_skill 踩过的坑回归钉死）
        r, br = self._call("SCHEDULE", {"cron": "lunar:13-40 09:00"})
        self.assertFalse(r["ok"], r)
        self.assertIn("cron 非法", r["error"])
        br.assert_not_called()

    def test_valid_cron_passes_to_bridge(self):
        with mock.patch.object(cron_helper, "validate", return_value=True):
            r, br = self._call("SCHEDULE", {"cron": "0 8 * * *"})
        self.assertTrue(r["ok"], r)
        br.assert_called_once_with("createTrigger", 3, "SCHEDULE", '{"cron": "0 8 * * *"}')

    def test_valid_lunar_exempt_and_passes(self):
        # lunar: 前缀豁免 croniter（cron_helper 内部转 lunar_helper，真实校验通过）
        r, br = self._call("SCHEDULE", {"cron": "lunar:8-15 09:00"})
        self.assertTrue(r["ok"], r)
        br.assert_called_once_with("createTrigger", 3, "SCHEDULE", '{"cron": "lunar:8-15 09:00"}')

    def test_event_type_unaffected(self):
        # EVENT 类触发器无 cron——不触发校验门，配置原样落桥
        r, br = self._call("EVENT", {"event": "power_connected"})
        self.assertTrue(r["ok"], r)
        br.assert_called_once_with("createTrigger", 3, "EVENT", '{"event": "power_connected"}')

    def test_empty_cron_defers_to_kotlin(self):
        # cron 为空不预拦：Kotlin 侧回「SCHEDULE 缺 cron」（单一缺参口径不双写）
        r, br = self._call("SCHEDULE", {})
        br.assert_called_once_with("createTrigger", 3, "SCHEDULE", "{}")


# ─── 项 3：危险分级错位修正 ───

class _AuthReset(unittest.TestCase):
    """每个用例前清任务内授权缓存（线程本地，host 单线程测试复用同一线程）。"""

    def setUp(self):
        if getattr(agent._TASK_CONFIRM_TLS, "auth", None) is not None:
            agent._TASK_CONFIRM_TLS.auth = {}
        agent._TASK_CONFIRM_TLS.mid_all = False

    tearDown = setUp


class TestDangerLevelFixes(_AuthReset):
    """分级断言：四项调整落表，确认行为随级走（mid 三态+缓存 / high 每次）。"""

    def test_levels(self):
        self.assertEqual("mid", agent._DANGER_LEVEL["download_file"],
                         "只读对端+写本机 downloads（可逆）——自 high 降 mid")
        self.assertEqual("mid", agent._DANGER_LEVEL["goal_create"],
                         "创建即每日自主烧 token 的执行面——自 low 升 mid")
        self.assertEqual("mid", agent._DANGER_LEVEL["goal_archive"],
                         "无 unarchive 反向出口，归档=停引擎——自 low 升 mid")
        self.assertEqual("high", agent._DANGER_LEVEL["toggle_trigger"], "维持 high 不动")
        self.assertEqual("high", agent._DANGER_LEVEL["call_device"], "远程写面不降")
        self.assertEqual("high", agent._DANGER_LEVEL["emit_event"], "远程写面不降")
        self.assertNotIn("goal_update", agent._DANGER_LEVEL, "纯数据备注仍 low 免确认")

    def test_download_file_mid_three_state_cached(self):
        # mid 行为：走三态弹窗通道，「允许一次」后本任务内同工具免弹
        with mock.patch.object(popup, "confirm_allow_all", return_value="ok") as pc:
            self.assertIsNone(agent._confirm_dangerous("download_file", "{}"))
            self.assertIsNone(agent._confirm_dangerous("download_file", "{}"))
        self.assertEqual(1, pc.call_count)
        self.assertIs(agent._task_auth("download_file"), True)

    def test_goal_create_mid_three_state_cached(self):
        with mock.patch.object(popup, "confirm_allow_all", return_value="ok") as pc:
            self.assertIsNone(agent._confirm_dangerous("goal_create", "{}"))
            self.assertIsNone(agent._confirm_dangerous("goal_create", "{}"))
        self.assertEqual(1, pc.call_count)
        self.assertIs(agent._task_auth("goal_create"), True)

    def test_toggle_trigger_high_confirms_every_time(self):
        with mock.patch.object(popup, "confirm", return_value=True) as pc:
            self.assertIsNone(agent._confirm_dangerous("toggle_trigger", "{}"))
            self.assertIsNone(agent._confirm_dangerous("toggle_trigger", "{}"))
        self.assertEqual(2, pc.call_count, "high 每次确认（只允许不缓存）")


# ─── 项 4：read_logs 幽灵变真工具 ───

class TestReadLogsTool(_AuthReset):
    """注册形态（核心+只读底座+low 免确认不留痕）与桥调用形态（logId<=0 列表 / >0 详情）。"""

    def test_registered_core_and_delegate_readonly(self):
        self.assertIn("read_logs", agent._DISPATCH)
        self.assertIn("read_logs", agent._CORE_TOOLS, "高频排障路径入核心常驻")
        self.assertIn("read_logs", agent._DELEGATE_TOOLS, "只读底座：子代理可代查日志")
        self.assertNotIn("read_logs", agent._DANGER_LEVEL, "只读 low 免确认（read_session 同类）")
        self.assertNotIn("read_logs", agent._JOURNAL_TOOLS, "只读不留痕")

    def test_list_mode_bridge_shape(self):
        with mock.patch.object(agent, "_bridge_tool") as br:
            br.return_value = {"ok": True, "logs": []}
            r = agent._ti_read_logs({})
        self.assertTrue(r["ok"], r)
        br.assert_called_once_with("readLogs", 0, 50)

    def test_detail_mode_bridge_shape(self):
        with mock.patch.object(agent, "_bridge_tool") as br:
            br.return_value = {"ok": True, "id": 7, "output": "traceback..."}
            r = agent._ti_read_logs({"log_id": 7})
        self.assertTrue(r["ok"], r)
        br.assert_called_once_with("readLogs", 7, 50)

    def test_bad_log_id_rejected_before_bridge(self):
        with mock.patch.object(agent, "_bridge_tool") as br:
            r = agent._ti_read_logs({"log_id": "abc"})
        self.assertFalse(r["ok"])
        self.assertIn("log_id", r["error"])
        br.assert_not_called()

    def test_system_prompt_mentions_read_logs(self):
        # S1b prompt 瘦身后 read_logs 不再进 SYSTEM_PROMPT 正文——钉死它的常驻面：核心工具集（每轮都发）
        self.assertIn("read_logs", agent._CORE_TOOLS)
        self.assertIn("read_logs", agent._DISPATCH)


class TestAgentApiReadLogsContract(unittest.TestCase):
    """Kotlin 侧 readLogs 桥源码级契约（test_agent_skill_gate 先例）：双模式/名称解析/截尾帽，漂移即红。"""

    def setUp(self):
        self.src = _read(AGENT_API)

    def test_signature_is_log_id_mode(self):
        self.assertIn("fun readLogs(logId: Long, limit: Int)", self.src, "桥签名必须是 logId 双模式")
        self.assertNotIn("fun readLogs(scriptId", self.src, "旧 scriptId 过滤签名必须退场")

    def test_detail_and_list_paths(self):
        self.assertIn("ep.runLogDao().getById(logId)", self.src, "详情模式按 id 取行")
        self.assertIn("ep.runLogDao().getPage(0, limit.coerceIn(1, 50))", self.src, "列表模式分页上限 50")

    def test_output_tail_capped(self):
        self.assertIn("LOG_OUTPUT_TAIL", self.src, "详情输出必须有截尾帽（防爆 LLM 上下文）")

    def test_name_resolution_shared(self):
        self.assertIn("scriptDisplayName", self.src, "脚本名解析抽共用助手（listRunning/readLogs 同口径）")


if __name__ == "__main__":
    unittest.main()
