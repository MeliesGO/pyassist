// zvec_jni.cpp —— zvec C API 的 JNI 封装（PyAssist 向量库引擎层）。
// 设计：schema 原生内建（pk/space/kind/content/meta/hits/updated_at + 256 维 FP32 HNSW cosine +
// content 挂 ngram FTS），Kotlin 侧只面对 open/upsert/query/delete 四个语义操作。
// 第三方库：zvec v0.7.0（Apache-2.0，https://github.com/alibaba/zvec），预编译库见 jniLibs/。
#include <jni.h>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>
#include <sys/stat.h>
#include <dirent.h>
#include <unistd.h>
#include "zvec/c_api.h"

namespace {

constexpr int kDefaultDim = 256;  // 主库维度（与 pyext/memdb 哈希嵌入同维，迁移免重嵌）；语义库维度由 nativeOpen 传入

std::string g_last_error;  // 线程不敏感：Kotlin 侧全局锁串行调用，单错误串够用

void remember_error(const char *ctx, zvec_error_code_t e) {
  char *msg = nullptr;
  zvec_get_last_error(&msg);
  char buf[512];
  snprintf(buf, sizeof buf, "%s: %d - %s", ctx, e, msg ? msg : "?");
  g_last_error = buf;
  if (msg) zvec_free(msg);
}

void throw_runtime(JNIEnv *env, const std::string &msg) {
  env->ThrowNew(env->FindClass("java/lang/RuntimeException"), msg.c_str());
}

// 固定 schema：open 时若无 collection 则按此创建
zvec_collection_t *create_collection(const char *path, int dim) {
  zvec_collection_schema_t *schema = zvec_collection_schema_create("pyassist_vdb");

  zvec_index_params_t *invert = zvec_index_params_create(ZVEC_INDEX_TYPE_INVERT);
  zvec_index_params_set_invert_params(invert, true, false);

  zvec_index_params_t *hnsw = zvec_index_params_create(ZVEC_INDEX_TYPE_HNSW);
  zvec_index_params_set_metric_type(hnsw, ZVEC_METRIC_TYPE_COSINE);
  zvec_index_params_set_hnsw_params(hnsw, 16, 200);

  zvec_index_params_t *fts = zvec_index_params_create(ZVEC_INDEX_TYPE_FTS);
  zvec_index_params_set_fts_params(fts, "ngram", nullptr, "");  // 中文按字二元切分

  auto add = [&](const char *name, zvec_data_type_t type, bool nullable, int dim,
                 zvec_index_params_t *idx) {
    zvec_field_schema_t *f = zvec_field_schema_create(name, type, nullable, dim);
    if (idx) zvec_field_schema_set_index_params(f, idx);
    return zvec_collection_schema_add_field(schema, f);
  };

  zvec_error_code_t e = ZVEC_OK;
  // pk 同时作为 doc 主键与标量字段（fetch/filter 用）
  e = add("pk", ZVEC_DATA_TYPE_STRING, false, 0, invert);
  if (e == ZVEC_OK) e = add("space", ZVEC_DATA_TYPE_STRING, false, 0, invert);
  if (e == ZVEC_OK) e = add("kind", ZVEC_DATA_TYPE_STRING, false, 0, invert);
  if (e == ZVEC_OK) e = add("content", ZVEC_DATA_TYPE_STRING, true, 0, fts);
  if (e == ZVEC_OK) e = add("meta", ZVEC_DATA_TYPE_STRING, true, 0, nullptr);
  if (e == ZVEC_OK) e = add("hits", ZVEC_DATA_TYPE_INT64, true, 0, nullptr);
  if (e == ZVEC_OK) e = add("updated_at", ZVEC_DATA_TYPE_INT64, true, 0, nullptr);
  if (e == ZVEC_OK) e = add("embedding", ZVEC_DATA_TYPE_VECTOR_FP32, false, dim, hnsw);

  zvec_index_params_destroy(invert);
  zvec_index_params_destroy(hnsw);
  zvec_index_params_destroy(fts);

  if (e != ZVEC_OK) {
    zvec_collection_schema_destroy(schema);
    remember_error("schema", e);
    return nullptr;
  }

  zvec_collection_options_t *opts = zvec_collection_options_create();
  zvec_collection_t *coll = nullptr;
  e = zvec_collection_create_and_open(path, schema, opts, &coll);
  zvec_collection_options_destroy(opts);
  zvec_collection_schema_destroy(schema);
  if (e != ZVEC_OK) {
    remember_error("create_and_open", e);
    return nullptr;
  }
  return coll;
}

// JSON 字符串转义（引号/反斜杠/控制字符）
void json_escape(std::string &out, const char *s, size_t n) {
  for (size_t i = 0; i < n; ++i) {
    unsigned char c = (unsigned char)s[i];
    switch (c) {
      case '"': out += "\\\""; break;
      case '\\': out += "\\\\"; break;
      case '\n': out += "\\n"; break;
      case '\r': out += "\\r"; break;
      case '\t': out += "\\t"; break;
      default:
        if (c < 0x20) {
          char b[8];
          snprintf(b, sizeof b, "\\u%04x", c);
          out += b;
        } else {
          out += (char)c;
        }
    }
  }
}

void json_field_str(std::string &out, const zvec_doc_t *doc, const char *name) {
  const void *v = nullptr;
  size_t n = 0;
  out += '"';
  out += name;
  out += "\":\"";
  if (zvec_doc_get_field_value_pointer(doc, name, ZVEC_DATA_TYPE_STRING, &v, &n) == ZVEC_OK && v) {
    // STRING pointer 形态保证 null 结尾；n 为含尾零长度时按 strlen 截
    size_t len = strnlen((const char *)v, n);
    json_escape(out, (const char *)v, len);
  }
  out += "\",";
}

void json_field_i64(std::string &out, const zvec_doc_t *doc, const char *name) {
  int64_t val = 0;
  out += '"';
  out += name;
  out += "\":";
  if (zvec_doc_get_field_value_basic(doc, name, ZVEC_DATA_TYPE_INT64, &val, sizeof val) == ZVEC_OK) {
    out += std::to_string(val);
  } else {
    out += "0";
  }
}

// 目录是否为真·空目录（只含 . / ..）；残留空目录判定用，含任何条目即 false
bool is_empty_dir(const char *path) {
  DIR *d = opendir(path);
  if (!d) return false;
  bool empty = true;
  while (dirent *ent = readdir(d)) {
    if (strcmp(ent->d_name, ".") != 0 && strcmp(ent->d_name, "..") != 0) {
      empty = false;
      break;
    }
  }
  closedir(d);
  return empty;
}

}  // namespace

extern "C" {

JNIEXPORT jstring JNICALL Java_com_pyassist_engine_zvec_ZvecEngine_nativeVersion(
    JNIEnv *env, jclass) {
  return env->NewStringUTF(zvec_get_version());
}

JNIEXPORT jlong JNICALL Java_com_pyassist_engine_zvec_ZvecEngine_nativeOpen(
    JNIEnv *env, jclass, jstring path, jint dim) {
  const char *p = env->GetStringUTFChars(path, nullptr);
  // 存在性先行（2026-09-14 事故修复）：zvec 的 create_and_open 要求路径**不存在**，
  // 旧实现"open 失败就回退 create"会把 open 的真实错误（如跨进程写锁）掩盖成
  // "path validate failed: path exists"。现在：路径在 → 只 open，失败直报原始错误；
  // 路径不在 → create_and_open。空目录特例：残留空目录让 open 永远失败，删掉后按新建。
  struct stat st;
  bool exists = (::stat(p, &st) == 0);
  zvec_collection_t *coll = nullptr;
  if (exists) {
    zvec_collection_options_t *opts = zvec_collection_options_create();
    zvec_error_code_t e = zvec_collection_open(p, opts, &coll);
    zvec_collection_options_destroy(opts);
    if (e != ZVEC_OK) {
      remember_error("open", e);
      if (S_ISDIR(st.st_mode) && is_empty_dir(p)) {
        ::rmdir(p);  // 空残留目录：create 也拒收已存在路径，先删再建
        zvec_clear_error();
        g_last_error.clear();
        coll = create_collection(p, dim > 0 ? dim : kDefaultDim);
      }
    }
  } else {
    coll = create_collection(p, dim > 0 ? dim : kDefaultDim);
  }
  env->ReleaseStringUTFChars(path, p);
  if (!coll) {
    throw_runtime(env, "zvec open failed: " + g_last_error);
    return 0;
  }
  return (jlong)(uintptr_t)coll;
}

JNIEXPORT void JNICALL Java_com_pyassist_engine_zvec_ZvecEngine_nativeClose(
    JNIEnv *, jclass, jlong handle) {
  // 注意：用 close（释放句柄保数据），destroy 是删除整个 collection
  auto *coll = reinterpret_cast<zvec_collection_t *>((uintptr_t)handle);
  if (coll) zvec_collection_close(coll);
}

JNIEXPORT void JNICALL Java_com_pyassist_engine_zvec_ZvecEngine_nativeFlush(
    JNIEnv *, jclass, jlong handle) {
  auto *coll = reinterpret_cast<zvec_collection_t *>((uintptr_t)handle);
  if (coll) zvec_collection_flush(coll);
}

JNIEXPORT jboolean JNICALL Java_com_pyassist_engine_zvec_ZvecEngine_nativeUpsert(
    JNIEnv *env, jclass, jlong handle, jstring pk, jstring space, jstring kind,
    jstring content, jstring meta, jlong hits, jlong updated_at, jfloatArray vec,
    jboolean flush) {
  auto *coll = reinterpret_cast<zvec_collection_t *>((uintptr_t)handle);
  if (!coll) return JNI_FALSE;
  const jsize vlen = env->GetArrayLength(vec);  // 维度由 Kotlin 侧按 collection 校验；这里按实际长度透传

  const char *s_pk = env->GetStringUTFChars(pk, nullptr);
  const char *s_space = env->GetStringUTFChars(space, nullptr);
  const char *s_kind = env->GetStringUTFChars(kind, nullptr);
  const char *s_content = content ? env->GetStringUTFChars(content, nullptr) : nullptr;
  const char *s_meta = meta ? env->GetStringUTFChars(meta, nullptr) : nullptr;
  jfloat *v = env->GetFloatArrayElements(vec, nullptr);

  zvec_doc_t *doc = zvec_doc_create();
  zvec_doc_set_pk(doc, s_pk);
  zvec_doc_add_field_by_value(doc, "pk", ZVEC_DATA_TYPE_STRING, s_pk, strlen(s_pk));
  zvec_doc_add_field_by_value(doc, "space", ZVEC_DATA_TYPE_STRING, s_space, strlen(s_space));
  zvec_doc_add_field_by_value(doc, "kind", ZVEC_DATA_TYPE_STRING, s_kind, strlen(s_kind));
  if (s_content) zvec_doc_add_field_by_value(doc, "content", ZVEC_DATA_TYPE_STRING, s_content, strlen(s_content));
  if (s_meta) zvec_doc_add_field_by_value(doc, "meta", ZVEC_DATA_TYPE_STRING, s_meta, strlen(s_meta));
  int64_t h = hits, ua = updated_at;
  zvec_doc_add_field_by_value(doc, "hits", ZVEC_DATA_TYPE_INT64, &h, sizeof h);
  zvec_doc_add_field_by_value(doc, "updated_at", ZVEC_DATA_TYPE_INT64, &ua, sizeof ua);
  zvec_doc_add_field_by_value(doc, "embedding", ZVEC_DATA_TYPE_VECTOR_FP32, v, vlen * sizeof(float));

  size_t ok = 0, bad = 0;
  zvec_error_code_t e = zvec_collection_upsert(coll, (const zvec_doc_t **)&doc, 1, &ok, &bad);
  // 记忆库写入低频默认即时落盘；批量导入（迁移）传 flush=false，由调用方收尾统一 nativeFlush
  if (e == ZVEC_OK && flush) zvec_collection_flush(coll);

  zvec_doc_destroy(doc);
  env->ReleaseStringUTFChars(pk, s_pk);
  env->ReleaseStringUTFChars(space, s_space);
  env->ReleaseStringUTFChars(kind, s_kind);
  if (s_content) env->ReleaseStringUTFChars(content, s_content);
  if (s_meta) env->ReleaseStringUTFChars(meta, s_meta);
  env->ReleaseFloatArrayElements(vec, v, JNI_ABORT);

  if (e != ZVEC_OK || bad > 0) {
    remember_error("upsert", e != ZVEC_OK ? e : ZVEC_ERROR_INTERNAL_ERROR);
    throw_runtime(env, "zvec upsert failed: " + g_last_error);
    return JNI_FALSE;
  }
  return JNI_TRUE;
}

JNIEXPORT jstring JNICALL Java_com_pyassist_engine_zvec_ZvecEngine_nativeQuery(
    JNIEnv *env, jclass, jlong handle, jfloatArray vec, jstring fts_text,
    jstring filter, jint topk) {
  auto *coll = reinterpret_cast<zvec_collection_t *>((uintptr_t)handle);
  if (!coll) return nullptr;

  zvec_vector_query_t *q = zvec_vector_query_create();
  jfloat *v = nullptr;
  const char *s_fts = nullptr;
  const char *s_filter = nullptr;
  zvec_fts_t *fts = nullptr;

  if (vec) {
    const jsize qlen = env->GetArrayLength(vec);
    zvec_vector_query_set_field_name(q, "embedding");
    v = env->GetFloatArrayElements(vec, nullptr);
    zvec_vector_query_set_query_vector(q, v, qlen * sizeof(float));
  }
  if (fts_text) {
    s_fts = env->GetStringUTFChars(fts_text, nullptr);
    if (!vec) zvec_vector_query_set_field_name(q, "content");
    fts = zvec_fts_create();
    zvec_fts_set_query_string(fts, s_fts);
    zvec_vector_query_set_fts(q, fts);
  }
  if (filter) {
    s_filter = env->GetStringUTFChars(filter, nullptr);
    zvec_vector_query_set_filter(q, s_filter);
  }
  zvec_vector_query_set_topk(q, topk > 0 ? topk : 5);

  zvec_doc_t **res = nullptr;
  size_t cnt = 0;
  zvec_error_code_t e = zvec_collection_query(coll, q, &res, &cnt);

  std::string out = "[";
  if (e == ZVEC_OK) {
    for (size_t i = 0; i < cnt; ++i) {
      const zvec_doc_t *d = res[i];
      if (i) out += ",";
      out += "{";
      const char *pk = zvec_doc_get_pk_copy(d);
      out += "\"pk\":\"";
      if (pk) json_escape(out, pk, strlen(pk));
      out += "\",";
      if (pk) zvec_free((void *)pk);
      char score[32];
      snprintf(score, sizeof score, "%.4f", zvec_doc_get_score(d));
      out += "\"score\":";
      out += score;
      out += ",";
      json_field_str(out, d, "space");
      json_field_str(out, d, "kind");
      json_field_str(out, d, "content");
      json_field_str(out, d, "meta");
      json_field_i64(out, d, "hits");
      out += ",";
      json_field_i64(out, d, "updated_at");
      out += "}";
    }
  }
  out += "]";

  if (res) zvec_docs_free(res, cnt);
  zvec_vector_query_destroy(q);
  if (fts) zvec_fts_destroy(fts);
  if (v) env->ReleaseFloatArrayElements(vec, v, JNI_ABORT);
  if (s_fts) env->ReleaseStringUTFChars(fts_text, s_fts);
  if (s_filter) env->ReleaseStringUTFChars(filter, s_filter);

  if (e != ZVEC_OK) {
    remember_error("query", e);
    throw_runtime(env, "zvec query failed: " + g_last_error);
    return nullptr;
  }
  return env->NewStringUTF(out.c_str());
}

JNIEXPORT jint JNICALL Java_com_pyassist_engine_zvec_ZvecEngine_nativeDeleteByPk(
    JNIEnv *env, jclass, jlong handle, jobjectArray pks) {
  auto *coll = reinterpret_cast<zvec_collection_t *>((uintptr_t)handle);
  if (!coll) return -1;
  jsize n = env->GetArrayLength(pks);
  std::vector<std::string> holder(n);
  std::vector<const char *> ptrs(n);
  for (jsize i = 0; i < n; ++i) {
    auto s = (jstring)env->GetObjectArrayElement(pks, i);
    const char *c = env->GetStringUTFChars(s, nullptr);
    holder[i] = c;
    ptrs[i] = holder[i].c_str();
    env->ReleaseStringUTFChars(s, c);
    env->DeleteLocalRef(s);
  }
  size_t ok = 0, bad = 0;
  zvec_error_code_t e = zvec_collection_delete(coll, ptrs.data(), (size_t)n, &ok, &bad);
  if (e == ZVEC_OK) zvec_collection_flush(coll);
  if (e != ZVEC_OK) {
    remember_error("delete", e);
    throw_runtime(env, "zvec delete failed: " + g_last_error);
    return -1;
  }
  return (jint)ok;
}

JNIEXPORT jlong JNICALL Java_com_pyassist_engine_zvec_ZvecEngine_nativeDocCount(
    JNIEnv *env, jclass, jlong handle) {
  auto *coll = reinterpret_cast<zvec_collection_t *>((uintptr_t)handle);
  if (!coll) return -1;
  zvec_collection_stats_t *stats = nullptr;
  zvec_error_code_t e = zvec_collection_get_stats(coll, &stats);
  if (e != ZVEC_OK) {
    remember_error("stats", e);
    throw_runtime(env, "zvec stats failed: " + g_last_error);
    return -1;
  }
  jlong cnt = (jlong)zvec_collection_stats_get_doc_count(stats);
  zvec_collection_stats_destroy(stats);
  return cnt;
}

// 全表遍历 + space 过滤（管理界面列表用；快照迭代器，上限防内存膨胀）
// 泄漏修复（P0 止血）：迭代器契约每条 doc 须 zvec_doc_destroy 释放（c_api.h:3886），
// 旧实现漏释放且默认 include_vector=true——每条泄漏一整条 FP32 向量+正文；扫描用不到向量，关掉。
JNIEXPORT jstring JNICALL Java_com_pyassist_engine_zvec_ZvecEngine_nativeScan(
    JNIEnv *env, jclass, jlong handle, jstring space, jint max_results) {
  auto *coll = reinterpret_cast<zvec_collection_t *>((uintptr_t)handle);
  if (!coll) return nullptr;
  const char *s_space = space ? env->GetStringUTFChars(space, nullptr) : nullptr;

  zvec_iterator_options_t *opts = zvec_iterator_options_create();
  if (opts) zvec_iterator_options_set_include_vector(opts, false);
  zvec_doc_iterator_t *iter = nullptr;
  zvec_error_code_t e = zvec_collection_create_iterator(coll, opts, &iter);
  if (opts) zvec_iterator_options_destroy(opts);
  if (e != ZVEC_OK) {
    if (s_space) env->ReleaseStringUTFChars(space, s_space);
    remember_error("create_iterator", e);
    throw_runtime(env, "zvec scan failed: " + g_last_error);
    return nullptr;
  }

  std::string out = "[";
  int emitted = 0;
  bool first = true;
  int cap = max_results > 0 ? max_results : 5000;
  while (emitted < cap) {
    zvec_doc_t *doc = nullptr;
    e = zvec_doc_iterator_next(iter, &doc);
    if (e != ZVEC_OK || !doc) break;  // 迭代结束（非错误码语义：doc=null 即到尾）
    // space 过滤（客户端侧；迭代器无过滤能力）
    if (s_space) {
      const void *v = nullptr;
      size_t n = 0;
      size_t want = strlen(s_space);
      bool match = zvec_doc_get_field_value_pointer(doc, "space", ZVEC_DATA_TYPE_STRING, &v, &n) == ZVEC_OK &&
                   v && strnlen((const char *)v, n) == want && memcmp(v, s_space, want) == 0;
      if (!match) {
        zvec_doc_destroy(doc);
        continue;
      }
    }
    if (!first) out += ",";
    first = false;
    out += "{";
    const char *pk = zvec_doc_get_pk_copy(doc);
    out += "\"pk\":\"";
    if (pk) json_escape(out, pk, strlen(pk));
    out += "\",";
    if (pk) zvec_free((void *)pk);
    json_field_str(out, doc, "space");
    json_field_str(out, doc, "kind");
    json_field_str(out, doc, "content");
    json_field_str(out, doc, "meta");
    json_field_i64(out, doc, "hits");
    out += ",";
    json_field_i64(out, doc, "updated_at");
    out += "}";
    zvec_doc_destroy(doc);
    emitted++;
  }
  out += "]";
  zvec_doc_iterator_close(iter);
  if (s_space) env->ReleaseStringUTFChars(space, s_space);
  return env->NewStringUTF(out.c_str());
}

// 迁移专用（S1 zvec→SQLite 收编）：按 skip/limit 分页导出，每行带 embedding 向量。
// 分页=迭代器从头 skip 条再取 limit 条（单次字符串体积受控，防大库内存爆；本函数随 zvec 摘除）。
JNIEXPORT jstring JNICALL Java_com_pyassist_engine_zvec_ZvecEngine_nativeDump(
    JNIEnv *env, jclass, jlong handle, jint skip, jint max_results) {
  auto *coll = reinterpret_cast<zvec_collection_t *>((uintptr_t)handle);
  if (!coll) return nullptr;

  zvec_iterator_options_t *opts = zvec_iterator_options_create();
  if (opts) zvec_iterator_options_set_include_vector(opts, true);
  zvec_doc_iterator_t *iter = nullptr;
  zvec_error_code_t e = zvec_collection_create_iterator(coll, opts, &iter);
  if (opts) zvec_iterator_options_destroy(opts);
  if (e != ZVEC_OK) {
    remember_error("create_iterator", e);
    throw_runtime(env, "zvec dump failed: " + g_last_error);
    return nullptr;
  }

  int passed = 0;
  while (passed < skip) {
    zvec_doc_t *doc = nullptr;
    e = zvec_doc_iterator_next(iter, &doc);
    if (e != ZVEC_OK || !doc) break;
    zvec_doc_destroy(doc);
    passed++;
  }

  std::string out = "[";
  int emitted = 0;
  bool first = true;
  int cap = max_results > 0 ? max_results : 500;
  while (emitted < cap) {
    zvec_doc_t *doc = nullptr;
    e = zvec_doc_iterator_next(iter, &doc);
    if (e != ZVEC_OK || !doc) break;
    if (!first) out += ",";
    first = false;
    out += "{";
    const char *pk = zvec_doc_get_pk_copy(doc);
    out += "\"pk\":\"";
    if (pk) json_escape(out, pk, strlen(pk));
    out += "\",";
    if (pk) zvec_free((void *)pk);
    json_field_str(out, doc, "space");
    json_field_str(out, doc, "kind");
    json_field_str(out, doc, "content");
    json_field_str(out, doc, "meta");
    json_field_i64(out, doc, "hits");
    out += ",";
    json_field_i64(out, doc, "updated_at");
    out += ",";
    const void *vp = nullptr;
    size_t vn = 0;
    out += "\"vec\":[";
    if (zvec_doc_get_field_value_pointer(doc, "embedding", ZVEC_DATA_TYPE_VECTOR_FP32, &vp, &vn) == ZVEC_OK && vp) {
      const float *fv = (const float *)vp;
      size_t fn = vn / sizeof(float);
      char num[32];
      for (size_t i = 0; i < fn; ++i) {
        if (i) out += ",";
        snprintf(num, sizeof num, "%.6g", fv[i]);
        out += num;
      }
    }
    out += "]}";
    zvec_doc_destroy(doc);
    emitted++;
  }
  out += "]";
  zvec_doc_iterator_close(iter);
  return env->NewStringUTF(out.c_str());
}

}  // extern "C"
