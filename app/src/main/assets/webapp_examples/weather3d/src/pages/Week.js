// 「七日」页：统计瓦片 + 逐日列表 + 空态引导 + 底部 TabBar（演示多页路由与数据组件）
import { html } from 'appkit';
import { Btn, EmptyState, GlassCard, Grid, IconBtn, ListItem, SectionTitle, StatTile, TabBar, TopBar } from 'ui';
import { ThemeShell } from '../components/ThemeShell.js';
import { refresh } from '../api.js';
import { store, useDays } from '../store.js';
import { THEMES, typeOf } from '../theme.js';

const TABS = [
  { path: '/', icon: '🌤', label: '今日' },
  { path: '/week', icon: '📅', label: '七日' },
];

export default function Week() {
  const days = useDays();
  const loading = store.use('loading');
  // 主题随今天天气（与今日页同源）
  const theme = THEMES[typeOf(days && days.length ? days[0].code : null)] || THEMES.cloudy;

  let stats = null;
  if (days && days.length) {
    const avg = (k) => Math.round(days.reduce((s, d) => s + d[k], 0) / days.length);
    stats = { max: avg('max'), min: avg('min'), rain: days.filter((d) => d.code >= 51).length };
  }

  return html`
    <${ThemeShell} theme=${theme}>
      <${TopBar} title="七日天气"
        left=${html`<${IconBtn} icon="‹" label="返回" onClick=${() => { location.hash = '#/'; }} />`} />

      <div style="flex:1;overflow-y:auto;padding-bottom:84px">
        ${days ? html`
          <${GlassCard}>
            <${Grid} cols=${3}>
              <${StatTile} value=${stats.max} unit="°" label="平均高温" />
              <${StatTile} value=${stats.min} unit="°" label="平均低温" />
              <${StatTile} value=${stats.rain} unit="天" label="降雨日数" />
            <//>
          <//>
          <${SectionTitle}>逐日<//>
          <${GlassCard} style="padding:4px 14px">
            ${days.map((d) => html`<${ListItem} key=${d.date} icon=${d.icon}
              title=${d.week + ' · ' + d.date.slice(5)} sub=${d.text}
              right=${d.min + '° / ' + d.max + '°'} />`)}
          <//>
        ` : html`
          <${GlassCard}>
            <${EmptyState} icon="🌦" text="还没有天气数据"
              action=${html`<${Btn} variant="primary" onClick=${refresh} disabled=${loading}>
                ${loading ? '拉取中…' : '立即拉取'}<//>`} />
          <//>`}
      </div>

      <${TabBar} items=${TABS} current="/week" />
    <//>`;
}
