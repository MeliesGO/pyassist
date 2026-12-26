/**
 * ui/base.js —— 基础容器/按钮/徽章组件（液态玻璃 lg-* 类的组件化封装，样式由壳页 liquid.css 提供）。
 *
 * 用法示例：
 *   import { GlassCard, Btn, Badge } from 'ui';
 *   html`<${GlassCard}>
 *     <${Btn} variant="primary" onClick=${onSave}>保存<//>
 *     <${Badge} variant="ok">已完成<//>
 *   <//>`
 */
import { h } from 'preact';
import htm from 'htm';

const html = htm.bind(h);

/**
 * 玻璃卡片容器（lg-card：毛玻璃底 + 圆角 + 按压反馈）。
 * @param {string} [class] 追加 class（如 'lg-row' 改变内部布局）
 * @param {Object|string} [style] 内联样式补充
 * @param {Function} [onClick] 点击回调（可点卡片用）
 * @param {*} children 卡片内容
 */
export function GlassCard({ class: cls, style, onClick, children }) {
  return html`<div class=${'lg-card' + (cls ? ' ' + cls : '')} style=${style} onClick=${onClick}>${children}</div>`;
}

/**
 * 页面主卡片：玻璃卡片 + 标题/副标题头 + 右侧槽。
 * @param {string} title 卡片标题
 * @param {string} [sub] 副标题（小字弱化）
 * @param {*} [right] 右侧槽（放 Badge/Btn 等）
 * @param {*} children 卡片正文
 */
export function PageCard({ title, sub, right, children }) {
  return html`<${GlassCard}>
    ${title ? html`<div class="lg-row-between" style="margin-bottom:8px">
      <div>
        <div class="lg-title">${title}</div>
        ${sub ? html`<div class="lg-muted" style="font-size:12px">${sub}</div>` : null}
      </div>
      ${right || null}
    </div>` : null}
    ${children}
  <//>`;
}

/**
 * 分区小标题（卡片之间的分组引导）。
 * @param {*} children 标题文字
 * @param {*} [right] 右侧槽（如「更多 >」按钮）
 */
export function SectionTitle({ right, children }) {
  return html`<div class="lg-row-between" style="margin:16px 2px 8px">
    <div class="lg-subtitle">${children}</div>
    ${right || null}
  </div>`;
}

/**
 * 按钮（lg-btn 封装）。
 * @param {string} [variant] 'primary' 主按钮（渐变）/ 'ghost' 幽灵（默认）/ 'danger' 危险（红字）
 * @param {string} [size] 'md'（默认，44px 触控）/ 'sm'（32px 紧凑）
 * @param {Function} [onClick] 点击回调
 * @param {boolean} [disabled] 禁用
 * @param {*} children 按钮文字
 */
export function Btn({ variant, size, onClick, disabled, children }) {
  let cls = 'lg-btn';
  if (variant === 'primary') cls += ' lg-btn-primary';
  if (variant === 'danger') cls += ' lg-btn-danger';
  const style = size === 'sm' ? 'min-height:32px;padding:4px 12px;font-size:13px' : null;
  return html`<button class=${cls} style=${style} onClick=${onClick} disabled=${!!disabled}>${children}</button>`;
}

/**
 * 图标按钮（emoji/单字符，正方形小按钮，卡片右上角操作用）。
 * @param {string} icon 图标字符（如 '🔁' '＋'）
 * @param {Function} [onClick] 点击回调
 * @param {string} [label] 无障碍说明
 */
export function IconBtn({ icon, onClick, label }) {
  return html`<button class="lg-btn" aria-label=${label || ''}
    style="min-height:36px;width:36px;padding:0;font-size:16px"
    onClick=${onClick}>${icon}</button>`;
}

/**
 * 状态徽章（lg-badge）。
 * @param {string} [variant] 'plain'（默认）/ 'ok' 绿 / 'danger' 红
 * @param {boolean} [dot] 前置状态点
 * @param {*} children 徽章文字
 */
export function Badge({ variant, dot, children }) {
  let cls = 'lg-badge';
  if (variant === 'ok') cls += ' lg-badge-ok';
  if (variant === 'danger') cls += ' lg-badge-danger';
  return html`<span class=${cls}>${dot ? html`<span class="lg-dot"></span>` : null}${children}</span>`;
}

/**
 * 可选标签片（筛选/标签云；选中态高亮）。
 * @param {boolean} [active] 是否选中
 * @param {Function} [onClick] 点击回调
 * @param {*} children 标签文字
 */
export function Chip({ active, onClick, children }) {
  const style = active
    ? 'background:var(--lg-gradient);color:#fff;border-color:transparent'
    : null;
  return html`<span class="lg-chip" style=${style} onClick=${onClick}>${children}</span>`;
}
