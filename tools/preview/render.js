// Renders the Android hologram shaders (extracted verbatim from Shaders.kt) with WebGL2 in
// headless Chromium, using meshes dumped by MeshDumpTest. Validates that every shader compiles
// under GLSL ES 3.00 and produces a preview screenshot.
//   GZ_DUMP_DIR=/tmp/meshes ./gradlew :core:test --rerun-tasks
//   node tools/preview/render.js /tmp/meshes out.png [yawDeg] [pitchDeg]
const fs = require('fs');
const path = require('path');
const { chromium } = require('playwright');

const [meshDir, outPng, yawDeg = '-25', pitchDeg = '52', mode = 'holo', daylight = '1'] = process.argv.slice(2);
const ktPath = path.join(__dirname, '../../android/app/src/main/java/com/groundzero/app/render/Shaders.kt');
const kt = fs.readFileSync(ktPath, 'utf8');

function extract(name) {
  const start = kt.indexOf(`const val ${name} = `);
  if (start < 0) throw new Error('shader ' + name + ' not found');
  let i = start + `const val ${name} = `.length;
  let out = '';
  for (;;) {
    while (/\s/.test(kt[i])) i++;
    if (kt.startsWith('"""', i)) {
      const end = kt.indexOf('"""', i + 3);
      out += kt.slice(i + 3, end);
      i = end + 3;
    } else {
      const m = /^[A-Z_]+/.exec(kt.slice(i));
      out += extract(m[0]);
      i += m[0].length;
    }
    let j = i; while (/[ \t]/.test(kt[j])) j++;
    if (kt[j] === '+') { i = j + 1; continue; }
    return out;
  }
}
const shaders = {};
for (const n of ['HOLO_VS', 'HOLO_FS', 'PATH_FS', 'CITY_FS', 'DISC_VS', 'DISC_FS', 'VOID_FS', 'BG_VS']) shaders[n] = extract(n);

const meshes = {};
for (const n of ['buildings', 'roads', 'areas', 'path', 'pin', 'marker', 'trees']) {
  const b = fs.readFileSync(path.join(meshDir, n + '.bin'));
  meshes[n] = Array.from(new Float32Array(b.buffer, b.byteOffset, b.length / 4));
}
const meta = JSON.parse(fs.readFileSync(path.join(meshDir, 'meta.json'), 'utf8'));

(async () => {
  const browser = await chromium.launch({ args: ['--use-gl=angle', '--use-angle=swiftshader', '--enable-unsafe-swiftshader'] });
  const page = await browser.newPage({ viewport: { width: 540, height: 960 }, deviceScaleFactor: 2 });
  page.on('console', m => console.log('[page]', m.text()));
  await page.setContent('<html><body style="margin:0;background:#000"><canvas id="c" width="1080" height="1920" style="width:540px;height:960px"></canvas></body></html>');
  const result = await page.evaluate(({ shaders, meshes, meta, yawDeg, pitchDeg, mode, daylight }) => {
    const c = document.getElementById('c');
    const gl = c.getContext('webgl2', { antialias: true, depth: true });
    if (!gl) return { error: 'no webgl2' };
    const errors = [];
    function prog(vs, fs, label) {
      const mk = (t, s) => { const sh = gl.createShader(t); gl.shaderSource(sh, s); gl.compileShader(sh);
        if (!gl.getShaderParameter(sh, gl.COMPILE_STATUS)) errors.push(label + ': ' + gl.getShaderInfoLog(sh)); return sh; };
      const p = gl.createProgram(); gl.attachShader(p, mk(gl.VERTEX_SHADER, vs)); gl.attachShader(p, mk(gl.FRAGMENT_SHADER, fs));
      gl.linkProgram(p); if (!gl.getProgramParameter(p, gl.LINK_STATUS)) errors.push(label + ' link: ' + gl.getProgramInfoLog(p));
      return p;
    }
    const holo = prog(shaders.HOLO_VS, shaders.HOLO_FS, 'holo');
    const pathP = prog(shaders.HOLO_VS, shaders.PATH_FS, 'path');
    const disc = prog(shaders.DISC_VS, shaders.DISC_FS, 'disc');
    const voidP = prog(shaders.BG_VS, shaders.VOID_FS, 'void');
    const city = prog(shaders.HOLO_VS, shaders.CITY_FS, 'city');
    if (errors.length) return { errors };

    // --- minimal column-major mat4 helpers (match android.opengl.Matrix)
    const I = () => [1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1];
    const mul = (a, b) => { const r = new Array(16).fill(0);
      for (let i = 0; i < 4; i++) for (let j = 0; j < 4; j++) for (let k = 0; k < 4; k++) r[j*4+i] += a[k*4+i] * b[j*4+k]; return r; };
    const T = (x, y, z) => { const m = I(); m[12] = x; m[13] = y; m[14] = z; return m; };
    const S = (x, y, z) => { const m = I(); m[0] = x; m[5] = y; m[10] = z; return m; };
    const RY = a => { const c = Math.cos(a), s = Math.sin(a); const m = I(); m[0] = c; m[2] = -s; m[8] = s; m[10] = c; return m; };
    const persp = (fovy, asp, n, f) => { const t = 1 / Math.tan(fovy / 2); const m = new Array(16).fill(0);
      m[0] = t / asp; m[5] = t; m[10] = (f + n) / (n - f); m[11] = -1; m[14] = 2 * f * n / (n - f); return m; };
    const lookAt = (e, c, u) => { const sub = (a, b) => a.map((v, i) => v - b[i]); const norm = v => { const l = Math.hypot(...v); return v.map(x => x / l); };
      const cross = (a, b) => [a[1]*b[2]-a[2]*b[1], a[2]*b[0]-a[0]*b[2], a[0]*b[1]-a[1]*b[0]];
      const f = norm(sub(c, e)); const s = norm(cross(f, u)); const uu = cross(s, f);
      const m = [s[0], uu[0], -f[0], 0, s[1], uu[1], -f[1], 0, s[2], uu[2], -f[2], 0, 0, 0, 0, 1];
      return mul(m, T(-e[0], -e[1], -e[2])); };

    const W = c.width, H = c.height;
    gl.viewport(0, 0, W, H);
    const yaw = yawDeg * Math.PI / 180, pitch = pitchDeg * Math.PI / 180, d = 3.6;
    const eye = [Math.sin(yaw) * Math.cos(pitch) * d, Math.sin(pitch) * d, Math.cos(yaw) * Math.cos(pitch) * d];
    const vp = mul(persp(55 * Math.PI / 180, W / H, 0.05, 60), lookAt(eye, [0, -0.15, 0], [0, 1, 0]));
    const R = meta.floorRadius, sc = meta.scale, ex = 1.0;
    const base = I();
    const mapM = mul(base, S(sc, sc * ex, sc));
    const primary = [1.0, 0.5, 0.1], accent = [0.2, 0.85, 1.0];
    const time = 1.7;

    function vao(data) {
      const v = gl.createVertexArray(); gl.bindVertexArray(v);
      const b = gl.createBuffer(); gl.bindBuffer(gl.ARRAY_BUFFER, b); gl.bufferData(gl.ARRAY_BUFFER, new Float32Array(data), gl.STATIC_DRAW);
      const st = 44; [[0,3,0],[1,3,12],[2,3,24],[3,2,36]].forEach(([l,n,o]) => { gl.enableVertexAttribArray(l); gl.vertexAttribPointer(l, n, gl.FLOAT, false, st, o); });
      gl.bindVertexArray(null); return { v, n: data.length / 11 };
    }
    const M = {}; for (const k in meshes) M[k] = vao(meshes[k]);
    const U = (p, n) => gl.getUniformLocation(p, n);
    function common(p, radius, intensity) {
      gl.uniformMatrix4fv(U(p, 'u_viewProj'), false, vp); gl.uniform3fv(U(p, 'u_camPos'), eye);
      gl.uniform3fv(U(p, 'u_anchor'), [0, 0, 0]); gl.uniform1f(U(p, 'u_radius'), radius); gl.uniform1f(U(p, 'u_time'), time);
      gl.uniform3fv(U(p, 'u_color'), primary); gl.uniform3fv(U(p, 'u_accent'), accent); gl.uniform1f(U(p, 'u_intensity'), intensity);
    }
    const nrm = [1,0,0, 0,1,0, 0,0,1];

    // backdrop
    const q = gl.createVertexArray(); gl.bindVertexArray(q);
    const qb = gl.createBuffer(); gl.bindBuffer(gl.ARRAY_BUFFER, qb);
    gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1,-1, 1,-1, -1,1, 1,1]), gl.STATIC_DRAW);
    gl.enableVertexAttribArray(0); gl.vertexAttribPointer(0, 2, gl.FLOAT, false, 0, 0);
    const qu = gl.createBuffer(); gl.bindBuffer(gl.ARRAY_BUFFER, qu);
    gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([0,0, 1,0, 0,1, 1,1]), gl.STATIC_DRAW);
    gl.enableVertexAttribArray(1); gl.vertexAttribPointer(1, 2, gl.FLOAT, false, 0, 0);
    gl.useProgram(voidP); gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);

    const draw = m => { gl.bindVertexArray(m.v); gl.drawArrays(gl.TRIANGLES, 0, m.n); };
    if (mode === 'city') {
      const day = +daylight;
      const sun = [0.45, 0.6 * day + 0.05, 0.35]; const sl = Math.hypot(...sun); const sunN = sun.map(v => v / sl);
      gl.enable(gl.BLEND); gl.blendFunc(gl.SRC_ALPHA, gl.ONE_MINUS_SRC_ALPHA); gl.disable(gl.DEPTH_TEST);
      gl.useProgram(disc); common(disc, R, day);
      gl.uniformMatrix4fv(U(disc, 'u_model'), false, base); gl.uniform1f(U(disc, 'u_discRadius'), R);
      gl.uniform1f(U(disc, 'u_scale'), sc); gl.uniform2f(U(disc, 'u_center'), 0, 0); gl.uniform1f(U(disc, 'u_grid'), 20);
      gl.uniform1i(U(disc, 'u_mode'), 2); gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
      gl.disable(gl.BLEND);
      gl.useProgram(city); common(city, R, 1);
      gl.uniformMatrix4fv(U(city, 'u_model'), false, mapM); gl.uniformMatrix3fv(U(city, 'u_normalMat'), false, nrm);
      gl.uniform1f(U(city, 'u_selected'), meta.selected); gl.uniform3fv(U(city, 'u_sunDir'), sunN); gl.uniform1f(U(city, 'u_daylight'), day);
      gl.uniform1i(U(city, 'u_layer'), 2); draw(M.areas);
      gl.uniform1i(U(city, 'u_layer'), 1); draw(M.roads);
      gl.enable(gl.DEPTH_TEST); gl.depthMask(true); gl.clear(gl.DEPTH_BUFFER_BIT);
      gl.uniform1i(U(city, 'u_layer'), 0); draw(M.buildings);
      gl.uniform1i(U(city, 'u_layer'), 4); draw(M.trees);
      gl.enable(gl.BLEND); gl.blendFunc(gl.ONE, gl.ONE); gl.depthMask(false);
    } else {
    gl.enable(gl.BLEND); gl.blendFunc(gl.ONE, gl.ONE); gl.disable(gl.DEPTH_TEST);
    gl.useProgram(disc); common(disc, R, 0.85);
    gl.uniformMatrix4fv(U(disc, 'u_model'), false, base); gl.uniform1f(U(disc, 'u_discRadius'), R);
    gl.uniform1f(U(disc, 'u_scale'), sc); gl.uniform2f(U(disc, 'u_center'), 0, 0); gl.uniform1f(U(disc, 'u_grid'), 20);
    gl.uniform1i(U(disc, 'u_mode'), 0); gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);

    gl.useProgram(holo); common(holo, R, 1);
    gl.uniformMatrix4fv(U(holo, 'u_model'), false, mapM); gl.uniformMatrix3fv(U(holo, 'u_normalMat'), false, nrm);
    gl.uniform1f(U(holo, 'u_clip'), 1); gl.uniform1f(U(holo, 'u_selected'), meta.selected);
    gl.uniform1i(U(holo, 'u_layer'), 2); gl.uniform1f(U(holo, 'u_fill'), 0.10); draw(M.areas);
    gl.uniform1i(U(holo, 'u_layer'), 1); gl.uniform1f(U(holo, 'u_fill'), 0.10); draw(M.roads);
    gl.uniform1i(U(holo, 'u_layer'), 0); gl.uniform1f(U(holo, 'u_fill'), 0.08); draw(M.buildings);

    }
    gl.useProgram(pathP); common(pathP, R, 1);
    gl.uniformMatrix4fv(U(pathP, 'u_model'), false, mapM); gl.uniformMatrix3fv(U(pathP, 'u_normalMat'), false, nrm);
    gl.uniform1f(U(pathP, 'u_scale'), sc); gl.uniform1f(U(pathP, 'u_total'), meta.routeLength); draw(M.path);

    gl.disable(gl.DEPTH_TEST);
    gl.useProgram(holo); common(holo, R, 1); gl.uniformMatrix3fv(U(holo, 'u_normalMat'), false, nrm); gl.uniform1i(U(holo, 'u_layer'), 3); gl.uniform1f(U(holo, 'u_clip'), 0); gl.uniform1f(U(holo, 'u_selected'), -1);
    const wx = meta.waypoint[0] * sc, wy = meta.waypoint[1] * sc;
    gl.uniformMatrix4fv(U(holo, 'u_model'), false, mul(mul(base, T(wx, 0, -wy)), S(0.34, 0.34, 0.34))); draw(M.pin);
    gl.uniform3fv(U(holo, 'u_accent'), [1, 0.95, 0.9]);
    gl.uniformMatrix4fv(U(holo, 'u_model'), false, mul(mul(base, T(0, 0.004, 0)), S(0.09, 0.09, 0.09))); draw(M.marker);
    const e = gl.getError();
    return { errors: [], glError: e, verts: Object.fromEntries(Object.entries(M).map(([k, v]) => [k, v.n])) };
  }, { shaders, meshes, meta, yawDeg: +yawDeg, pitchDeg: +pitchDeg, mode, daylight });
  console.log(JSON.stringify(result));
  await page.locator('#c').screenshot({ path: outPng });
  await browser.close();
  if (result.errors && result.errors.length) process.exit(1);
})();
