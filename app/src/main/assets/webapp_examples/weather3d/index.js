// 3D 天气示例（WebApp 2.0 骨架）：薄入口 = appkit createApp + 路由表
// 架构：src/app.js 路由 ｜ src/pages/ 页件 ｜ src/components/ 场景与特效 ｜ src/store.js 状态 ｜ src/api.js 后端收口
// 链路不变：刷新 → py/weather.py 取数 → logic/format.js 格式化 → panel.set 状态推送上屏
import { createApp } from 'appkit';
import { routes } from './src/app.js';

createApp({ routes });
