// 路由表：今日（全屏 3D 场景）+ 七日（列表页）；加页面 = src/pages/ 新建文件 + 这里加一行
export const routes = {
  '/': () => import('./pages/Today.js'),
  '/week': () => import('./pages/Week.js'),
};
