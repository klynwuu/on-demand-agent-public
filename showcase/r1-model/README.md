# r1-model

A 3D model of an R1-style pocket device, drawn in three.js code, plus a small desktop
**studio** for making stills, clips and a `.glb` of it.

This is an unofficial fan model. The geometry, colours and textures are our own code:
no model files, no photos or textures from anywhere, no rabbit assets, logos or marks.

| File | What it is |
|---|---|
| `r1-model.js` | The model. The only copy anyone edits. |
| `r1-model.mjs` | ES-module entry: `import R1Model from './r1-model.mjs'`. |
| `studio.html`, `studio.js` | The studio (desktop Chrome, through a local server). |
| `vendor/three.module.js`, `vendor/GLTFExporter.js` | three.js r149, for the studio only. |
| `vendor/LICENSE-three.txt` | three.js MIT licence. |

## The model

`r1-model.js` is a pure factory: ES2017, no DOM, no page logic, and it never reads a
global `THREE` — you pass it in. Built for three r149 with
`THREE.ColorManagement.legacyMode = false`, sRGB output and ACES Filmic tone mapping.
Units are millimetres (body 78 × 78 × 13); origin at the centre of the body,
+x right, +y up, +z out of the screen. All sizes are in `R1Model.DIM`, colours in
`R1Model.LOOK`.

```js
// classic <script src="r1-model.js">  → window.R1Model
// CommonJS                            → const R1Model = require('./r1-model.js')
// ES modules                          → import R1Model from './r1-model.mjs'
const r1 = R1Model.create(THREE, { color: 0xFF4C04, finish: 'gloss' });
scene.add(r1.group, r1.shadow);
scene.add(R1Model.lights(THREE));
scene.environment = R1Model.environment(THREE, renderer).texture;
r1.setScreen(myCanvas, { fit: 'fill' });
```

Options for `create`: `color`, `ringColor` (default: a lighter mix of the body colour),
`buttonColor`, `finish` (`'gloss'`, `'satin'`, `'matte'`), `lowPoly`.

What `create` returns:

- `group` — the device; `shadow` — a soft contact shadow, a separate mesh to place under it.
- `setScreen(src, { fit, mirror, anisotropy })` — a canvas, image, video or texture;
  `fit` `'cover'` (default) or `'fill'`; `null` turns the screen off. After drawing on a
  canvas, call `updateScreen()`. `refitScreen(opts)` re-crops after the source changes size.
- `setCamera(radians)` — the camera barrel; `CAMERA_SELF` (lens to the user),
  `CAMERA_REST` (down, the default) and `CAMERA_OUT` (to the back). `getCamera()`.
- `setWheel(radians)` / `getWheel()` — the scroll wheel's roll.
- `setButton(0…1)` — the side button pressed in.
- `setGlow(0…1)` — the warm "listening" glow; `setWheelFocus(0…1)` — a focus hint on the wheel.
- `setColor(hex, ringHex)`, `setButtonColor(hex)`, `setFinish(name)`.
- `parts` (`body`, `glass`, `display`, `sheen`, `barrel`, `lens`, `wheel`, `button`),
  `pickables` (for a Raycaster), `screenPoint(uv)`, `materials`, `DIM`.
- `refreshTextures()` after a WebGL context restore; `dispose()` frees everything it made.

`R1Model.lights(THREE)` and `R1Model.environment(THREE, renderer)` give the lighting and
the reflection room the model was tuned under.

## Using it elsewhere

Copy `r1-model.js` into your page or package and load it with a classic `<script>` after
three.js (or import `r1-model.mjs`). Treat copies as generated: edit only this file, then
copy again (`cmp` tells you whether a copy is current). It is ES2017, so it runs in the
R1's Chrome 61-class WebView.

## The studio

It uses ES modules and an import map, so open it through a local server, not as a file:

```sh
cd showcase
python3 -m http.server 8000 --bind 127.0.0.1
# then open http://localhost:8000/r1-model/studio.html in desktop Chrome
```

The "Agent 0 pages" screen option loads an HTML mock-up of the app from
`../her-showcase-v3/index.html` (`AGENT0` in `studio.js`). That page is **not included** in
this repository, so that option shows nothing here: use "off", or an image or video from
your disk (a screenshot of your own app works), or point `AGENT0` at a page of your own.

- **View**: front, ¾ left, ¾ right, side (the button edge), back, top. Drag to turn it,
  scroll or the slider to zoom. Frame 16:9, 1:1, 4:5 or 9:16.
- **Background**: transparent (checkerboard on screen) or a solid colour; shadow on or off.
- **Device**: body colour, finish, lens direction, listening glow.
- **Screen**: the Agent 0 pages (needs the page described above; home, chat, listening,
  record, camera, boot — the page runs hidden and its screen is copied in), off, or any
  image or video from your disk (cropped to the screen's 3:4; it stays in the browser).
- **Animation**: turntable, gentle float, camera flip, wheel roll (an Agent 0 page steps
  with it), button press, listening pulse; loop length in seconds.
- **Export**:
  - PNG at 1×, 2× or 4× of the frame (16:9 is 960 × 540, so 4× is 3840 × 2160),
    transparent unless a background colour is set.
  - WebM (MediaRecorder on the canvas) at 30 or 60 fps, 1× or 2×, for N seconds,
    starting from the beginning of the animation. Use a solid background for video.
  - `.glb` (GLTFExporter, binary) in metres, with the current screen as a picture,
    colour and part poses. The additive screen reflection is left out.

For scripts, `window.studio` exposes the same actions: `preset(name)`, `background(hex|null)`,
`screen('agent0:home'|'off')`, `useFile(file)`, `set({...})`, `renderPNG(scale)`,
`recordWebM({ seconds, fps, scale })`, `exportGLB()`.

## Licence

three.js is MIT licensed (`vendor/LICENSE-three.txt`, copyright three.js authors). The
model itself is MIT, like the rest of this repository.

The model's sizes were measured by looking at photos of a real device. No photo is part of
this repository, and nothing in this folder is made from one: no textures, no tracing.
