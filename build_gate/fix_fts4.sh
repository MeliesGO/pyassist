#!/system/bin/sh
cd /data/data/com.pyassist/files
# 撤销我对 dir0 的替换：拷贝体删除，原始损坏 FTS 放回
rm -rf "zvec_vdb/0/fts.2.rocksdb"
mv "fts_quarantine/zvec_vdb_0_fts.2.rocksdb" "zvec_vdb/0/fts.2.rocksdb"
echo "restored original dir0 fts"
ls zvec_vdb/0/ | grep -c fts
