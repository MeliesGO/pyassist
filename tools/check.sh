#!/usr/bin/env bash
# check.sh —— 核心链路一键回归（docs/核心链路加固方案.md）：
# ① Python host 测试（pyext 纯逻辑 + mock HTTP，无需 Android 环境）
# ② Kotlin JVM 单元测试（testDebugUnitTest）
# ③ agent 行为仿真（tools/agent_sim mock-LLM 回放，改 agent.py 主循环/网关/prompt 必过）
set -euo pipefail
cd "$(dirname "$0")/.."

echo "== [1/3] Python host tests =="
python3 -m unittest discover -s tools/tests "$@"

echo "== [2/3] Kotlin unit tests =="
./gradlew -q :app:testDebugUnitTest

echo "== [3/3] agent 行为仿真 =="
for sim in tools/agent_sim/sim[0-9]*.py; do
  echo "--- $sim ---"
  python3 "$sim"
done

echo "== 全部通过 =="
