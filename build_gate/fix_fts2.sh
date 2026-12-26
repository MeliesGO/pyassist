#!/system/bin/sh
cd /data/data/com.pyassist/files
n=0
while read f; do
  if [ ! -d "$f" ]; then
    mkdir -p "$f"
    n=$((n+1))
  fi
done < tmp_fts/dirs.txt
echo "recreated empty: $n"
