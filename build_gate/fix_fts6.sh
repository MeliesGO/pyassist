#!/system/bin/sh
cd /data/data/com.pyassist/files
# 找一个健康的 FTS 目录（fresh d512 的段）
SRC=""
for d in zvec_vdb_sem_d512/*/; do
  if [ -f "${d}fts.2.rocksdb/CURRENT" ]; then
    SRC="${d}fts.2.rocksdb"
    break
  fi
done
echo "src=$SRC"
if [ -z "$SRC" ]; then echo "无可用源"; exit 1; fi
n=0
for d in zvec_vdb/*/; do
  f="${d}fts.2.rocksdb"
  if [ -d "$f" ] && [ ! -f "$f/CURRENT" ]; then
    rm -rf "$f"
    cp -r "$SRC" "$f"
    n=$((n+1))
  fi
done
echo "repaired: $n"
