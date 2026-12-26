// 天气类型/主题/档位共享常量（两个页面与 3D 场景共用）
// 主题随选中日天气类型切换（0.6s 渐变过渡），场景底色与页面渐变同表驱动

// WMO code → 特效类型
export function typeOf(code) {
  if (code == null) return 'cloudy';
  if (code === 0) return 'sun';
  if (code <= 2) return 'partly';
  if (code === 3) return 'cloudy';
  if (code === 45 || code === 48) return 'fog';
  if (code >= 51 && code <= 55) return 'drizzle';
  if (code >= 61 && code <= 65) return 'rain';
  if (code >= 71 && code <= 77) return 'snow';
  if (code >= 80 && code <= 82) return 'heavyrain';
  if (code >= 95) return 'storm';
  return 'cloudy';
}

export const TYPE_LABEL = { sun: '晴', partly: '多云', cloudy: '阴', fog: '雾', drizzle: '毛毛雨', rain: '雨', heavyrain: '暴雨', snow: '雪', storm: '雷雨' };
export const TYPE_BG = { sun: 0x1a2f4a, partly: 0x1c2833, cloudy: 0x1a1d21, fog: 0x23282c, drizzle: 0x16202e, rain: 0x141e2c, heavyrain: 0x101a26, snow: 0x24303c, storm: 0x0d1420 };

// 页面主题（随天气类型切换）：渐变底 + 强调色 + 场景上方过渡罩
export const THEMES = {
  sun: { bg: 'linear-gradient(165deg,#1b2a4a 0%,#3a2c1e 60%,#4a3315 100%)', accent: '#ffc86e', veil: 'rgba(255,170,60,.10)' },
  partly: { bg: 'linear-gradient(165deg,#18253c 0%,#24344e 60%,#2c3e5a 100%)', accent: '#9ecfff', veil: 'rgba(140,190,255,.08)' },
  cloudy: { bg: 'linear-gradient(165deg,#16191f 0%,#1f242c 60%,#262c35 100%)', accent: '#9fb4c8', veil: 'rgba(160,180,200,.07)' },
  fog: { bg: 'linear-gradient(165deg,#1d2126 0%,#272c31 60%,#2e343a 100%)', accent: '#c3ccd2', veil: 'rgba(190,200,205,.08)' },
  drizzle: { bg: 'linear-gradient(165deg,#101d30 0%,#16273e 60%,#1b3049 100%)', accent: '#7db8ff', veil: 'rgba(110,160,255,.09)' },
  rain: { bg: 'linear-gradient(165deg,#0e1826 0%,#14233a 60%,#182c48 100%)', accent: '#6aa9ff', veil: 'rgba(90,150,255,.10)' },
  heavyrain: { bg: 'linear-gradient(165deg,#0b1420 0%,#101d30 60%,#14253e 100%)', accent: '#5b9bff', veil: 'rgba(80,140,255,.11)' },
  snow: { bg: 'linear-gradient(165deg,#1c2733 0%,#263646 60%,#2f4356 100%)', accent: '#dff1ff', veil: 'rgba(220,240,255,.09)' },
  storm: { bg: 'linear-gradient(165deg,#0c1220 0%,#141226 60%,#1d1638 100%)', accent: '#b8a5ff', veil: 'rgba(150,120,255,.10)' }
};

// 密度档位（粒子数；雨/雪/雹/雷雨吃这个数）
export const LEVELS = [{ label: '流畅', n: 600 }, { label: '标准', n: 2000 }, { label: '极限', n: 8000 }, { label: '狂暴', n: 24000 }];

// 数字排版：等宽数字防跳动
export const FONT_NUM = 'font-variant-numeric:tabular-nums;';
