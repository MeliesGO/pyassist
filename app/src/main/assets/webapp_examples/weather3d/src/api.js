import { api } from 'appkit';
import { store } from './store.js';

// 后端调用收口：页面一律从这里调容器脚本，禁止直接 PyAssist.runScript。
// 取数链路与旧版一致：py/weather.py 网络取数（写 weather_raw）→ logic/format.js 格式化（写 weather_days）
// → panel.set 状态推送上屏；脚本失败 api.* 会 reject（中文错误），这里落到状态栏。
export async function refresh() {
  store.set('loading', true);
  store.set('status', 'Python 正在取数…');
  try {
    await api.py('py/weather.py', {});
    store.set('status', 'JS 正在格式化…');
    await api.logic('logic/format.js', {});
    store.set('status', '更新于 ' + new Date().toLocaleTimeString());
    if (window.PyAssist && PyAssist.toast) PyAssist.toast('天气已更新');
  } catch (e) {
    store.set('status', (e && e.message) || String(e));
  } finally {
    store.set('loading', false);
  }
}
