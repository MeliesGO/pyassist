# run_eval.py —— 意图解析评测台（P2 评测回归）：对 intent_cases.json 逐条过真实 LLM，输出准确率。
# 用法：python3 run_eval.py [--ollama]     （默认 MiMo 云端，Key 取 local.properties 的 mimo.default.api.key）
# 注意：每条用例都是一次真实 LLM 调用（有网络耗时与 token 消耗），不要当单元测试跑。
import json
import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "../../app/src/main/python"))

from pyext import mimo_llm, ollama_llm


def load_key():
    """从 local.properties 读内置 Key（源码不含明文，评测台与 App 同源）。"""
    props_path = os.path.join(os.path.dirname(__file__), "../../local.properties")
    try:
        with open(props_path, encoding="utf-8") as f:
            for line in f:
                if line.startswith("mimo.default.api.key="):
                    return line.split("=", 1)[1].strip()
    except FileNotFoundError:
        pass
    return None


def main():
    use_ollama = "--ollama" in sys.argv
    cases_path = os.path.join(os.path.dirname(__file__), "intent_cases.json")
    with open(cases_path, encoding="utf-8") as f:
        cases = json.load(f)

    api_key = load_key()
    if not use_ollama and not api_key:
        print("未找到 local.properties 的 mimo.default.api.key"); sys.exit(2)

    scripts = [{"id": 31, "name": "每日一句"}, {"id": 1, "name": "每日天气播报"}]
    ok = 0
    fails = []
    for c in cases:
        q = c["q"]
        if use_ollama:
            r = ollama_llm.parse_intent(q, scripts)
        else:
            r = mimo_llm.parse_intent(q, scripts, api_key=api_key)
        got = r.get("intent")
        hit = got == c["expect_intent"]
        ok += hit
        mark = "✓" if hit else "✗"
        print(f"{mark} [{c['expect_intent']:<17}→{got:<17}] {q}")
        if not hit:
            fails.append((q, c["expect_intent"], got))
    total = len(cases)
    print(f"\n意图准确率：{ok}/{total} = {ok * 100 // total}%")
    if fails:
        print("失败用例：")
        for q, e, g in fails:
            print(f"  {q}：期望 {e}，实得 {g}")
    sys.exit(0 if not fails else 1)


main()
