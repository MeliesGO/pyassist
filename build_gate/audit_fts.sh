#!/system/bin/sh
cd /data/data/com.pyassist/files
for d in zvec_vdb/*/; do
  seg=$(basename "$d")
  f="$d/fts.2.rocksdb"
  if [ -d "$f" ]; then
    if [ -f "$f/CURRENT" ]; then
      echo "$seg OK"
    elif [ -d "$f/fts.2.rocksdb" ]; then
      if [ -f "$f/fts.2.rocksdb/CURRENT" ]; then
        echo "$seg NESTED_VALID"
      else
        echo "$seg NESTED_BROKEN"
      fi
    else
      echo "$seg EMPTY_OR_BROKEN"
    fi
  else
    echo "$seg MISSING"
  fi
done
