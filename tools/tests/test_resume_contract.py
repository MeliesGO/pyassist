# test_resume_contract.py —— 长任务 checkpoint/续跑协议（双端）对拍。
# 向量：tools/tests/vectors/resume_chain.json。
# ① host 直测 pyassist checkpoint 模块生命周期（checkpoint/resume_state/done/None 清除）；
# ② 对拍 Kotlin 侧源码（ResumePolicy 键名/上限、ExecutionBus 接线、PythonExecutor/bootstrap 目录注入、
#    Room 链列），漂移即红。
import json
import os
import sys
import tempfile
import unittest

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
VECTORS = os.path.join(os.path.dirname(__file__), "vectors", "resume_chain.json")
PY_SRC = os.path.join(ROOT, "app", "src", "main", "python")
RESUME_POLICY = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                             "engine", "ResumePolicy.kt")
EXECUTION_BUS = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                             "engine", "ExecutionBus.kt")
CHECKPOINT_STORE = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                                "engine", "CheckpointStore.kt")
PYTHON_EXECUTOR = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                               "engine", "PythonExecutor.kt")
BOOTSTRAP = os.path.join(PY_SRC, "bootstrap.py")
RUN_LOG_ENTITY = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                              "data", "db", "RunLogEntity.kt")

sys.path.insert(0, os.path.abspath(PY_SRC))


class TestCheckpointModuleHost(unittest.TestCase):
    """pyassist checkpoint 模块生命周期（host 直测，无需 Android）。"""

    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        os.environ["PYASSIST_CHECKPOINT_DIR"] = self.tmp
        from pyassist import _bridge
        _bridge.set_extras({"__script_id": 7})
        import pyassist._checkpoint as ckpt   # 模块无 import 期状态（env/extras 调用时读），无需 reload
        self.ckpt = ckpt

    def tearDown(self):
        os.environ.pop("PYASSIST_CHECKPOINT_DIR", None)
        from pyassist import _bridge
        _bridge.set_extras({})

    def test_lifecycle(self):
        self.assertIsNone(self.ckpt.resume_state())          # 无 checkpoint → None
        self.assertTrue(self.ckpt.checkpoint({"done": 3}))   # 写断点
        self.assertEqual({"done": 3}, self.ckpt.resume_state())
        # 文件形态契约：filesDir/checkpoints/<scriptId>.json
        self.assertTrue(os.path.isfile(os.path.join(self.tmp, "7.json")))
        self.assertTrue(self.ckpt.checkpoint({"done": 9}))   # 覆盖写
        self.assertEqual({"done": 9}, self.ckpt.resume_state())
        self.assertTrue(self.ckpt.checkpoint_done())         # 完成信号 → 删除
        self.assertIsNone(self.ckpt.resume_state())
        self.assertFalse(os.path.exists(os.path.join(self.tmp, "7.json")))

    def test_none_is_done_alias(self):
        self.ckpt.checkpoint({"x": 1})
        self.assertTrue(self.ckpt.checkpoint(None))          # checkpoint(None) = 清除语义
        self.assertIsNone(self.ckpt.resume_state())

    def test_no_script_context_noop(self):
        from pyassist import _bridge
        _bridge.set_extras({})                                # 无 __script_id（internal: 通道/host）
        self.assertFalse(self.ckpt.checkpoint({"x": 1}))
        self.assertIsNone(self.ckpt.resume_state())
        self.assertTrue(self.ckpt.checkpoint_done())          # 幂等不炸

    def test_corrupt_file_returns_none(self):
        with open(os.path.join(self.tmp, "7.json"), "w", encoding="utf-8") as f:
            f.write("{broken")                                # 强杀写半截的兜底
        self.assertIsNone(self.ckpt.resume_state())

    def test_facade_exports(self):
        import pyassist
        self.assertIs(pyassist.checkpoint, self.ckpt.checkpoint)
        self.assertIs(pyassist.checkpoint_done, self.ckpt.checkpoint_done)
        self.assertIs(pyassist.resume_state, self.ckpt.resume_state)


class TestResumeVector(unittest.TestCase):
    """契约向量形态 + Kotlin 源码对拍。"""

    @classmethod
    def setUpClass(cls):
        with open(VECTORS, encoding="utf-8") as f:
            cls.vec = json.load(f)

    def test_vector_well_formed(self):
        self.assertEqual("checkpoint-resume", self.vec["protocol"])
        self.assertEqual("checkpoints", self.vec["checkpoint_dir"])
        self.assertEqual("PYASSIST_CHECKPOINT_DIR", self.vec["checkpoint_dir_env"])
        self.assertEqual(20, self.vec["max_segments"])
        self.assertEqual("TIMEOUT", self.vec["resume_trigger_status"])
        for k in ("resume", "resume_seg", "resume_chain", "script_id"):
            self.assertIn(k, self.vec["extras_keys"])
        self.assertEqual("1", self.vec["resume_flag_value"])

    def test_resume_policy_source_matches_vector(self):
        src = open(RESUME_POLICY, encoding="utf-8").read()
        keys = self.vec["extras_keys"]
        self.assertIn('EXTRA_RESUME = "%s"' % keys["resume"], src)
        self.assertIn('EXTRA_RESUME_SEG = "%s"' % keys["resume_seg"], src)
        self.assertIn('EXTRA_RESUME_CHAIN = "%s"' % keys["resume_chain"], src)
        self.assertIn("MAX_SEGMENTS = %d" % self.vec["max_segments"], src)
        # 判定四要件：超时 + 有 checkpoint + 非手动停 + 段未超限
        self.assertIn("STATUS_TIMEOUT", src)
        self.assertIn("hasCheckpoint", src)
        self.assertIn("manualStop", src)

    def test_execution_bus_wiring(self):
        src = open(EXECUTION_BUS, encoding="utf-8").read()
        # 终态走 onTerminal 收尾（SUCCESS 清 checkpoint / TIMEOUT 判定续跑）
        self.assertIn("onTerminal(logId, status)", src)
        self.assertIn("ResumePolicy.shouldResume", src)
        self.assertIn("ResumePolicy.resumeExtras", src)
        # 段上限置 FAILED，手动停止不续跑
        self.assertIn("STATUS_FAILED", src)
        self.assertIn("manualStopLogs", src)
        # 日志链：首段回填 chainId
        self.assertIn("setChainId", src)
        # Phase 1：超时/停止走任务级取消（MSG_CANCEL_EXECUTION），正常路径不再杀 :py 进程
        self.assertIn("MSG_CANCEL_EXECUTION", src)
        self.assertIn("requestTaskCancel", src)
        self.assertNotIn("sendStop()", src.split("private fun requestTaskCancel")[0])

    def test_checkpoint_store_source_matches_vector(self):
        src = open(CHECKPOINT_STORE, encoding="utf-8").read()
        self.assertIn('DIR_NAME = "%s"' % self.vec["checkpoint_dir"], src)
        self.assertIn('DIR_ENV = "%s"' % self.vec["checkpoint_dir_env"], src)
        # 续跑只面向真实脚本（internal: 通道 scriptId<=0 不参与）
        self.assertIn("scriptId > 0", src)

    def test_executor_bootstrap_wire_checkpoint_dir(self):
        kt = open(PYTHON_EXECUTOR, encoding="utf-8").read()
        py = open(BOOTSTRAP, encoding="utf-8").read()
        self.assertIn("CheckpointStore.dir(context.filesDir)", kt)
        self.assertIn("checkpoint_dir", py)
        self.assertIn('os.environ["PYASSIST_CHECKPOINT_DIR"]', py)

    def test_run_log_entity_has_chain_columns(self):
        src = open(RUN_LOG_ENTITY, encoding="utf-8").read()
        for col in self.vec["log_columns"]:
            self.assertIn("val %s:" % col, src)

    def test_checkpoint_module_source_contract(self):
        src = open(os.path.join(PY_SRC, "pyassist", "_checkpoint.py"), encoding="utf-8").read()
        # 完成信号三形态与向量的 done_signals 对齐
        self.assertIn("def checkpoint_done", src)
        self.assertIn("state is None", src)
        # 脚本身份取自 extras 的 __script_id（PythonExecutor 注入）
        self.assertIn('"%s"' % self.vec["extras_keys"]["script_id"], src)
        # 原子写防强杀半截文件
        self.assertIn("os.replace", src)


class TestAgentResumeVector(unittest.TestCase):
    """agent 任务（internal:assistant）续跑形态——向量 agent_resume 节双端对拍。"""

    @classmethod
    def setUpClass(cls):
        with open(VECTORS, encoding="utf-8") as f:
            cls.vec = json.load(f)["agent_resume"]

    def test_vector_well_formed(self):
        self.assertEqual("internal:assistant", self.vec["channel"])
        self.assertEqual("agent_", self.vec["file_prefix"])
        self.assertEqual("agent_<chainId>.json", self.vec["file_pattern"])
        for k in ("task", "extras", "plan", "progress", "seg"):
            self.assertIn(k, self.vec["payload_keys"])

    def test_agentckpt_module_source_contract(self):
        src = open(os.path.join(PY_SRC, "pyext", "agentckpt.py"), encoding="utf-8").read()
        # 文件名前缀与目录复用契约
        self.assertIn('FILE_PREFIX = "%s"' % self.vec["file_prefix"], src)
        self.assertIn("_checkpoint._dir()", src)
        # 生命周期四函数 + 纯函数（上下文构造/注入文案）
        for fn in ("def begin", "def on_plan", "def load", "def clear",
                   "def context_from_extras", "def resume_message"):
            self.assertIn(fn, src)
        # extras 白名单与向量逐键对齐
        for k in self.vec["extras_whitelist"]:
            self.assertIn('"%s"' % k, src)
        # 原子写防强杀半截
        self.assertIn("os.replace", src)

    def test_agent_wiring_in_agent_and_assistant(self):
        agent_src = open(os.path.join(PY_SRC, "pyext", "agent.py"), encoding="utf-8").read()
        # run() 收 ckpt_ctx 续跑上下文；resume 段先 load 再 begin（顺序契约：begin 覆盖写同一路径）
        self.assertIn("ckpt_ctx=None", agent_src)
        self.assertIn("agentckpt.load", agent_src)
        self.assertIn("agentckpt.begin", agent_src)
        self.assertIn("agentckpt.on_plan", agent_src)   # update_plan 刷新钩子
        # delegate 子代理线程不建档（depth 守卫）
        self.assertIn("_DELEGATE_TLS", agent_src)
        asst_src = open(os.path.join(PY_SRC, "pyext", "assistant.py"), encoding="utf-8").read()
        # 无头 gate + 主线程 extras 捕获透传 + 收尾清除（checkpoint_done 语义）
        self.assertIn("context_from_extras", asst_src)
        self.assertIn("if headless else None", asst_src)
        self.assertIn("agentckpt.clear", asst_src)

    def test_kotlin_agent_resume_wiring(self):
        store = open(CHECKPOINT_STORE, encoding="utf-8").read()
        self.assertIn('AGENT_FILE_PREFIX = "%s"' % self.vec["file_prefix"], store)
        self.assertIn("hasAgentCheckpoint", store)
        self.assertIn("clearAgent", store)
        bus = open(EXECUTION_BUS, encoding="utf-8").read()
        # internal:assistant 哨兵识别 + 链 id 首段=logId + 换段走原通道重发
        self.assertIn('INTERNAL_ASSISTANT_PATH = "%s"' % self.vec["channel"], bus)
        self.assertIn("hasAgentCheckpoint", bus)
        self.assertIn("logId.toString()", bus)
        self.assertIn("startExecutionWithPath(meta.scriptId, meta.scriptPath", bus)
        # RunMeta 携带换段重发三件套
        self.assertIn("val scriptPath: String", bus)
        self.assertIn("val timeoutMs: Long", bus)


if __name__ == "__main__":
    unittest.main()
