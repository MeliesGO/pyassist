# test_tinyllm.py —— 本地小档引擎（0.6B，11436）宿主契约测试。
# 覆盖：宿主降级（health/model缺失/ensure False/cfg None）/ cfg_override 形状与
# 回落语义（rule/micro → None；local_big 需 4B 健康）/ 模型文件路径契约。
import os
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))


class TinyTestBase(unittest.TestCase):

    def setUp(self):
        self._old_home = os.environ.get("HOME")
        os.environ["HOME"] = tempfile.mkdtemp(prefix="tinyllm_")
        for m in list(sys.modules):
            if m.endswith(("tinyllm", "store", "services")):
                del sys.modules[m]
        from pyext import tinyllm
        self.tl = tinyllm

    def tearDown(self):
        if self._old_home is not None:
            os.environ["HOME"] = self._old_home


class TestHostDegrade(TinyTestBase):
    """宿主/未装环境：全部安全降级，不炸。"""

    def test_all_false_and_none(self):
        self.assertFalse(self.tl.healthy())
        self.assertFalse(self.tl.model_downloaded())
        self.assertFalse(self.tl.ensure())
        self.assertIsNone(self.tl.cfg_override({}, "local_small"),
                          "模型缺失 → None（调用方回落云端配置）")


class TestCfgOverride(TinyTestBase):

    def test_local_small_shape(self):
        with mock.patch.object(self.tl, "ensure", return_value=True), \
             mock.patch.object(self.tl, "model_file", return_value="Qwen3-0.6B-Q8_0.gguf"):
            cfg = self.tl.cfg_override({}, "local_small")
        self.assertEqual("http://127.0.0.1:11436/v1", cfg["openai_base_url"])
        self.assertEqual("Qwen3-0.6B-Q8_0", cfg["openai_model"])
        self.assertEqual("", cfg["openai_api_key"])
        self.assertEqual("openai", cfg["llm_provider"])

    def test_rule_and_micro_none(self):
        self.assertIsNone(self.tl.cfg_override({}, "rule"))
        self.assertIsNone(self.tl.cfg_override({}, "micro"))

    def test_local_big_requires_4b(self):
        with mock.patch.object(self.tl, "healthy_4b", return_value=False):
            self.assertIsNone(self.tl.cfg_override({}, "local_big"))
        with mock.patch.object(self.tl, "healthy_4b", return_value=True), \
             mock.patch.object(self.tl, "big_model_name", return_value="Qwen3-4B"):
            cfg = self.tl.cfg_override({}, "local_big")
        self.assertEqual("http://127.0.0.1:11435/v1", cfg["openai_base_url"])

    def test_model_file_path_contract(self):
        # rootfs 相对路径契约（Kotlin LlamaCppCore.MODEL_DIR_REL 同位）
        self.assertIn(os.path.join("ubuntu", "rootfs", "root", "models", "llm"),
                      self.tl._rootfs_model_rel())


class TestModelNameSafety(TinyTestBase):
    """模型名经 store 可写 + 拼进 proot shell 命令：必须白名单校验，非法回退默认。"""

    def test_safe_name_passthrough(self):
        self.assertEqual("Qwen3-0.6B-Q8_0.gguf", self.tl.safe_model_name("Qwen3-0.6B-Q8_0.gguf"))
        self.assertEqual("my-model_v2.gguf", self.tl.safe_model_name("  my-model_v2.gguf  "))

    def test_injection_names_fallback_default(self):
        bad = [
            "x.gguf; rm -rf /",
            "$(reboot).gguf",
            "`id`.gguf",
            "../../etc/passwd",
            "dir\\evil.gguf",
            "a/b.gguf",
            "a b.gguf",
            "..gguf",
            ".hidden.gguf",
            "noext",
            "",
            None,
        ]
        for name in bad:
            self.assertEqual(self.tl.DEFAULT_MODEL, self.tl.safe_model_name(name), "应回退默认：%r" % (name,))
            self.assertNotIn(";", self.tl.safe_model_name(name))
            self.assertNotIn("/", self.tl.safe_model_name(name))
            self.assertNotIn("`", self.tl.safe_model_name(name))

    def test_store_value_sanitized_and_cmd_uses_safe_name(self):
        from pyext import store
        store.set(self.tl.MODEL_KEY, "a.gguf; touch /tmp/pwned")
        self.assertEqual(self.tl.DEFAULT_MODEL, self.tl.model_file())
        cmd = self.tl._cmd()
        self.assertIn("-m /root/models/llm/" + self.tl.DEFAULT_MODEL, cmd)
        self.assertNotIn("touch", cmd)


if __name__ == "__main__":
    unittest.main()
