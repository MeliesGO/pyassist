# test_voice_skill_gate.py —— 语音链路技能拦截加固的源码级契约守卫（评审 B3/B4 + B1 停止词，P1 批 2）。
# B3：触发词子串匹配前必过否定/疑问过滤（「我不要打卡了」不得命中「打卡」技能）——纯逻辑在
# SkillTriggerMatch（app/src/test 有 JVM 单测），这里钉 dispatcher 确实委托它。
# B4：技能拦截必须在本地快速意图之前（用户显式建的技能优先于内置「电量/几点」快速意图）；
# 触发词恰好等于本地词的技能因此改变既有行为（有意为之，本文件钉死顺序）。
# B1：本地停止词表扩充常见说法（停掉/别跑了/停止任务/取消任务），仍走本地快速停止不绕道 agent。
# Kotlin 实现 host 跑不了 Android，仿 test_headless_agent_config.py 做源码级契约断言，漂移即红。
import os
import unittest

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
DISPATCHER = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                          "trigger", "voice", "VoiceCommandDispatcher.kt")
MATCHER = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                       "trigger", "voice", "SkillTriggerMatch.kt")


def _read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


def _dispatch_internal_body(src):
    start = src.index("private suspend fun dispatchInternal")
    end = src.index("private suspend fun collectActions", start)
    return src[start:end]


class TestNegationFilterWired(unittest.TestCase):
    """B3：dispatcher 的触发词匹配必须委托 SkillTriggerMatch（否定过滤单点维护）。"""

    def test_dispatcher_delegates_to_matcher(self):
        src = _read(DISPATCHER)
        self.assertIn("SkillTriggerMatch.pick(skillDao.getEnabled(), command)", src,
                      "matchSkillTrigger 必须委托 SkillTriggerMatch.pick（否定过滤才生效）")

    def test_matcher_has_block_markers(self):
        src = _read(MATCHER)
        self.assertIn("BLOCK_MARKERS", src)
        for w in ("不要", "别", "不用", "取消", "为什么", "怎么"):
            self.assertIn('"%s"' % w, src, "否定/疑问过滤词表缺 %s" % w)
        self.assertIn("if (isBlocked(command)) return null", src, "过滤必须在匹配之前短路")


class TestSkillBeforeLocalIntent(unittest.TestCase):
    """B4：dispatchInternal 内技能拦截先于本地快速意图（顺序漂移即红）。"""

    def test_skill_gate_precedes_local_intent(self):
        body = _dispatch_internal_body(_read(DISPATCHER))
        i_skill = body.index("matchSkillTrigger(command)")
        i_local = body.index("matchLocalIntent(command)")
        self.assertLess(i_skill, i_local,
                        "技能拦截必须在本地快速意图之前（触发词为「电量/几点」的技能不再被遮蔽）")


class TestLocalStopWords(unittest.TestCase):
    """B1：本地停止词表扩充常见说法（仍整词匹配、本地快速停止）。"""

    def test_stop_words_cover_common_phrases(self):
        src = _read(DISPATCHER)
        self.assertIn("LOCAL_STOP_WORDS", src)
        for w in ("停止", "停掉", "停一下", "别说了", "别做了", "闭嘴", "stop",
                  "别跑了", "停止任务", "取消任务", "停下", "别干了"):
            self.assertIn('"%s"' % w, src, "本地停止词表缺 %s" % w)

    def test_local_intent_uses_stop_word_list(self):
        src = _read(DISPATCHER)
        self.assertIn("if (cmd in LOCAL_STOP_WORDS)", src,
                      "matchLocalIntent 停止分支必须走 LOCAL_STOP_WORDS 词表")
        self.assertIn("executionBus.stopAllRunning()", src, "本地停止语义=stopAllRunning 不变")


if __name__ == "__main__":
    unittest.main()
