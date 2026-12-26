// 实例化粒子特效（雨/雪/雹）：InstancedMesh + DynamicDrawUsage，每帧只更新矩阵。
// 每个构建器返回 {tick(t,dt), dispose()}——dispose 必须释放 geometry/material（three.js 性能纪律）。
import * as THREE from 'three';

export function rainFX(scene, count, { heavy = false } = {}) {
  const geo = new THREE.CylinderGeometry(0.008, 0.008, heavy ? 0.5 : 0.35, 5);
  const mat = new THREE.MeshBasicMaterial({ color: 0x9ecfff, transparent: true, opacity: 0.55 });
  const mesh = new THREE.InstancedMesh(geo, mat, count);
  mesh.instanceMatrix.setUsage(THREE.DynamicDrawUsage);
  mesh.frustumCulled = false;
  scene.add(mesh);
  const dummy = new THREE.Object3D();
  const parts = [];
  for (let i = 0; i < count; i++) {
    parts.push({ x: (Math.random() - 0.5) * 14, y: Math.random() * 12 - 2, z: (Math.random() - 0.5) * 10, v: (heavy ? 9 : 6) + Math.random() * 4 });
  }
  return {
    tick(t, dt) {
      for (let i = 0; i < count; i++) {
        const p = parts[i];
        p.y -= p.v * dt;
        if (p.y < -2.5) { p.y = 9 + Math.random() * 2; p.x = (Math.random() - 0.5) * 14; }
        dummy.position.set(p.x, p.y, p.z);
        dummy.rotation.z = 0.12;
        dummy.updateMatrix();
        mesh.setMatrixAt(i, dummy.matrix);
      }
      mesh.instanceMatrix.needsUpdate = true;
    },
    dispose() { scene.remove(mesh); geo.dispose(); mat.dispose(); }
  };
}

export function snowFX(scene, count) {
  const geo = new THREE.IcosahedronGeometry(0.035, 0);
  const mat = new THREE.MeshBasicMaterial({ color: 0xffffff, transparent: true, opacity: 0.9 });
  const mesh = new THREE.InstancedMesh(geo, mat, count);
  mesh.instanceMatrix.setUsage(THREE.DynamicDrawUsage);
  mesh.frustumCulled = false;
  scene.add(mesh);
  const dummy = new THREE.Object3D();
  const parts = [];
  for (let i = 0; i < count; i++) {
    parts.push({ x: (Math.random() - 0.5) * 14, y: Math.random() * 12 - 2, z: (Math.random() - 0.5) * 10, v: 0.8 + Math.random() * 1.2, drift: 0.3 + Math.random() * 0.5 });
  }
  return {
    tick(t, dt) {
      for (let i = 0; i < count; i++) {
        const p = parts[i];
        p.y -= p.v * dt;
        p.x += Math.sin(t + i) * p.drift * dt;
        if (p.y < -2.5) { p.y = 9 + Math.random() * 2; p.x = (Math.random() - 0.5) * 14; }
        dummy.position.set(p.x, p.y, p.z);
        dummy.rotation.x = t * 2 + i;
        dummy.rotation.y = t * 3 + i;
        dummy.updateMatrix();
        mesh.setMatrixAt(i, dummy.matrix);
      }
      mesh.instanceMatrix.needsUpdate = true;
    },
    dispose() { scene.remove(mesh); geo.dispose(); mat.dispose(); }
  };
}

export function hailFX(scene, count) {
  const geo = new THREE.IcosahedronGeometry(0.06, 0);
  const mat = new THREE.MeshBasicMaterial({ color: 0xd8ecff });
  const mesh = new THREE.InstancedMesh(geo, mat, count);
  mesh.instanceMatrix.setUsage(THREE.DynamicDrawUsage);
  mesh.frustumCulled = false;
  scene.add(mesh);
  const dummy = new THREE.Object3D();
  const parts = [];
  for (let i = 0; i < count; i++) {
    parts.push({ x: (Math.random() - 0.5) * 14, y: Math.random() * 12 - 2, z: (Math.random() - 0.5) * 10, v: 10 + Math.random() * 6 });
  }
  return {
    tick(t, dt) {
      for (let i = 0; i < count; i++) {
        const p = parts[i];
        p.y -= p.v * dt;
        if (p.y < -2.5) { p.y = 9 + Math.random() * 2; p.x = (Math.random() - 0.5) * 14; }
        dummy.position.set(p.x, p.y, p.z);
        dummy.updateMatrix();
        mesh.setMatrixAt(i, dummy.matrix);
      }
      mesh.instanceMatrix.needsUpdate = true;
    },
    dispose() { scene.remove(mesh); geo.dispose(); mat.dispose(); }
  };
}
