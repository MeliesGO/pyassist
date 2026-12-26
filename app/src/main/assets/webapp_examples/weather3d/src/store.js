import { useMemo } from 'preact/hooks';
import { createStore, usePyState } from 'appkit';

// 全局状态集中在这里：页面 store.use(key) 订阅，store.set(key, val) 写入
export const store = createStore({
  sel: 0,          // 选中的日卡下标（驱动 3D 特效与主题）
  levelIdx: 1,     // 粒子密度档位（LEVELS 下标）
  fps: 0,          // 场景 FPS 角标
  loading: false,  // 刷新中
  status: '点刷新拉取天气',
});

// weather_days（logic/format.js 写入的 JSON 串）→ 解析后的日数组；两个页面共用这一个绑定。
// usePyState：初读 getState，panel.set 变更经 onState 推送自动上屏。
export function useDays() {
  const [raw] = usePyState('weather_days', null);
  return useMemo(() => {
    if (!raw) return null;
    try {
      const d = JSON.parse(raw);
      return Array.isArray(d) ? d : null;
    } catch (e) { return null; }
  }, [raw]);
}
