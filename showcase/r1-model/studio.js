// R1 studio: stills, clips and a .glb of the R1 model, for posts and videos. A desktop tool (Chrome), opened
// through a local server; see README.md. The model is r1-model.js, the same file the mockup uses.
import * as THREE from 'three';
import { GLTFExporter } from './vendor/GLTFExporter.js';
import './r1-model.js';                 // sets self.R1Model (r1-model.mjs does the same, as a default export)

const R1Model = self.R1Model;

const RAD = Math.PI / 180;
const $ = (id) => document.getElementById(id);

// output frames: the 1x size; 2x and 4x multiply it (4x of 960 is 3840 wide)
const ASPECTS = { '16:9': [960, 540], '1:1': [960, 960], '4:5': [960, 1200], '9:16': [960, 1707] };
// device poses, in degrees: x tips the top toward the camera, y turns it (negative shows the button edge)
const PRESETS = {
  front: { x: 0, y: 0 },
  left: { x: 12, y: 35 },
  right: { x: 12, y: -35 },
  side: { x: 6, y: -90 },
  back: { x: 10, y: -160 },
  top: { x: 58, y: -18 }
};
const AGENT0 = '../her-showcase-v3/index.html';

const S = {
  preset: 'right', pose: { x: 12, y: -35 }, aspect: '16:9', zoom: 1,
  bg: null, shadow: true, lens: 'rest', glow: 0,
  anim: 'none', animSecs: 6, t0: performance.now(), recording: false,
  screen: 'agent0:home'
};

/* ---- renderer, scene, the model ---- */
THREE.ColorManagement.legacyMode = false;
const canvas = $('c');
const renderer = new THREE.WebGLRenderer({ canvas, antialias: true, alpha: true, preserveDrawingBuffer: true });
renderer.setClearColor(0x000000, 0);
renderer.outputEncoding = THREE.sRGBEncoding;
renderer.toneMapping = THREE.ACESFilmicToneMapping;
renderer.toneMappingExposure = 0.92;

const scene = new THREE.Scene();
const camera = new THREE.PerspectiveCamera(22, 16 / 9, 10, 4000);
const r1 = R1Model.create(THREE, {});
const pivot = new THREE.Group();
pivot.add(r1.group);
scene.add(pivot);
scene.add(r1.shadow);
scene.add(R1Model.lights(THREE));
const env = R1Model.environment(THREE, renderer);
scene.environment = env.texture;

/* ---- framing ---- */
function fitCamera(aspect) {
  const r = 58;                                             // the device with its button, as a sphere
  const v = camera.fov * RAD / 2;
  const h = Math.atan(Math.tan(v) * aspect);
  const dist = Math.max(r / Math.sin(v), r / Math.sin(h)) * 1.08 / S.zoom;
  camera.aspect = aspect;
  camera.position.set(0, 0, dist);
  camera.lookAt(0, -3, 0);
  camera.near = dist / 10; camera.far = dist * 4;
  camera.updateProjectionMatrix();
}
let view = { w: 0, h: 0 };
function layout() {
  const [bw, bh] = ASPECTS[S.aspect];
  const main = document.querySelector('main');
  const room = { w: main.clientWidth - 48, h: main.clientHeight - 60 };
  const k = Math.min(room.w / bw, room.h / bh);
  const w = Math.max(80, Math.floor(bw * k)), h = Math.max(45, Math.floor(bh * k));
  const frame = $('frame');
  frame.style.width = w + 'px'; frame.style.height = h + 'px';
  view = { w, h };
  if (!S.recording) { setDrawSize(w, h, Math.min(window.devicePixelRatio || 1, 2)); }
}
function setDrawSize(w, h, pr) {
  renderer.setPixelRatio(pr);
  renderer.setSize(w, h, false);
  fitCamera(w / h);
}
window.addEventListener('resize', layout);

/* ---- the screen ---- */
const screenCopy = document.createElement('canvas');      // the Agent 0 pages, copied from the v3 page each frame
screenCopy.width = 512; screenCopy.height = 1024;
const copyCtx = screenCopy.getContext('2d');
let agentCanvas = null, agentWin = null, mediaEl = null, mediaUrl = null, loadSeq = 0;

function loadAgent0(page) {
  const seq = ++loadSeq;
  agentCanvas = null; agentWin = null;
  r1.setScreen(screenCopy, { fit: 'fill' });
  copyCtx.fillStyle = '#0B0B0C'; copyCtx.fillRect(0, 0, 512, 1024);
  return new Promise((resolve) => {
    const iframe = $('agent0');
    iframe.onload = () => {
      const w = iframe.contentWindow;
      let tries = 0;
      (function wait() {
        if (seq !== loadSeq) { resolve(false); return; }
        if (w.R1View && w.R1View.screenCanvas) {
          w.R1View.ready.then(() => { if (seq === loadSeq) { agentCanvas = w.R1View.screenCanvas; agentWin = w; } resolve(true); });
        } else if (tries++ < 80) { setTimeout(wait, 100); } else { status('The Agent 0 page did not start (no WebGL in the frame?)'); resolve(false); }
      })();
    };
    const hash = page === 'listening' || page === 'boot' ? page : 'screen-' + page;
    iframe.src = AGENT0 + '?studio=' + seq + '#' + hash;
  });
}
function dropMedia() {
  if (mediaEl && mediaEl.pause) { mediaEl.pause(); }
  if (mediaUrl) { URL.revokeObjectURL(mediaUrl); }
  mediaEl = null; mediaUrl = null;
}
function useFile(file) {
  dropMedia();
  agentCanvas = null; agentWin = null; loadSeq++;
  mediaUrl = URL.createObjectURL(file);
  return new Promise((resolve, reject) => {
    if (/^video\//.test(file.type)) {
      const v = document.createElement('video');
      v.muted = true; v.loop = true; v.playsInline = true; v.autoplay = true;
      v.onloadeddata = () => { r1.setScreen(v, { fit: 'cover' }); v.play().catch(() => {}); resolve(v); };
      v.onerror = reject;
      v.src = mediaUrl;
      mediaEl = v;
    } else {
      const img = new Image();
      img.onload = () => { r1.setScreen(img, { fit: 'cover' }); resolve(img); };
      img.onerror = reject;
      img.src = mediaUrl;
      mediaEl = img;
    }
  });
}
async function setScreen(value) {
  S.screen = value;
  if (value === 'off') { dropMedia(); agentCanvas = null; loadSeq++; r1.setScreen(null); return true; }
  if (value.indexOf('agent0:') === 0) { dropMedia(); return loadAgent0(value.slice(7)); }
  return false;
}

/* ---- pose, look, animation ---- */
function easeInOut(p) { return p < 0.5 ? 2 * p * p : 1 - Math.pow(-2 * p + 2, 2) / 2; }
const LENS = { rest: r1.CAMERA_REST, self: r1.CAMERA_SELF, out: r1.CAMERA_OUT };
let wheelStepAt = -1;

function frameState(t) {
  const T = Math.max(0.5, S.animSecs), p = (t % T) / T;
  let px = S.pose.x, py = S.pose.y, lift = 0, roll = 0, cam = LENS[S.lens], glow = S.glow, wheel = 0, press = 0;
  switch (S.anim) {
    case 'turntable': py = S.pose.y + 360 * p; break;
    case 'float':
      lift = 2.4 * Math.sin(2 * Math.PI * p);
      px = S.pose.x + 3 * Math.sin(2 * Math.PI * p + 0.8);
      roll = 1.6 * Math.sin(2 * Math.PI * p + 2.1);
      break;
    case 'flip': {
      // rest, then toward the user, then to the back, then home again
      const k = [LENS.rest, LENS.self, LENS.self, LENS.out, LENS.out, LENS.rest], seg = p * 5, i = Math.floor(seg);
      cam = k[i] + (k[Math.min(i + 1, 5)] - k[i]) * easeInOut(seg - i);
      break;
    }
    case 'wheel': {
      // four detents per loop, each a quick roll; the Agent 0 page steps with it
      const step = Math.floor(p * 4), q = p * 4 - step;
      wheel = (step + easeInOut(Math.min(1, q / 0.35))) * 0.9;
      if (agentWin && step !== wheelStepAt) {
        wheelStepAt = step;
        const w = agentWin.document.getElementById('wheel');
        if (w) { w.dispatchEvent(new agentWin.KeyboardEvent('keydown', { key: 'ArrowDown', bubbles: true })); }
      }
      break;
    }
    case 'press': {
      // press and hold, listening glow while held, release
      const on = p > 0.15 && p < 0.65;
      press = on ? 1 : 0;
      glow = Math.max(glow, on ? easeInOut(Math.min(1, (p - 0.15) / 0.12)) : (p >= 0.65 ? Math.max(0, 1 - (p - 0.65) / 0.25) : 0));
      break;
    }
    case 'pulse': glow = Math.max(glow, 0.5 + 0.5 * Math.sin(2 * Math.PI * p * 2 - Math.PI / 2)); break;
    default: break;
  }
  return { px, py, lift, roll, cam, glow, wheel, press };
}
function apply(f) {
  pivot.rotation.set(f.px * RAD, f.py * RAD, f.roll * RAD);
  pivot.position.y = f.lift;
  const yy = Math.abs((((f.py % 360) + 540) % 360) - 180);
  const square = Math.min(yy, 180 - yy);
  r1.shadow.visible = S.shadow;
  r1.shadow.scale.x = R1Model.DIM.shadow.w * (1 - square / 260);
  r1.shadow.position.x = Math.sin(f.py * RAD) * 4;
  r1.shadow.material.opacity = Math.max(0, Math.min(1, 1 - f.lift / 12));
  r1.setCamera(f.cam);
  r1.setGlow(f.glow);
  r1.setWheel(f.wheel);
  r1.setButton(f.press);
}
function drawFrame(t) {
  if (agentCanvas) { copyCtx.drawImage(agentCanvas, 0, 0, 512, 1024); r1.updateScreen(); }
  apply(frameState(t));
  renderer.render(scene, camera);
}
function clock() { return (performance.now() - S.t0) / 1000; }
function loop() {
  drawFrame(clock());
  requestAnimationFrame(loop);
}

/* ---- exports ---- */
function download(blob, name) {
  const a = document.createElement('a');
  a.href = URL.createObjectURL(blob);
  a.download = name;
  document.body.appendChild(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(a.href), 4000);
}
function stamp() { const d = new Date(); return d.toISOString().slice(0, 19).replace(/[-:T]/g, ''); }
function status(text) { $('status').textContent = text; }

// a still at 1x, 2x or 4x of the frame size, transparent unless a background colour is set
async function renderPNG(scale) {
  const [bw, bh] = ASPECTS[S.aspect];
  const W = bw * scale, H = bh * scale;
  setDrawSize(W, H, 1);
  drawFrame(clock());
  const blob = await new Promise((resolve) => canvas.toBlob(resolve, 'image/png'));
  layout();
  if (!blob) { throw new Error('the browser could not encode a ' + W + ' x ' + H + ' PNG'); }
  return { blob, width: W, height: H };
}
// the animation from its start, for `seconds`, through MediaRecorder
async function recordWebM(opts) {
  const o = Object.assign({ seconds: 6, fps: 30, scale: 1 }, opts || {});
  if (!canvas.captureStream || !window.MediaRecorder) { throw new Error('this browser cannot record a canvas (use desktop Chrome)'); }
  const mime = ['video/webm;codecs=vp9', 'video/webm;codecs=vp8', 'video/webm'].find((m) => MediaRecorder.isTypeSupported(m));
  if (!mime) { throw new Error('WebM recording is not supported here'); }
  const [bw, bh] = ASPECTS[S.aspect];
  S.recording = true;
  setDrawSize(bw * o.scale, bh * o.scale, 1);
  const stream = canvas.captureStream(o.fps);
  const rec = new MediaRecorder(stream, { mimeType: mime, videoBitsPerSecond: o.scale > 1 ? 20e6 : 10e6 });
  const chunks = [];
  rec.ondataavailable = (e) => { if (e.data && e.data.size) { chunks.push(e.data); } };
  const stopped = new Promise((resolve) => { rec.onstop = resolve; });
  S.t0 = performance.now(); wheelStepAt = -1;
  rec.start(250);
  await new Promise((resolve) => setTimeout(resolve, o.seconds * 1000));
  rec.stop();
  await stopped;
  stream.getTracks().forEach((t) => t.stop());
  S.recording = false;
  layout();
  return { blob: new Blob(chunks, { type: 'video/webm' }), mime };
}
// the device as glTF binary, in metres, as it looks now (the screen as a picture)
async function exportGLB() {
  const sheen = r1.parts.sheen, keepScale = r1.group.scale.x;
  let restore = null;
  if (mediaEl && mediaEl.tagName === 'VIDEO') {
    // a video screen goes into the file as the current frame
    const v = mediaEl, c = document.createElement('canvas');
    c.width = v.videoWidth; c.height = v.videoHeight;
    c.getContext('2d').drawImage(v, 0, 0);
    r1.setScreen(c, { fit: 'cover' });
    restore = () => r1.setScreen(v, { fit: 'cover' });
  }
  sheen.visible = false;                                     // an additive reflection: not a glTF thing
  r1.group.scale.setScalar(0.001);
  try {
    const result = await new Promise((resolve, reject) => new GLTFExporter().parse(r1.group, resolve, reject, { binary: true, onlyVisible: true }));
    return new Blob([result], { type: 'model/gltf-binary' });
  } finally {
    r1.group.scale.setScalar(keepScale);
    sheen.visible = true;
    if (restore) { restore(); }
  }
}

/* ---- the panel ---- */
function choosePreset(name) {
  S.preset = name;
  S.pose = Object.assign({}, PRESETS[name]);
  document.querySelectorAll('#presets button').forEach((b) => b.classList.toggle('on', b.dataset.preset === name));
}
function setBackground(hex) {
  S.bg = hex;
  scene.background = hex ? new THREE.Color(hex) : null;
  $('frame').classList.toggle('clear', !hex);
}
document.querySelectorAll('#presets button').forEach((b) => b.addEventListener('click', () => choosePreset(b.dataset.preset)));
$('aspect').addEventListener('change', (e) => { S.aspect = e.target.value; layout(); pngNote(); });
$('zoom').addEventListener('input', (e) => { S.zoom = parseFloat(e.target.value); layout(); });
document.querySelectorAll('input[name="bg"]').forEach((r) => r.addEventListener('change', () => {
  setBackground(document.querySelector('input[name="bg"]:checked').value === 'solid' ? $('bgColor').value : null);
}));
$('bgColor').addEventListener('input', (e) => { if (S.bg) { setBackground(e.target.value); } });
$('shadow').addEventListener('change', (e) => { S.shadow = e.target.checked; });
$('bodyColor').addEventListener('input', (e) => r1.setColor(parseInt(e.target.value.slice(1), 16)));
$('finish').addEventListener('change', (e) => r1.setFinish(e.target.value));
$('lens').addEventListener('change', (e) => { S.lens = e.target.value; });
$('glow').addEventListener('input', (e) => { S.glow = parseFloat(e.target.value); });
$('screen').addEventListener('change', (e) => {
  if (e.target.value === 'file') { $('file').click(); return; }
  setScreen(e.target.value);
});
$('file').addEventListener('change', (e) => {
  const f = e.target.files && e.target.files[0];
  if (f) { S.screen = 'file'; useFile(f).then(() => status('Screen: ' + f.name), () => status('Could not open ' + f.name)); }
});
$('anim').addEventListener('change', (e) => { S.anim = e.target.value; S.t0 = performance.now(); wheelStepAt = -1; });
$('animSecs').addEventListener('change', (e) => { S.animSecs = Math.max(1, parseFloat(e.target.value) || 6); });
function pngNote() {
  const [bw, bh] = ASPECTS[S.aspect];
  $('pngNote').textContent = '1× ' + bw + '×' + bh + ' · 2× ' + bw * 2 + '×' + bh * 2 + ' · 4× ' + bw * 4 + '×' + bh * 4;
}
document.querySelectorAll('[data-png]').forEach((b) => b.addEventListener('click', async () => {
  const s = parseInt(b.dataset.png, 10);
  status('Rendering ' + s + '×…');
  try {
    const r = await renderPNG(s);
    download(r.blob, 'r1-' + S.preset + '-' + s + 'x-' + stamp() + '.png');
    status('PNG ' + r.width + '×' + r.height + ', ' + Math.round(r.blob.size / 1024) + ' KB');
  } catch (err) { status(String(err.message || err)); }
}));
$('rec').addEventListener('click', async () => {
  const btn = $('rec');
  btn.disabled = true;
  const o = { fps: parseInt($('fps').value, 10), scale: parseInt($('vscale').value, 10), seconds: Math.max(1, parseFloat($('vsecs').value) || 6) };
  status('Recording ' + o.seconds + ' s…');
  try {
    const r = await recordWebM(o);
    download(r.blob, 'r1-' + S.anim + '-' + stamp() + '.webm');
    status('WebM (' + r.mime + '), ' + Math.round(r.blob.size / 1024) + ' KB');
  } catch (err) { status(String(err.message || err)); }
  btn.disabled = false;
});
$('glb').addEventListener('click', async () => {
  status('Writing .glb…');
  try {
    const blob = await exportGLB();
    download(blob, 'r1-' + stamp() + '.glb');
    status('.glb, ' + Math.round(blob.size / 1024) + ' KB');
  } catch (err) { status(String(err.message || err)); }
});

/* drag to turn, wheel to zoom */
let drag = null;
canvas.addEventListener('pointerdown', (e) => { drag = { x: e.clientX, y: e.clientY, px: S.pose.x, py: S.pose.y }; canvas.setPointerCapture(e.pointerId); });
canvas.addEventListener('pointermove', (e) => {
  if (!drag) { return; }
  S.pose.y = drag.py + (e.clientX - drag.x) * 0.4;
  S.pose.x = Math.max(-80, Math.min(80, drag.px + (e.clientY - drag.y) * 0.3));
  document.querySelectorAll('#presets button').forEach((b) => b.classList.remove('on'));
});
canvas.addEventListener('pointerup', () => { drag = null; });
canvas.addEventListener('wheel', (e) => {
  e.preventDefault();
  S.zoom = Math.max(0.6, Math.min(1.8, S.zoom * (e.deltaY > 0 ? 0.95 : 1.05)));
  $('zoom').value = String(S.zoom);
  layout();
}, { passive: false });

/* ---- start ---- */
choosePreset('right');
setBackground(null);
layout();
pngNote();
requestAnimationFrame(loop);
const ready = setScreen('agent0:home').then(() => { status('Ready'); return true; });

// for scripts and tests: the same things the panel does
window.studio = {
  ready, THREE, r1, R1Model,
  preset: choosePreset,
  background: setBackground,
  screen: setScreen,
  useFile,
  set(opts) {
    if (opts.aspect) { S.aspect = opts.aspect; $('aspect').value = opts.aspect; layout(); pngNote(); }
    if (opts.zoom) { S.zoom = opts.zoom; layout(); }
    if (opts.anim) { S.anim = opts.anim; S.t0 = performance.now(); }
    if (opts.animSecs) { S.animSecs = opts.animSecs; }
    if (opts.lens) { S.lens = opts.lens; }
    if (opts.glow !== undefined) { S.glow = opts.glow; }
    if (opts.shadow !== undefined) { S.shadow = opts.shadow; }
    if (opts.color) { r1.setColor(opts.color); }
    if (opts.finish) { r1.setFinish(opts.finish); }
  },
  renderPNG, recordWebM, exportGLB
};
