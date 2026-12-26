// 场景特效构建器（云/日/雾/雷雨）与组装入口 buildEffect。
// 每个构建器返回 {tick(t,dt), dispose()}——dispose 里清 geometry/material/贴图/灯（three.js 性能纪律）。
import * as THREE from 'three';
import { rainFX, snowFX } from './fxParticles.js';

const CLOUD_GEO = new THREE.SphereGeometry(0.5, 12, 10);
function makeCloud(x, y, z, scale, color, opacity) {
  const g = new THREE.Group();
  const mat = new THREE.MeshLambertMaterial({ color, transparent: true, opacity });
  for (let i = 0; i < 7; i++) {
    const s = new THREE.Mesh(CLOUD_GEO, mat);
    s.position.set((Math.random() - 0.5) * 1.7, (Math.random() - 0.5) * 0.45, (Math.random() - 0.5) * 0.6);
    const r = 0.5 + Math.random() * 0.6;
    s.scale.set(r * 1.7, r, r);
    g.add(s);
  }
  g.position.set(x, y, z);
  g.scale.setScalar(scale);
  return g;
}

export function cloudsFX(scene, { count = 3, color = 0xf2f4f6, opacity = 0.85, dark = false, speed = 0.25 }) {
  const group = new THREE.Group();
  const clouds = [];
  for (let i = 0; i < count; i++) {
    const c = makeCloud((Math.random() - 0.5) * 10, 2.6 + Math.random() * 1.4, -1 - Math.random() * 3,
      0.9 + Math.random() * 0.8, dark ? 0x6b7178 : color, opacity);
    clouds.push({ c, v: speed * (0.6 + Math.random() * 0.8) });
    group.add(c);
  }
  scene.add(group);
  return {
    tick(t, dt) {
      for (const { c, v } of clouds) {
        c.position.x += v * dt;
        if (c.position.x > 8) c.position.x = -8;
      }
    },
    dispose() { scene.remove(group); group.traverse(o => { if (o.material) o.material.dispose(); }); }
  };
}

export function sunFX(scene) {
  const group = new THREE.Group();
  const sun = new THREE.Mesh(
    new THREE.SphereGeometry(0.9, 32, 32),
    new THREE.MeshBasicMaterial({ color: 0xffd76a })
  );
  group.add(sun);
  const light = new THREE.PointLight(0xffd700, 2.2, 25);
  group.add(light);
  const cv = document.createElement('canvas');
  cv.width = cv.height = 128;
  const g2 = cv.getContext('2d');
  const grad = g2.createRadialGradient(64, 64, 0, 64, 64, 64);
  grad.addColorStop(0, 'rgba(255,220,120,1)');
  grad.addColorStop(0.35, 'rgba(255,190,80,0.55)');
  grad.addColorStop(1, 'rgba(255,180,60,0)');
  g2.fillStyle = grad;
  g2.fillRect(0, 0, 128, 128);
  const glowTex = new THREE.CanvasTexture(cv);
  const glow = new THREE.Sprite(new THREE.SpriteMaterial({
    map: glowTex, transparent: true, depthWrite: false, blending: THREE.AdditiveBlending
  }));
  glow.scale.setScalar(4);
  group.add(glow);
  group.position.set(0, 2.4, -1.5);
  scene.add(group);
  return {
    tick(t) {
      sun.rotation.y = t * 0.15;
      glow.scale.setScalar(3.8 + Math.sin(t * 1.6) * 0.25);
    },
    dispose() {
      scene.remove(group);
      sun.geometry.dispose(); sun.material.dispose();
      glow.material.map.dispose(); glow.material.dispose();
    }
  };
}

export function stormFX(scene, count) {
  const rain = rainFX(scene, count, { heavy: true });
  const clouds = cloudsFX(scene, { count: 4, dark: true, opacity: 0.92, speed: 0.35 });
  const flash = new THREE.PointLight(0xe6d8b3, 0, 30, 0.8);
  flash.position.set(0, 4.5, -2);
  scene.add(flash);
  let nextFlash = 1 + Math.random() * 3, flashLeft = 0;
  return {
    tick(t, dt) {
      rain.tick(t, dt);
      clouds.tick(t, dt);
      nextFlash -= dt;
      if (nextFlash <= 0) {
        flashLeft = 0.10 + Math.random() * 0.14;
        flash.intensity = 60;
        flash.position.x = (Math.random() - 0.5) * 8;
        nextFlash = 1.5 + Math.random() * 4;
      }
      if (flashLeft > 0) {
        flashLeft -= dt;
        if (flashLeft <= 0) flash.intensity = 0;
      }
    },
    dispose() { rain.dispose(); clouds.dispose(); scene.remove(flash); }
  };
}

export function fogFX(scene) {
  scene.fog = new THREE.FogExp2(0x9aa5ad, 0.055);
  const clouds = cloudsFX(scene, { count: 4, color: 0xb9c0c4, opacity: 0.5, speed: 0.12 });
  return {
    tick(t, dt) { clouds.tick(t, dt); },
    dispose() { scene.fog = null; clouds.dispose(); }
  };
}

// 特效组装：天气类型 + 粒子数 → 组合特效（tick 广播给各子特效）
export function buildEffect(type, count, scene) {
  const parts = [];
  switch (type) {
    case 'sun': parts.push(sunFX(scene)); break;
    case 'partly': parts.push(sunFX(scene), cloudsFX(scene, { count: 2, speed: 0.18 })); break;
    case 'cloudy': parts.push(cloudsFX(scene, { count: 4, dark: true, speed: 0.2 })); break;
    case 'fog': parts.push(fogFX(scene)); break;
    case 'drizzle': parts.push(cloudsFX(scene, { count: 2, dark: true }), rainFX(scene, Math.floor(count * 0.4))); break;
    case 'rain': parts.push(cloudsFX(scene, { count: 3, dark: true }), rainFX(scene, count)); break;
    case 'heavyrain': parts.push(cloudsFX(scene, { count: 3, dark: true, opacity: 0.9 }), rainFX(scene, count, { heavy: true })); break;
    case 'snow': parts.push(cloudsFX(scene, { count: 2, speed: 0.15 }), snowFX(scene, count)); break;
    case 'storm': parts.push(stormFX(scene, count)); break;
    default: parts.push(cloudsFX(scene, { count: 3 }));
  }
  return {
    tick(t, dt) { parts.forEach(p => p.tick(t, dt)); },
    dispose() { parts.forEach(p => p.dispose()); }
  };
}
