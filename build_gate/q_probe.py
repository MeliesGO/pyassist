import sqlite3
conn = sqlite3.connect('/tmp/pyassist.db')
print("── scripts (probe/gate) ──")
for r in conn.execute("SELECT id, name FROM scripts WHERE name LIKE '%probe%' OR name LIKE '%gate%' OR name LIKE '%verify%'"):
    print(r)
print("── last 10 runs ──")
for r in conn.execute("SELECT id, scriptId, triggerType, status, startedAt FROM run_logs ORDER BY id DESC LIMIT 10"):
    print(r)
import time
print("now_ms:", int(time.time()*1000))
