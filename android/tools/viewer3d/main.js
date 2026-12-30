// File Manager's 3D model viewer (runs inside a locked-down WebView; see ModelViewerActivity.kt).
//
// The page talks to the app only through console lines that start with "FM3D|" (the app listens to the console; there is no JavaScript
// bridge object in the page). The app talks to the page by calling window.fm3d.* . The model itself is fetched from "model" on the page's own
// private origin; companion files (textures, .bin, .mtl) from "res/<path>". Nothing else is reachable: the page has no network access.
import * as THREE from 'three';
import { OrbitControls } from 'three/examples/jsm/controls/OrbitControls.js';
import { RoomEnvironment } from 'three/examples/jsm/environments/RoomEnvironment.js';
import { GLTFLoader } from 'three/examples/jsm/loaders/GLTFLoader.js';
import { DRACOLoader } from 'three/examples/jsm/loaders/DRACOLoader.js';
import { MeshoptDecoder } from 'three/examples/jsm/libs/meshopt_decoder.module.js';
import { OBJLoader } from 'three/examples/jsm/loaders/OBJLoader.js';
import { MTLLoader } from 'three/examples/jsm/loaders/MTLLoader.js';
import { STLLoader } from 'three/examples/jsm/loaders/STLLoader.js';
import { PLYLoader } from 'three/examples/jsm/loaders/PLYLoader.js';
import { ColladaLoader } from 'three/examples/jsm/loaders/ColladaLoader.js';
import { ThreeMFLoader } from 'three/examples/jsm/loaders/3MFLoader.js';
import { FBXLoader } from 'three/examples/jsm/loaders/FBXLoader.js';

const params = new URLSearchParams(location.search);
const ext = (params.get('ext') || '').toLowerCase();
const status = document.getElementById('status');

function send(kind, data) { try { console.log('FM3D|' + kind + '|' + JSON.stringify(data === undefined ? {} : data)); } catch (e) { /* never let reporting break the viewer */ } }
function say(text, isError) {
  status.textContent = text || '';
  status.className = text ? (isError ? 'error' : 'busy') : 'hidden';
}
function fail(code, message) { say(message, true); send('error', { code, message }); }

window.addEventListener('error', (e) => fail('script', String((e && e.message) || 'The viewer stopped')));
window.addEventListener('unhandledrejection', (e) => fail('script', String((e && e.reason && e.reason.message) || e.reason || 'The viewer stopped')));

// ---- Scene ---------------------------------------------------------------------------------------------------------

const BACKGROUNDS = { dark: 0x0b0b0b, grey: 0x3b3b3b, light: 0xe9e9e9 };
let renderer;
try {
  renderer = new THREE.WebGLRenderer({ antialias: true, powerPreference: 'high-performance' });
} catch (e) {
  fail('webgl', "This phone's browser engine can't draw 3D here (WebGL is not available).");
  throw e;
}
renderer.setPixelRatio(Math.min(window.devicePixelRatio || 1, 2));
renderer.toneMapping = THREE.NeutralToneMapping;
renderer.domElement.addEventListener('webglcontextlost', (e) => { e.preventDefault(); fail('context', 'The graphics memory ran out. Close other apps and open the model again.'); });
document.body.appendChild(renderer.domElement);

const scene = new THREE.Scene();
scene.background = new THREE.Color(BACKGROUNDS.dark);
const pmrem = new THREE.PMREMGenerator(renderer);
scene.environment = pmrem.fromScene(new RoomEnvironment(), 0.04).texture;
scene.environmentIntensity = 0.7;

const camera = new THREE.PerspectiveCamera(45, 1, 0.01, 1000);
scene.add(camera);
// Simple lights too, for the materials that ignore the environment (OBJ, Collada): a soft sky and one light that follows the camera.
scene.add(new THREE.HemisphereLight(0xffffff, 0x404040, 0.55));
const headlight = new THREE.DirectionalLight(0xffffff, 1.1);
headlight.position.set(0.4, 0.8, 1);
camera.add(headlight);

const controls = new OrbitControls(camera, renderer.domElement);
controls.enableDamping = true;
controls.dampingFactor = 0.12;
controls.screenSpacePanning = true;
controls.touches = { ONE: THREE.TOUCH.ROTATE, TWO: THREE.TOUCH.DOLLY_PAN };

const holder = new THREE.Group();   // moves the model so it stands on the floor, centred
const pivot = new THREE.Group();    // turns the model (Y up or Z up)
holder.add(pivot);
scene.add(holder);

let model = null;
let grid = null;
let mixer = null;
let lastTick = performance.now();
function elapsed() { const now = performance.now(); const dt = Math.min((now - lastTick) / 1000, 0.25); lastTick = now; return dt; }
let state = { wireframe: false, autoRotate: false, grid: true, zUp: ext === 'stl' || ext === '3mf', animate: true, background: 'dark' };
let dirty = true;
let frameInfo = { radius: 1, target: new THREE.Vector3() };

controls.addEventListener('change', () => { dirty = true; });

function resize() {
  const w = Math.max(1, window.innerWidth), h = Math.max(1, window.innerHeight);
  renderer.setSize(w, h, false);
  renderer.domElement.style.width = w + 'px'; renderer.domElement.style.height = h + 'px';
  camera.aspect = w / h; camera.updateProjectionMatrix();
  dirty = true;
}
window.addEventListener('resize', resize);
resize();

renderer.setAnimationLoop(() => {
  const dt = elapsed();
  let animating = false;
  if (mixer && state.animate) { mixer.update(dt); animating = true; }
  controls.autoRotate = state.autoRotate;
  const moved = controls.update(dt);
  if (dirty || moved || animating || state.autoRotate) { renderer.render(scene, camera); dirty = false; }
});
document.addEventListener('visibilitychange', () => { dirty = true; elapsed(); });

// ---- Placing and framing the model -------------------------------------------------------------------------------------

function frame(reset) {
  if (!model) return;
  pivot.rotation.set(state.zUp ? -Math.PI / 2 : 0, 0, 0);
  holder.position.set(0, 0, 0);
  holder.updateMatrixWorld(true);
  const box = new THREE.Box3().setFromObject(pivot);
  if (box.isEmpty()) return;
  const c = box.getCenter(new THREE.Vector3());
  holder.position.set(-c.x, -box.min.y, -c.z);
  holder.updateMatrixWorld(true);
  const size = box.getSize(new THREE.Vector3());
  const radius = Math.max(size.length() / 2, 1e-6);
  frameInfo = { radius, target: new THREE.Vector3(0, size.y / 2, 0), size };
  camera.near = radius / 200; camera.far = radius * 200; camera.updateProjectionMatrix();
  controls.minDistance = radius * 0.05; controls.maxDistance = radius * 30;
  if (reset !== false) {
    const dist = radius / Math.sin(THREE.MathUtils.degToRad(camera.fov / 2)) * 1.05;
    const dir = new THREE.Vector3(0.8, 0.55, 1.1).normalize();
    camera.position.copy(frameInfo.target).addScaledVector(dir, dist);
    controls.target.copy(frameInfo.target);
    controls.update();
  }
  buildGrid(Math.max(size.x, size.z, radius));
  // A point cloud's dots are sized from the model, so they are neither invisible on a big scan nor blobs on a small one.
  model.traverse((o) => { if (o.isPoints && o.material) { o.material.size = radius / 110; o.material.needsUpdate = true; } });
  dirty = true;
}

function buildGrid(extent) {
  if (grid) { scene.remove(grid); grid.geometry.dispose(); [].concat(grid.material).forEach((m) => m.dispose()); grid = null; }
  const span = Math.pow(10, Math.ceil(Math.log10(Math.max(extent, 1e-6) * 2.4)));
  const light = state.background === 'light';
  grid = new THREE.GridHelper(span, 20, light ? 0x9a9a9a : 0x4a4a4a, light ? 0xc4c4c4 : 0x252525);
  grid.position.y = 0;
  grid.visible = state.grid;
  scene.add(grid);
}

function setModel(object, animations) {
  if (model) { pivot.remove(model); }
  model = object;
  pivot.add(model);
  if (animations && animations.length) {
    mixer = new THREE.AnimationMixer(model);
    animations.forEach((clip) => mixer.clipAction(clip).play());
  }
  applyWireframe();
  frame(true);
}

function applyWireframe() {
  if (!model) return;
  model.traverse((o) => { if (o.material) [].concat(o.material).forEach((m) => { if ('wireframe' in m) m.wireframe = state.wireframe; }); });
  dirty = true;
}

// ---- Facts for the Info dialog -------------------------------------------------------------------------------------------

function describe(object, animations) {
  let vertices = 0, triangles = 0, meshes = 0, points = 0;
  const materials = new Set(), textures = new Set();
  object.traverse((o) => {
    if (o.isMesh || o.isSkinnedMesh) {
      meshes++;
      const g = o.geometry;
      if (g && g.attributes && g.attributes.position) {
        vertices += g.attributes.position.count;
        triangles += g.index ? g.index.count / 3 : g.attributes.position.count / 3;
      }
    } else if (o.isPoints) {
      points += o.geometry.attributes.position.count;
    }
    if (o.material) [].concat(o.material).forEach((m) => {
      materials.add(m);
      for (const k in m) { const v = m[k]; if (v && v.isTexture) textures.add(v); }
    });
  });
  return { meshes, vertices: Math.round(vertices), triangles: Math.round(triangles), points, materials: materials.size, textures: textures.size, animations: animations ? animations.length : 0 };
}

// ---- Loading -----------------------------------------------------------------------------------------------------------

const GREY = () => new THREE.MeshStandardMaterial({ color: 0xaab1bb, roughness: 0.6, metalness: 0.1, side: THREE.DoubleSide });

async function fetchBuffer(url) {
  const r = await fetch(url);
  if (!r.ok) throw new Error('The file could not be read (' + r.status + ')');
  return await r.arrayBuffer();
}

function geometryObject(geometry, vertexColors) {
  if (!geometry.attributes.normal && geometry.index !== undefined) geometry.computeVertexNormals();
  const hasFaces = !!geometry.index || geometry.attributes.position.count >= 3;
  const colored = vertexColors || !!geometry.attributes.color;
  if (geometry.userData && geometry.userData.pointsOnly) {
    return new THREE.Points(geometry, new THREE.PointsMaterial({ size: 0.01, sizeAttenuation: true, vertexColors: colored, color: colored ? 0xffffff : 0xdddddd }));
  }
  const material = GREY();
  if (colored) { material.vertexColors = true; material.color.set(0xffffff); }
  return hasFaces ? new THREE.Mesh(geometry, material) : new THREE.Points(geometry, new THREE.PointsMaterial({ size: 0.01 }));
}

async function load() {
  if (!ext) return fail('type', 'This kind of 3D file is not supported.');
  say('Opening…');
  let buffer;
  try { buffer = await fetchBuffer('model'); } catch (e) { return fail('read', e.message); }
  // Let the "Opening…" text paint before the parser takes the thread.
  await new Promise((r) => setTimeout(r, 30));
  const bytes = buffer.byteLength;
  let object = null, animations = [];
  const text = () => new TextDecoder().decode(buffer);
  try {
    switch (ext) {
      case 'glb':
      case 'gltf': {
        const loader = new GLTFLoader();
        const draco = new DRACOLoader();
        draco.setDecoderPath('draco/');
        loader.setDRACOLoader(draco);
        loader.setMeshoptDecoder(MeshoptDecoder);
        const gltf = await new Promise((ok, no) => loader.parse(ext === 'glb' ? buffer : text(), 'res/', ok, no));
        object = gltf.scene || gltf.scenes[0];
        animations = gltf.animations || [];
        draco.dispose();
        break;
      }
      case 'obj': {
        const source = text();
        const loader = new OBJLoader();
        const lib = /^\s*mtllib\s+(.+?)\s*$/m.exec(source);
        let hasMaterials = false;
        if (lib) {
          try {
            const mtlText = new TextDecoder().decode(await fetchBuffer('res/' + encodeURI(lib[1])));
            const mtl = new MTLLoader();
            mtl.setResourcePath('res/');
            const materials = mtl.parse(mtlText, 'res/');
            materials.preload();
            loader.setMaterials(materials);
            hasMaterials = true;
          } catch (e) { send('missing', { what: lib[1] }); }
        }
        object = loader.parse(source);
        object.traverse((o) => {
          if (o.isMesh) {
            if (!o.geometry.attributes.normal) o.geometry.computeVertexNormals();
            if (!hasMaterials) o.material = GREY();
            else [].concat(o.material).forEach((m) => { m.side = THREE.DoubleSide; });
          }
        });
        break;
      }
      case 'stl': {
        object = geometryObject(new STLLoader().parse(buffer));
        break;
      }
      case 'ply': {
        const geometry = new PLYLoader().parse(buffer);
        const faces = geometry.index && geometry.index.count > 0;
        if (!faces) geometry.userData = Object.assign(geometry.userData || {}, { pointsOnly: true });
        object = geometryObject(geometry);
        break;
      }
      case 'dae': {
        const collada = new ColladaLoader().parse(text(), 'res/');
        object = collada.scene;
        animations = collada.animations || [];
        break;
      }
      case '3mf': {
        object = new ThreeMFLoader().parse(buffer);
        break;
      }
      case 'fbx': {
        object = new FBXLoader().parse(buffer, 'res/');
        animations = object.animations || [];
        break;
      }
      default:
        return fail('type', 'This kind of 3D file is not supported.');
    }
  } catch (e) {
    const msg = (e && e.message) ? e.message : String(e);
    return fail('parse', 'This file could not be read as a 3D model. ' + msg.slice(0, 200));
  }
  if (!object) return fail('parse', 'The file has no 3D shapes in it.');
  const facts = describe(object, animations);
  if (facts.meshes === 0 && facts.points === 0) return fail('empty', 'The file has no 3D shapes in it.');
  setModel(object, animations);
  say('');
  const s = frameInfo.size || new THREE.Vector3();
  send('ready', Object.assign({ bytes, ext, size: [s.x, s.y, s.z], zUp: state.zUp }, facts));
}

// ---- Controls for the app --------------------------------------------------------------------------------------------------

window.fm3d = {
  setWireframe(on) { state.wireframe = !!on; applyWireframe(); },
  setAutoRotate(on) { state.autoRotate = !!on; dirty = true; },
  setGrid(on) { state.grid = !!on; if (grid) grid.visible = state.grid; dirty = true; },
  setZUp(on) { state.zUp = !!on; frame(true); },
  setAnimation(on) { state.animate = !!on; if (mixer) mixer.timeScale = on ? 1 : 0; dirty = true; },
  setBackground(name) {
    if (!BACKGROUNDS[name]) return;
    state.background = name;
    scene.background.set(BACKGROUNDS[name]);
    document.body.style.background = '#' + BACKGROUNDS[name].toString(16).padStart(6, '0');
    status.style.color = name === 'light' ? '#222' : '#ddd';
    if (model) buildGrid(Math.max(frameInfo.size.x, frameInfo.size.z, frameInfo.radius));
    dirty = true;
  },
  resetView() { frame(true); },
  state() { return JSON.stringify(state); }
};

// Double tap puts the model back in the middle.
let lastTap = 0;
renderer.domElement.addEventListener('pointerup', (e) => {
  if (e.pointerType === 'mouse' && e.button !== 0) return;
  const now = performance.now();
  if (now - lastTap < 300) { frame(true); lastTap = 0; } else lastTap = now;
});

load();
