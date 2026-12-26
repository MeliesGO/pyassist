/**
 * appkit.js —— WebApp 2.0 应用骨架内核（自包含 ESM，只用 importmap 已有 specifier，离线可用）。
 *
 * 三行起步：
 *   import { createApp } from 'appkit';
 *   import { routes } from './src/app.js';
 *   createApp({ routes });            // 自动挂到 #root，按 location.hash 懒加载页面
 *
 * 设计约定（AI 写应用时严格遵守）：
 *   1. 单文件 ≤300 行，一页一文件（src/pages/<Name>.js，默认导出组件）；
 *   2. 全局状态集中在 src/store.js（createStore），页面用 store.use(key) 订阅；
 *   3. 后端调用收口在 src/api.js（api.py/api.logic/api.lib），页面禁止直接 PyAssist.runScript；
 *   4. UI 一律拼 ui 组件库（import { Page, GlassCard } from 'ui'），不手写裸 CSS。
 */
import { h, render } from 'preact';
import { useState, useEffect, useRef } from 'preact/hooks';
import htm from 'htm';
import { ErrorBoundary, ErrorCard, Loading } from './ui/feedback.js';

/** htm 绑定好的模板标签：页面直接 `import { html } from 'appkit'` 再写 html`...`。 */
export const html = htm.bind(h);

/** preact hooks 转发：页面 `import { html, useState, useEffect } from 'appkit'` 一行拿齐。
 *  模型写页面最常漏「hooks 要单独从 preact/hooks 导入」这一步（渲染时 ReferenceError 白屏，
 *  落盘前的静态检查拦不住未定义标识符）——转发后与 html 同源导入，消灭这一类错误。 */
export { useState, useEffect, useRef, useMemo, useCallback } from 'preact/hooks';

/**
 * 集中式状态仓库。
 * @param {Object} initial 初始键值（如 { count: 0 }）
 * @returns {{get(key):*, set(key,*):void, use(key):*}}
 *   get 读值；set 写值并通知订阅者；use 是 hook（useState+useEffect 订阅，值变更自动重渲染）。
 */
export function createStore(initial) {
  const state = Object.assign({}, initial || {});
  const subs = {};   // key → Set<fn>
  return {
    get(key) { return state[key]; },
    set(key, val) {
      state[key] = val;
      const s = subs[key];
      if (s) s.forEach((f) => { try { f(val); } catch (_) {} });
    },
    use(key) {
      const [v, setV] = useState(state[key]);
      useEffect(() => {
        const f = (nv) => setV(nv);
        (subs[key] = subs[key] || new Set()).add(f);
        return () => subs[key].delete(f);
      }, [key]);
      return v;
    },
  };
}

// ─── usePyState：PyAssist getState/setState 双向绑定（桥是异步的；onState 推送做扇出） ───

const _pySubs = {};   // key → Set<fn>（onState 推送分发给各 hook 实例）
let _pyWired = false;

function _wirePyState() {
  if (_pyWired || !window.PyAssist || !PyAssist.onState) return;
  _pyWired = true;
  PyAssist.onState((values) => {   // 推送载荷 = 平铺的 {key: value} 映射
    if (!values) return;
    for (const key in _pySubs) {
      if (Object.prototype.hasOwnProperty.call(values, key)) {
        _pySubs[key].forEach((f) => { try { f(values[key]); } catch (_) {} });
      }
    }
  });
}

/**
 * 容器状态双向绑定 hook：初值读桥（读不到用 initial），set 本地生效并同步写桥，
 * 脚本侧 panel.set 变更经 onState 推送自动上屏。
 * @param {string} key 状态键
 * @param {*} initial 读不到桥值时的兜底初值
 * @returns {[*, Function]} [当前值, 写值函数]
 */
export function usePyState(key, initial) {
  const [v, setV] = useState(initial);
  useEffect(() => {
    if (!window.PyAssist) return undefined;
    _wirePyState();
    let dead = false;
    PyAssist.getState(key)
      .then((sv) => { if (!dead && sv !== null && sv !== undefined) setV(sv); })
      .catch(() => {});
    const f = (nv) => setV(nv);
    (_pySubs[key] = _pySubs[key] || new Set()).add(f);
    return () => { dead = true; _pySubs[key].delete(f); };
  }, [key]);
  const set = (nv) => {
    setV(nv);
    if (window.PyAssist) PyAssist.setState(key, nv).catch(() => {});
  };
  return [v, set];
}

// ─── createApp：hash 路由 + 动态 import 懒加载 + 错误边界包裹 ───

function _route() {
  return (location.hash || '').replace(/^#/, '') || '/';
}

/**
 * 创建并挂载应用根组件（自动 render 到 #root，入口文件一行 createApp({ routes }) 即可）。
 * @param {Object} opts.routes 路由表：路径 → 懒加载函数，如 { '/': () => import('./pages/Home.js') }
 *   （页面模块默认导出组件；切换时动态 import，Loading 占位，失败显示错误卡）
 * @param {Function} [opts.fallback] 未知路径组件（收 path prop；缺省显示错误卡）
 * @param {Element} [opts.mount] 挂载点（缺省 document.getElementById('root')）
 * @returns {Function} 根组件
 */
export function createApp({ routes, fallback, mount }) {
  function Lazy({ loader }) {
    const [Comp, setComp] = useState(null);
    const [err, setErr] = useState(null);
    useEffect(() => {
      let dead = false;
      loader()
        .then((m) => { if (!dead) setComp(() => m.default || m); })
        .catch((e) => { if (!dead) setErr(e); });
      return () => { dead = true; };
    }, [loader]);
    if (err) {
      return html`<${ErrorCard} error=${'页面加载失败：' + ((err && err.message) || err)}
        onRetry=${() => { setErr(null); setComp(null); }} />`;
    }
    if (!Comp) return html`<div class="lg-page"><${Loading} lines=${4} /><//>`;
    return html`<${Comp} />`;
  }

  function Routed() {
    const [path, setPath] = useState(_route());
    useEffect(() => {
      const on = () => setPath(_route());
      window.addEventListener('hashchange', on);
      return () => window.removeEventListener('hashchange', on);
    }, []);
    const loader = (routes || {})[path];
    if (!loader) {
      return fallback
        ? html`<${fallback} path=${path} />`
        : html`<div class="lg-page"><${ErrorCard} error=${'没有这个页面：' + path} /><//>`;
    }
    return html`<${Lazy} key=${path} loader=${loader} />`;
  }

  function Root() {
    return html`<${ErrorBoundary}><${Routed} /><//>`;
  }

  render(html`<${Root} />`, mount || document.getElementById('root'));
  return Root;
}

// ─── api：PyAssist.runScript 的 Promise 化收口（流式行收集 + {"result":...} 末行解析） ───

function _tailResult(text) {
  // 从输出尾部找最后一个 {"result": ...} 行（与 Kotlin parseResultLine 同约定）
  const lines = String(text || '').split('\n');
  for (let i = lines.length - 1; i >= 0; i--) {
    const t = lines[i].trim();
    if (!t.startsWith('{') || t.indexOf('"result"') < 0) continue;
    try {
      const d = JSON.parse(t);
      if (d && Object.prototype.hasOwnProperty.call(d, 'result')) return { found: true, value: d.result };
    } catch (_) {}
  }
  return { found: false };
}

function _callScript(path, params, timeoutMs) {
  if (!window.PyAssist) {
    return Promise.reject(new Error('PyAssist 桥不可用——页面请在容器内打开'));
  }
  const limit = timeoutMs || 60000;
  return new Promise((resolve, reject) => {
    const lines = [];
    let done = false;
    const timer = setTimeout(() => {
      if (done) return;
      done = true;
      reject(new Error('脚本执行超时（' + Math.round(limit / 1000) + ' 秒）：' + path));
    }, limit);
    PyAssist.runScript(path, params || {}, (line) => { lines.push(line); })
      .then((r) => {
        if (done) return;
        done = true;
        clearTimeout(timer);
        if (!r || r.ok === false) {
          const why = (r && (r.output || r.status)) || '未知原因';
          reject(new Error('脚本执行失败：' + path + '——' + why));
          return;
        }
        if (Object.prototype.hasOwnProperty.call(r, 'result') && r.result !== null) {
          resolve(r.result);   // 桥已解析好结构化返回
          return;
        }
        const text = (lines.length ? lines.join('\n') : (r.output || '')).trim();
        const found = _tailResult(text);
        resolve(found.found ? found.value : text);   // 无 result 行 → 返回全文本
      })
      .catch((e) => {
        if (done) return;
        done = true;
        clearTimeout(timer);
        reject(new Error('脚本调用被拒绝：' + path + '——' + ((e && e.message) || e)
          + '（检查 manifest.permissions 是否声明 run_script 并已授权）'));
      });
  });
}

/**
 * 后端调用 facade（页面唯一允许的后端通道）：
 *   api.py('py/store.py', { action: 'load' })   → 容器内 Python 脚本（默认 60s 超时）
 *   api.logic('logic/calc.js', { x: 1 })        → 容器内 JS 脚本（页面引擎执行）
 *   api.lib('脚本名', { ... })                   → 脚本库现成脚本（lib:<id|uuid|名称>）
 * 返回值：脚本输出末行 {"result": ...} 的 result；没有约定行则 resolve 全文本；
 * 失败/超时/未授权一律 reject（中文错误信息）。
 */
export const api = {
  py: (path, params, timeoutMs) => _callScript(path, params, timeoutMs),
  logic: (path, params, timeoutMs) => _callScript(path, params, timeoutMs || 30000),
  lib: (name, params, timeoutMs) => _callScript('lib:' + name, params, timeoutMs),
};
