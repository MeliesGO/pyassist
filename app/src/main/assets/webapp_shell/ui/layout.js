/**
 * ui/layout.js —— 页面骨架与排布组件（安全区/间距/栅格）。
 *
 * 用法示例：
 *   import { AppShell, Stack, Row, Grid, Bento } from 'ui';
 *   html`<${AppShell} title="首页" tabbar=${true}>
 *     <${Stack} gap=${12}>…卡片们…<//>
 *   <//>`
 *
 * 两代骨架并存（存量兼容）：新页面一律 AppShell（sticky 玻璃顶栏 + 顶部安全区 + dvh +
 * 底部 TabBar 让位）；Page 是 v1 骨架（简单流式，老页面继续用，不再新增）。
 */
import { h } from 'preact';
import htm from 'htm';

const html = htm.bind(h);

/**
 * [v2 推荐] 应用骨架：sticky 玻璃顶栏（标题+左右槽，带顶部安全区）+ 内容区 + 可选 FAB。
 * 有 TabBar 的页面把 TabBar/BottomNav 放 children 末尾并传 tabbar=${true}（内容区自动让位）。
 * @param {string} [title] 顶栏标题（不传则无顶栏，内容全屏）
 * @param {*} [left] 顶栏左侧槽（返回 IconBtn 等）
 * @param {*} [right] 顶栏右侧槽（操作按钮）
 * @param {boolean} [tabbar] 页面带底部导航时传 true（内容区底部留出导航高度）
 * @param {Function} [onFab] FAB 点击回调（传了才显示右下角主操作球）
 * @param {string} [fabIcon] FAB 图标（Icon 键名或 emoji，默认 '+'）
 * @param {*} children 页面内容（建议用 Stack 包一层卡片）
 */
export function AppShell({ title, left, right, tabbar, onFab, fabIcon, children }) {
  const hasBar = !!(title || left || right);
  return html`<div class=${'lg-app' + (tabbar ? ' lg-has-tab' : '')}>
    ${hasBar ? html`<header class="lg-topbar">
      ${left || null}
      ${title ? html`<div class="lg-topbar-title">${title}</div>` : html`<div class="lg-spacer"></div>`}
      ${right || null}
    </header>` : null}
    <main class="lg-app-body">${children}</main>
    ${onFab ? html`<button class=${'lg-fab' + (tabbar ? ' lg-above-tab' : '')}
      aria-label="主操作" onClick=${onFab}><${Icon} name=${fabIcon || 'plus'} size=${26} /><//>` : null}
  </div>`;
}

/**
 * [v1 兼容] 旧页面骨架（lg-page：极光底 + 安全区 + 纵向流式）。新页面请用 AppShell。
 * @param {string} [title] 页面大标题（不传则无标题区）
 * @param {*} [right] 标题右侧槽（放 IconBtn/Btn）
 * @param {*} children 页面内容（建议用 Stack 包一层卡片）
 */
export function Page({ title, right, children }) {
  return html`<div class="lg-page">
    ${title ? html`<div class="lg-row-between" style="margin-bottom:14px">
      <div class="lg-title" style="font-size:24px;margin:0">${title}</div>
      ${right || null}
    </div>` : null}
    ${children}
  </div>`;
}

/**
 * 竖排堆叠（等间距，页面卡片的标准排法）。
 * @param {number} [gap] 间距 px（默认 12）
 * @param {*} children 子元素
 */
export function Stack({ gap, children }) {
  return html`<div class="lg-col" style=${'gap:' + (gap == null ? 12 : gap) + 'px'}>${children}</div>`;
}

/**
 * 横排（flex 行 + 间距 + 对齐）。
 * @param {number} [gap] 间距 px（默认 10）
 * @param {string} [align] 纵向对齐 center/stretch/flex-start/flex-end（默认 center）
 * @param {string} [justify] 横向分布 flex-start/space-between/center 等
 * @param {*} children 子元素
 */
export function Row({ gap, align, justify, children }) {
  const style = 'gap:' + (gap == null ? 10 : gap) + 'px'
    + (align ? ';align-items:' + align : '')
    + (justify ? ';justify-content:' + justify : '');
  return html`<div class="lg-row" style=${style}>${children}</div>`;
}

/**
 * 等宽栅格（统计瓦片/图标入口用）。
 * @param {number} [cols] 列数（默认 2；不传则自适应 minmax 150px）
 * @param {number} [gap] 间距 px（默认 12）
 * @param {*} children 格子内容
 */
export function Grid({ cols, gap, children }) {
  const style = (cols ? 'grid-template-columns:repeat(' + cols + ',1fr)' : '')
    + (gap != null ? ';gap:' + gap + 'px' : '');
  return html`<div class="lg-grid" style=${style}>${children}</div>`;
}

/**
 * [v2] bento 网格（2 列不对称仪表盘布局）：子项加 span=${2} 横跨两列 / rowSpan=${2} 纵跨两行。
 * @param {number} [gap] 间距 px（默认 12）
 * @param {*} children 格子内容（建议 GlassCard，跨列卡传 span=${2}）
 */
export function Bento({ gap, children }) {
  return html`<div class="lg-bento" style=${gap != null ? 'gap:' + gap + 'px' : null}>${children}</div>`;
}

/** [v2] bento 子项跨列包装：span=2 横跨两列、rowSpan=2 纵跨两行（放 Bento 里用）。 */
export function BentoItem({ span, rowSpan, children }) {
  const cls = (span === 2 ? 'lg-span2' : '') + (rowSpan === 2 ? ' lg-row2' : '');
  return html`<div class=${cls || null}>${children}</div>`;
}
