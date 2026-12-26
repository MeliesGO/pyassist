import sqlite3
conn = sqlite3.connect('/tmp/pyassist.db')
rows = conn.execute("SELECT id, status, startedAt, substr(output, -400) FROM run_logs WHERE output LIKE '%vdb_save%' OR output LIKE '%反思%' ORDER BY id DESC LIMIT 3").fetchall()
for r in rows:
    print('logId', r[0], r[1], r[2])
    print(r[3] or '')
