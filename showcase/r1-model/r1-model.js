/* r1-model.js — an R1-style pocket device drawn in three.js code.
   Unofficial fan model: our own geometry and colours, no model files, no outside textures,
   no rabbit assets or marks.

   Canonical source: showcase/r1-model/r1-model.js. Copies used elsewhere are made with `cp`
   (see showcase/r1-model/README.md) and are never edited by hand.

   ES2017, no DOM and no page logic. THREE is passed in, it is never taken from a global:
     var r1 = R1Model.create(THREE, { color: 0xFF5A12, finish: 'gloss' });
     scene.add(r1.group); scene.add(r1.shadow);
     r1.setScreen(canvasOrImageOrVideoOrTexture);
   Classic <script>: window.R1Model. CommonJS: module.exports. ES modules: r1-model.mjs re-exports it.
   Made for three r149 with ColorManagement.legacyMode = false and sRGB output.
   Units are millimetres. Origin: the centre of the body; +x right, +y up, +z out of the screen. */
(function (root, factory) {
  var api = factory();
  if (typeof module === 'object' && module && module.exports) { module.exports = api; }
  if (root) { root.R1Model = api; }
}(typeof self !== 'undefined' ? self : (typeof global !== 'undefined' ? global : this), function () {
  'use strict';

  /* ---------------------------------------------------------------------------------
     Every size, in millimetres, measured from the owner's photos (front, back, four edges,
     three-quarter close-ups) against a 78 x 78 x 13 mm body.
     --------------------------------------------------------------------------------- */
  var DIM = {
    body:    { w: 78, h: 78, d: 13, corner: 7.8, edge: 2.2, edgeSegs: 8, cornerSegs: 12 },
    glass:   { x: -9.1, y: 0, w: 55.2, h: 73.4, corner: 4.6, raise: 0.18 },         // one black glass panel, ~71% x 94%
    display: { x: -9.1, y: 0.85, w: 43.0, h: 57.33, corner: 1.6 },                  // the lit area inside it, 3:4
    camera:  {
      x: 28.7, y: 29.0,                       // top aligned with the glass
      inner: 10.4, innerCorner: 3.0,          // the window the barrel turns in
      ring: 2.4,                              // frosted ring around it: 10.4 + 2 x 2.4 = 15.2 opening
      lip: 0.3, chamfer: 0.75,                // rounded body edge, then the ring's sloped inner edge
      barrelR: 4.95, barrelLen: 9.2, barrelEdge: 0.9,
      bossR: 1.75, bossH: 0.5, lensR: 1.15,
      rest: 76                                // lens direction in degrees: 0 the user, 90 down, 180 the back
                                              // (at rest it points down, a sliver of it showing in front)
    },
    wheel:   { x: 28.7, y: 7.5, w: 14.8, h: 15.2, corner: 2.7, lip: 0.3, r: 7.4, len: 13.9, edge: 1.1 },
    button:  { y: 7.5, r: 3.2, collar: 3.6, proud: 1.0, edge: 0.7, dome: 0.3, travel: 0.6 },
    grille:  { x: 28.7, y: -21.0, w: 14.6, h: 28.6, corner: 4.7, lip: 0.3, depth: 0.6, pitch: 0.62, dot: 0.2, margin: 0.9 },
    usb:     { y: 7.1, len: 8.9, h: 3.2 },        // on the left edge, the one opposite the column
    sim:     { y: -8.2, len: 14.4, h: 5.0, line: 0.22 },
    mics:    { x: [-13.2, 13.2], r: 0.42 },      // on the top edge
    seam:    { from: -64, to: -68 },              // back cover line, degrees round the back edge
    shadow:  { w: 124, d: 46, gap: 5 }
  };

  var LOOK = {
    color: 0xFF4C04,          // body: glossy, saturated "fluorescent" orange; renders close to the
                              // photos' ~#F95C0D under R1Model.lights() and R1Model.environment()
    ring: null,               // camera ring: a lighter, paler tint of the body when null
    button: 0x9DA0A9,         // push-to-talk: cool light grey
    gap: 0x1C0F0A,            // thin dark gaps and the inside of the openings
    glass: 0x060607,
    screenOff: 0x0B0B0C,
    lensBoss: 0x2A2624,
    lens: 0x040404,
    port: 0x16130F,
    tongue: 0x6E6E74,
    grille: '#D84A16', grilleDot: '#2E0F06', grilleRim: '#E86A34',
    glow: 0xFF8A4C,
    shadow: [84, 34, 12, 0.52]
  };

  var FINISH = {
    gloss: { roughness: 0.34, clearcoat: 1.0, clearcoatRoughness: 0.05, env: 0.85 },
    satin: { roughness: 0.48, clearcoat: 0.45, clearcoatRoughness: 0.28, env: 0.7 },
    matte: { roughness: 0.78, clearcoat: 0.0, clearcoatRoughness: 0.5, env: 0.5 }
  };

  var RAD = Math.PI / 180;

  /* ---------------------------------------------------------------------------------
     colour helpers (sRGB hex ints)
     --------------------------------------------------------------------------------- */
  function mixHex(a, b, t) {
    var r = Math.round(((a >> 16) & 255) * (1 - t) + ((b >> 16) & 255) * t);
    var g = Math.round(((a >> 8) & 255) * (1 - t) + ((b >> 8) & 255) * t);
    var bl = Math.round((a & 255) * (1 - t) + (b & 255) * t);
    return (r << 16) | (g << 8) | bl;
  }
  function scaleHex(a, k) { return mixHex(a, 0, 1 - k); }
  function ringOf(body) { return mixHex(body, 0xF2B489, 0.4); }

  /* ---------------------------------------------------------------------------------
     geometry helpers
     --------------------------------------------------------------------------------- */
  // points round a rounded rectangle, counter-clockwise from the top-right corner, offset by o along
  // their own normals (o > 0 grows it): {x, y, nx, ny}. The same parameters always give the same points.
  function rrectPts(c, o, k) {
    var ax = c.w / 2 - c.r, ay = c.h / 2 - c.r, rr = Math.max(0, c.r + o), pts = [];
    var sx = [1, -1, -1, 1], sy = [1, 1, -1, -1];
    for (var q = 0; q < 4; q++) {
      for (var s = 0; s <= k; s++) {
        var t = (q + s / k) * Math.PI / 2, cx = Math.cos(t), cy = Math.sin(t);
        pts.push({ x: c.cx + sx[q] * ax + rr * cx, y: c.cy + sy[q] * ay + rr * cy, nx: cx, ny: cy });
      }
    }
    return pts;
  }
  function dedupe(pts) {
    var out = [];
    for (var i = 0; i < pts.length; i++) {
      var p = pts[i], q = out[out.length - 1];
      if (!q || Math.abs(p.x - q.x) + Math.abs(p.y - q.y) > 1e-6) { out.push(p); }
    }
    var f = out[0], l = out[out.length - 1];
    if (out.length > 1 && Math.abs(f.x - l.x) + Math.abs(f.y - l.y) <= 1e-6) { out.pop(); }
    return out;
  }

  // a band swept round a rounded rectangle: each row is {o, z, no, nz} (offset, depth, and the normal
  // as a mix of the contour's own normal and +z). Faces point along the given normals.
  function sweep(THREE, c, rows, k) {
    var pos = [], nor = [], uv = [], idx = [], N = 4 * (k + 1), R = rows.length, j, i;
    for (j = 0; j < R; j++) {
      var row = rows[j], l = Math.sqrt(row.no * row.no + row.nz * row.nz) || 1;
      var no = row.no / l, nz = row.nz / l, pts = rrectPts(c, row.o, k);
      for (i = 0; i < N; i++) {
        pos.push(pts[i].x, pts[i].y, row.z);
        nor.push(pts[i].nx * no, pts[i].ny * no, nz);
        uv.push(i / N, R > 1 ? j / (R - 1) : 0);
      }
    }
    function v(n) { return [pos[3 * n], pos[3 * n + 1], pos[3 * n + 2]]; }
    for (j = 0; j < R - 1; j++) {
      var best = -1, flip = false;
      for (i = 0; i < N; i++) {
        var a = j * N + i, b = j * N + (i + 1) % N, d = (j + 1) * N + i;
        var A = v(a), B = v(b), D = v(d);
        var e1 = [B[0] - A[0], B[1] - A[1], B[2] - A[2]], e2 = [D[0] - A[0], D[1] - A[1], D[2] - A[2]];
        var n = [e1[1] * e2[2] - e1[2] * e2[1], e1[2] * e2[0] - e1[0] * e2[2], e1[0] * e2[1] - e1[1] * e2[0]];
        var area = Math.abs(n[0]) + Math.abs(n[1]) + Math.abs(n[2]);
        if (area > best) {
          best = area;
          flip = n[0] * nor[3 * a] + n[1] * nor[3 * a + 1] + n[2] * nor[3 * a + 2] < 0;
        }
      }
      for (i = 0; i < N; i++) {
        var p0 = j * N + i, p1 = j * N + (i + 1) % N, p2 = (j + 1) * N + (i + 1) % N, p3 = (j + 1) * N + i;
        if (flip) { idx.push(p0, p3, p1, p1, p3, p2); } else { idx.push(p0, p1, p3, p1, p2, p3); }
      }
    }
    var g = new THREE.BufferGeometry();
    g.setAttribute('position', new THREE.Float32BufferAttribute(pos, 3));
    g.setAttribute('normal', new THREE.Float32BufferAttribute(nor, 3));
    g.setAttribute('uv', new THREE.Float32BufferAttribute(uv, 2));
    g.setIndex(idx);
    return g;
  }
  // rows for a quarter round: centre (oc, zc), radius r, from angle a0 to a1 (degrees, in the o-z plane)
  function arcRows(oc, zc, r, a0, a1, n, out) {
    for (var s = 0; s <= n; s++) {
      var a = (a0 + (a1 - a0) * s / n) * RAD, co = Math.cos(a), si = Math.sin(a);
      out.push({ o: oc + r * co, z: zc + r * si, no: co, nz: si });
    }
    return out;
  }
  function mirrorRows(rows) {
    return rows.map(function (r) { return { o: r.o, z: -r.z, no: r.no, nz: -r.nz }; }).reverse();
  }

  // a flat face: an outline with holes (point lists), facing +z (dir 1) or -z (dir -1), at depth z.
  // uvBox {x, y, w, h} maps the face's own uv to that box (for a texture); else uv is raw mm.
  function face(THREE, outer, holes, z, dir, uvBox) {
    var V = function (p) { return new THREE.Vector2(p.x, p.y); };
    var shape = new THREE.Shape(dedupe(outer).map(V));
    (holes || []).forEach(function (h) { shape.holes.push(new THREE.Path(dedupe(h).map(V))); });
    var g = new THREE.ShapeGeometry(shape);
    var pos = g.attributes.position, uv = g.attributes.uv, nor = g.attributes.normal, i;
    if (uvBox) {
      for (i = 0; i < pos.count; i++) { uv.setXY(i, (pos.getX(i) - uvBox.x) / uvBox.w, (pos.getY(i) - uvBox.y) / uvBox.h); }
    }
    if (dir < 0) {
      var ix = g.index.array;
      for (i = 0; i < ix.length; i += 3) { var t = ix[i + 1]; ix[i + 1] = ix[i + 2]; ix[i + 2] = t; }
      for (i = 0; i < nor.count; i++) { nor.setXYZ(i, 0, 0, -1); }
    }
    g.translate(0, 0, z);
    return g;
  }

  // a cylinder with rounded ends, its axis along x (lathe round y, then turned)
  function roundCyl(THREE, R, L, e, segs, flatEnds) {
    var P = function (x, y) { return new THREE.Vector2(x, y); }, pts = [P(0, -L / 2)], s, a, n = 6;
    for (s = 0; s <= n; s++) { a = (-90 + 90 * s / n) * RAD; pts.push(P(R - e + e * Math.cos(a), -L / 2 + e + e * Math.sin(a))); }
    for (s = 0; s <= n; s++) { a = (90 * s / n) * RAD; pts.push(P(R - e + e * Math.cos(a), L / 2 - e + e * Math.sin(a))); }
    pts.push(P(0, L / 2));
    if (flatEnds) { pts[0] = P(0.0001, -L / 2); pts[pts.length - 1] = P(0.0001, L / 2); }
    var g = new THREE.LatheGeometry(pts, segs);
    g.rotateZ(-Math.PI / 2);
    return g;
  }
  // a short button: flat base, straight side, rounded shoulder, slightly domed top; axis +x
  function domeButton(THREE, R, H, e, dome, segs) {
    var P = function (x, y) { return new THREE.Vector2(x, y); }, pts = [P(0.0001, 0), P(R, 0), P(R, H - e)], s, a, n = 6;
    for (s = 1; s <= n; s++) { a = (90 * s / n) * RAD; pts.push(P(R - e + e * Math.cos(a), H - e + e * Math.sin(a))); }
    for (s = 1; s <= 4; s++) { var t = s / 4, x = (R - e) * (1 - t); pts.push(P(Math.max(0.0001, x), H + dome * (1 - (x / (R - e)) * (x / (R - e))))); }
    var g = new THREE.LatheGeometry(pts, segs);
    g.rotateZ(-Math.PI / 2);
    return g;
  }

  /* ---------------------------------------------------------------------------------
     textures made from numbers (no canvas, no DOM)
     --------------------------------------------------------------------------------- */
  function hexRgb(h) {
    var v = parseInt(h.replace('#', ''), 16);
    return [(v >> 16) & 255, (v >> 8) & 255, v & 255];
  }
  function dataTex(THREE, w, h, data) {
    var t = new THREE.DataTexture(data, w, h, THREE.RGBAFormat);
    t.magFilter = THREE.LinearFilter;
    t.minFilter = THREE.LinearMipmapLinearFilter;
    t.generateMipmaps = true;
    t.wrapS = t.wrapT = THREE.ClampToEdgeWrapping;
    if ('colorSpace' in t) { t.colorSpace = 'srgb'; } else { t.encoding = THREE.sRGBEncoding; }
    t.needsUpdate = true;
    return t;
  }
  function smooth(e0, e1, x) { var t = Math.min(1, Math.max(0, (x - e0) / (e1 - e0))); return t * t * (3 - 2 * t); }
  // the speaker grille: a hex mesh of dark holes, a plain margin round it
  function grilleTex(THREE, G) {
    var W = 256, H = 512, data = new Uint8Array(W * H * 4);
    var base = hexRgb(LOOK.grille), dot = hexRgb(LOOK.grilleDot), rim = hexRgb(LOOK.grilleRim);
    var rowH = G.pitch * 0.866, pxmm = W / G.w;
    var hw = G.w / 2 - G.margin, hh = G.h / 2 - G.margin, rr = Math.max(0, G.corner - G.margin);
    for (var py = 0; py < H; py++) {
      var y = (py + 0.5) / H * G.h - G.h / 2;
      for (var px = 0; px < W; px++) {
        var x = (px + 0.5) / W * G.w - G.w / 2;
        // inside the dotted field? (rounded-rectangle distance)
        var qx = Math.abs(x) - (hw - rr), qy = Math.abs(y) - (hh - rr);
        var out = Math.sqrt(Math.max(qx, 0) * Math.max(qx, 0) + Math.max(qy, 0) * Math.max(qy, 0)) + Math.min(Math.max(qx, qy), 0) - rr;
        var field = 1 - smooth(-0.15, 0.1, out);
        // nearest hole on a hex grid
        var row = Math.round(y / rowH), dmin = 9;
        for (var dr = -1; dr <= 1; dr++) {
          var rw = row + dr, off = (rw & 1) ? G.pitch / 2 : 0;
          var col = Math.round((x - off) / G.pitch), cx = col * G.pitch + off, cy = rw * rowH;
          var d = Math.sqrt((x - cx) * (x - cx) + (y - cy) * (y - cy));
          if (d < dmin) { dmin = d; }
        }
        var hole = (1 - smooth(G.dot - 0.6 / pxmm, G.dot + 0.6 / pxmm, dmin)) * field;
        var edge = smooth(0.9, 0.25, Math.min(Math.abs(Math.abs(x) - G.w / 2), Math.abs(Math.abs(y) - G.h / 2)));
        var i = (py * W + px) * 4;
        for (var ch = 0; ch < 3; ch++) {
          var c = base[ch] * (1 - edge * 0.5) + rim[ch] * edge * 0.5;
          data[i + ch] = Math.round(c * (1 - hole) + dot[ch] * hole);
        }
        data[i + 3] = 255;
      }
    }
    return dataTex(THREE, W, H, data);
  }
  function shadowTex(THREE) {
    var W = 64, data = new Uint8Array(W * W * 4), s = LOOK.shadow;
    for (var y = 0; y < W; y++) {
      for (var x = 0; x < W; x++) {
        var dx = (x + 0.5) / W * 2 - 1, dy = (y + 0.5) / W * 2 - 1, r = Math.sqrt(dx * dx + dy * dy);
        var a = r < 0.45 ? s[3] + (0.22 - s[3]) * (r / 0.45) : Math.max(0, 0.22 * (1 - (r - 0.45) / 0.55));
        var i = (y * W + x) * 4;
        data[i] = s[0]; data[i + 1] = s[1]; data[i + 2] = s[2]; data[i + 3] = Math.round(a * 255);
      }
    }
    return dataTex(THREE, W, W, data);
  }

  /* =================================================================================
     the device
     ================================================================================= */
  function create(THREE, options) {
    if (!THREE || !THREE.BufferGeometry) { throw new Error('R1Model.create(THREE, options): pass the three.js namespace'); }
    var opt = options || {};
    var B = DIM.body, h = B.d / 2, k = B.cornerSegs, lathe = opt.lowPoly ? 40 : 64;
    var owned = { geo: [], mat: [], tex: [] };
    function G(g) { owned.geo.push(g); return g; }
    function M(m) { owned.mat.push(m); return m; }

    var group = new THREE.Group();
    group.name = 'R1';

    /* ---- materials ---- */
    var bodyHex = opt.color !== undefined ? opt.color : LOOK.color;
    var finish = FINISH[opt.finish] || FINISH.gloss;
    var mat = {
      body: M(new THREE.MeshPhysicalMaterial({ color: bodyHex, roughness: finish.roughness, metalness: 0, clearcoat: finish.clearcoat, clearcoatRoughness: finish.clearcoatRoughness, envMapIntensity: finish.env, emissive: LOOK.glow, emissiveIntensity: 0 })),
      wheel: M(new THREE.MeshPhysicalMaterial({ color: bodyHex, roughness: finish.roughness, metalness: 0, clearcoat: finish.clearcoat, clearcoatRoughness: finish.clearcoatRoughness, envMapIntensity: finish.env, emissive: LOOK.glow, emissiveIntensity: 0 })),
      // the barrel sits in shade inside its window: soft, no hard white streak
      barrel: M(new THREE.MeshPhysicalMaterial({ color: bodyHex, roughness: 0.58, metalness: 0, clearcoat: 0, specularIntensity: 0.5, envMapIntensity: 0.32 })),
      ring: M(new THREE.MeshPhysicalMaterial({ color: opt.ringColor || LOOK.ring || ringOf(bodyHex), roughness: 0.45, metalness: 0, clearcoat: 0.5, clearcoatRoughness: 0.25, envMapIntensity: 0.7, emissive: opt.ringColor || LOOK.ring || ringOf(bodyHex), emissiveIntensity: 0.06 })),
      gap: M(new THREE.MeshStandardMaterial({ color: LOOK.gap, roughness: 0.85, metalness: 0, envMapIntensity: 0.3, side: THREE.DoubleSide })),
      button: M(new THREE.MeshPhysicalMaterial({ color: opt.buttonColor || LOOK.button, roughness: 0.36, metalness: 0, clearcoat: 0.6, clearcoatRoughness: 0.2, envMapIntensity: 0.8 })),
      // black glass: sharp, cool-tinted reflections so the warm room does not turn it brown
      glass: M(new THREE.MeshPhysicalMaterial({ color: LOOK.glass, roughness: 0.05, metalness: 0, clearcoat: 0, specularIntensity: 1, specularColor: 0x9DB2C8, envMapIntensity: 1.1 })),
      display: M(new THREE.MeshBasicMaterial({ color: LOOK.screenOff, toneMapped: false })),
      sheen: M(new THREE.MeshPhysicalMaterial({ color: 0x000000, roughness: 0.2, metalness: 0, envMapIntensity: 0.26, transparent: true, depthWrite: false, blending: THREE.AdditiveBlending })),
      boss: M(new THREE.MeshPhysicalMaterial({ color: LOOK.lensBoss, roughness: 0.35, metalness: 0.2, clearcoat: 0.6, clearcoatRoughness: 0.2, envMapIntensity: 0.6 })),
      lens: M(new THREE.MeshPhysicalMaterial({ color: LOOK.lens, roughness: 0.05, metalness: 0, clearcoat: 1, clearcoatRoughness: 0.02, envMapIntensity: 1.2 })),
      lensRing: M(new THREE.MeshBasicMaterial({ color: 0x34302E })),
      decal: M(new THREE.MeshStandardMaterial({ color: LOOK.port, roughness: 0.7, metalness: 0, polygonOffset: true, polygonOffsetFactor: -2, polygonOffsetUnits: -2 })),
      tongue: M(new THREE.MeshStandardMaterial({ color: LOOK.tongue, roughness: 0.4, metalness: 0.5, polygonOffset: true, polygonOffsetFactor: -4, polygonOffsetUnits: -4 })),
      line: M(new THREE.MeshStandardMaterial({ color: scaleHex(bodyHex, 0.55), roughness: 0.6, metalness: 0, polygonOffset: true, polygonOffsetFactor: -2, polygonOffsetUnits: -2 }))
    };
    var gTex = grilleTex(THREE, DIM.grille);
    owned.tex.push(gTex);
    mat.grille = M(new THREE.MeshStandardMaterial({ map: gTex, roughness: 0.62, metalness: 0, envMapIntensity: 0.5 }));

    function mesh(geo, m, part, parent) {
      var x = new THREE.Mesh(G(geo), m);
      x.userData.r1part = part || 'body';
      (parent || group).add(x);
      return x;
    }

    /* ---- the openings, as contours ---- */
    var C = DIM.camera, Wl = DIM.wheel, Gr = DIM.grille;
    var camC = { cx: C.x, cy: C.y, w: C.inner, h: C.inner, r: C.innerCorner };
    var camCap = C.ring;                                  // the body's opening is the ring's outside
    var whC = { cx: Wl.x, cy: Wl.y, w: Wl.w, h: Wl.h, r: Wl.corner };
    var grC = { cx: Gr.x, cy: Gr.y, w: Gr.w, h: Gr.h, r: Gr.corner };
    var capC = { cx: 0, cy: 0, w: B.w - 2 * B.edge, h: B.h - 2 * B.edge, r: B.corner - B.edge };

    /* ---- body: rounded rim, front and back faces with the openings cut through ---- */
    var rimRows = [];
    arcRows(0, h - B.edge, B.edge, 90, 0, B.edgeSegs, rimRows);
    arcRows(0, -(h - B.edge), B.edge, 0, -90, B.edgeSegs, rimRows);
    var bodyMeshes = [];
    bodyMeshes.push(mesh(sweep(THREE, capC, rimRows, k), mat.body));
    var capOuter = rrectPts(capC, 0, k);
    bodyMeshes.push(mesh(face(THREE, capOuter, [rrectPts(camC, camCap, k), rrectPts(whC, Wl.lip, k)], h, 1), mat.body));
    bodyMeshes.push(mesh(face(THREE, capOuter, [rrectPts(camC, camCap, k), rrectPts(whC, Wl.lip, k), rrectPts(grC, Gr.lip, k)], -h, -1), mat.body));

    // back cover line round the back edge
    var seamRows = [];
    arcRows(0, -(h - B.edge), B.edge + 0.012, DIM.seam.from, DIM.seam.to, 1, seamRows);
    mesh(sweep(THREE, capC, seamRows, k), mat.line, 'body');

    /* ---- the camera: rounded lip, a frosted ring set in, a dark window, the barrel ---- */
    function lipRows(oCap, lip, top) {   // body edge curling down into an opening (front: top = h)
      var r = [];
      arcRows(oCap, top - lip, lip, 90, 180, 4, r);
      return r.map(function (q) { return { o: q.o, z: q.z, no: q.no, nz: q.nz }; });
    }
    var camLip = lipRows(camCap, C.lip, h);
    bodyMeshes.push(mesh(sweep(THREE, camC, camLip, k), mat.body));
    bodyMeshes.push(mesh(sweep(THREE, camC, mirrorRows(camLip), k), mat.body));
    var zf = h - C.lip, oFace = camCap - C.lip, zc = zf - C.chamfer;
    var ringRows = [
      { o: oFace, z: zf, no: 0, nz: 1 }, { o: C.chamfer, z: zf, no: 0, nz: 1 },
      { o: C.chamfer, z: zf, no: -1, nz: 1 }, { o: 0, z: zc, no: -1, nz: 1 }
    ];
    mesh(sweep(THREE, camC, ringRows, k), mat.ring, 'camera');
    mesh(sweep(THREE, camC, mirrorRows(ringRows), k), mat.ring, 'camera');
    mesh(sweep(THREE, camC, [{ o: 0, z: zc, no: -1, nz: 0 }, { o: 0, z: -zc, no: -1, nz: 0 }], k), mat.gap, 'camera');
    mesh(face(THREE, rrectPts(camC, 0, k), null, 0, 1), mat.gap, 'camera');

    var barrel = new THREE.Group();
    barrel.position.set(C.x, C.y, 0);
    group.add(barrel);
    mesh(roundCyl(THREE, C.barrelR, C.barrelLen, C.barrelEdge, lathe), mat.barrel, 'camera', barrel);
    var lensGroup = new THREE.Group();
    barrel.add(lensGroup);
    var boss = mesh(new THREE.CylinderGeometry(C.bossR, C.bossR, C.bossH + 0.4, 32), mat.boss, 'camera', lensGroup);
    boss.rotation.x = Math.PI / 2;
    boss.position.z = C.barrelR - 0.4 + (C.bossH + 0.4) / 2;     // from inside the barrel to bossH above it
    var lensTop = C.barrelR + C.bossH;
    var lensDisk = mesh(new THREE.CircleGeometry(C.lensR, 32), mat.lens, 'camera', lensGroup);
    lensDisk.position.z = lensTop + 0.002;
    var lensRing = mesh(new THREE.RingGeometry(C.lensR * 0.45, C.lensR * 0.56, 32), mat.lensRing, 'camera', lensGroup);
    lensRing.position.z = lensTop + 0.004;

    /* ---- the wheel: a squarish opening with a thin dark gap, a chunky glossy cylinder through it ---- */
    var whLip = lipRows(Wl.lip, Wl.lip, h);
    bodyMeshes.push(mesh(sweep(THREE, whC, whLip, k), mat.body));
    bodyMeshes.push(mesh(sweep(THREE, whC, mirrorRows(whLip), k), mat.body));
    mesh(sweep(THREE, whC, [{ o: 0, z: h - Wl.lip, no: -1, nz: 0 }, { o: 0, z: -(h - Wl.lip), no: -1, nz: 0 }], k), mat.gap, 'wheel');
    mesh(face(THREE, rrectPts(whC, 0, k), null, 0, 1), mat.gap, 'wheel');
    var wheel = mesh(roundCyl(THREE, Wl.r, Wl.len, Wl.edge, lathe), mat.wheel, 'wheel');
    wheel.position.set(Wl.x, Wl.y, 0);

    /* ---- speaker grille on the back, a shallow pocket ---- */
    var grLip = mirrorRows(lipRows(Gr.lip, Gr.lip, h));
    bodyMeshes.push(mesh(sweep(THREE, grC, grLip, k), mat.body));
    mesh(sweep(THREE, grC, [{ o: 0, z: -(h - Gr.lip), no: -1, nz: 0 }, { o: 0, z: -(h - Gr.depth), no: -1, nz: 0 }], k), mat.body);
    mesh(face(THREE, rrectPts(grC, 0, k), null, -(h - Gr.depth), -1,
      { x: Gr.x - Gr.w / 2, y: Gr.y - Gr.h / 2, w: Gr.w, h: Gr.h }), mat.grille);

    /* ---- push-to-talk: a grey round button on the right edge, level with the wheel ---- */
    var Bt = DIM.button, sideX = B.w / 2;
    var collar = mesh(new THREE.CylinderGeometry(Bt.collar, Bt.collar, 0.4, 40), mat.gap, 'button');
    collar.rotation.z = Math.PI / 2;
    collar.position.set(sideX - 0.18, Bt.y, 0);
    var btnBase = sideX - 0.4;
    var button = mesh(domeButton(THREE, Bt.r, Bt.proud + 0.4 - Bt.dome, Bt.edge, Bt.dome, 40), mat.button, 'button');
    button.position.set(btnBase, Bt.y, 0);

    /* ---- small details on the edges: USB-C and SIM tray (left), two mics (top) ---- */
    function onLeft(geo, off) { geo.rotateY(-Math.PI / 2); geo.translate(-sideX - off, 0, 0); return geo; }
    function rr2(w, hh, r, cx, cy) { return rrectPts({ cx: cx || 0, cy: cy || 0, w: w, h: hh, r: r }, 0, 6); }
    var U = DIM.usb, S = DIM.sim;
    mesh(onLeft(face(THREE, rr2(U.h, U.len, U.h / 2, 0, U.y), null, 0, 1), 0.01), mat.decal);
    mesh(onLeft(face(THREE, rr2(0.7, U.len - 2.4, 0.3, 0, U.y), null, 0, 1), 0.015), mat.tongue);
    mesh(onLeft(face(THREE, rr2(S.h, S.len, S.h / 2, 0, S.y), [rr2(S.h - 2 * S.line, S.len - 2 * S.line, S.h / 2 - S.line, 0, S.y)], 0, 1), 0.01), mat.line);
    mesh(onLeft(face(THREE, rr2(0.7, 1.7, 0.3, -S.h / 2 + 1.1, S.y + S.len / 2 - 1.6), null, 0, 1), 0.012), mat.decal);
    DIM.mics.x.forEach(function (mx) {
      var g = new THREE.CircleGeometry(DIM.mics.r, 16);
      g.rotateX(-Math.PI / 2);
      g.translate(mx, B.h / 2 + 0.01, 0);
      mesh(g, mat.decal);
    });

    /* ---- the screen: one black glass panel, the lit display in it, a faint reflection on top ---- */
    var Gl = DIM.glass, D = DIM.display;
    var glassShape = new THREE.Shape(dedupe(rrectPts({ cx: Gl.x, cy: Gl.y, w: Gl.w, h: Gl.h, r: Gl.corner }, 0, k)).map(function (p) { return new THREE.Vector2(p.x, p.y); }));
    var glassGeo = new THREE.ExtrudeGeometry(glassShape, { depth: Gl.raise, bevelEnabled: false });
    glassGeo.translate(0, 0, h);
    var glass = mesh(glassGeo, mat.glass, 'screen');
    var dispBox = { x: D.x - D.w / 2, y: D.y - D.h / 2, w: D.w, h: D.h };
    var dispPts = rrectPts({ cx: D.x, cy: D.y, w: D.w, h: D.h, r: D.corner }, 0, 6);
    var display = mesh(face(THREE, dispPts, null, h + Gl.raise + 0.006, 1, dispBox), mat.display, 'screen');
    var sheen = mesh(face(THREE, dispPts, null, h + Gl.raise + 0.012, 1, dispBox), mat.sheen, 'screen');
    sheen.renderOrder = 2;

    /* ---- soft contact shadow (not in the group: it stays on the floor while the device turns) ---- */
    var sTex = shadowTex(THREE);
    owned.tex.push(sTex);
    var shadowMat = M(new THREE.MeshBasicMaterial({ map: sTex, transparent: true, depthWrite: false, toneMapped: false }));
    var shadow = new THREE.Mesh(G(new THREE.PlaneGeometry(1, 1)), shadowMat);
    shadow.name = 'R1 shadow';
    shadow.rotation.x = -Math.PI / 2;
    shadow.scale.set(DIM.shadow.w, DIM.shadow.d, 1);
    shadow.position.y = -B.h / 2 - DIM.shadow.gap;

    /* ---- controls ---- */
    var state = { camera: C.rest * RAD, wheel: 0, button: 0, glow: 0 };
    var screen = { tex: null, own: false, video: false };

    function sourceSize(src) {
      if (!src) { return null; }
      var w = src.videoWidth || src.naturalWidth || src.width, hh = src.videoHeight || src.naturalHeight || src.height;
      return w && hh ? { w: w, h: hh } : null;
    }
    // 'cover' crops the source to the display's 3:4, 'fill' stretches it
    function fitScreen(fit, mirror) {
      var t = screen.tex;
      if (!t) { return; }
      var sz = sourceSize(t.image), rx = 1, ry = 1, ox = 0, oy = 0, a = D.w / D.h;
      if (sz && fit !== 'fill') {
        var sa = sz.w / sz.h;
        if (sa > a) { rx = a / sa; ox = (1 - rx) / 2; } else { ry = sa / a; oy = (1 - ry) / 2; }
      }
      t.repeat.set(mirror ? -rx : rx, ry);
      t.offset.set(mirror ? ox + rx : ox, oy);
    }
    function dropScreen() {
      if (screen.tex && screen.own) { screen.tex.dispose(); }
      screen.tex = null; screen.own = false; screen.video = false;
    }

    var api = {
      group: group,
      shadow: shadow,
      DIM: DIM,
      parts: { body: bodyMeshes, glass: glass, display: display, sheen: sheen, barrel: barrel, lens: lensGroup, wheel: wheel, button: button },
      // what a raycaster should test; each object carries userData.r1part: screen, body, wheel, button, camera
      pickables: [display].concat(bodyMeshes, [wheel, button]),

      // the screen: a canvas, image, video, ImageBitmap or a THREE.Texture (null switches it off).
      // o.fit: 'cover' (default) or 'fill'; o.mirror: flip left-right; o.anisotropy.
      setScreen: function (src, o) {
        o = o || {};
        dropScreen();
        if (!src) {
          mat.display.map = null; mat.display.color.setHex(LOOK.screenOff); mat.display.needsUpdate = true;
          return null;
        }
        var t;
        if (src.isTexture) { t = src; } else {
          screen.video = typeof src.videoWidth === 'number' && typeof src.play === 'function';
          t = screen.video ? new THREE.VideoTexture(src) : new THREE.CanvasTexture(src);
          screen.own = true;
          if ('colorSpace' in t) { t.colorSpace = 'srgb'; } else { t.encoding = THREE.sRGBEncoding; }
          t.minFilter = THREE.LinearFilter;
          t.generateMipmaps = false;
        }
        if (o.anisotropy) { t.anisotropy = o.anisotropy; }
        screen.tex = t;
        fitScreen(o.fit || 'cover', !!o.mirror);
        t.needsUpdate = true;
        mat.display.map = t; mat.display.color.setHex(0xFFFFFF); mat.display.needsUpdate = true;
        return t;
      },
      // fit again once a video or image knows its size
      refitScreen: function (o) { o = o || {}; fitScreen(o.fit || 'cover', !!o.mirror); },
      // call after drawing into the canvas given to setScreen (a video updates by itself)
      updateScreen: function () { if (screen.tex && !screen.video) { screen.tex.needsUpdate = true; } },
      // a point on the display from a raycast uv: {x, y} in 0..1 from the top-left corner
      screenPoint: function (uv) { return uv ? { x: uv.x, y: 1 - uv.y } : null; },

      // the camera barrel: radians, 0 = lens toward the user, PI/2 = down (rest), PI = toward the back
      setCamera: function (a) { state.camera = a; barrel.rotation.x = a; },
      getCamera: function () { return state.camera; },
      CAMERA_SELF: 0, CAMERA_REST: C.rest * RAD, CAMERA_OUT: Math.PI,
      // the wheel: radians round its own axis
      setWheel: function (a) { state.wheel = a; wheel.rotation.x = a; },
      getWheel: function () { return state.wheel; },
      // the side button: 0 up, 1 pressed in
      setButton: function (t) { state.button = t; button.position.x = btnBase - t * Bt.travel; },
      // a warm glow on the body while listening: 0..1
      setGlow: function (t) { state.glow = t; mat.body.emissiveIntensity = t * 0.22; mat.wheel.emissiveIntensity = t * 0.22 + state.focus; },
      // a faint lift on the wheel (keyboard focus): 0..1
      setWheelFocus: function (t) { state.focus = t * 0.18; mat.wheel.emissiveIntensity = state.glow * 0.22 + state.focus; },
      setColor: function (hex, ringHex) {
        mat.body.color.setHex(hex); mat.wheel.color.setHex(hex); mat.barrel.color.setHex(hex);
        var rc = ringHex || opt.ringColor || LOOK.ring || ringOf(hex);
        mat.ring.color.setHex(rc); mat.ring.emissive.setHex(rc);
        mat.line.color.setHex(scaleHex(hex, 0.55));
      },
      setButtonColor: function (hex) { mat.button.color.setHex(hex); },
      setFinish: function (name) {
        var f = FINISH[name] || FINISH.gloss;
        [mat.body, mat.wheel].forEach(function (m) {
          m.roughness = f.roughness; m.clearcoat = f.clearcoat; m.clearcoatRoughness = f.clearcoatRoughness; m.envMapIntensity = f.env;
          m.needsUpdate = true;
        });
      },
      // after a lost WebGL context comes back: upload the textures again
      refreshTextures: function () {
        owned.tex.forEach(function (t) { t.needsUpdate = true; });
        if (screen.tex && !screen.video) { screen.tex.needsUpdate = true; }
      },
      materials: mat,
      dispose: function () {
        dropScreen();
        if (group.parent) { group.parent.remove(group); }
        if (shadow.parent) { shadow.parent.remove(shadow); }
        owned.geo.forEach(function (g) { g.dispose(); });
        owned.mat.forEach(function (m) { m.dispose(); });
        owned.tex.forEach(function (t) { t.dispose(); });
      }
    };
    state.focus = 0;
    api.setCamera(state.camera);
    return api;
  }

  /* ---------------------------------------------------------------------------------
     the light it was tuned under: a warm lamp up and to the left, a soft fill, and
     reflections from a small room built in code (PMREM). Optional.
     --------------------------------------------------------------------------------- */
  function lights(THREE) {
    var g = new THREE.Group();
    g.name = 'R1 lights';
    g.add(new THREE.HemisphereLight(0xFFEADB, 0x5A3022, 0.36));
    var key = new THREE.DirectionalLight(0xFFF0E2, 1.0);
    key.position.set(-70, 110, 120);
    g.add(key);
    var fill = new THREE.DirectionalLight(0xFFD8C0, 0.24);
    fill.position.set(120, 10, 60);
    g.add(fill);
    var rim = new THREE.DirectionalLight(0xFFE2CC, 0.3);
    rim.position.set(60, 60, -120);
    g.add(rim);
    return g;
  }
  // returns a PMREM render target: scene.environment = env.texture; env.dispose() when done
  function environment(THREE, renderer) {
    var pm = new THREE.PMREMGenerator(renderer);
    var room = new THREE.Scene(), trash = [];
    function add(geo, color, k, x, y, z) {
      var m = new THREE.MeshBasicMaterial({ color: new THREE.Color(color).multiplyScalar(k) });
      var me = new THREE.Mesh(geo, m);
      me.position.set(x, y, z); me.lookAt(0, 0, 0);
      room.add(me); trash.push(geo, m);
    }
    var box = new THREE.BoxGeometry(80, 80, 80);
    var walls = new THREE.MeshBasicMaterial({ color: 0x3A2620, side: THREE.BackSide });
    room.add(new THREE.Mesh(box, walls)); trash.push(box, walls);
    add(new THREE.PlaneGeometry(36, 18), 0xFFF1E0, 3.0, -16, 26, 22);     // the lamp's soft box
    add(new THREE.PlaneGeometry(14, 50), 0xF5E3CC, 1.3, 34, 4, 10);       // a cream wall on the right
    add(new THREE.PlaneGeometry(14, 50), 0xD9603A, 0.9, -34, 0, 6);       // a coral wall on the left
    add(new THREE.PlaneGeometry(60, 10), 0xEBA597, 0.6, 0, -24, 26);      // warm bounce from below
    add(new THREE.PlaneGeometry(30, 30), 0xFFE9D6, 0.9, 10, 20, -34);     // a window behind, for the back
    var rt = pm.fromScene(room, 0.035);
    pm.dispose();
    trash.forEach(function (d) { d.dispose(); });
    return rt;
  }

  return { create: create, lights: lights, environment: environment, DIM: DIM, LOOK: LOOK, FINISH: FINISH, version: '1.0.0' };
}));
