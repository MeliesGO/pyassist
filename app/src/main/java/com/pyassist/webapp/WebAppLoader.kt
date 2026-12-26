package com.pyassist.webapp

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * WebApp 加载器：打开容器前的「依赖准备」+ 壳 HTML 组装。
 * - npm 依赖：jsdelivr +esm 构建，缓存 webpkgs/（按 name@version 版本化），离线复用；
 *   传递依赖（echarts→zrender 这类）由 WebView 侧 /npm/ 路径运行时代理回源 CDN 并落同一缓存
 * - pip 依赖：委托调用方注入的安装器（ExecutionBus.installPackage 通路），装进全局 pylibs
 * - compat=babel：额外拉 @babel/standalone（固定 7.26.4，~3MB，仅首次）
 *
 * 壳页面在虚拟域 https://webapp.local 下由 WebAppScreen 的 WebViewClient 拦截供给（file:// 下
 * ES module 被 CORS 拦死，故不用裸 file；importmap 全部站内相对/绝对路径，无跨域）。
 * React 形态经 preact/compat 别名提供（react / react-dom/client → 内置 compat 模块，
 * 离线可用且无 react 双实例问题）；deps 里自包含库（echarts/three/dayjs 等）直接可用。
 */
object WebAppLoader {

    const val HOST = "webapp.local"

    /** 容器页面地址（WebView loadUrl 目标）。 */
    fun pageUrl(appId: String) = "https://$HOST/app/${java.net.URLEncoder.encode(appId, "UTF-8")}/index.html"

    /** 准备完成的产物：manifest + 壳 HTML + 依赖准备问题清单（不致命，页面照开，问题展示在加载页/标题栏）。 */
    data class Prepared(
        val manifest: WebAppStore.Manifest,
        val shellHtml: String,
        val problems: List<String>,
        val bridgeToken: String
    )

    const val BABEL_VERSION = "7.26.4"
    private const val BABEL_URL = "https://cdn.jsdelivr.net/npm/@babel/standalone@$BABEL_VERSION/babel.min.js"

    /** npm 包缓存文件名（@scope/name@ver → __scope__name@ver.mjs）。 */
    fun pkgFileName(name: String, version: String): String =
        name.removePrefix("@").replace("/", "__") + "@" + version + ".mjs"

    private val babelFileName = "babel-standalone@$BABEL_VERSION.min.js"

    /**
     * 打开前准备：拉齐 npm 依赖（已缓存跳过；带 TOFU 哈希锁定）→ compat=babel 拉编译器 → 装 pip 依赖 → 组装壳 HTML。
     * installPip：pip 安装器（spec → 是否成功），由 Screen 注入 ExecutionBus 通路。
     *
     * TOFU 完整性（webpkgs/_lock.json）：首次下载记录 sha256；缓存命中且锁里有记录时校验，
     * 不一致重下并更新锁（防缓存被篡改/腐坏/CDN 内容漂移；首次信任自 CDN+HTTPS）。
     */
    suspend fun prepare(
        ctx: Context,
        appId: String,
        installPip: suspend (String) -> Boolean
    ): Prepared = withContext(Dispatchers.IO) {
        val dir = WebAppStore.appDir(ctx, appId)
        val manifest = WebAppStore.readManifest(dir)
        val problems = mutableListOf<String>()
        val pkgs = WebAppStore.pkgsDir(ctx).apply { mkdirs() }

        val resolved = mutableMapOf<String, String>()
        for ((name, ver) in manifest.deps) {
            val fname = pkgFileName(name, ver)
            val f = File(pkgs, fname)
            if (f.isFile && !PkgLock.verify(pkgs, fname)) {
                f.delete()   // 哈希不匹配：缓存不可信，重下
                problems += "依赖缓存校验失败，已重下：$name@$ver"
            }
            if (!f.isFile) {
                if (download(depUrl(name, ver), f)) {
                    PkgLock.record(pkgs, fname)
                } else {
                    problems += "npm 依赖下载失败：$name@$ver（检查版本号是否存在/网络）"
                    continue
                }
            } else {
                PkgLock.record(pkgs, fname)   // 老缓存补登记（TOFU）
            }
            resolved[name] = fname
        }

        if (manifest.compat == "babel") {
            val bf = File(pkgs, babelFileName)
            if (!bf.isFile && !download(BABEL_URL, bf)) {
                problems += "Babel 编译器下载失败（compat=babel 需要网络首载一次）"
            }
        }

        for (spec in manifest.pipDeps) {
            val ok = try {
                installPip(spec)
            } catch (_: Exception) {
                false
            }
            if (!ok) problems += "pip 依赖安装失败：$spec"
        }

        // window.fetch polyfill 只在 net 权限已声明且已批准时注入（manifest.netHosts 空表也注入——
        // 白名单为空时 polyfill 给页面明确报错，比原生 fetch 静默 403 好排障）；批准后关弹窗重装配即生效
        val netGranted = WebAppPerms.NET in manifest.permissions &&
            WebAppPerms.NET in WebAppStore.grantedPerms(ctx, appId)

        val bridgeToken = java.util.UUID.randomUUID().toString().replace("-", "")
        Prepared(
            manifest,
            buildShell(manifest, resolved, if (netGranted) manifest.netHosts else null, bridgeToken),
            problems,
            bridgeToken
        )
    }

    /**
     * 依赖下载地址：普通形态 npm/pkg@ver/+esm（jsdelivr 单文件重写）；
     * 子路径形态 pkg/path@ver（如 echarts/dist/echarts.esm.min）直取包内官方构建产物——
     * +esm 重打包对跨包 instanceof 敏感的库（echarts/zrender）会静默画不出，官方 dist bundle 是可靠路径。
     */
    fun depUrl(name: String, version: String): String {
        val seg = name.split("/")
        val pkgSegs = if (name.startsWith("@")) 2 else 1   // @scope/pkg 占两段
        return if (seg.size > pkgSegs) {
            "https://cdn.jsdelivr.net/npm/${seg.take(pkgSegs).joinToString("/")}@$version/" +
                seg.drop(pkgSegs).joinToString("/")
        } else {
            "https://cdn.jsdelivr.net/npm/$name@$version/+esm"
        }
    }

    /** 依赖下载（跟随重定向，30s 超时，tmp+rename 原子落盘；失败清理残件）。 */
    private fun download(url: String, target: File): Boolean {
        val tmp = File(target.parentFile, target.name + ".tmp")
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 30_000
                readTimeout = 30_000
                instanceFollowRedirects = true
            }
            if (conn.responseCode !in 200..299) return false
            conn.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
            tmp.renameTo(target)
        } catch (_: Exception) {
            tmp.delete()
            false
        }
    }

    // ─── /npm/ 二级依赖代理（echarts→zrender 等传递依赖） ───

    /** /npm/zrender@5.6.1/lib/core/WeakMap.js/+esm → 缓存文件名（目录扁平化，保留版本）。纯函数，单测覆盖。 */
    fun transitiveFileName(urlPath: String): String =
        urlPath.removePrefix("/npm/").replace("/", "__")

    /**
     * 按需取回二级依赖：命中缓存直接给，否则回源 cdn.jsdelivr.net 同路径下载并登记 TOFU 锁。
     * 同步阻塞——只在 WebView 资源拦截线程（shouldInterceptRequest，非 UI 线程）调用。
     */
    fun fetchTransitive(ctx: Context, urlPath: String): File? {
        if (!urlPath.startsWith("/npm/") || urlPath.contains("..")) return null
        val pkgs = WebAppStore.pkgsDir(ctx).apply { mkdirs() }
        val fname = transitiveFileName(urlPath)
        val f = File(pkgs, fname)
        if (f.isFile && !PkgLock.verify(pkgs, fname)) f.delete()   // 哈希不符：不可信，重下
        if (!f.isFile) {
            if (!download("https://cdn.jsdelivr.net$urlPath", f)) return null
            PkgLock.record(pkgs, fname)
        }
        return f
    }

    /**
     * 组装壳 HTML（纯函数，单测直接覆盖）。
     * pkgFiles：npm 包名 → 缓存文件名（/pkg/ 路径）。htm 模式直引入口模块；babel 模式交给 @babel/standalone。
     * netHosts：非 null = net 权限已批准 → 注入 window.fetch polyfill（白名单内路由 PyAssist.fetch 原生出网）。
     */
    fun buildShell(
        manifest: WebAppStore.Manifest,
        pkgFiles: Map<String, String>,
        netHosts: List<String>? = null,
        bridgeToken: String = ""
    ): String {
        // org.json 在本地单测是 android.jar 桩（全抛异常），壳组装必须可单测 → 用 kotlinx
        val imports = mutableMapOf(
            // 内核四件套（assets 内置，离线可用）：preact 本体 / hooks / htm / compat（react 别名）
            "preact" to "/shell/preact.js",
            "preact/hooks" to "/shell/preact-hooks.js",
            "htm" to "/shell/htm.js",
            "primitive" to "/shell/primitive.js",   // 原语运行时（低代码 IR 的 Web 端解释器）
            // WebApp 2.0 内核：应用骨架（路由/store/api 收口）+ 自写组件库（页面唯一入口 'ui'）
            "appkit" to "/shell/appkit.js",
            "ui" to "/shell/ui/index.js",
            "react" to "/shell/preact-compat.js",
            "react-dom" to "/shell/preact-compat.js",
            "react-dom/client" to "/shell/preact-compat.js"
        )
        for ((name, fname) in pkgFiles) imports[name] = "/pkg/$fname"
        val importmap = kotlinx.serialization.json.JsonObject(
            mapOf("imports" to kotlinx.serialization.json.JsonObject(
                imports.mapValues { kotlinx.serialization.json.JsonPrimitive(it.value) }))
        ).toString()

        val entryTag = if (manifest.compat == "babel") {
            """<script src="/pkg/$babelFileName"></script>
    <script type="text/babel" data-type="module" data-presets="react" src="./${manifest.entry}"></script>"""
        } else {
            """<script type="module">import './${manifest.entry}';</script>"""
        }

        // fetch polyfill 注入（net 已批准时）：白名单烘进页面（只留域名安全字符，防 manifest 手写入 script 逃逸）
        val netTag = if (netHosts != null) {
            val safe = netHosts.map { it.trim() }
                .filter { it.matches(Regex("""^\*?\.?[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)*\.?$""")) }
            val hostsJson = kotlinx.serialization.json.JsonArray(
                safe.map { kotlinx.serialization.json.JsonPrimitive(it) }).toString()
            """<script>window.__PYASSIST_NET_HOSTS=$hostsJson;$NET_FETCH_POLYFILL</script>"""
        } else ""

        // 主题注入（v2 UIKit）：preset 钉 data-lg-theme；mode 非 auto 另钉 data-lg-mode（plain/warm 深浅）；
        // hue 非 222 注入 :root 覆写（声明在 liquid.css 之后，同特异性后者胜）。非法值 sanitized 兜底。
        val t = manifest.theme?.sanitized()
        val themeAttr = if (t != null && t.preset != "glass-dark") """ data-lg-theme="${t.preset}"""" else ""
        val modeAttr = if (t != null && t.mode != "auto") """ data-lg-mode="${t.mode}"""" else ""
        val hueTag = if (t != null && t.hue != 222) "<style>:root{--lg-hue:${t.hue}}</style>" else ""

        val tokenJson = kotlinx.serialization.json.JsonPrimitive(bridgeToken).toString()

        return """<!doctype html>
<html$themeAttr$modeAttr>
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover,interactive-widget=resizes-content">
<style>
html,body{margin:0;padding:0}
body{font-family:system-ui,-apple-system,sans-serif;background:var(--lg-surface,#0b0d12);color:var(--lg-text-1,inherit)}
button{padding:6px 14px;border:1px solid #8884;border-radius:8px;background:transparent;color:inherit;font-size:14px}
</style>
<link rel="stylesheet" href="/shell/liquid.css">
$hueTag
<script type="importmap">$importmap</script>
</head>
<body>
<div id="root"></div>
<script>window.__PYASSIST_BRIDGE_TOKEN=$tokenJson;</script>
<script>$BRIDGE_JS</script>
    $netTag
    $entryTag
</body>
</html>"""
    }

    /**
     * 桥 helper（页面侧 window.PyAssist）：invoke → Promise；__pyassistResolve/__pyassistState 是
     * Kotlin 回调入口（evaluateJavascript 调用）。方法表与 WebAppBridge 一一对应。
     * 末尾的错误钩子把未捕获异常/Promise 拒绝上报进调试抽屉与 logs/runtime.log（免权限诊断通道）。
     */
    private const val BRIDGE_JS = """
window.PyAssist = (function(){
  var seq = 0, cbs = {}, stateCbs = [], streamCbs = {};
  window.__pyassistResolve = function(id, ok, payload){
    var cb = cbs[id]; if (!cb) return; delete cbs[id]; delete streamCbs[id];
    var v = null;
    try { v = payload ? JSON.parse(payload) : null; } catch(e) { cb.rej(e); return; }
    if (ok) cb.res(v); else cb.rej(new Error((v && v.error) || 'bridge error'));
  };
  // 流式输出行派发（runScript(path, params, onOutput) 注册的回调）
  window.__pyassistOutput = function(id, text){
    var cb = streamCbs[id]; if (cb) { try { cb(text); } catch(e){} }
  };
  window.__pyassistState = function(json){
    var s = null;
    try { s = JSON.parse(json); } catch(e) { return; }
    for (var i = 0; i < stateCbs.length; i++) { try { stateCbs[i](s); } catch(e){} }
  };
  function invoke(method, params, onStream){
    return new Promise(function(res, rej){
      var id = String(++seq);
      cbs[id] = { res: res, rej: rej };
      if (typeof onStream === 'function') { streamCbs[id] = onStream; params.stream = true; }
      __PyAssistNative.invoke(window.__PYASSIST_BRIDGE_TOKEN || '', id, method, JSON.stringify(params || {}));
    });
  }
  return {
    // runScript(path, params[, onOutput])：path 支持容器相对路径与 lib:<id|uuid|名称>（调脚本库）；
    // onOutput 每行输出实时回调（长任务进度）；脚本末行 print 一个 {"result":...} 即结构化返回（响应带 result 字段）
    runScript: function(path, params, onOutput){ return invoke('run_script', { path: path, params: params || {} }, onOutput); },
    getState: function(key){
      return invoke('get_state', key ? { key: key } : {}).then(function(r){
        // 解包：带 key → 裸值（缺键 null）；不带 → values 映射表
        if (key) return (r && r.value !== undefined) ? r.value : null;
        return (r && r.values) || {};
      });
    },
    setState: function(key, value){ return invoke('set_state', { key: key, value: String(value) }); },
    toast: function(text){ return invoke('toast', { text: String(text) }); },
    notify: function(title, text){ return invoke('notify', { title: String(title), text: String(text) }); },
    clipboardGet: function(){ return invoke('clipboard_get', {}).then(function(r){ return r ? r.text : null; }); },
    clipboardSet: function(text){ return invoke('clipboard_set', { text: String(text) }); },
    vibrate: function(ms){ return invoke('vibrate', { ms: ms || 200 }); },
    popupShow: function(title, text, timeout){ return invoke('popup_show', { title: String(title), text: String(text), timeout: timeout || 5 }); },
    // 弹确认框阻塞等用户；返回 'ok'/'取消或超时 null'
    popupConfirm: function(title, text, timeout){ return invoke('popup_confirm', { title: String(title), text: String(text), timeout: timeout || 30 }).then(function(r){ return r ? r.result : null; }); },
    // pickFile() → 调系统文件选择器读文本文件（需 "file" 权限）；用户取消返回 null，否则 {name, content}
    pickFile: function(){ return invoke('pick_file', {}).then(function(r){ return (r && r.cancelled) ? null : r; }); },
    // 向量记忆库（manifest 需声明 "vdb" 权限；空间固定本应用私有 webapp:<appId>，跨应用隔离）：
    // vdbRemember(content, {kind, meta}) → {ok, pk, rejected_quota}（pk 缺省=内容 MD5，同内容去重更新）
    vdbRemember: function(content, opts){ opts = opts || {}; return invoke('vdb_remember', { content: String(content), kind: opts.kind || 'knowledge', meta: opts.meta || null }); },
    // vdbRecall(query, {topk, minScore}) → [{pk, score, kind, content, meta, hits, updated_at}]（稠密 0.7 + 全文 0.3 融合，score 降序）
    vdbRecall: function(query, opts){ opts = opts || {}; return invoke('vdb_recall', { query: String(query), topk: opts.topk || 5, minScore: opts.minScore || 0.12 }).then(function(r){ return (r && r.results) || []; }); },
    // vdbForget(pk 或 [pk]) → 实际删除条数
    vdbForget: function(pks){ if (!Array.isArray(pks)) pks = [pks]; return invoke('vdb_forget', { pks: pks }).then(function(r){ return r ? (r.deleted || 0) : 0; }); },
    vdbStats: function(){ return invoke('vdb_stats', {}); },
    // vdbScan({kind, limit}) → [{pk, kind, content, meta, hits, updated_at}]（本空间全量扫描，条件筛选在 JS 侧做；复习到期/错题本用）
    vdbScan: function(opts){ opts = opts || {}; return invoke('vdb_scan', { kind: opts.kind || '', limit: opts.limit || 500 }).then(function(r){ return (r && r.entries) || []; }); },
    // fetch(url, {method, headers, body|bodyBase64, timeout(秒,默认30), binary}) → {status, headers, body|bodyBase64, url}
    // 受控网络出口：需 "net" 权限 + manifest.net_hosts 域名白名单；原生侧发请求（无 CORS），https 强制（http 仅局域网/回环）
    fetch: function(url, opts){ opts = opts || {}; return invoke('fetch', { url: String(url), method: opts.method || 'GET', headers: opts.headers || null, body: (opts.body === undefined || opts.body === null) ? null : String(opts.body), bodyBase64: opts.bodyBase64 || null, timeout: opts.timeout || 30, binary: !!opts.binary }); },
    manifest: function(){ return invoke('get_manifest', {}); },
    // 通用直调（内置特权方法组走这里；权限语义由桥侧判定）
    call: function(method, params){ return invoke(method, params || {}); },
    onState: function(cb){ stateCbs.push(cb); }
  };
})();
// 错误回流：未捕获异常与 Promise 拒绝上报宿主（log 方法免权限），进调试抽屉与 logs/runtime.log
window.addEventListener('error', function(e){
  try {
    __PyAssistNative.invoke(window.__PYASSIST_BRIDGE_TOKEN || '', 'err', 'log', JSON.stringify({
      text: '[页面错误] ' + e.message + ' @' + String(e.filename || '').split('/').pop() + ':' + e.lineno
    }));
  } catch(_) {}
});
window.addEventListener('unhandledrejection', function(e){
  try {
    __PyAssistNative.invoke(window.__PYASSIST_BRIDGE_TOKEN || '', 'err', 'log', JSON.stringify({
      text: '[Promise 拒绝] ' + String((e.reason && e.reason.stack) || e.reason)
    }));
  } catch(_) {}
});
"""

    /**
     * window.fetch polyfill（仅 net 权限已批准时由 buildShell 注入，白名单烘在 __PYASSIST_NET_HOSTS）：
     * 站内请求（webapp.local 壳/容器资源）透传原生 fetch；白名单内域名透明路由 PyAssist.fetch（原生出网，
     * 无 CORS）；白名单外 reject 并给出 manifest 写法提示。返回 Response 形态子集（status/ok/headers/
     * text()/json()/arrayBuffer()）。host 匹配语义与 Kotlin WebAppFetch.hostAllowed 必须保持一致（双端各一份）。
     */
    private const val NET_FETCH_POLYFILL = """
(function(){
  if (!window.PyAssist || !PyAssist.fetch) return;
  var HOSTS = window.__PYASSIST_NET_HOSTS || [];
  var orig = window.fetch ? window.fetch.bind(window) : null;
  function norm(h){ return String(h || '').toLowerCase().replace(/\.+${'$'}/, ''); }
  function allowed(h){
    h = norm(h);
    for (var i = 0; i < HOSTS.length; i++){
      var p = norm(HOSTS[i]);
      if (p.indexOf('*.') === 0){
        var s = p.slice(2);
        if (s && (h === s || h.slice(-s.length - 1) === '.' + s)) return true;
      } else if (h === p) return true;
    }
    return false;
  }
  function Resp(r){
    this._t = (r && r.body) || '';
    this._b = (r && r.bodyBase64) || null;
    this.status = (r && r.status) || 0;
    this.ok = this.status >= 200 && this.status < 300;
    this.url = (r && r.url) || '';
    var hs = (r && r.headers) || {};
    this.headers = {
      get: function(k){ var v = hs[String(k).toLowerCase()]; return v === undefined ? null : v; },
      forEach: function(cb){ for (var k in hs) cb(hs[k], k); }
    };
  }
  Resp.prototype.text = function(){ var t = this._t; return Promise.resolve(t); };
  Resp.prototype.json = function(){ return this.text().then(JSON.parse); };
  Resp.prototype.arrayBuffer = function(){
    if (this._b){
      var bin = atob(this._b), u8 = new Uint8Array(bin.length);
      for (var i = 0; i < bin.length; i++) u8[i] = bin.charCodeAt(i);
      return Promise.resolve(u8.buffer);
    }
    return Promise.resolve(new TextEncoder().encode(this._t).buffer);
  };
  Resp.prototype.clone = function(){ return this; };
  window.fetch = function(input, init){
    init = init || {};
    var u;
    try { u = new URL(typeof input === 'string' ? input : String((input && input.url) || ''), location.href); }
    catch (e){ return Promise.reject(new Error('fetch 非法 URL: ' + input)); }
    if (u.hostname === location.hostname) {
      return orig ? orig(input, init) : Promise.reject(new Error('原生 fetch 不可用'));
    }
    var h = norm(u.hostname);
    if (!allowed(h)) {
      return Promise.reject(new Error('域名不在白名单：' + h + '——manifest.json 的 net_hosts 加 ["' + h + '"] 或后缀通配 ["*.' + h.split('.').slice(-2).join('.') + '"]（并确认 net 权限已批准）'));
    }
    var headers = {}, ih = init.headers;
    if (ih) {
      if (typeof ih.forEach === 'function') { ih.forEach(function(v, k){ headers[k] = String(v); }); }
      else if (Array.isArray(ih)) { for (var i = 0; i < ih.length; i++) headers[ih[i][0]] = String(ih[i][1]); }
      else { for (var k in ih) headers[k] = String(ih[k]); }
    }
    if (init.body !== undefined && init.body !== null && typeof init.body !== 'string') {
      return Promise.reject(new Error('polyfill fetch 仅支持字符串 body（二进制上传请直调 PyAssist.fetch(url, {bodyBase64})）'));
    }
    return PyAssist.fetch(u.href, {
      method: init.method || 'GET', headers: headers, body: init.body, timeout: init.timeout
    }).then(function(r){ return new Resp(r); });
  };
})();
"""

    /** npm 缓存完整性锁（TOFU）：webpkgs/_lock.json 存 {文件名: sha256}。纯文件实现，单测直调。 */
    internal object PkgLock {

        /** 校验缓存文件哈希；锁里没记录=老缓存放行（调用方随后 record 补登记）；文件不存在放行（下载逻辑兜）。 */
        fun verify(pkgsDir: File, fname: String): Boolean {
            val f = File(pkgsDir, fname)
            if (!f.isFile) return true
            val want = lockMap(pkgsDir)[fname] ?: return true
            return sha256Hex(f) == want
        }

        /** 登记当前文件哈希（tmp+rename 原子写锁文件）。 */
        fun record(pkgsDir: File, fname: String) {
            val f = File(pkgsDir, fname)
            if (!f.isFile) return
            val map = lockMap(pkgsDir).toMutableMap()
            map[fname] = sha256Hex(f)
            writeLock(pkgsDir, map)
        }

        internal fun lockMap(pkgsDir: File): Map<String, String> {
            val f = File(pkgsDir, "_lock.json")
            if (!f.isFile) return emptyMap()
            // org.json 在本地单测是 android.jar 桩（全抛异常）——用 kotlinx（同 PanelStateMerge 血泪教训）
            return try {
                val obj = kotlinx.serialization.json.Json.parseToJsonElement(f.readText())
                    as? kotlinx.serialization.json.JsonObject ?: return emptyMap()
                obj.mapValues { (_, v) ->
                    (v as? kotlinx.serialization.json.JsonPrimitive)?.content ?: v.toString()
                }
            } catch (_: Exception) {
                emptyMap()
            }
        }

        private fun writeLock(pkgsDir: File, map: Map<String, String>) {
            try {
                val tmp = File(pkgsDir, "_lock.json.tmp")
                tmp.writeText(kotlinx.serialization.json.JsonObject(
                    map.mapValues { kotlinx.serialization.json.JsonPrimitive(it.value) }
                ).toString())
                tmp.renameTo(File(pkgsDir, "_lock.json"))
            } catch (_: Exception) {
            }
        }

        internal fun sha256Hex(f: File): String {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            f.inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
