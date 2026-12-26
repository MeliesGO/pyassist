/**
 * ui/data.js —— 数据展示组件（统计/列表/空态/进度/走势图/时间线/折叠/无限列表）。
 *
 * 用法示例：
 *   import { StatTile, ListItem, Spark, Avatar, Timeline } from 'ui';
 *   html`<${StatTile} value="42" label="今日步数" trend=${1} />
 *        <${Spark} data=${[3, 5, 2, 8, 6]} />`
 */
import { h } from 'preact';
import { useState, useEffect, useRef, useCallback } from 'preact/hooks';
import htm from 'htm';
import { Icon } from './icons.js';

const html = htm.bind(h);

/**
 * 统计瓦片：大数字 + 标签 + 趋势箭头（配合 Grid/Bento 摆一排）。
 * @param {string|number} value 主数值（display 大字）
 * @param {string} label 指标名（小字弱化）
 * @param {number} [trend] 趋势：>0 涨（绿↑）/ <0 跌（红↓）/ 0 或不传不显示
 * @param {string} [unit] 单位（跟在数值后，小字）
 * @param {string} [icon] [v2] 前置图标（Icon 键名/emoji）
 */
export function StatTile({ value, label, trend, unit, icon }) {
  let arrow = null;
  if (trend > 0) arrow = html`<span style="display:inline-flex;color:var(--lg-ok);font-size:13px;vertical-align:middle"><${Icon} name="trending-up" size=${14} /></span>`;
  else if (trend < 0) arrow = html`<span style="display:inline-flex;color:var(--lg-danger);font-size:13px;vertical-align:middle"><${Icon} name="trending-down" size=${14} /></span>`;
  return html`<div>
    ${icon ? html`<div style="display:flex;color:var(--lg-primary);margin-bottom:4px"><${Icon} name=${icon} size=${18} /></div>` : null}
    <div class="lg-hero" style="font-size:var(--lg-fs-display)">${value}${unit
      ? html`<span style="font-size:13px;font-weight:400" class="lg-muted"> ${unit}</span>` : null}
      ${arrow}</div>
    <div class="lg-muted" style="font-size:12px;margin-top:2px">${label}</div>
  </div>`;
}

/**
 * 列表行：图标/头像 + 主副标题 + 右侧槽 + 可选 chevron（设置页/记录流的标准行）。
 * v2 用 .lg-cell 类（触控反馈/主题联动）；v1 props 签名全保留。
 * @param {string} [icon] 左侧图标（Icon 键名/emoji）
 * @param {string} title 主标题
 * @param {string} [sub] 副标题（小字弱化）
 * @param {*} [right] 右侧槽（Badge/Switch/文字）
 * @param {boolean} [chevron] 末尾显示 ›（可点行才加）
 * @param {Function} [onClick] 点击回调
 */
export function ListItem({ icon, title, sub, right, chevron, onClick }) {
  return html`<div class=${'lg-cell' + (onClick ? ' lg-tappable' : '')} onClick=${onClick}>
    ${icon ? html`<span style="display:flex;color:var(--lg-primary)"><${Icon} name=${icon} size=${20} /></span>` : null}
    <div style="flex:1;min-width:0">
      <div class="lg-cell-title">${title}</div>
      ${sub ? html`<div class="lg-cell-sub">${sub}</div>` : null}
    </div>
    ${right || null}
    ${chevron ? html`<span style="display:flex;color:var(--lg-text-3)"><${Icon} name="chevron-right" size=${16} /></span>` : null}
  </div>`;
}

/**
 * 键值行（详情页字段展示：左键右值）。
 * @param {string} k 键名
 * @param {*} v 值（可传 Badge 等组件）
 */
export function KVRow({ k, v }) {
  return html`<div class="lg-row-between" style="padding:6px 0">
    <span class="lg-muted" style="font-size:13px">${k}</span>
    <span style="font-size:14px">${v}</span>
  </div>`;
}

/**
 * 空态占位（列表/数据为空时，给文案与下一步操作）。
 * @param {string} [icon] 图标（Icon 键名/emoji，默认 🗂️）
 * @param {string} text 说明文案
 * @param {*} [action] 操作槽（放 Btn 引导用户下一步）
 */
export function EmptyState({ icon = '🗂️', text, action }) {
  const isKey = /^[a-z][a-z0-9-]*$/.test(icon) && !icon.match(/[^\x00-\x7F]/);
  return html`<div style="text-align:center;padding:36px 16px">
    ${icon ? (isKey
      ? html`<div style="display:flex;justify-content:center;color:var(--lg-text-3)"><${Icon} name=${icon} size=${44} /></div>`
      : html`<div style="font-size:40px">${icon}</div>`) : null}
    <div class="lg-muted" style="margin:10px 0 14px">${text}</div>
    ${action || null}
  </div>`;
}

/**
 * 进度条。
 * @param {number} value 当前值
 * @param {number} [max] 总量（默认 100）
 * @param {string} [color] [v2] 填充色（'ok'/'danger' 或任意 CSS 色，默认主色渐变）
 */
export function Progress({ value, max, color }) {
  const pct = Math.max(0, Math.min(100, (value / (max || 100)) * 100));
  const fill = color === 'ok' ? 'var(--lg-ok)' : color === 'danger' ? 'var(--lg-danger)'
    : color || 'var(--lg-gradient)';
  return html`<div style="height:8px;border-radius:4px;background:var(--lg-surface-3);overflow:hidden">
    <div style=${'height:100%;border-radius:4px;background:' + fill + ';width:' + pct + '%;transition:width .3s'}></div>
  </div>`;
}

/**
 * 迷你走势图（纯 SVG 折线，无依赖；传 number[] 即可）。
 * @param {number[]} data 数据点（至少 2 个）
 * @param {number} [width] 画布宽（默认 96）
 * @param {number} [height] 画布高（默认 28）
 * @param {string} [color] 线条色（默认主题 primary）
 */
export function Spark({ data, width, height, color }) {
  const w = width || 96, hh = height || 28;
  const arr = (data || []).filter((v) => typeof v === 'number');
  if (arr.length < 2) return html`<svg width=${w} height=${hh}></svg>`;
  const lo = Math.min(...arr), hi = Math.max(...arr), span = hi - lo || 1;
  const pts = arr.map((v, i) =>
    ((i / (arr.length - 1)) * (w - 2) + 1).toFixed(1) + ',' +
    (hh - 2 - ((v - lo) / span) * (hh - 4)).toFixed(1)).join(' ');
  return html`<svg width=${w} height=${hh} viewBox=${'0 0 ' + w + ' ' + hh}>
    <polyline points=${pts} fill="none" stroke=${color || 'var(--lg-primary)'}
      stroke-width="1.6" stroke-linejoin="round" stroke-linecap="round" />
  </svg>`;
}

// ─── v2 新增 ───

/**
 * 头像（文字/单字符圆形底；配 ListItem left 槽或列表行首）。
 * @param {string} text 文字（取首字符显示；emoji 原样）
 * @param {string} [size] 'sm'(28) / 'md'(40 默认) / 'lg'(56)
 */
export function Avatar({ text, size }) {
  const cls = 'lg-avatar' + (size === 'sm' ? ' lg-avatar-sm' : size === 'lg' ? ' lg-avatar-lg' : '');
  const t = String(text || '?').trim();
  return html`<span class=${cls}>${t.codePointAt(0) > 0xffff ? String.fromCodePoint(t.codePointAt(0)) : t.slice(0, 1)}</span>`;
}

/**
 * 中性标签（分类/计数小签；强调状态用 Badge）。
 * @param {*} children 标签文字
 */
export function Tag({ children }) {
  return html`<span class="lg-tag">${children}</span>`;
}

/**
 * 时间线（操作记录/日程流；items 每项 = {time, title, sub?, color?}）。
 * @param {Array<{time?:string, title:string, sub?:string, color?:string}>} items 条目
 */
export function Timeline({ items }) {
  return html`<ul class="lg-timeline">
    ${(items || []).map((it, i) => html`<li key=${i} class="lg-tl-item">
      ${it.time ? html`<div class="lg-tl-time">${it.time}</div>` : null}
      <div style="font-size:14px">${it.title}</div>
      ${it.sub ? html`<div class="lg-cell-sub">${it.sub}</div>` : null}
    </li>`)}
  </ul>`;
}

/**
 * 折叠面板（受控：open + onChange；标题行 + 旋转箭头 + 内容）。
 * @param {string} title 标题
 * @param {boolean} [open] 是否展开（不传转内部态）
 * @param {Function} [onChange] 展开/收起回调（收到新布尔）
 * @param {*} children 内容（收起时不渲染）
 */
export function Collapse({ title, open, onChange, children }) {
  const [inner, setInner] = useState(false);
  const isOpen = open != null ? open : inner;
  const toggle = () => {
    const nv = !isOpen;
    if (onChange) onChange(nv); else setInner(nv);
  };
  return html`<div class=${'lg-collapse' + (isOpen ? ' lg-open' : '')}>
    <button type="button" class="lg-collapse-head" onClick=${toggle} aria-expanded=${isOpen}>
      <span>${title}</span>
      <span class="lg-collapse-arrow" style="display:flex"><${Icon} name="chevron-right" size=${16} /></span>
    </button>
    ${isOpen ? html`<div class="lg-collapse-body">${children}</div>` : null}
  </div>`;
}

/**
 * 无限列表：滚动接近底部触发 onLoadMore（配合 Loading 占位；分页取数场景用）。
 * @param {Function} onLoadMore 触底回调（返回 Promise；加载中自动防重）
 * @param {boolean} [hasMore] 还有更多（false 则不再触发）
 * @param {*} [loading] 加载占位（传 <${Loading} lines=${2} /> 显示在尾部）
 * @param {*} children 已有列表项
 */
export function InfiniteList({ onLoadMore, hasMore, loading, children }) {
  const busy = useRef(false);
  const onScroll = useCallback(() => {
    if (!hasMore || busy.current || !onLoadMore) return;
    const sc = document.scrollingElement || document.documentElement;
    if (sc.scrollTop + sc.clientHeight >= sc.scrollHeight - 240) {
      busy.current = true;
      Promise.resolve()
        .then(() => onLoadMore())
        .catch(() => {})
        .finally(() => { busy.current = false; });
    }
  }, [onLoadMore, hasMore]);
  useEffect(() => {
    window.addEventListener('scroll', onScroll, { passive: true });
    return () => window.removeEventListener('scroll', onScroll);
  }, [onScroll]);
  return html`<div>${children}${hasMore ? loading : null}</div>`;
}
