# run_codegen_eval.py —— 脚本生成评测台（稳定性方案 E8）：对 codegen_cases.json 逐条过真实 LLM，
# 静态指标判定（不执行脚本）：JSON 解析通过 / 语法编译 / codecheck 静态校验 / trigger 类型与 cron 正确。
# 用法：python3 run_codegen_eval.py [--model MODEL] [--base-url URL] [--repeats N]
#   默认 MiMo 云端（Key 取 local.properties）；--base-url/--model 走 OpenAI 兼容端点（E7）。
# 注意：每条用例都是一次真实 LLM 调用（token 消耗），不要当单元测试跑。
import argparse
import json
import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "../../app/src/main/python"))

from pyext import codegen, codecheck


def load_key():
    props_path = os.path.join(os.path.dirname(__file__), "../../local.properties")
    try:
        with open(props_path, encoding="utf-8") as f:
            for line in f:
                if line.startswith("mimo.default.api.key="):
                    return line.split("=", 1)[1].strip()
    except FileNotFoundError:
        pass
    return None


def judge(case, r):
    """单例判定：返回 (指标 dict, 失败原因列表)。"""
    m = {"format": False, "syntax": False, "static": False, "trigger": False}
    fails = []
    if r.get("error"):
        fails.append("生成失败: " + r["error"])
        return m, fails
    m["format"] = True
    code = r.get("code") or ""
    try:
        compile(code, r.get("name") or "case", "exec")
        m["syntax"] = True
    except SyntaxError as e:
        fails.append(f"语法错误 第{e.lineno}行")
    errs = codecheck.validate(code)
    if errs:
        fails.append("静态校验: " + "；".join(errs[:2]))
    else:
        m["static"] = True
    trig = r.get("trigger") or {}
    ttype = trig.get("type") or "none"
    if ttype == case.get("expect_trigger", "none"):
        ok = True
        if case.get("expect_cron"):
            ok = trig.get("cron") == case["expect_cron"]
        m["trigger"] = ok
        if not ok:
            fails.append(f"cron 不符: 期望 {case['expect_cron']} 实得 {trig.get('cron')}")
    else:
        fails.append(f"trigger 期望 {case.get('expect_trigger','none')} 实得 {ttype}")
    return m, fails


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", default=None)
    ap.add_argument("--base-url", dest="base_url", default=None)
    ap.add_argument("--repeats", type=int, default=1)
    args = ap.parse_args()

    cases_path = os.path.join(os.path.dirname(__file__), "codegen_cases.json")
    with open(cases_path, encoding="utf-8") as f:
        cases = json.load(f)
    api_key = load_key()

    totals = {"format": 0, "syntax": 0, "static": 0, "trigger": 0, "all": 0}
    runs = 0
    all_fails = []
    for rep in range(args.repeats):
        print(f"\n── 第 {rep + 1}/{args.repeats} 轮 ──")
        for c in cases:
            r = codegen.generate_script(
                c["q"], provider="mimo", api_key=api_key,
                openai_base_url=args.base_url, openai_model=args.model,
            )
            m, fails = judge(c, r)
            runs += 1
            for k in totals:
                if m.get(k):
                    totals[k] += 1
            passed = all(m.values())
            if passed:
                totals["all"] += 1
            mark = "✅" if passed else "❌"
            print(f"{mark} [{c['q'][:24]}] cron={ (r.get('trigger') or {}).get('cron','-') }")
            for f_ in fails:
                print(f"     · {f_}")
            if fails:
                all_fails.append((rep, c["q"], fails))

    n = max(1, runs)
    print(f"\n══ 基线（{runs} 次生成）══")
    print(f"  JSON/格式通过 : {totals['format']}/{n} = {totals['format'] * 100 // n}%")
    print(f"  语法编译通过  : {totals['syntax']}/{n} = {totals['syntax'] * 100 // n}%")
    print(f"  静态校验通过  : {totals['static']}/{n} = {totals['static'] * 100 // n}%")
    print(f"  trigger 正确  : {totals['trigger']}/{n} = {totals['trigger'] * 100 // n}%")
    print(f"  全指标通过    : {totals['all']}/{n} = {totals['all'] * 100 // n}%")
    sys.exit(0)


if __name__ == "__main__":
    main()
