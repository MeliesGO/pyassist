import sqlite3
conn = sqlite3.connect('/tmp/pyassist.db')
r = conn.execute("SELECT id FROM scripts WHERE name='restore_reflection'").fetchone()
print("script:", r)
if r:
    run = conn.execute("SELECT status, substr(output,-300) FROM run_logs WHERE scriptId=? ORDER BY id DESC LIMIT 1", (r[0],)).fetchone()
    print("run:", run)
