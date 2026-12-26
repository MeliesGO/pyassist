#!/system/bin/sh
cd /data/data/com.pyassist/files
echo "=== dir0 递归 ==="
find zvec_vdb/0 | head -30
echo "=== dir0 fts 相关 ==="
ls -la zvec_vdb/0/ | grep -i fts
echo "=== 顶层 ==="
ls zvec_vdb/ | head -10
