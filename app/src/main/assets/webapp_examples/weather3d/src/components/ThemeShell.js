// 主题壳：天气主题渐变铺底 + 可选 3D 场景层 + 双层过渡罩（顶部清透、底部沉入主题色保文字可读）
// 两个页面共用——视觉与旧版单文件一致（0.6s 主题渐变过渡）。
import { html } from 'appkit';

/**
 * @param {Object} theme THEMES 条目（bg/accent/veil）
 * @param {*} [scene] 可选 3D 场景层（SceneCanvas vnode，铺在过渡罩之下）
 * @param {*} children 页面内容（相对层 z-index:1 的纵向 flex 列）
 */
export function ThemeShell({ theme, scene, children }) {
  return html`<div style=${'position:fixed;inset:0;color:#f2f5f8;overflow:hidden;'
    + 'font-family:system-ui,-apple-system,sans-serif;transition:background .6s ease;background:' + theme.bg}>
    ${scene || null}
    <div style=${'position:absolute;inset:0;pointer-events:none;'
      + 'background:linear-gradient(180deg,rgba(0,0,0,.18) 0%,rgba(0,0,0,0) 34%,rgba(10,14,20,.55) 78%,rgba(10,14,20,.78) 100%)'} />
    <div style=${'position:absolute;inset:0;pointer-events:none;transition:background .6s ease;background:' + theme.veil} />
    <div style="position:relative;z-index:1;height:100%;display:flex;flex-direction:column;padding:16px 16px 14px;box-sizing:border-box">
      ${children}
    </div>
  </div>`;
}
