/**
 * ui/feedback.js —— 加载/错误/反馈组件。
 * v1 三件（Loading/ErrorCard/ErrorBoundary）原样保留；v2 新增弹层四件套 +
 * 命令式 showToast/uiConfirm（CSS 类 .lg-toast/.lg-dialog/.lg-sheet 由壳 liquid.css 提供）。
 *
 * 用法示例：
 *   import { showToast, uiConfirm, Dialog, ActionSheet, Sheet } from 'ui';
 *   showToast('已保存', 'ok');
 *   if (await uiConfirm({ title: '删除', message: '不可恢复', danger: true })) { … }
 */
import { h, Component, render } from 'preact';
import { useState, useEffect, useRef } from 'preact/hooks';
import htm from 'htm';
import { Btn, IconBtn } from './base.js';
import { Icon } from './icons.js';

const html = htm.bind(h);

/** 关闭动画停留 hook：open=false 后再渲染 ms 毫秒（播完 .lg-out 退场动画才卸载）。 */
function useStay(open, ms) {
  const [shown, setShown] = useState(open);
  useEffect(() => {
    if (open) { setShown(true); return undefined; }
    const t = setTimeout(() => setShown(false), ms);
    return () => clearTimeout(t);
  }, [open]);
  return shown;
}

// ─── v2：Toast（命令式单例） ───

let _toastHost = null;
let _toastTimer = null;

/**
 * 轻提示（单例，后到覆盖先到，2.4s 自动消失）。
 * @param {string} text 提示文字
 * @param {string} [variant] 'ok' 绿 / 'err' 红 / 缺省中性
 */
export function showToast(text, variant) {
  if (!_toastHost) {
    _toastHost = document.createElement('div');
    document.body.appendChild(_toastHost);
  }
  const cls = 'lg-toast' + (variant === 'ok' ? ' lg-toast-ok' : variant === 'err' ? ' lg-toast-err' : '');
  render(html`<div class=${cls} role="status">${text}</div>`, _toastHost);
  clearTimeout(_toastTimer);
  _toastTimer = setTimeout(() => { if (_toastHost) render(null, _toastHost); }, 2400);
}

// ─── v2：Dialog（居中确认框，声明式） ───

/**
 * 居中对话框：点 backdrop 关闭（onClose）；actions 槽放 Btn（约定右侧主按钮）。
 * @param {boolean} open 是否打开
 * @param {string} [title] 标题
 * @param {Function} [onClose] 关闭回调（backdrop 点击）
 * @param {*} [actions] 底部按钮槽（html`<${Btn} …/>` 列表）
 * @param {*} children 正文（提示文字/表单）
 */
export function Dialog({ open, title, onClose, actions, children }) {
  const shown = useStay(open, 150);
  if (!shown) return null;
  return html`<div class=${'lg-dialog-backdrop' + (open ? '' : ' lg-out')}
    onClick=${(e) => { if (e.target === e.currentTarget && onClose) onClose(); }}>
    <div class="lg-dialog" role="dialog" aria-modal="true">
      ${title ? html`<div class="lg-title" style="margin:0 0 8px">${title}</div>` : null}
      <div style="color:var(--lg-text-2);font-size:14px;line-height:1.5">${children}</div>
      ${actions ? html`<div class="lg-row" style="gap:8px;justify-content:flex-end;margin-top:16px">${actions}</div>` : null}
    </div>
  </div>`;
}

/**
 * 命令式确认框（Promise 化，免状态样板）：`if (await uiConfirm({…})) { … }`。
 * @param {string} [title] 标题
 * @param {string} message 正文
 * @param {string} [okText] 确认按钮文字（默认「确定」）
 * @param {boolean} [danger] 危险操作（确认按钮红色）
 * @returns {Promise<boolean>} 用户是否确认
 */
export function uiConfirm({ title, message, okText, danger }) {
  return new Promise((resolve) => {
    const host = document.createElement('div');
    document.body.appendChild(host);
    const close = (val) => { render(null, host); host.remove(); resolve(val); };
    render(html`<${Dialog} open=${true} title=${title} onClose=${() => close(false)}
      actions=${html`<${Btn} onClick=${() => close(false)}>取消<//>
        <${Btn} variant=${danger ? 'danger' : 'primary'} onClick=${() => close(true)}>${okText || '确定'}<//>`}>
      ${message}
    <//>`, host);
  });
}

// ─── v2：ActionSheet（底部动作面板） ───

/**
 * 底部动作面板（替代长按菜单/多操作选择）。
 * @param {boolean} open 是否打开
 * @param {string} [title] 顶部说明行
 * @param {Array<{label:string, icon?:string, danger?:boolean, onClick?:Function}>} actions 动作列表
 * @param {Function} [onClose] 关闭回调（backdrop/取消）
 */
export function ActionSheet({ open, title, actions, onClose }) {
  const shown = useStay(open, 200);
  if (!shown) return null;
  return html`<div class=${'lg-backdrop' + (open ? '' : ' lg-out')} onClick=${onClose}>
    <div class="lg-sheet" onClick=${(e) => e.stopPropagation()}>
      <div class="lg-sheet-grip"></div>
      ${title ? html`<div class="lg-muted" style="text-align:center;font-size:13px;padding:2px 0 8px">${title}</div>` : null}
      ${(actions || []).map((a) => html`<button key=${a.label}
        class="lg-sheet-btn" style=${a.danger ? 'color:var(--lg-danger)' : null}
        onClick=${() => { if (onClose) onClose(); if (a.onClick) a.onClick(); }}>
        ${a.icon ? html`<${Icon} name=${a.icon} size=${18} />` : null}${a.label}
      </button>`)}
      <button class="lg-sheet-btn lg-sheet-cancel" onClick=${onClose}>取消</button>
    </div>
  </div>`;
}

// ─── v2：Sheet（通用底部弹出层） ───

/**
 * 通用底部弹出层（表单选择器/详情预览的容器；标题行 + 关闭钮 + 内容）。
 * @param {boolean} open 是否打开
 * @param {string} [title] 标题
 * @param {Function} [onClose] 关闭回调（backdrop/关闭钮）
 * @param {*} children 内容（弹层内自动 overscroll 管束）
 */
export function Sheet({ open, title, onClose, children }) {
  const shown = useStay(open, 200);
  if (!shown) return null;
  return html`<div class=${'lg-backdrop' + (open ? '' : ' lg-out')} onClick=${onClose}>
    <div class="lg-sheet" onClick=${(e) => e.stopPropagation()}>
      <div class="lg-sheet-grip"></div>
      ${title ? html`<div class="lg-row-between" style="padding:0 0 10px">
        <div class="lg-title" style="margin:0;font-size:16px">${title}</div>
        <${IconBtn} icon="close" onClick=${onClose} />
      <//>` : null}
      ${children}
    </div>
  </div>`;
}

// ─── v1 兼容三件（原样保留） ───

/**
 * 骨架屏加载占位（lg-skeleton 呼吸条）。
 * @param {number} [lines] 行数（默认 3）
 * @param {number} [height] 每行高度 px（默认 18）
 */
export function Loading({ lines, height }) {
  const n = lines || 3, hh = height || 18;
  return html`<div class="lg-col" style="gap:10px;padding:4px 0">
    ${Array.from({ length: n }, (_, i) => html`<div class="lg-skeleton"
      style=${'height:' + hh + 'px;width:' + (i === n - 1 ? '60%' : '100%')}></div>`)}
  </div>`;
}

/**
 * 错误卡：错误信息 + 重试槽（取数失败/脚本报错时展示，别裸抛文字）。
 * @param {string|Error} error 错误内容
 * @param {Function} [onRetry] 重试回调（传了才显示重试按钮）
 */
export function ErrorCard({ error, onRetry }) {
  const msg = (error && error.message) ? error.message : String(error || '未知错误');
  return html`<div class="lg-card">
    <div class="lg-row" style="gap:8px"><span style="color:var(--lg-danger);display:flex"><${Icon} name="alert" size=${18} /></span>
      <div class="lg-title" style="margin:0;font-size:15px">出错了</div></div>
    <div class="lg-muted" style="font-size:13px;margin:6px 0 10px;word-break:break-all">${msg}</div>
    ${onRetry ? html`<${Btn} onClick=${onRetry}>重试<//>` : null}
  </div>`;
}

/**
 * 局部错误边界：子树渲染抛错时兜成 ErrorCard，页面其余部分不白屏。
 * createApp 已给每个页面包了一层；页内高风险区块（图表/第三方件）可再自包。
 * @param {*} children 被保护的子树
 * @param {Function} [onRetry] 自定义重试逻辑（默认 = 卸载重挂子树）
 */
export class ErrorBoundary extends Component {
  constructor(props) {
    super(props);
    this.state = { err: null };
  }
  static getDerivedStateFromError(err) {
    return { err };
  }
  componentDidCatch(err) {
    try { console.error('[ErrorBoundary]', err && err.stack || err); } catch (_) {}
  }
  render() {
    if (this.state.err) {
      const retry = () => {
        if (this.props.onRetry) this.props.onRetry();
        this.setState({ err: null });
      };
      return html`<${ErrorCard} error=${this.state.err} onRetry=${retry} />`;
    }
    return this.props.children;
  }
}
