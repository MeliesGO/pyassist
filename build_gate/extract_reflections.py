import sqlite3, json, re
conn = sqlite3.connect('/tmp/pyassist.db')
rows = conn.execute("""
SELECT id, startedAt, output FROM run_logs 
WHERE triggerType='REFLECTION' AND status='SUCCESS' AND output LIKE '%反思%'
ORDER BY id DESC LIMIT 30""").fetchall()
out = []
for r in rows:
    out_text = r[2] or ''
    # 反思报告 = vdb_save 的正文/最终 say——从输出提取最后的 say 段
    says = re.findall(r'"content":\s*"([^"]{50,600})"', out_text)
    if says:
        out.append({"log_id": r[0], "ts": r[1], "text": says[-1][:400]})
print(json.dumps({"count": len(out)}, ensure_ascii=False))
with open("build_gate/reflection_history.json", "w", encoding="utf-8") as f:
    json.dump(out, f, ensure_ascii=False, indent=1)
