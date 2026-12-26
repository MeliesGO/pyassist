// JS 逻辑层：读原始天气 → 格式化为展示结构（周几/文案/图标）写回状态
// 演示分工：JS 负责数据格式化（容器逻辑层 JS 侧，无头 WebView 引擎执行）
const raw = pyassist.getState('weather_raw');
if (!raw) {
  console.log('无原始数据，请先运行 py/weather.py');
  return { ok: false, error: '暂无数据' };
}

const WMO = {
  0: ['晴', '☀️'], 1: ['多云', '⛅'], 2: ['多云', '🌥️'], 3: ['阴', '☁️'],
  45: ['雾', '🌫️'], 48: ['雾凇', '🌫️'],
  51: ['毛毛雨', '🌦️'], 53: ['毛毛雨', '🌦️'], 55: ['毛毛雨', '🌦️'],
  61: ['小雨', '🌧️'], 63: ['中雨', '🌧️'], 65: ['大雨', '🌧️'],
  71: ['小雪', '🌨️'], 73: ['中雪', '🌨️'], 75: ['大雪', '❄️'],
  80: ['阵雨', '🌦️'], 81: ['阵雨', '🌧️'], 82: ['暴雨', '⛈️'],
  95: ['雷雨', '⛈️'], 96: ['冰雹', '🌨️'], 99: ['冰雹', '🌨️']
};
const WEEK = ['周日', '周一', '周二', '周三', '周四', '周五', '周六'];

const d = JSON.parse(raw);
const days = d.days.map(x => {
  const info = WMO[x.code] || ['未知', '❓'];
  return {
    date: x.date,
    week: WEEK[new Date(x.date + 'T00:00:00').getDay()],
    code: x.code, text: info[0], icon: info[1],
    max: Math.round(x.max), min: Math.round(x.min)
  };
});

pyassist.setState('weather_days', JSON.stringify(days));
console.log('已格式化 ' + days.length + ' 天');
return { ok: true, count: days.length };
