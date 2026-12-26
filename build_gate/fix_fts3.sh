#!/system/bin/sh
cd /data/data/com.pyassist/files
n=0
while read f; do
  tag=$(echo "$f" | tr '/' '_')
  if [ -d "fts_quarantine/$tag" ]; then
    mv "fts_quarantine/$tag" "$f"
    n=$((n+1))
  fi
done < tmp_fts/dirs.txt
echo "restored: $n"
rm -rf "zvec_vdb/0/fts.2.rocksdb"
cp -r "zvec_vdb/1/fts.2.rocksdb" "zvec_vdb/0/fts.2.rocksdb"
echo "dir0 replaced from dir1: $(ls zvec_vdb/0/fts.2.rocksdb | head -1)"
