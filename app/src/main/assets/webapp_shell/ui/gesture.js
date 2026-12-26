/**
 * ui/gesture.js —— 手势组件（v2：移动列表标配的下拉刷新与左滑操作；纯 touch 事件零依赖）。
 *
 * 用法示例：
 *   import { PullRefresh, SwipeCell } from 'ui';
 *   html`<${PullRefresh} onRefresh=${load}>
 *     …列表…
 *     <${SwipeCell} actions=${[{ label: '删除', danger: true, onClick: del }]}>
 *       <${ListItem} … />
 *     <//>
 *   <//>`
 */
import { h } from 'preact';
import { useState, useEffect, useRef } from 'preact/hooks';
import htm from 'htm';
import { Icon } from './icons.js';

const html = htm.bind(h);

/** 触发刷新的下拉阈值（px，阻尼后）。 */
const PULL_TRIGGER = 48;
/** 停留高度（刷新中指示器）。 */
const PULL_BUSY = 40;
/** 单个滑动操作位宽（px）。 */
const SWIPE_ACTION_W = 68;

/**
 * 下拉刷新：包住页面可滚动内容，顶部下拉过阈值松手 → onRefresh（await 完成自动收起）。
 * 原理：根容器 overscroll-behavior-y:contain 压掉浏览器原生下拉 + 非被动 touchmove
 * 阻尼跟手（dist = dy×0.4，最大 80px）；顶部已滚动到顶（scrollTop=0）才生效。
 * @param {Function} onRefresh 异步刷新回调（返回 Promise）
 * @param {*} children 内容
 */
export function PullRefresh({ onRefresh, children }) {
  const root = useRef(null);
  const ind = useRef(null);
  const st = useRef({ y0: 0, pulling: false, dist: 0 });
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    const el = root.current;
    if (!el) return undefined;
    const sc = () => document.scrollingElement || document.documentElement;
    const start = (e) => {
      if (busy) return;
      if (sc().scrollTop <= 0) {
        st.current.y0 = e.touches[0].clientY;
        st.current.pulling = true;
        st.current.dist = 0;
      }
    };
    const move = (e) => {
      const s = st.current;
      if (!s.pulling || busy) return;
      const dy = e.touches[0].clientY - s.y0;
      if (dy > 0 && sc().scrollTop <= 0) {
        s.dist = Math.min(dy * 0.4, 80);
        if (ind.current) ind.current.style.height = s.dist.toFixed(0) + 'px';
        if (dy > 8) e.preventDefault();   // 非被动监听：压掉原生下拉
      } else {
        s.dist = 0;
        if (ind.current) ind.current.style.height = '0px';
      }
    };
    const end = () => {
      const s = st.current;
      if (!s.pulling) return;
      s.pulling = false;
      if (s.dist >= PULL_TRIGGER && onRefresh && !busy) {
        setBusy(true);
        if (ind.current) ind.current.style.height = PULL_BUSY + 'px';
        Promise.resolve()
          .then(() => onRefresh())
          .catch(() => {})
          .finally(() => {
            setBusy(false);
            if (ind.current) ind.current.style.height = '0px';
          });
      } else if (ind.current) {
        ind.current.style.height = '0px';
      }
    };
    el.addEventListener('touchstart', start, { passive: true });
    el.addEventListener('touchmove', move, { passive: false });
    el.addEventListener('touchend', end);
    el.addEventListener('touchcancel', end);
    return () => {
      el.removeEventListener('touchstart', start);
      el.removeEventListener('touchmove', move);
      el.removeEventListener('touchend', end);
      el.removeEventListener('touchcancel', end);
    };
  }, [onRefresh, busy]);

  return html`<div ref=${root} style="overscroll-behavior-y:contain">
    <div class="lg-pull-ind" ref=${ind}>
      ${busy
        ? html`<span class="lg-spin"><${Icon} name="refresh" size=${18} /></span>`
        : html`<${Icon} name="chevron-down" size=${18} />`}
    </div>
    ${children}
  </div>`;
}

/**
 * 左滑操作单元格：内容向左滑出右侧操作钮（快滑也可触发；点操作或点内容收回）。
 * @param {Array<{label:string, danger?:boolean, onClick?:Function}>} actions 右侧动作（1~2 个）
 * @param {*} children 行内容（ListItem 等）
 */
export function SwipeCell({ actions, children }) {
  const content = useRef(null);
  const st = useRef({ x0: 0, base: 0, cur: 0, open: false, w: 0, t0: 0 });
  const n = (actions || []).length;

  useEffect(() => {
    const el = content.current;
    if (!el || !n) return undefined;
    const w = Math.min(SWIPE_ACTION_W * n, SWIPE_ACTION_W * 2 + 24);
    st.current.w = w;
    const start = (e) => {
      st.current.x0 = e.touches[0].clientX;
      st.current.base = st.current.open ? -w : 0;
      st.current.t0 = Date.now();
      el.parentElement.classList.add('lg-dragging');
    };
    const move = (e) => {
      const raw = e.touches[0].clientX - st.current.x0 + st.current.base;
      const x = Math.max(-w - 24, Math.min(0, raw));
      el.style.transform = 'translateX(' + x.toFixed(1) + 'px)';
      st.current.cur = x;
    };
    const end = () => {
      el.parentElement.classList.remove('lg-dragging');
      const fast = Date.now() - st.current.t0 < 250 && Math.abs(st.current.cur - st.current.base) > 12;
      const open = st.current.cur < -w / 2 || (fast && st.current.cur < st.current.base);
      el.style.transform = 'translateX(' + (open ? -w : 0) + 'px)';
      st.current.open = open;
      st.current.cur = open ? -w : 0;
    };
    el.addEventListener('touchstart', start, { passive: true });
    el.addEventListener('touchmove', move, { passive: true });
    el.addEventListener('touchend', end);
    el.addEventListener('touchcancel', end);
    return () => {
      el.removeEventListener('touchstart', start);
      el.removeEventListener('touchmove', move);
      el.removeEventListener('touchend', end);
      el.removeEventListener('touchcancel', end);
    };
  }, [n]);

  const close = () => {
    if (content.current) {
      content.current.style.transform = 'translateX(0)';
      st.current.open = false;
      st.current.cur = 0;
    }
  };
  return html`<div class="lg-swipe">
    <div class="lg-swipe-actions">
      ${(actions || []).map((a) => html`<button key=${a.label} class="lg-swipe-action"
        style=${a.danger ? 'background:var(--lg-danger)' : 'background:var(--lg-primary)'}
        onClick=${() => { close(); if (a.onClick) a.onClick(); }}>${a.label}</button>`)}
    </div>
    <div class="lg-swipe-content" ref=${content} onClick=${() => { if (st.current.open) close(); }}>${children}</div>
  </div>`;
}
