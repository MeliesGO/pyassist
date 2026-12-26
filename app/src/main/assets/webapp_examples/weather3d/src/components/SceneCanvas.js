// 3D 舞台组件（全屏铺底）：renderer/scene/camera/灯光 + buildEffect 组装 + RAF 循环 + FPS 上报。
// 性能纪律（避坑模式，勿改）：
//   1. 调用方用 key=<类型>_<档位> 控制重建——特效参数变化必须整场景重建，不要在 RAF 闭包里读 state；
//   2. useEffect 清理里 cancelAnimationFrame + fx.dispose() + renderer.dispose() + 清空容器；
//   3. 循环内需要的最新值走闭包捕获的本次挂载值（重建即新闭包），不跨帧读 React state。
import { html } from 'appkit';
import { useEffect, useRef } from 'preact/hooks';
import * as THREE from 'three';
import { buildEffect } from './effects.js';
import { TYPE_BG } from '../theme.js';

/**
 * @param {string} type 天气类型（theme.js typeOf 产出）
 * @param {number} level 粒子数（LEVELS[i].n）
 * @param {Function} onFps 每秒 FPS 上报
 */
export function SceneCanvas({ type, level, onFps }) {
  const ref = useRef(null);
  useEffect(() => {
    const el = ref.current;
    const renderer = new THREE.WebGLRenderer({ antialias: true });
    const w = el.clientWidth, h = el.clientHeight;
    renderer.setSize(w, h);
    renderer.setPixelRatio(Math.min(window.devicePixelRatio, 2));
    el.appendChild(renderer.domElement);

    const scene = new THREE.Scene();
    scene.background = new THREE.Color(TYPE_BG[type] || 0x141e2c);
    const camera = new THREE.PerspectiveCamera(55, w / h, 0.1, 100);
    camera.position.set(0, 1.4, 7);
    scene.add(new THREE.AmbientLight(0xffffff, 0.55));
    const dir = new THREE.DirectionalLight(0xffffff, 0.8);
    dir.position.set(4, 8, 3);
    scene.add(dir);

    const fx = buildEffect(type, level, scene);
    let raf = 0, last = performance.now(), frames = 0, fpsT = last;
    const loop = (now) => {
      const dt = Math.min((now - last) / 1000, 0.05);
      last = now;
      const t = now / 1000;
      fx.tick(t, dt);
      camera.position.x = Math.sin(t * 0.12) * 0.35;
      camera.lookAt(0, 1.4, 0);
      renderer.render(scene, camera);
      frames++;
      if (now - fpsT >= 1000) { onFps(Math.round(frames * 1000 / (now - fpsT))); frames = 0; fpsT = now; }
      raf = requestAnimationFrame(loop);
    };
    raf = requestAnimationFrame(loop);
    return () => { cancelAnimationFrame(raf); fx.dispose(); renderer.dispose(); el.innerHTML = ''; };
  }, [type, level]);
  return html`<div ref=${ref} style="position:absolute;inset:0" />`;
}
