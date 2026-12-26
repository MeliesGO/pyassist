/**
 * ui/nav.js —— 导航组件（顶栏/分段/底部标签栏）。
 *
 * 用法示例：
 *   import { TopBar, Segmented, BottomNav } from 'ui';
 *   html`<${Segmented} options=${['日', '周', '月']} value=${tab} onChange=${setTab} />`
 *
 * 底部导航两代并存：新页面用 BottomNav（竖排图标+角标，配 AppShell tabbar）；TabBar 是
 * v1 横排胶囊（老页面继续用，不再新增）。
 */
import { h } from 'preact';
import htm from 'htm';
import { Icon } from './icons.js';

const html = htm.bind(h);

/**
 * 页内顶栏：标题 + 左右槽（子页面标题行用；页面主顶栏优先用 AppShell 自带 bar）。
 * @param {string} title 标题
 * @param {*} [left] 左侧槽（如返回 IconBtn）
 * @param {*} [right] 右侧槽（操作按钮）
 */
export function TopBar({ title, left, right }) {
  return html`<div class="lg-row-between" style="margin-bottom:12px">
    <div class="lg-row" style="gap:8px;min-width:0">${left || null}
      <div class="lg-title" style="margin:0;font-size:18px">${title}</div></div>
    ${right || null}
  </div>`;
}

/**
 * 分段选择器（2~4 个互斥选项的切换，如日/周/月）。
 * @param {Array<string|{value:string,label:string}>} options 选项
 * @param {string} value 当前值
 * @param {Function} onChange 切换回调（收到 option.value）
 */
export function Segmented({ options, value, onChange }) {
  const opts = (options || []).map((o) => typeof o === 'string' ? { value: o, label: o } : o);
  return html`<div class="lg-segmented">
    ${opts.map((o) => html`<button key=${o.value} class=${o.value === value ? 'lg-on' : null}
      onClick=${() => onChange && onChange(o.value)}>${o.label}</button>`)}
  </div>`;
}

/**
 * [v1 兼容] 底部悬浮标签栏（横排胶囊；老页面继续用）。新页面用 BottomNav。
 * @param {Array<{path:string,icon:string,label:string}>} items 标签项（path 如 '/' '/stats'）
 * @param {string} [current] 当前路径（缺省自动读 location.hash）
 */
export function TabBar({ items, current }) {
  let cur = current;
  if (cur == null) {
    cur = (location.hash || '').replace(/^#/, '') || '/';
  }
  return html`<nav class="lg-nav">
    ${(items || []).map((it) => html`<button key=${it.path}
      class=${it.path === cur ? 'lg-active' : ''}
      onClick=${() => { location.hash = '#' + it.path; }}>
      ${it.icon} ${it.label}</button>`)}
  </nav>`;
}

/**
 * [v2] 底部标签栏（竖排图标+文字，3~5 个 Tab；点按切 hash 路由；配 AppShell tabbar=${true}）。
 * @param {Array<{path:string,icon:string,label:string,badge?:number|string}>} items
 *   icon 传 Icon 键名（'home'）或 emoji 原样；badge 角标（数字/文字，0/空不显示）
 * @param {string} [current] 当前路径（缺省自动读 location.hash）
 */
export function BottomNav({ items, current }) {
  let cur = current;
  if (cur == null) {
    cur = (location.hash || '').replace(/^#/, '') || '/';
  }
  return html`<nav class="lg-nav lg-nav-v2">
    ${(items || []).map((it) => html`<button key=${it.path}
      class=${it.path === cur ? 'lg-active' : ''}
      onClick=${() => { location.hash = '#' + it.path; }}>
      <${Icon} name=${it.icon} size=${22} />
      ${it.badge ? html`<span class="lg-nav-badge">${it.badge}</span>` : null}
      <span>${it.label}</span>
    </button>`)}
  </nav>`;
}
