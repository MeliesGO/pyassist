#!/system/bin/sh
cd /data/data/com.pyassist/files
find zvec_vdb -type d -name "fts.2.rocksdb" > tmp_fts/dirs.txt
n=0
while read f; do
  tag=$(echo "$f" | tr '/' '_')
  mv "$f" "fts_quarantine/$tag"
  n=$((n+1))
done < tmp_fts/dirs.txt
echo "quarantined dirs: $n"
