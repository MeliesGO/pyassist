# test_state_registry.py —— Phase 0 持久化状态盘点守卫（StateRegistry 唯一来源）。
# Kotlin 侧 StateRegistryTest 直测表完整性/备份白名单推导；本用例从源码契约确认
# FullBackupCore.WHITELIST 不再手写第二份、Python 侧关键状态文件全部在册。
import os
import unittest

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
REGISTRY = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist", "data", "StateRegistry.kt")
FULL_BACKUP = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist", "data", "FullBackupCore.kt")


def _read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


class TestStateRegistryContract(unittest.TestCase):

    def test_backup_whitelist_is_derived_not_duplicated(self):
        fb = _read(FULL_BACKUP)
        self.assertIn("val WHITELIST: List<String> = StateRegistry.backupWhitelist()", fb)
        self.assertNotIn("val WHITELIST: List<String> = listOf(", fb)

    def test_registry_covers_python_state_files(self):
        src = _read(REGISTRY)
        for rel in (
            "pyext_store.json", "vdb_space_bind.json", "embedding_config.json",
            "agent_memory.db", "dataspace.db", "world.db", "vdb.db",
            "proactive_state.json", "companion_state.json", "goals.json",
            "foresight_state.json", "perception.json", "pursuit_state.json",
            "rapport_state.json", "situation_state.json", "timemachine_state.json",
            "mind_now.json", "mind_state.json", "mind_digests.jsonl",
            "kb_docs.json", "skill_candidates.json", "panel_user_templates.json",
            "ubuntu_mcp.json", "llama_server.json",
            "agent_profile.md", "experiments.json", "lab_signals.jsonl",
        ):
            self.assertIn('"%s"' % rel, src, "StateRegistry 缺 Python 状态域 %s" % rel)

    def test_batch_c_legacy_vector_state_excluded_from_backup(self):
        src = _read(REGISTRY)
        for rel in ("embedding_config.json", "vdb_space_bind.json", "zvec_migrated.json"):
            self.assertIn('path = "%s"' % rel, src)
        self.assertIn("state.db state_kv", src)
        # 旧向量状态 JSON 不再是备份域（state.db 统一收）
        for block in src.split("StateDomain(")[1:]:
            if 'path = "vdb_space_bind.json"' in block or 'path = "embedding_config.json"' in block or 'path = "zvec_migrated.json"' in block:
                self.assertIn("inFullBackup = false", block)
                self.assertIn("LEGACY_READ_ONLY", block)

    def test_batch_d_workspace_truth_single_writers(self):
        src = _read(REGISTRY)
        self.assertIn("data/ModelRoutingConfig.kt / pyext/routing.py", src)
        self.assertIn("webide/McpClientStore.kt（唯一写方", src)
        screen = _read(os.path.join(
            ROOT, "app", "src", "main", "java", "com", "pyassist", "ui", "settings", "ModelRoutingScreen.kt"))
        self.assertIn("ModelRoutingConfig.setOverride", screen)
        self.assertNotIn("routing.json.tmp", screen)
        py_routing = _read(os.path.join(
            ROOT, "app", "src", "main", "python", "pyext", "routing.py"))
        self.assertIn("fcntl.flock", py_routing)
        self.assertNotIn('tmp = path + ".tmp"', py_routing)

    def test_registry_covers_workspace_domains_and_prefs(self):
        src = _read(REGISTRY)
        for rel in (
            "mcp_servers.json", "routing.json", "agent_playbook.json",
            "services", "panels", "shared", "plugins", "artifacts/outbox",
            "checkpoints", "workspace_root.json", "shared_prefs",
        ):
            self.assertIn(rel, src, "StateRegistry 缺工作区/临时域 %s" % rel)


if __name__ == "__main__":
    unittest.main()
