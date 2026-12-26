/**
 * ui/form.js —— 表单控件（受控组件：value + onInput/onChange 回写）。
 *
 * 用法示例：
 *   import { Field, Input, Switch, RadioGroup, Picker } from 'ui';
 *   const [name, setName] = useState('');
 *   html`<${Field} label="昵称" hint="会同步到后端"><${Input} value=${name} onInput=${setName} /><//>`
 */
import { h } from 'preact';
import { useState } from 'preact/hooks';
import htm from 'htm';
import { Icon } from './icons.js';
import { Sheet } from './feedback.js';

const html = htm.bind(h);

/**
 * 表单行包裹：label + 控件 + hint 说明。
 * @param {string} label 字段名
 * @param {string} [hint] 字段说明/错误提示（小字弱化）
 * @param {*} children 控件（Input/Select/Switch…）
 */
export function Field({ label, hint, children }) {
  return html`<label style="display:block">
    <div class="lg-subtitle" style="margin:0 2px 6px">${label}</div>
    ${children}
    ${hint ? html`<div class="lg-muted" style="font-size:12px;margin:4px 2px 0">${hint}</div>` : null}
  </label>`;
}

/**
 * 单行输入框（lg-input）。
 * @param {string} value 当前值
 * @param {Function} onInput 输入回调（收到新字符串，非事件对象）
 * @param {string} [placeholder] 占位文字
 * @param {string} [type] 原生 type（text/number/password…，默认 text）
 */
export function Input({ value, onInput, placeholder, type }) {
  return html`<input class="lg-input" type=${type || 'text'} value=${value}
    placeholder=${placeholder || ''}
    onInput=${(e) => onInput && onInput(e.currentTarget.value)} />`;
}

/**
 * 多行输入框。
 * @param {string} value 当前值
 * @param {Function} onInput 输入回调（收到新字符串）
 * @param {string} [placeholder] 占位文字
 * @param {number} [rows] 行数（默认 3）
 */
export function TextArea({ value, onInput, placeholder, rows }) {
  return html`<textarea class="lg-input" rows=${rows || 3} value=${value}
    placeholder=${placeholder || ''} style="padding-top:10px;resize:vertical"
    onInput=${(e) => onInput && onInput(e.currentTarget.value)} />`;
}

/**
 * 下拉选择。
 * @param {string} value 当前值
 * @param {Array<string|{value:string,label:string}>} options 选项（字符串或 {value,label}）
 * @param {Function} onChange 选择回调（收到 option.value）
 */
export function Select({ value, options, onChange }) {
  const opts = (options || []).map((o) => typeof o === 'string' ? { value: o, label: o } : o);
  return html`<select class="lg-input" value=${value}
    onChange=${(e) => onChange && onChange(e.currentTarget.value)}>
    ${opts.map((o) => html`<option value=${o.value} selected=${o.value === value}>${o.label}</option>`)}
  </select>`;
}

/**
 * 开关（胶囊滑块，触控 ≥44px 热区）。
 * @param {boolean} checked 是否开
 * @param {Function} onChange 切换回调（收到新布尔值）
 */
export function Switch({ checked, onChange }) {
  return html`<button type="button" role="switch" aria-checked=${!!checked}
    class=${'lg-switch' + (checked ? ' lg-on' : '')}
    onClick=${() => onChange && onChange(!checked)}><span class="lg-knob"></span></button>`;
}

/**
 * [v2] 复选框（原生控件定制外观，键盘/读屏友好）。
 * @param {boolean} checked 是否选中
 * @param {Function} onChange 切换回调（收到新布尔值）
 * @param {string} [label] 右侧文字（传了整行可点）
 */
export function Checkbox({ checked, onChange, label }) {
  const box = html`<input type="checkbox" class="lg-check" checked=${!!checked}
    onChange=${(e) => onChange && onChange(e.currentTarget.checked)} />`;
  if (!label) return box;
  return html`<label class="lg-row" style="gap:10px;min-height:44px;cursor:pointer">
    ${box}<span style="font-size:15px">${label}</span>
  </label>`;
}

/**
 * [v2] 单选组（互斥；一行一项，整行可点）。
 * @param {string} value 当前值
 * @param {Array<string|{value:string,label:string}>} options 选项
 * @param {Function} onChange 选择回调（收到 option.value）
 */
export function RadioGroup({ value, options, onChange }) {
  const opts = (options || []).map((o) => typeof o === 'string' ? { value: o, label: o } : o);
  return html`<div class="lg-col" style="gap:0">
    ${opts.map((o) => html`<label key=${o.value} class="lg-row"
      style="gap:10px;min-height:44px;cursor:pointer;border-bottom:1px solid var(--lg-outline)">
      <input type="radio" class="lg-check lg-radio" checked=${o.value === value}
        onChange=${() => onChange && onChange(o.value)} />
      <span style="font-size:15px">${o.label}</span>
    </label>`)}
  </div>`;
}

/**
 * [v2] 搜索框（圆角胶囊 + 内嵌放大镜；受控）。
 * @param {string} value 当前值
 * @param {Function} onInput 输入回调（收到新字符串）
 * @param {string} [placeholder] 占位文字（默认「搜索」）
 */
export function SearchBar({ value, onInput, placeholder }) {
  return html`<div class="lg-search">
    <span class="lg-search-icon"><${Icon} name="search" size=${16} /></span>
    <input class="lg-input" type="search" value=${value} placeholder=${placeholder || '搜索'}
      onInput=${(e) => onInput && onInput(e.currentTarget.value)} />
  </div>`;
}

/**
 * [v2] 底部弹出选择器（移动端最佳选择形态：点开 Sheet 单选，确认回写）。
 * @param {string} value 当前值
 * @param {Array<string|{value:string,label:string}>} options 选项
 * @param {Function} onChange 选择回调（收到 option.value，选完自动收起）
 * @param {string} [placeholder] 收起态占位（默认「请选择」）
 * @param {string} [title] 弹出层标题
 */
export function Picker({ value, options, onChange, placeholder, title }) {
  const opts = (options || []).map((o) => typeof o === 'string' ? { value: o, label: o } : o);
  const [open, setOpen] = useState(false);
  const cur = opts.find((o) => o.value === value);
  return html`<div>
    <button type="button" class="lg-input" style="display:flex;align-items:center;justify-content:space-between;text-align:left"
      onClick=${() => setOpen(true)}>
      <span style=${cur ? null : 'color:var(--lg-text-3)'}>${cur ? cur.label : (placeholder || '请选择')}</span>
      <span style="display:flex;color:var(--lg-text-3)"><${Icon} name="chevron-down" size=${16} /></span>
    </button>
    <${Sheet} open=${open} title=${title || placeholder || '请选择'} onClose=${() => setOpen(false)}>
      <${RadioGroup} options=${opts} value=${value}
        onChange=${(v) => { setOpen(false); onChange && onChange(v); }} />
    <//>
  </div>`;
}

/**
 * 滑杆（数值粗调）。
 * @param {number} value 当前值
 * @param {number} [min] 最小值（默认 0）
 * @param {number} [max] 最大值（默认 100）
 * @param {number} [step] 步长（默认 1）
 * @param {Function} onInput 拖动回调（收到 number）
 */
export function Slider({ value, min, max, step, onInput }) {
  return html`<input type="range" style="width:100%;accent-color:var(--lg-primary);min-height:32px"
    value=${value} min=${min == null ? 0 : min} max=${max == null ? 100 : max} step=${step == null ? 1 : step}
    onInput=${(e) => onInput && onInput(Number(e.currentTarget.value))} />`;
}

/**
 * 步进器（- 数值 +，精确微调）。
 * @param {number} value 当前值
 * @param {Function} onChange 变更回调（收到新 number）
 * @param {number} [min] 下限
 * @param {number} [max] 上限
 * @param {number} [step] 步长（默认 1）
 */
export function Stepper({ value, onChange, min, max, step }) {
  const st = step == null ? 1 : step;
  const clamp = (v) => Math.min(max == null ? 1e15 : max, Math.max(min == null ? -1e15 : min, v));
  const btn = 'min-height:36px;width:36px;padding:0;font-size:18px';
  return html`<div class="lg-row" style="gap:8px">
    <button class="lg-btn" style=${btn} onClick=${() => onChange && onChange(clamp(value - st))}>−</button>
    <div style="min-width:40px;text-align:center;font-variant-numeric:tabular-nums">${value}</div>
    <button class="lg-btn" style=${btn} onClick=${() => onChange && onChange(clamp(value + st))}>＋</button>
  </div>`;
}
