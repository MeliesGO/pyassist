#!/system/bin/sh
cd /data/data/com.pyassist/files
n=0
for d in zvec_vdb/*/; do
  nested="${d}fts.2.rocksdb/fts.2.rocksdb"
  if [ -d "$nested" ]; then
    cp -r "$nested"/. "${d}fts.2.rocksdb/"
    n=$((n+1))
  fi
done
echo "unnested: $n"
rm -rf fts_quarantine tmp_fts
