// primitive.js —— JS 端原语运行时（PrimitiveRuntime）：与 Kotlin ui/panel/PanelModel.kt 的
// 组合卡原语树同语义渲染（低代码 IR 的 Web 端解释器）。
// 用法（WebApp/画板通用）：
//   import { PrimitiveTree, TOKENS } from '/shell/primitive.js'（importmap 已映射 "primitive"）
//   html`<${PrimitiveTree} tree=${tree} state=${state} run=${run} setState=${setState} confirm=${confirm} />`
// ctx 参数：state=状态键值；run(script, fixed, node)=动作执行；setState(k,v)=乐观写；confirm(text)→Promise<bool>。
import { h } from 'preact';

// 语义色 token → CSS（v2 拉齐：引用壳 liquid.css 三层 token 的语义层，随 4 主题换肤；
// 回退值 = 旧暗色硬编码，保证脱离壳页时仍可渲染）。面板 8 token 词表不变。
export const TOKENS = {
  primary: 'var(--lg-primary, #6e8aff)', secondary: 'var(--lg-accent-2, #9d6eff)', tertiary: 'var(--lg-accent-3, #37b6ff)',
  active: 'var(--lg-primary, #6e8aff)', running: 'var(--lg-accent-2, #9d6eff)', error: 'var(--lg-danger, #ff6b6b)',
  idle: 'var(--lg-text-3, rgba(128,128,128,.25))', surface: 'var(--lg-surface-3, rgba(128,128,128,.14))'
};

/** canvas 2D 不认 CSS 变量：读根元素语义 token 的解析值（失败/空回落 fallback）。 */
function cssVar(name, fallback) {
  try {
    const v = getComputedStyle(document.documentElement).getPropertyValue(name).trim();
    return v || fallback;
  } catch (e) { return fallback; }
}

/** 颜色值解析（canvas 用）：'var(--x, fb)' 形态 → 读解析值；其余原样。 */
function resolveColor(c) {
  if (typeof c === 'string' && c.startsWith('var(')) {
    const m = c.match(/var\(([^,)]+)/);
    return cssVar(m ? m[1] : '', c);
  }
  return c;
}

const SIZES = { label: 11, body: 13, title: 16 };
const ON_WORDS = ['true', 'on', '1', 'yes'];   // 与 Kotlin PanelState.isOn 词表一致
const isOn = v => ON_WORDS.includes(String(v ?? '').trim().toLowerCase());

/** 文本插值：$key → state 值（缺键显 "—"），$$ 转义字面 $（与 PanelCards.resolveRef 同语义）。 */
export function interp(text, state) {
  if (text == null) return '';
  return String(text).replace(/\$\$|\$([A-Za-z0-9_\u4e00-\u9fa5]+)/g, (m, k) =>
    m === '$$' ? '$' : (k in state ? String(state[k]) : '—'));
}

// ─── 表达式求值（PanelExpr 白名单同语义：|| && == != > >= < <= + - ! 括号 $键 数字/字符串/布尔） ───

export function evalExpr(expr, state) {
  try {
    return evalBool(tokenize(expr), state);
  } catch (e) {
    return false;   // 求值失败按隐藏处理（与 Kotlin 一致）
  }
}

function tokenize(s) {
  const out = [];
  let i = 0;
  while (i < s.length) {
    const c = s[i];
    if (/\s/.test(c)) { i++; continue; }
    if (c === '$') {
      let j = i + 1;
      while (j < s.length && /[A-Za-z0-9_\u4e00-\u9fa5]/.test(s[j])) j++;
      out.push({ t: 'var', v: s.slice(i + 1, j) });
      i = j; continue;
    }
    if (/[0-9.]/.test(c)) {
      let j = i;
      while (j < s.length && /[0-9.]/.test(s[j])) j++;
      out.push({ t: 'num', v: parseFloat(s.slice(i, j)) });
      i = j; continue;
    }
    if (c === "'" || c === '"') {
      let j = i + 1, buf = '';
      while (j < s.length && s[j] !== c) { buf += s[j]; j++; }
      out.push({ t: 'str', v: buf });
      i = j + 1; continue;
    }
    const two = s.slice(i, i + 2);
    if (['||', '&&', '==', '!=', '>=', '<='].includes(two)) { out.push({ t: two }); i += 2; continue; }
    if ('><+-!()'.includes(c)) { out.push({ t: c }); i++; continue; }
    if (s.startsWith('true', i)) { out.push({ t: 'num', v: 1 }); i += 4; continue; }
    if (s.startsWith('false', i)) { out.push({ t: 'num', v: 0 }); i += 5; continue; }
    throw new Error('bad char ' + c);
  }
  return out;
}

function evalBool(toks, state) {
  let pos = 0;
  const peek = () => toks[pos];
  const eat = t => { if (toks[pos] && toks[pos].t === t) { pos++; return true; } return false; };

  function parsePrimary() {
    const tk = toks[pos];
    if (!tk) throw new Error('eof');
    if (eat('(')) { const v = parseOr(); if (!eat(')')) throw new Error('no )'); return v; }
    if (eat('!')) return !truthy(parseUnary());
    if (eat('-')) return -num(parseUnary());
    pos++;
    if (tk.t === 'num') return tk.v;
    if (tk.t === 'str') return tk.v;
    if (tk.t === 'var') return state[tk.v] ?? '';
    throw new Error('bad token');
  }
  function parseUnary() { return parsePrimary(); }
  function parseAdd() {
    let l = parseUnary();
    while (peek() && peek().t === '+') {
      pos++;
      const r = parseUnary();
      l = (typeof l === 'number' && typeof r === 'number') ? l + r : String(l) + String(r);
    }
    return l;
  }
  function parseCmp() {
    let l = parseAdd();
    while (peek() && ['==', '!=', '>', '>=', '<', '<='].includes(peek().t)) {
      const op = toks[pos++].t;
      const r = parseAdd();
      const bothNum = !isNaN(Number(l)) && !isNaN(Number(r)) && String(l).trim() !== '' && String(r).trim() !== '';
      const a = bothNum ? Number(l) : String(l), b = bothNum ? Number(r) : String(r);
      l = op === '==' ? a === b : op === '!=' ? a !== b
        : op === '>' ? a > b : op === '>=' ? a >= b : op === '<' ? a < b : a <= b;
    }
    return l;
  }
  function parseAnd() { let l = parseCmp(); while (eat('&&')) l = truthy(l) && truthy(parseCmp()); return l; }
  function parseOr() { let l = parseAnd(); while (eat('||')) l = truthy(l) || truthy(parseAnd()); return l; }

  return truthy(parseOr());
}

const truthy = v => typeof v === 'boolean' ? v : (typeof v === 'number' ? v !== 0 : String(v ?? '').trim() !== '' && String(v) !== 'false' && String(v) !== '0');
const num = v => Number(v) || 0;

// ─── 渲染器 ───

const sizeOf = s => SIZES[s] || SIZES.body;
const colorOf = c => c ? (TOKENS[c] || c) : '';

/** 单原语渲染（递归容器）。editor 非空=编辑态：每节点包一层可点选包装（display:contents 保布局，
 *  选中样式由调用方 CSS 选择器 [data-pwrap][data-sel="1"] > * 提供）。 */
export function Primitive({ node, state, run, setState, confirm, editor, path }) {
  if (!node || !node.type) return null;
  const myPath = path || '';
  const kids = (list) => (list || []).map((c, i) =>
    h(Primitive, { key: i, node: c, state, run, setState, confirm, editor, path: myPath + '.' + i }));
  let inner = null;
  const wrap = (el) => editor
    ? h('span', {
        'data-pwrap': '1', 'data-sel': editor.sel === myPath ? '1' : null,
        style: { display: 'contents' },
        onClickCapture: e => { e.stopPropagation(); editor.onSelect(myPath); }
      }, el)
    : el;
  const render_ = () => { switch (node.type) {
    // 布局
    case 'row':
      return h('div', { style: { display: 'flex', gap: (node.gap ?? 8) + 'px', alignItems: { center: 'center', start: 'flex-start', end: 'flex-end' }[node.align] || 'center', overflowX: 'auto' } }, kids(node.children));
    case 'column':
      return h('div', { style: { display: 'flex', flexDirection: 'column', gap: (node.gap ?? 8) + 'px', alignItems: { start: 'flex-start', center: 'center', stretch: 'stretch' }[node.align] || 'flex-start' } }, kids(node.children));
    case 'box':
      return h('div', { style: { background: TOKENS[node.color] || TOKENS.surface, borderRadius: '12px', padding: (node.pad ?? 10) + 'px', display: 'flex', flexDirection: 'column', gap: '8px' } }, kids(node.children));
    case 'spacer': return h('div', { style: { height: (node.height ?? 8) + 'px' } });
    case 'divider': return h('hr', { style: { border: 'none', borderTop: '1px solid var(--lg-outline)', margin: '2px 0', width: '100%' } });
    // 展示
    case 'text': {
      const st = { fontSize: sizeOf(node.size), fontWeight: node.bold ? 600 : 400, margin: 0, wordBreak: 'break-all' };
      const c = colorOf(node.color); if (c) st.color = c;
      if ((node.maxLines ?? 2) > 0) Object.assign(st, { display: '-webkit-box', webkitBoxOrient: 'vertical', webkitLineClamp: String(node.maxLines ?? 2), overflow: 'hidden' });
      return h('p', { style: st }, interp(node.value, state));
    }
    case 'badge':
      return h('span', { style: { background: TOKENS[node.color] || TOKENS.tertiary, color: 'var(--lg-on-primary, #fff)', borderRadius: '999px', padding: '1px 8px', fontSize: '11px' } }, interp(node.text, state));
    case 'icon': {
      const st = { fontSize: (node.size ?? 22) + 'px', lineHeight: 1 };
      const c = colorOf(node.color); if (c) st.color = c;
      return h('span', { style: st }, iconGlyph(node.name));
    }
    case 'progress': {
      const v = parseFloat(state[node.key] ?? 0) || 0;
      const pct = Math.max(0, Math.min(100, v / (node.max || 100) * 100));
      return h('div', { style: { display: 'flex', alignItems: 'center', gap: '8px', width: '100%' } }, [
        h('div', { key: 'b', style: { flex: 1, height: '6px', borderRadius: '3px', background: 'var(--lg-surface-3)' } },
          h('div', { style: { width: pct + '%', height: '100%', borderRadius: '3px', background: TOKENS.primary, transition: 'width .3s' } })),
        h('span', { key: 't', style: { fontSize: '11px', color: 'var(--lg-text-2)', fontVariantNumeric: 'tabular-nums' } }, (state[node.key] ?? '0') + (node.unit || ''))
      ]);
    }
    case 'sparkline': return h(Sparkline, { node, state });
    case 'gauge': return h(Gauge, { node, state });
    case 'image': {
      const src = interp(node.src, state);
      const url = /^(https?:|\/|\.)/.test(src) ? src : './' + src;
      return h('img', {
        src: url,
        style: { width: '100%', height: (node.height ?? 160) + 'px', objectFit: 'cover', borderRadius: '10px', cursor: node.script ? 'pointer' : 'default' },
        onClick: node.script ? () => run(node.script, node.fixed || {}, node) : undefined
      });
    }
    case 'kv':
      return h('div', { style: { display: 'flex', flexDirection: 'column', gap: '3px', width: '100%' } },
        (node.keys || []).map(k =>
          h('div', { key: k, style: { display: 'flex', justifyContent: 'space-between', fontSize: '12px' } }, [
            h('span', { style: { color: 'var(--lg-text-2)' } }, k),
            h('span', { style: { fontVariantNumeric: 'tabular-nums' } }, state[k] ?? '—')
          ])));
    case 'list': {
      let items = [];
      try { items = JSON.parse(state[node.key] || '[]'); } catch (e) { }
      if (!Array.isArray(items)) items = [];
      const show = items.slice(-(node.max || 5)).reverse();
      return h('div', { style: { display: 'flex', flexDirection: 'column', gap: '3px', width: '100%', fontSize: '12px' } },
        show.length ? show.map((it, i) => h('div', { key: i, style: { padding: '2px 0', borderBottom: '1px solid var(--lg-outline)' } }, typeof it === 'object' ? JSON.stringify(it) : String(it)))
          : [h('div', { key: 'e', style: { color: 'var(--lg-text-3)' } }, node.empty || '暂无记录')]);
    }
    // 输入
    case 'toggle': {
      const key = node.binding || node.stateKey || node.id || '';
      const cur = isOn(state[key]);
      return h('label', { style: { display: 'flex', alignItems: 'center', justifyContent: 'space-between', width: '100%', fontSize: '13px', cursor: 'pointer' } }, [
        h('span', null, interp(node.label, state)),
        h('input', {
          type: 'checkbox', checked: cur,
          onChange: e => {
            const nv = String(e.target.checked);
            if (key) setState(key, nv);
            if (node.script) run(node.script, { ...(node.fixed || {}), ...(node.binding ? { [node.binding]: nv } : {}) }, node);
          }
        })
      ]);
    }
    case 'slider': {
      const key = node.binding || node.stateKey || '';
      const v = parseFloat(state[key] ?? node.min ?? 0);
      return h('div', { style: { width: '100%' } }, [
        node.label ? h('div', { key: 'l', style: { fontSize: '12px', color: 'var(--lg-text-2)', marginBottom: '2px' } }, interp(node.label, state) + '：' + v + (node.unit || '')) : null,
        h('input', {
          key: 'r', type: 'range', min: node.min ?? 0, max: node.max ?? 100, step: node.step ?? 1, value: v,
          style: { width: '100%' },
          onInput: e => { if (key) setState(key, e.target.value); },
          onChange: e => { if (node.script) run(node.script, { ...(node.fixed || {}), ...(node.binding ? { [node.binding]: e.target.value } : {}) }, node); }
        })
      ]);
    }
    case 'segmented': {
      const key = node.binding || node.stateKey || '';
      const cur = state[key] ?? '';
      return h('div', null, [
        node.label ? h('div', { key: 'l', style: { fontSize: '12px', color: 'var(--lg-text-2)', marginBottom: '4px' } }, interp(node.label, state)) : null,
        h('div', { key: 'b', style: { display: 'flex', gap: '4px', flexWrap: 'wrap' } },
          (node.options || []).map(opt => h('button', {
            key: opt,
            style: { padding: '4px 10px', fontSize: '12px', borderRadius: '8px', border: '1px solid ' + (opt === cur ? TOKENS.primary : 'var(--lg-outline)'), background: opt === cur ? 'rgba(110,138,255,.3)' : 'transparent', color: 'inherit' },
            onClick: () => {
              if (key) setState(key, opt);
              if (node.script) run(node.script, { ...(node.fixed || {}), ...(node.binding ? { [node.binding]: opt } : {}) }, node);
            }
          }, opt)))
      ]);
    }
    case 'select': {
      const key = node.binding || node.stateKey || '';
      return h('label', { style: { display: 'flex', alignItems: 'center', gap: '8px', fontSize: '13px', width: '100%' } }, [
        h('span', { style: { color: 'var(--lg-text-2)', fontSize: '12px' } }, interp(node.label, state)),
        h('select', {
          value: state[key] ?? '',
          style: { flex: 1, background: 'var(--lg-surface-3)', color: 'inherit', border: '1px solid var(--lg-outline)', borderRadius: '8px', padding: '5px 8px' },
          onChange: e => {
            if (key) setState(key, e.target.value);
            if (node.script) run(node.script, { ...(node.fixed || {}), ...(node.binding ? { [node.binding]: e.target.value } : {}) }, node);
          }
        }, [h('option', { key: '_', value: '' }, '选择…')].concat((node.options || []).map(o => h('option', { key: o, value: o }, o))))
      ]);
    }
    case 'textfield': return h(TextField_, { node, state, run, setState });
    case 'stepper': {
      const key = node.key || '';
      const v = parseFloat(state[key] ?? 0) || 0;
      const clamp = x => Math.max(node.min ?? 0, Math.min(node.max ?? 100, x));
      const stepTo = nv => {
        if (key) setState(key, String(nv));
        if (node.script) run(node.script, { [key || 'value']: String(nv) }, node);
      };
      const btn = { padding: '2px 12px', fontSize: '15px', borderRadius: '8px', border: '1px solid var(--lg-outline)', background: 'transparent', color: 'inherit' };
      return h('div', { style: { display: 'flex', alignItems: 'center', gap: '10px' } }, [
        node.label ? h('span', { key: 'l', style: { fontSize: '12px', color: 'var(--lg-text-2)' } }, interp(node.label, state)) : null,
        h('button', { key: '-', style: btn, onClick: () => stepTo(clamp(v - (node.step ?? 1))) }, '−'),
        h('span', { key: 'v', style: { fontVariantNumeric: 'tabular-nums', fontSize: '14px' } }, String(v) + (node.unit || '')),
        h('button', { key: '+', style: btn, onClick: () => stepTo(clamp(v + (node.step ?? 1))) }, '+')
      ]);
    }
    // 动作
    case 'button':
      return h('button', {
        style: { padding: '7px 16px', borderRadius: '10px', border: 'none', background: TOKENS.primary, color: 'var(--lg-on-primary, #fff)', fontSize: '13px' },
        onClick: async () => {
          if (node.confirm && !(await confirm(node.confirm))) return;
          if (node.script) run(node.script, node.fixed || {}, node);
        }
      }, (node.icon ? iconGlyph(node.icon) + ' ' : '') + interp(node.label, state));
    case 'actionrow':
      return h('div', { style: { display: 'flex', gap: '6px', flexWrap: 'wrap' } },
        (node.actions || []).map((a, i) => h('button', {
          key: i,
          style: { padding: '4px 10px', fontSize: '12px', borderRadius: '8px', border: '1px solid var(--lg-outline)', background: 'transparent', color: 'inherit' },
          onClick: () => { if (a.script) run(a.script, a.fixed || {}, node); }
        }, (a.icon ? iconGlyph(a.icon) + ' ' : '') + interp(a.label, state))));
    case 'link': {
      const open = () => {
        if (node.url) window.open(interp(node.url, state), '_blank');
        else if (node.panel) { try { PyAssist.toast('跳面板「' + node.panel + '」（Web 端不支持，去面板页打开）'); } catch (e) { } }
      };
      return h('button', {
        style: { padding: '5px 12px', fontSize: '12px', borderRadius: '8px', border: '1px solid var(--lg-outline)', background: 'transparent', color: TOKENS.tertiary },
        onClick: open
      }, iconGlyph(node.icon || 'link') + ' ' + interp(node.label, state));
    }
    default:
      return h('span', { style: { color: TOKENS.error, fontSize: '11px' } }, '未知原语: ' + node.type);
  } };
  return wrap(render_());
}

/** 文本输入（受控提交：Enter/失焦提交，numeric 非数字拒收，min<max 值域钳制）。 */
function TextField_({ node, state, run, setState }) {
  const key = node.binding || node.stateKey || '';
  const commit = (raw) => {
    let v = raw;
    if (node.numeric) {
      if (!/^-?\d+(\.\d+)?$/.test(raw)) return;
      let n = parseFloat(raw);
      if ((node.min ?? 0) < (node.max ?? 0)) n = Math.max(node.min, Math.min(node.max, n));
      v = String(n);
    }
    if (key) setState(key, v);
    if (node.script) run(node.script, key ? { [key]: v } : {}, node);
  };
  return h('label', { style: { display: 'flex', alignItems: 'center', gap: '8px', width: '100%' } }, [
    node.label ? h('span', { style: { fontSize: '12px', color: 'var(--lg-text-2)' } }, interp(node.label, state)) : null,
    h('input', {
      type: node.numeric ? 'number' : 'text',
      placeholder: node.hint || '',
      defaultValue: state[key] ?? '',
      style: { flex: 1, background: 'var(--lg-surface-3)', border: '1px solid var(--lg-outline)', borderRadius: '8px', padding: '6px 8px', color: 'inherit', fontSize: '13px' },
      onKeyDown: e => { if (e.key === 'Enter') commit(e.target.value); },
      onBlur: e => commit(e.target.value)
    }),
    node.unit ? h('span', { style: { fontSize: '12px', color: 'var(--lg-text-3)' } }, node.unit) : null
  ]);
}

/** 迷你趋势图（canvas）：状态值逗号分隔数字序列；threshold>0 虚线；key2 叠加对比色；labels 标最值。 */
function Sparkline({ node, state }) {
  const ref = { current: null };
  const draw = (cv) => {
    if (!cv) return;
    const w = cv.width = cv.offsetWidth * 2, hgt = cv.height = (node.height ?? 40) * 2;
    const ctx = cv.getContext('2d');
    const parse = k => String(state[k] || '').split(',').map(s => parseFloat(s)).filter(n => !isNaN(n));
    const a = parse(node.key), b = node.key2 ? parse(node.key2) : [];
    const all = a.concat(b).concat(node.threshold > 0 ? [node.threshold] : []);
    if (all.length === 0) { return; }
    const min = Math.min(...all), max = Math.max(...all), span = (max - min) || 1;
    const plot = (arr, color) => {
      if (arr.length < 2) return;
      ctx.strokeStyle = color; ctx.lineWidth = 3; ctx.beginPath();
      arr.forEach((v, i) => {
        const x = i / (arr.length - 1) * (w - 8) + 4, y = hgt - 6 - (v - min) / span * (hgt - 12);
        i === 0 ? ctx.moveTo(x, y) : ctx.lineTo(x, y);
      });
      ctx.stroke();
    };
    if (node.threshold > 0) {
      ctx.strokeStyle = cssVar('--lg-text-3', 'rgba(128,128,128,.5)'); ctx.setLineDash([6, 6]); ctx.lineWidth = 2;
      const y = hgt - 6 - (node.threshold - min) / span * (hgt - 12);
      ctx.beginPath(); ctx.moveTo(0, y); ctx.lineTo(w, y); ctx.stroke(); ctx.setLineDash([]);
    }
    plot(a, resolveColor(TOKENS[node.color] || TOKENS.primary));
    plot(b, resolveColor(TOKENS.tertiary));
    if (node.labels && a.length) {
      ctx.fillStyle = cssVar('--lg-text-2', 'rgba(128,128,128,.85)'); ctx.font = '18px system-ui';
      ctx.fillText(String(Math.max(...a)), 6, 20);
      ctx.fillText(String(Math.min(...a)), 6, hgt - 8);
    }
  };
  return h('canvas', {
    ref: el => { ref.current = el; if (el) setTimeout(() => draw(el), 0); },
    style: { width: '100%', height: (node.height ?? 40) + 'px' }
  });
}

/** 仪表盘（canvas）：270° 弧表 + 中心数值。 */
function Gauge({ node, state }) {
  const draw = cv => {
    if (!cv) return;
    const size = cv.width = cv.offsetWidth * 2;
    cv.height = size * 0.72;
    const ctx = cv.getContext('2d');
    const v = parseFloat(state[node.key] ?? 0) || 0;
    const pct = Math.max(0, Math.min(1, v / (node.max || 100)));
    const cx = size / 2, cy = cv.height * 0.78, r = size * 0.36;
    const a0 = Math.PI * 0.75, a1 = Math.PI * 2.25;
    ctx.lineCap = 'round';
    ctx.lineWidth = size * 0.045;
    ctx.strokeStyle = cssVar('--lg-outline', 'rgba(128,128,128,.25)');
    ctx.beginPath(); ctx.arc(cx, cy, r, a0, a1); ctx.stroke();
    ctx.strokeStyle = resolveColor(TOKENS[node.color] || TOKENS.primary);
    ctx.beginPath(); ctx.arc(cx, cy, r, a0, a0 + (a1 - a0) * pct); ctx.stroke();
    ctx.fillStyle = cssVar('--lg-text-1', 'rgba(255,255,255,.92)');
    ctx.font = '600 ' + Math.round(size * 0.16) + 'px system-ui';
    ctx.textAlign = 'center';
    ctx.fillText(String(state[node.key] ?? '0') + (node.unit || ''), cx, cy + size * 0.02);
  };
  return h('canvas', {
    ref: el => { if (el) setTimeout(() => draw(el), 0); },
    style: { width: '100%', height: 'auto', aspectRatio: '1.4' }
  });
}

/** 原语树入口（editor 非空=编辑态：节点可点选，见 Primitive）。 */
export function PrimitiveTree({ tree, state, run, setState, confirm, editor }) {
  return h('div', { style: { display: 'flex', flexDirection: 'column', gap: '8px', width: '100%' } },
    (tree || []).map((n, i) => h(Primitive, { key: i, node: n, state, run, setState, confirm, editor, path: '' + i })));
}

/** 图标键 → 字形（面板 PanelIcons 的 Web 端近似：键命中表，未命中且像 emoji 原文用，否则默认点）。 */
function iconGlyph(name) {
  if (!name) return '•';
  if (ICON_MAP[name]) return ICON_MAP[name];
  return /[^\x00-\x7F]/.test(name) ? name : '•';
}

const ICON_MAP = {
  phone: '📱', home: '🏠', light: '💡', fan: '🌀', ac: '❄️', tv: '📺', lock: '🔒', door: '🚪',
  camera: '📷', weather: '🌤', music: '🎵', play: '▶️', pause: '⏸️', stop: '⏹️', bolt: '⚡',
  power: '🔌', battery: '🔋', wifi: '📶', bluetooth: '🔵', clock: '🕐', alarm: '⏰',
  calendar: '📅', mail: '📧', message: '💬', bell: '🔔', star: '⭐', heart: '❤️',
  check: '✅', close: '❌', plus: '➕', minus: '➖', refresh: '🔄', download: '⬇️', upload: '⬆️',
  folder: '📁', file: '📄', search: '🔍', settings: '⚙️', link: '🔗', run: '▶️',
  water: '💧', plant: '🌱', pet: '🐾', car: '🚗', moon: '🌙', sun: '☀️', cloud: '☁️',
  rain: '🌧️', snow: '❄️', temp: '🌡️', humid: '💦', money: '💰', book: '📖', tool: '🔧'
};
