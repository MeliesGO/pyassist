// 「今日」页：3D 场景全屏铺底 + 顶栏（状态/FPS/刷新）+ 超大温度 + 日卡横条 + 密度分段
// 场景重建纪律：SceneCanvas 挂 key=<类型>_<粒子数>，选中日/档位变化即整场景销毁重建（见组件头注释）
import { html } from 'appkit';
import { Badge, Btn, GlassCard, IconBtn, Row, Segmented } from 'ui';
import { SceneCanvas } from '../components/SceneCanvas.js';
import { ThemeShell } from '../components/ThemeShell.js';
import { refresh } from '../api.js';
import { store, useDays } from '../store.js';
import { FONT_NUM, LEVELS, THEMES, TYPE_LABEL, typeOf } from '../theme.js';

export default function Today() {
  const days = useDays();
  const sel = store.use('sel');
  const levelIdx = store.use('levelIdx');
  const fps = store.use('fps');
  const status = store.use('status');
  const loading = store.use('loading');

  const day = days && days.length ? days[Math.min(sel, days.length - 1)] : null;
  const type = typeOf(day ? day.code : null);
  const theme = THEMES[type] || THEMES.cloudy;
  const level = LEVELS[levelIdx] || LEVELS[1];

  const tileStyle = (i) => 'min-width:76px;padding:10px 4px;text-align:center;flex-shrink:0;'
    + 'cursor:pointer;transition:all .25s ease;'
    + 'border:1px solid ' + (i === sel ? theme.accent : 'rgba(255,255,255,.10)') + ';'
    + (i === sel ? 'transform:translateY(-3px);' : '');

  return html`
    <${ThemeShell} theme=${theme} scene=${html`
      <${SceneCanvas} key=${type + '_' + level.n} type=${type} level=${level.n}
        onFps=${(v) => store.set('fps', v)} />`}>

      <!-- 顶栏：地点 + 状态 / FPS + 刷新 + 七日页入口 -->
      <${Row} justify="space-between">
        <div style="flex:1;min-width:0">
          <div style="font-size:15px;font-weight:600;letter-spacing:.02em">北京</div>
          <div style="font-size:11px;color:rgba(255,255,255,.55);margin-top:2px">${status}</div>
        </div>
        <${Badge} variant="ok">${fps} FPS<//>
        <${Btn} size="sm" onClick=${refresh} disabled=${loading}>${loading ? '刷新中…' : '刷新'}<//>
        <${IconBtn} icon="📅" label="七日" onClick=${() => { location.hash = '#/week'; }} />
      <//>

      <!-- 主信息：超大温度（tabular-nums 等宽数字防跳动）+ 天气文案；hero 字号超组件语义，保留定制 -->
      <div style="margin-top:auto;margin-bottom:14px">
        <div style=${'font-size:13px;font-weight:600;letter-spacing:.06em;margin-bottom:2px;transition:color .6s;color:' + theme.accent}>
          ${day ? (sel === 0 ? '今天' : day.week) + ' · ' + (TYPE_LABEL[type] || day.text) : '7 日天气'}
        </div>
        <div style="display:flex;align-items:flex-end;gap:12px">
          <span style=${FONT_NUM + 'font-size:64px;font-weight:200;line-height:1;letter-spacing:-.02em'}>
            ${day ? day.max + '°' : '--'}
          </span>
          <span style=${FONT_NUM + 'font-size:16px;color:rgba(255,255,255,.6);padding-bottom:8px'}>
            ${day ? '低 ' + day.min + '°' : ''}
          </span>
          <span style="font-size:34px;padding-bottom:2px">${day ? day.icon : '⛅'}</span>
        </div>
      </div>

      <!-- 日卡横条（玻璃卡；选中=主题色描边 + 上浮） -->
      <div style="display:flex;gap:8px;overflow-x:auto;padding-bottom:4px;scrollbar-width:none">
        ${days ? days.map((d, i) => html`
          <${GlassCard} key=${d.date} style=${tileStyle(i)} onClick=${() => store.set('sel', i)}>
            <div style=${'font-size:11px;font-weight:' + (i === sel ? '600' : '400') + ';'
              + 'color:' + (i === sel ? theme.accent : 'rgba(255,255,255,.55)')}>${i === 0 ? '今天' : d.week}</div>
            <div style="font-size:22px;margin:6px 0 2px">${d.icon}</div>
            <div style=${FONT_NUM + 'font-size:12px;color:rgba(255,255,255,.85)'}>
              ${d.min}°<span style="color:rgba(255,255,255,.45)"> / ${d.max}°</span>
            </div>
          <//>`) : html`
          <${GlassCard} style="padding:14px 18px;cursor:pointer" onClick=${refresh}>
            <span style="font-size:13px;color:rgba(255,255,255,.7)">暂无数据 · 点我拉取</span>
          <//>`}
      </div>

      <!-- 底栏：密度分段控件（切档位 = key 重建场景） -->
      <div style="margin-top:10px">
        <${Segmented} value=${String(levelIdx)}
          options=${LEVELS.map((lv, i) => ({ value: String(i), label: lv.label + (lv.n >= 8000 ? ' ' + lv.n / 1000 + 'k' : '') }))}
          onChange=${(v) => store.set('levelIdx', Number(v))} />
      </div>
      <div style="font-size:10px;color:rgba(255,255,255,.35);margin-top:8px;text-align:center">
        Python 取数 · JS 格式化 · three.js 场景 · 点卡片切换当天特效
      </div>
    <//>`;
}
