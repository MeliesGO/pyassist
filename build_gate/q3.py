import sqlite3
conn = sqlite3.connect('/tmp/pyassist.db')
print(conn.execute("SELECT id, name FROM scripts WHERE name='vdb_repair'").fetchall())
