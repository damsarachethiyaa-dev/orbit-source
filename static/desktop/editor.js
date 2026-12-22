/* The photo editor. Everything is worked out on the device by a shader; the original is never changed, Save makes a new photo.
   Order: source + redactions -> geometry (turn, mirror, straighten, perspective) -> light and colour -> filter -> drawings and text.
   Drawings and redactions are kept in the photo's own coordinates, so they stay in place when it is turned or cropped later. */
(() => {
  const root = $("#editor"), cv = $("#edCanvas"), live = $("#edLive"), edStage = $("#edStage"), box = $("#edBox"), panel = $("#edPanel"), tabsEl = $("#edTabs"), saveBtn = $("#edSave");
  const PREVIEW = 1600, MAX_PIXELS = onAndroid ? 16e6 : 40e6, clamp = (v, a, b) => Math.max(a, Math.min(b, v)), lerp = (a, b, t) => a + (b - a) * t;
  const FULL = () => ({ x: 0, y: 0, w: 1, h: 1 });

  /* ----- what can be changed ----- */
  const S = (p, extra = "") => `<svg viewBox="0 0 24 24">${p}${extra}</svg>`;
  const ADJ = [
    ["bri", "Brightness", '<circle cx="12" cy="12" r="4"/><path d="M12 3v2M12 19v2M3 12h2M19 12h2M5.6 5.6L7 7M17 17l1.4 1.4M18.4 5.6L17 7M7 17l-1.4 1.4"/>'],
    ["con", "Contrast", '<circle cx="12" cy="12" r="9"/><path d="M12 3a9 9 0 0 1 0 18z" fill="currentColor"/>'],
    ["tone", "Tone", '<path d="M3 18c5 0 5-12 9-12s4 12 9 12"/>'],
    ["wp", "White point", '<circle cx="12" cy="12" r="9"/><circle cx="12" cy="12" r="3.5"/>'],
    ["hi", "Highlights", '<path d="M10 5a7 7 0 0 0 0 14zM14 6h7M14 10h7M14 14h7M14 18h7"/>'],
    ["sh", "Shadows", '<path d="M10 5a7 7 0 0 0 0 14z" fill="currentColor"/><path d="M14 6h7M14 10h7M14 14h7M14 18h7"/>'],
    ["bp", "Black point", '<circle cx="12" cy="12" r="9"/><circle cx="12" cy="12" r="3.5" fill="currentColor"/>'],
    ["sat", "Saturation", '<path d="M12 3s6.5 6.8 6.5 11.3A6.5 6.5 0 0 1 12 21a6.5 6.5 0 0 1-6.5-6.7C5.5 9.8 12 3 12 3z"/><path d="M12 21V9" />'],
    ["warm", "Warmth", '<path d="M10 14.5V5a2 2 0 1 1 4 0v9.5a4 4 0 1 1-4 0z"/><path d="M12 9v8"/>'],
    ["tint", "Tint", '<path d="M4 20l9-9M11 7l6 6M14 4l6 6-3 3-6-6z"/>'],
    ["pop", "Pop", '<path d="M12 4l8 14H4z"/><path d="M12 10v4"/>'],
    ["shp", "Sharpen", '<path d="M12 3l9 18H3z"/>'],
    ["vig", "Vignette", '<rect x="3" y="4" width="18" height="16" rx="2"/><ellipse cx="12" cy="12" rx="6" ry="5"/>'],
  ];
  const ONE_WAY = new Set(["pop", "shp", "vig"]);
  /* contrast, saturation, fade, warmth, brightness, shadow colour, highlight colour */
  const FILTERS = [
    ["", "None"], ["vivid", "Vivid", .22, .32, 0, .04, .03], ["sun", "Sunny", .08, .12, .02, .32, .05], ["frost", "Frost", .1, -.05, .02, -.34, .04], ["film", "Film", .12, -.12, .12, .1, .02, [.0, .03, .06], [.06, .03, -.04]],
    ["teal", "Teal", .16, .06, .04, .02, 0, [-.05, .03, .08], [.09, .03, -.06]], ["dusk", "Dusk", .1, .04, .06, -.05, -.05, [.05, -.02, .1], [.08, .0, .02]], ["fade", "Faded", -.14, -.24, .2, .06, .04], ["gold", "Gold", .12, .08, .04, .42, 0, [.03, .01, -.03], [.08, .04, -.06]],
    ["soft", "Soft", -.12, -.05, .06, .08, .1], ["bold", "Bold", .5, .16, 0, 0, -.03], ["mono", "Mono", .1, -1, .02, 0, .02], ["noir", "Noir", .62, -1, 0, 0, -.06], ["sepia", "Sepia", .05, -1, .08, 0, .02, [.07, .02, -.05], [.08, .03, -.1]],
  ];
  const RATIOS = [["free", "Free"], ["orig", "Original"], ["1", "Square"], [String(4 / 5), "4:5"], [String(3 / 4), "3:4"], [String(9 / 16), "9:16"], [String(4 / 3), "4:3"], [String(16 / 9), "16:9"]];
  const COLORS = ["#ffffff", "#000000", "#ea4335", "#fbbc04", "#34a853", "#4285f4", "#a142f4"];
  const TABS = [["auto", "Auto"], ["crop", "Crop"], ["adjust", "Adjust"], ["filters", "Filters"], ["markup", "Markup"]];
  const fresh = () => ({ rot: 0, flip: false, angle: 0, pv: 0, ph: 0, crop: FULL(), adj: {}, auto: "", filter: "", famt: 100, marks: [] });

  let E = null, item = null, src = null, W = 1, H = 1, tab = "auto", tool = "", hist = [], at = 0, ratio = "free", ink = "#ea4335", size = 40, cover = "blur", picked = -1, busy = false, openId = 0;
  let view = FULL(), viewAnim = 0, raf = 0, raw = false, base = null, over = null, baseDirty = true, overDirty = true;
  const isOpen = () => !root.hidden, copy = o => JSON.parse(JSON.stringify(o));
  const dirty = () => at > 0;

  /* ----- geometry: 3x3 matrices, by rows ----- */
  const mul = (a, b) => { const o = []; for (let r = 0; r < 3; r++) for (let c = 0; c < 3; c++) o.push(a[r * 3] * b[c] + a[r * 3 + 1] * b[c + 3] + a[r * 3 + 2] * b[c + 6]); return o; };
  const app = (m, x, y) => { const w = m[6] * x + m[7] * y + m[8]; return [(m[0] * x + m[1] * y + m[2]) / w, (m[3] * x + m[4] * y + m[5]) / w, w]; };
  const frame = () => E.rot % 2 ? [H, W] : [W, H];
  /* From a place in the finished frame (0..1) to the place in the photo it is taken from. Zoomed in just enough that no empty corner shows. */
  function matrix() {
    const [fw, fh] = frame(), a = -E.angle * Math.PI / 180, c = Math.cos(a), s = Math.sin(a), k = .0035;
    let m = [1 / W, 0, .5, 0, 1 / H, .5, 0, 0, 1];
    for (let i = 0; i < E.rot; i++) m = mul(m, [0, 1, 0, -1, 0, 0, 0, 0, 1]);
    if (E.flip) m = mul(m, [-1, 0, 0, 0, 1, 0, 0, 0, 1]);
    m = mul(m, [c, -s, 0, s, c, 0, 0, 0, 1]);
    m = mul(m, [1, 0, 0, 0, 1, 0, E.ph * k / (fw / 2), E.pv * k / (fh / 2), 1]);
    const at = z => mul(m, [fw / z, 0, -fw / 2 / z, 0, fh / z, -fh / 2 / z, 0, 0, 1]);
    const fits = z => { const q = at(z); return [[0, 0], [1, 0], [0, 1], [1, 1]].every(([x, y]) => { const p = app(q, x, y); return p[2] > 0 && p[0] > -1e-6 && p[0] < 1 + 1e-6 && p[1] > -1e-6 && p[1] < 1 + 1e-6; }); };
    if (fits(1)) return at(1);
    let lo = 1, hi = 8;
    for (let i = 0; i < 22; i++) { const mid = (lo + hi) / 2; if (fits(mid)) hi = mid; else lo = mid; }
    return at(hi);
  }

  /* ----- the shader ----- */
  const VS = `#version 300 es
in vec2 p; out vec2 v; void main() { v = vec2(p.x * .5 + .5, .5 - p.y * .5); gl_Position = vec4(p, 0., 1.); }`;
  const FS = `#version 300 es
precision highp float;
in vec2 v; out vec4 o;
uniform sampler2D img, ov; uniform mat3 m; uniform vec4 view, crop; uniform vec2 px; uniform float raw, lod;
uniform float bri, con, tone, wp, hi, sh, bp, sat, warm, tint, pop, shp, vig;
uniform float famt, fcon, fsat, ffade, fwarm, fbri; uniform vec3 flo, fhi;
float lum(vec3 c) { return dot(c, vec3(.2126, .7152, .0722)); }
vec3 light(vec3 c, float b) { return b >= 0. ? 1. - pow(1. - clamp(c, 0., 1.), vec3(1. + b * 1.4)) : c * (1. + b * .75); }
vec3 curve(vec3 c, float k) { c = clamp(c, 0., 1.); return k >= 0. ? mix(c, c * c * (3. - 2. * c), k) : mix(c, vec3(.5), -k * .6); }
vec3 heat(vec3 c, float w) { return c * vec3(1. + .16 * w, 1. + .02 * w, 1. - .18 * w); }
void main() {
  vec2 f = view.xy + v * view.zw; vec3 q = m * vec3(f, 1.); vec2 uv = q.xy / q.z;
  vec3 c = texture(img, uv).rgb;
  if (raw > .5) { o = vec4(c, 1.); return; }
  if (shp > 0.) { vec3 n = texture(img, uv + vec2(px.x, 0.)).rgb + texture(img, uv - vec2(px.x, 0.)).rgb + texture(img, uv + vec2(0., px.y)).rgb + texture(img, uv - vec2(0., px.y)).rgb; c += (c - n * .25) * shp * 1.6; }
  if (pop > 0.) { vec3 n = vec3(0.); for (int i = 0; i < 8; i++) { float a = float(i) * .7854; n += textureLod(img, uv + vec2(cos(a), sin(a)) * px * 22., lod).rgb; } c += (c - n * .125) * pop * .7; }
  c = light(c, bri);
  c = c / (1. - wp * .3); c = (c - bp * .18) / (1. - bp * .18); c = clamp(c, 0., 1.);
  float l = lum(c), H = clamp(hi - tone * .7, -1., 1.), D = clamp(sh + tone * .8, -1., 1.), a = smoothstep(.35, 1., l), d = 1. - smoothstep(0., .65, l);
  c += H * a * .45 * (H > 0. ? (1. - c) : c * (.35 + .65 * a));
  c += D * d * (D > 0. ? c * (1. - c) * 1.7 : c * .7);
  c = curve(c, con);
  c = mix(vec3(lum(c)), c, 1. + sat); c = heat(c, warm); c *= vec3(1. + .08 * tint, 1. - .1 * tint, 1. + .08 * tint);
  c = clamp(c, 0., 1.);
  if (famt > 0.) {
    vec3 g = curve(light(c, fbri), fcon); float y = lum(g); g = mix(vec3(y), g, 1. + fsat); g = heat(g, fwarm);
    g += flo * (1. - y) * (1. - y) * 1.6 + fhi * y * y * 1.2; g = g * (1. - ffade) + ffade * .55 * (1. - y) + ffade * .3 * y; c = mix(c, clamp(g, 0., 1.), famt);
  }
  if (vig > 0.) { vec2 e = (f - crop.xy) / crop.zw - .5; c *= 1. - vig * .85 * smoothstep(.16, .62, dot(e, e) * 1.25); }
  vec4 t = texture(ov, uv); o = vec4(clamp(c, 0., 1.) * (1. - t.a) + t.rgb, 1.);
}`;
  let gl = null, prog = null, loc = {}, texImg = null, texOv = null, maxTex = 4096;
  function initGl() {
    gl = cv.getContext("webgl2", { alpha: false, antialias: false, powerPreference: "high-performance" });
    if (!gl) return false;
    const mk = (type, code) => { const s = gl.createShader(type); gl.shaderSource(s, code); gl.compileShader(s); if (!gl.getShaderParameter(s, gl.COMPILE_STATUS)) throw new Error(gl.getShaderInfoLog(s) || "shader"); return s; };
    prog = gl.createProgram(); gl.attachShader(prog, mk(gl.VERTEX_SHADER, VS)); gl.attachShader(prog, mk(gl.FRAGMENT_SHADER, FS)); gl.linkProgram(prog);
    if (!gl.getProgramParameter(prog, gl.LINK_STATUS)) throw new Error("link");
    gl.useProgram(prog); loc = {};
    for (let i = 0, n = gl.getProgramParameter(prog, gl.ACTIVE_UNIFORMS); i < n; i++) { const u = gl.getActiveUniform(prog, i).name; loc[u] = gl.getUniformLocation(prog, u); }
    gl.bindBuffer(gl.ARRAY_BUFFER, gl.createBuffer()); gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1, -1, 1, -1, -1, 1, 1, 1]), gl.STATIC_DRAW);
    const p = gl.getAttribLocation(prog, "p"); gl.enableVertexAttribArray(p); gl.vertexAttribPointer(p, 2, gl.FLOAT, false, 0, 0);
    gl.uniform1i(loc.img, 0); gl.uniform1i(loc.ov, 1); gl.pixelStorei(gl.UNPACK_PREMULTIPLY_ALPHA_WEBGL, true);
    texImg = gl.createTexture(); texOv = gl.createTexture(); maxTex = gl.getParameter(gl.MAX_TEXTURE_SIZE);
    baseDirty = overDirty = true;
    return true;
  }
  cv.addEventListener("webglcontextlost", e => e.preventDefault());
  cv.addEventListener("webglcontextrestored", () => { try { if (initGl() && isOpen()) paint(); } catch {} });
  function upload(tex, unit, canvas, mips) {
    gl.activeTexture(gl.TEXTURE0 + unit); gl.bindTexture(gl.TEXTURE_2D, tex);
    gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, gl.RGBA, gl.UNSIGNED_BYTE, canvas);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE); gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR); gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, mips ? gl.LINEAR_MIPMAP_LINEAR : gl.LINEAR);
    if (mips) gl.generateMipmap(gl.TEXTURE_2D);
  }

  /* ----- drawings, text and redactions, drawn at any size ----- */
  const mkCanvas = (w, h) => { const c = document.createElement("canvas"); c.width = Math.max(1, Math.round(w)); c.height = Math.max(1, Math.round(h)); return c; };
  const FONT = s => `600 ${s}px Roboto, "Google Sans", "Segoe UI", system-ui, sans-serif`;
  function drawBase(w, h) {
    const c = mkCanvas(w, h), g = c.getContext("2d");
    g.imageSmoothingQuality = "high"; g.drawImage(src, 0, 0, c.width, c.height);
    for (const k of E.marks) if (k.k === "hide") {
      const p = k.p.map(([x, y]) => [x * c.width, y * c.height]), xs = p.map(q => q[0]), ys = p.map(q => q[1]);
      const x0 = clamp(Math.floor(Math.min(...xs)), 0, c.width - 1), y0 = clamp(Math.floor(Math.min(...ys)), 0, c.height - 1), bw = clamp(Math.ceil(Math.max(...xs)) - x0, 1, c.width - x0), bh = clamp(Math.ceil(Math.max(...ys)) - y0, 1, c.height - y0);
      g.save(); g.beginPath(); p.forEach(([x, y], i) => i ? g.lineTo(x, y) : g.moveTo(x, y)); g.closePath(); g.clip();
      if (k.mode === "black") { g.fillStyle = "#000"; g.fillRect(x0, y0, bw, bh); }
      else {
        /* A handful of averaged blocks: what was there can't be worked out again. Halving step by step keeps it a true average. */
        const cell = Math.max(Math.min(bw, bh) / 2, Math.min(c.width, c.height) / 28);
        let t = mkCanvas(bw, bh); t.getContext("2d").drawImage(c, x0, y0, bw, bh, 0, 0, t.width, t.height);
        const tw = Math.max(1, Math.round(bw / cell)), th = Math.max(1, Math.round(bh / cell));
        while (t.width > tw || t.height > th) { const n = mkCanvas(Math.max(tw, t.width / 2), Math.max(th, t.height / 2)); n.getContext("2d").drawImage(t, 0, 0, n.width, n.height); t = n; }
        g.imageSmoothingEnabled = true; g.drawImage(t, x0, y0, bw, bh);
      }
      g.restore();
    }
    return c;
  }
  function line(g, pts) {
    g.beginPath(); g.moveTo(pts[0][0], pts[0][1]);
    if (pts.length < 3) g.lineTo(pts[pts.length - 1][0] + .01, pts[pts.length - 1][1]);
    for (let i = 1; i < pts.length - 1; i++) g.quadraticCurveTo(pts[i][0], pts[i][1], (pts[i][0] + pts[i + 1][0]) / 2, (pts[i][1] + pts[i + 1][1]) / 2);
    if (pts.length > 2) g.lineTo(pts[pts.length - 1][0], pts[pts.length - 1][1]);
    g.lineJoin = "round"; g.stroke();
  }
  function drawOver(w, h) {
    const c = mkCanvas(w, h), g = c.getContext("2d"), L = Math.max(c.width, c.height);
    for (const k of E.marks) {
      if (k.k === "pen" || k.k === "hl") { g.save(); g.globalAlpha = k.k === "hl" ? .42 : 1; g.lineCap = k.k === "hl" ? "butt" : "round"; g.strokeStyle = k.c; g.lineWidth = k.w * L; line(g, k.p.map(([x, y]) => [x * c.width, y * c.height])); g.restore(); }
      if (k.k === "text") {
        g.save(); g.transform(k.a[0], k.a[1], k.b[0], k.b[1], k.x * c.width, k.y * c.height);
        g.font = FONT(k.s * L); g.textAlign = "center"; g.textBaseline = "middle"; g.shadowColor = k.c === "#000000" ? "rgba(255,255,255,.55)" : "rgba(0,0,0,.55)"; g.shadowBlur = k.s * L * .14; g.fillStyle = k.c; g.fillText(k.t, 0, 0); g.restore();
      }
    }
    return c;
  }

  /* ----- painting ----- */
  const fitSize = lim => { const k = Math.min(1, lim / Math.max(W, H)); return [W * k, H * k]; };
  function refresh() {
    if (baseDirty) { base = drawBase(...fitSize(PREVIEW)); upload(texImg, 0, base, true); baseDirty = false; }
    if (overDirty) { over = drawOver(...fitSize(PREVIEW)); upload(texOv, 1, over, false); overDirty = false; }
  }
  function draw(v, vp, o = {}) {
    const m = matrix(), u = (n, x) => { if (loc[n]) gl.uniform1f(loc[n], x); }, a = E.adj, fid = o.filter !== undefined ? o.filter : E.filter, f = FILTERS.find(x => x[0] === fid) || FILTERS[0];
    gl.viewport(vp[0], vp[1], vp[2], vp[3]);
    gl.uniformMatrix3fv(loc.m, false, [m[0], m[3], m[6], m[1], m[4], m[7], m[2], m[5], m[8]]);
    gl.uniform4f(loc.view, v.x, v.y, v.w, v.h); gl.uniform4f(loc.crop, E.crop.x, E.crop.y, E.crop.w, E.crop.h);
    gl.uniform2f(loc.px, Math.max(W, H) / W / PREVIEW, Math.max(W, H) / H / PREVIEW);
    u("lod", Math.max(0, Math.log2((o.tex || Math.max(base.width, base.height)) / 110))); u("raw", raw && !o.final ? 1 : 0);
    ADJ.forEach(([k]) => u(k, (a[k] || 0) / 100));
    u("famt", f[0] ? (o.filter !== undefined ? 1 : E.famt / 100) : 0); u("fcon", f[2] || 0); u("fsat", f[3] || 0); u("ffade", f[4] || 0); u("fwarm", f[5] || 0); u("fbri", f[6] || 0);
    gl.uniform3fv(loc.flo, f[7] || [0, 0, 0]); gl.uniform3fv(loc.fhi, f[8] || [0, 0, 0]);
    gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
  }
  /* Where the visible part of the frame sits on the stage, in CSS pixels. */
  function rectOf(v) {
    const [fw, fh] = frame(), sw = edStage.clientWidth, sh = edStage.clientHeight, pad = 20, k = Math.min((sw - pad * 2) / (v.w * fw), (sh - pad * 2) / (v.h * fh)), w = v.w * fw * k, h = v.h * fh * k;
    return { x: (sw - w) / 2, y: (sh - h) / 2, w, h };
  }
  function paintNow() {
    raf = 0; if (!E || !isOpen() || !gl || gl.isContextLost()) return;
    const d = Math.min(2, devicePixelRatio || 1), sw = Math.round(edStage.clientWidth * d), sh = Math.round(edStage.clientHeight * d);
    if (cv.width !== sw || cv.height !== sh) { cv.width = sw; cv.height = sh; }
    refresh(); gl.clearColor(0, 0, 0, 1); gl.clear(gl.COLOR_BUFFER_BIT);
    const r = rectOf(view); draw(view, [Math.round(r.x * d), Math.round(sh - (r.y + r.h) * d), Math.round(r.w * d), Math.round(r.h * d)]);
    const b = tab === "crop" ? { x: r.x + (E.crop.x - view.x) / view.w * r.w, y: r.y + (E.crop.y - view.y) / view.h * r.h, w: E.crop.w / view.w * r.w, h: E.crop.h / view.h * r.h } : r;
    box.style.cssText = `left:${b.x}px;top:${b.y}px;width:${b.w}px;height:${b.h}px`;
  }
  const paint = () => { if (!raf) raf = requestAnimationFrame(paintNow); };
  /* Crop shows the whole frame with a box in it; every other tab shows only what will be kept. The change glides. */
  function goView(quick) {
    const to = tab === "crop" ? FULL() : { ...E.crop }, from = { ...view }, t0 = performance.now(), run = ++viewAnim, ms = quick || calmMotion ? 0 : 280;
    const step = () => { if (run !== viewAnim) return; const t = ms ? clamp((performance.now() - t0) / ms, 0, 1) : 1, e = 1 - Math.pow(1 - t, 3); ["x", "y", "w", "h"].forEach(k => { view[k] = lerp(from[k], to[k], e); }); paint(); if (t < 1) requestAnimationFrame(step); };
    step();
  }

  /* ----- steps, undo and redo ----- */
  const touchMarks = () => { baseDirty = overDirty = true; };
  function commit() { hist = hist.slice(0, at + 1); if (JSON.stringify(hist[at]) !== JSON.stringify(E)) { hist.push(copy(E)); at = hist.length - 1; } if (hist.length > 60) { hist.shift(); at--; } buttons(); }
  function go(d) { if (!hist[at + d]) return; triggerHaptic(); at += d; E = copy(hist[at]); picked = -1; touchMarks(); clearLive(); buttons(); goView(); panelPaint(); }
  function buttons() { $("#edUndo").disabled = at <= 0; $("#edRedo").disabled = at >= hist.length - 1; saveBtn.disabled = busy || !dirty(); }

  /* ----- the dial ----- */
  let dial = null;
  function dialHtml(names, on) {
    return `<div class="ed-names" role="tablist">${names.map(([k, n]) => `<button type="button" data-name="${k}" class="${k === on ? "on" : ""}">${esc(n)}</button>`).join("")}</div>
      <div class="ed-slide"><div class="ed-dial" id="edDial" tabindex="0" role="slider"><i class="ticks"></i><i class="mark"></i><output></output></div><button type="button" class="ed-round" data-act="reset" aria-label="Reset">${S('<path d="M3 12a9 9 0 1 0 3-6.7L3 8M3 3v5h5"/>')}</button><button type="button" class="ed-done" data-act="done">Done</button></div>`;
  }
  function startDial(o) {
    dial = o; const el = $("#edDial"); let d = null;
    el.setAttribute("aria-label", o.label); el.setAttribute("aria-valuemin", o.min); el.setAttribute("aria-valuemax", o.max);
    const show = () => { const v = o.get(); el.querySelector(".ticks").style.backgroundPositionX = `calc(50% + ${-v * o.px}px)`; el.querySelector("output").textContent = o.say ? o.say(v) : (v > 0 ? "+" : "") + Math.round(v); el.setAttribute("aria-valuenow", v); };
    const put = v => { v = clamp(Math.round(v / o.step) * o.step, o.min, o.max); const old = o.get(); if (v === old) return; if (v === 0 || (old && Math.sign(old) !== Math.sign(v))) triggerHaptic(); o.set(v); show(); paint(); };
    el.style.setProperty("--tick", o.px * (o.every || 5) + "px");
    el.onpointerdown = e => { el.setPointerCapture(e.pointerId); el.focus({ preventScroll: true }); d = { x: e.clientX, v: o.get() }; el.classList.add("drag"); };
    el.onpointermove = e => { if (!d) return; let v = d.v - (e.clientX - d.x) / o.px; if (Math.abs(v) < 6 / o.px) v = 0; put(v); };
    el.onpointerup = el.onpointercancel = () => { if (!d) return; d = null; el.classList.remove("drag"); commit(); };
    el.onkeydown = e => { const s = { ArrowRight: 1, ArrowUp: 1, ArrowLeft: -1, ArrowDown: -1 }[e.key]; if (!s) return; e.preventDefault(); e.stopPropagation(); put(o.get() + s * o.step * (e.shiftKey ? 10 : 1)); commit(); };
    el.onwheel = e => { e.preventDefault(); put(o.get() + (e.deltaY < 0 ? 1 : -1) * o.step * 2); clearTimeout(dial.t); dial.t = setTimeout(commit, 350); };
    dial.reset = () => { put(0); commit(); };
    show();
  }

  /* ----- panels ----- */
  const tile = (k, label, ico, on, dot) => `<button type="button" class="ed-tile${on ? " on" : ""}${dot ? " dot" : ""}" data-tool="${k}"><span>${esc(label)}</span><i>${ico}</i></button>`;
  function panelPaint() {
    dial = null; root.dataset.tab = tab; root.dataset.tool = tool;
    let h = "";
    if (tool && tab === "adjust") { h = dialHtml(ADJ, tool); }
    else if (tool && tab === "crop") h = dialHtml([["angle", "Straighten"], ["pv", "Vertical"], ["ph", "Horizontal"]], tool);
    else if (tool === "famt") h = dialHtml([["famt", (FILTERS.find(f => f[0] === E.filter) || [])[1] || "Strength"]], "famt");
    else if (tool && tab === "markup") h = markupHtml();
    else if (tab === "auto") h = `<div class="ed-tiles">${tile("none", "Original", S('<circle cx="12" cy="12" r="9"/><path d="M6 18L18 6"/>'), !E.auto)}${tile("enhance", "Enhance", S('<path d="M12 3l1.8 5.2L19 10l-5.2 1.8L12 17l-1.8-5.2L5 10l5.2-1.8z"/><path d="M19 16v4M17 18h4"/>'), E.auto === "enhance")}${tile("dynamic", "Dynamic", S('<path d="M3 18l6-9 4 6 3-4 5 7z"/><circle cx="17" cy="6" r="2"/>'), E.auto === "dynamic")}${tile("warmer", "Warm", S(ADJ[8][2]), E.auto === "warmer")}${tile("cooler", "Cool", S('<path d="M12 3v18M4.2 7.5l15.6 9M19.8 7.5l-15.6 9"/>'), E.auto === "cooler")}</div>`;
    else if (tab === "crop") h = `<div class="ed-tiles">${tile("ratio", ratio === "free" ? "Shape" : RATIOS.find(r => r[0] === ratio)[1], S('<rect x="3" y="6" width="18" height="12" rx="2"/><path d="M7 12V9.5h2.5M17 12v2.5h-2.5"/>'), ratio !== "free")}${tile("angle", "Straighten", S('<path d="M3 16h18M3 16l17-7"/><path d="M12 16a5 5 0 0 0-.6-3.4"/>'), 0, E.angle)}${tile("turn", "Rotate", S('<rect x="4" y="11" width="11" height="9" rx="1.5"/><path d="M10 6h4a5 5 0 0 1 5 5v2M16.5 10.5L19 13l2.5-2.5"/>'))}${tile("flip", "Flip", S('<path d="M12 3v18M9 7L3 17h6zM15 7l6 10h-6z"/>'), E.flip)}${tile("pv", "Perspective", S('<path d="M7 5h10l4 14H3zM12 5v14M5 12h14"/>'), 0, E.pv || E.ph)}${tile("uncrop", "Reset", S('<path d="M3 12a9 9 0 1 0 3-6.7L3 8M3 3v5h5"/>'))}</div>`;
    else if (tab === "adjust") h = `<div class="ed-tiles">${ADJ.map(([k, n, i]) => tile(k, n, S(i), 0, E.adj[k])).join("")}</div>`;
    else if (tab === "filters") h = `<div class="ed-tiles looks">${FILTERS.map(([k, n]) => tile(k || "none", n, `<canvas width="150" height="150"></canvas>`, E.filter === k)).join("")}</div>`;
    else if (tab === "markup") h = `<div class="ed-tiles">${tile("pen", "Pen", S('<path d="M4 20l1-5L16 4l4 4L9 19zM14 6l4 4"/>'))}${tile("hl", "Highlighter", S('<path d="M8 14l8-10 4 3-7 10H8zM8 17l-3 3h6"/>'))}${tile("hide", "Redact", S('<rect x="3" y="7" width="18" height="10" rx="2"/><path d="M7 7l-3 6M12 7l-5 10M17 7l-5 10M21 9l-4 8"/>'))}${tile("text", "Text", S('<path d="M5 6V4.5h14V6M12 4.5V20M9 20h6"/>'))}${E.marks.length ? tile("unmark", "Clear all", S('<path d="M4 7h16M10 11v6M14 11v6M6 7l1 13h10l1-13M9 7V4h6v3"/>')) : ""}</div>`;
    const key = tab + tool, keep = panel.querySelector(".ed-tiles") && panel.dataset.key === key ? panel.querySelector(".ed-tiles").scrollLeft : 0;
    panel.classList.toggle("in", panel.dataset.key !== key); panel.innerHTML = h; panel.dataset.key = key;
    if (keep) panel.querySelector(".ed-tiles").scrollLeft = keep;
    if (tool && tab === "adjust") { const n = ADJ.find(a => a[0] === tool)[1]; startDial({ label: n, min: ONE_WAY.has(tool) ? 0 : -100, max: 100, step: 1, px: 3, get: () => E.adj[tool] || 0, set: v => { if (v) E.adj[tool] = v; else delete E.adj[tool]; } }); }
    if (tool && tab === "crop") startDial(tool === "angle" ? { label: "Straighten", min: -45, max: 45, step: .5, px: 9, every: 1, get: () => E.angle, set: v => { E.angle = v; }, say: v => (v > 0 ? "+" : "") + v + "°" } : { label: tool === "pv" ? "Vertical" : "Horizontal", min: -100, max: 100, step: 1, px: 3, get: () => E[tool], set: v => { E[tool] = v; } });
    if (tool === "famt") { startDial({ label: "Strength", min: 0, max: 100, step: 1, px: 3, get: () => E.famt, set: v => { E.famt = v; }, say: v => Math.round(v) + "%" }); dial.reset = () => { E.famt = 100; commit(); panelPaint(); paint(); }; }
    if (tab === "filters" && !tool) looks();
    const on = panel.querySelector(".ed-names .on"); if (on) { const n = on.parentElement; n.scrollLeft = on.offsetLeft - (n.clientWidth - on.offsetWidth) / 2; }
    const hint = tab === "markup" && tool === "hide" ? "Drag over what you want to hide" : tab === "markup" && tool === "text" && E.marks.some(k => k.k === "text") ? "Drag text to move it, tap it to change it" : tab === "markup" && (tool === "pen" || tool === "hl") && !E.marks.length ? "Draw on the photo" : "";
    $("#edHint").textContent = hint; $("#edHint").classList.toggle("on", !!hint);
    tabsEl.querySelectorAll("button").forEach(b => { b.classList.toggle("on", b.dataset.tab === tab); b.setAttribute("aria-selected", b.dataset.tab === tab); });
    paint();
  }
  function markupHtml() {
    const colors = tool === "hide" ? `<div class="ed-seg"><button type="button" data-cover="blur" class="${cover === "blur" ? "on" : ""}">Blur out</button><button type="button" data-cover="black" class="${cover === "black" ? "on" : ""}">Black</button></div>`
      : `<div class="ed-colors">${COLORS.map(c => `<button type="button" data-color="${c}" class="${c === ink ? "on" : ""}" style="--c:${c}" aria-label="Color ${c}"></button>`).join("")}</div>`;
    return `<div class="ed-ink">${colors}${tool === "text" ? `<button type="button" class="ed-round" data-act="addtext" aria-label="Add text">${S('<path d="M12 5v14M5 12h14"/>')}</button>${picked >= 0 ? `<button type="button" class="ed-round" data-act="deltext" aria-label="Delete text">${S('<path d="M4 7h16M10 11v6M14 11v6M6 7l1 13h10l1-13M9 7V4h6v3"/>')}</button>` : ""}` : ""}</div>
      <div class="ed-slide">${tool === "hide" ? '<span class="ed-note">What you cover can\'t be recovered from the saved photo.</span>' : `<label class="ed-size"><i></i><input type="range" id="edSize" min="4" max="100" value="${size}" aria-label="Size"><i class="big"></i></label>`}<button type="button" class="ed-done" data-act="done">Done</button></div>`;
  }
  /* Small previews of every filter on this very photo, made by the same shader. */
  function looks() {
    requestAnimationFrame(() => {
      const list = [...panel.querySelectorAll(".looks canvas")]; if (!list.length || !gl) return;
      const [fw, fh] = frame(), c = E.crop, w = c.w * fw, h = c.h * fh, s = Math.min(w, h), v = { x: c.x + (w - s) / 2 / fw, y: c.y + (h - s) / 2 / fh, w: s / fw, h: s / fh };
      refresh(); cv.width = cv.height = 150;
      list.forEach((t, i) => { draw(v, [0, 0, 150, 150], { filter: FILTERS[i][0], final: true }); t.getContext("2d").drawImage(cv, 0, 0); });
      paintNow();
    });
  }
  function openTool(k) { tool = k; picked = -1; clearLive(); panelPaint(); }

  /* ----- automatic improvements, from the photo's own light ----- */
  function autoAdj(kind) {
    if (kind === "warmer") return { warm: 28, sat: 6 }; if (kind === "cooler") return { warm: -26, con: 6 };
    const s = mkCanvas(96, 96); s.getContext("2d").drawImage(base, 0, 0, 96, 96);
    const d = s.getContext("2d").getImageData(0, 0, 96, 96).data, l = []; let sat = 0;
    for (let i = 0; i < d.length; i += 4) { l.push((d[i] * .2126 + d[i + 1] * .7152 + d[i + 2] * .0722) / 255); sat += (Math.max(d[i], d[i + 1], d[i + 2]) - Math.min(d[i], d[i + 1], d[i + 2])) / 255; }
    l.sort((a, b) => a - b); sat /= l.length;
    const lo = l[Math.floor(l.length * .01)], mid = l[l.length >> 1], hi = l[Math.floor(l.length * .99)], o = {}, set = (k, v) => { v = Math.round(v); if (v) o[k] = v; };
    set("wp", clamp((1 - hi / .97) / .3, 0, .7) * 100); set("bp", clamp((lo - .02) / .18, 0, .7) * 100); set("bri", clamp((.45 - mid) * 60, -14, 24));
    set("con", kind === "dynamic" ? 12 : 8); set("sat", clamp((.32 - sat) * 70, 0, 18) + (kind === "dynamic" ? 6 : 4)); set("sh", mid < .4 ? 14 : 4);
    if (kind === "dynamic") { set("tone", 30); set("pop", 26); }
    return o;
  }

  /* ----- drawing on the photo ----- */
  const g2 = live.getContext("2d"); let ld = 1;
  function clearLive() { const d = devicePixelRatio || 1, w = Math.round(edStage.clientWidth * d), h = Math.round(edStage.clientHeight * d); if (live.width !== w || live.height !== h) { live.width = w; live.height = h; } ld = d; g2.setTransform(d, 0, 0, d, 0, 0); g2.clearRect(0, 0, w, h); }
  const local = e => { const r = edStage.getBoundingClientRect(); return [e.clientX - r.left, e.clientY - r.top]; };
  const toFrame = ([x, y]) => { const r = rectOf(view); return [view.x + clamp((x - r.x) / r.w, 0, 1) * view.w, view.y + clamp((y - r.y) / r.h, 0, 1) * view.h]; };
  const toPhoto = p => { const f = toFrame(p); return app(matrix(), f[0], f[1]).slice(0, 2); };
  /* How far one CSS pixel at p moves in the photo, as vectors in photo pixels. */
  function basis(p) { const m = matrix(), r = rectOf(view), f = toFrame(p), dx = view.w / r.w, dy = view.h / r.h, o = app(m, f[0], f[1]), a = app(m, f[0] + dx, f[1]), b = app(m, f[0], f[1] + dy); return [[(a[0] - o[0]) * W, (a[1] - o[1]) * H], [(b[0] - o[0]) * W, (b[1] - o[1]) * H]]; }
  const len = v => Math.hypot(v[0], v[1]) || 1, unit = v => [v[0] / len(v), v[1] / len(v)], strokePx = () => tool === "hl" ? 8 + size * .5 : 2 + size * .26, textPx = () => 16 + size * .9;
  const textAt = p => {
    const q = toPhoto(p), L = Math.max(W, H);
    for (let i = E.marks.length - 1; i >= 0; i--) { const k = E.marks[i]; if (k.k !== "text") continue; g2.font = FONT(100); const w = g2.measureText(k.t).width / 100 * k.s * L, d = [(q[0] - k.x) * W, (q[1] - k.y) * H], pad = k.s * L * .35; if (Math.abs(d[0] * k.a[0] + d[1] * k.a[1]) < w / 2 + pad && Math.abs(d[0] * k.b[0] + d[1] * k.b[1]) < k.s * L * .6 + pad) return i; }
    return -1;
  };
  async function typeText(i) {
    const id = openId, old = i >= 0 ? E.marks[i].t : "", t = await promptDialog(old ? "Change text" : "Add text", old, old ? "Save" : "Add");
    if (!t || !isOpen() || id !== openId) return;
    if (i >= 0) E.marks[i].t = t;
    else { const r = rectOf(view), p = [r.x + r.w / 2, r.y + r.h / 2], q = toPhoto(p), [a, b] = basis(p); g2.font = FONT(100); const fit = Math.min(textPx(), r.w * .9 / (g2.measureText(t).width / 100)); E.marks.push({ k: "text", t, x: q[0], y: q[1], a: unit(a), b: unit(b), s: fit * len(b) / Math.max(W, H), c: ink }); i = E.marks.length - 1; }
    picked = i; overDirty = true; commit(); panelPaint();
  }
  let act = null, holdT = 0;
  edStage.addEventListener("pointerdown", e => {
    if (!E || busy || e.button > 0 || act) return;
    const p = local(e);
    if (tab === "markup" && tool) {
      if (tool === "text") { const i = textAt(p); if (i < 0) { if (picked >= 0) { picked = -1; panelPaint(); } return; } picked = i; ink = E.marks[i].c; act = { id: e.pointerId, k: "move", i, p, q: toPhoto(p), x: E.marks[i].x, y: E.marks[i].y, far: false }; }
      else act = { id: e.pointerId, k: tool, pts: [p] };
      edStage.setPointerCapture(e.pointerId); clearLive(); if (tool !== "text") stroke(); return;
    }
    if (tab === "crop") return;
    act = { id: e.pointerId, k: "hold" }; edStage.setPointerCapture(e.pointerId);
    holdT = setTimeout(() => { if (!dirty()) return; raw = true; $("#edHint").textContent = "Original"; $("#edHint").classList.add("on"); paint(); }, 160);
  });
  function stroke() {
    clearLive(); const r = rectOf(view); g2.save(); g2.beginPath(); g2.rect(r.x, r.y, r.w, r.h); g2.clip();
    if (act.k === "hide") { const a = act.pts[0], b = act.pts[act.pts.length - 1]; g2.fillStyle = cover === "black" ? "rgba(0,0,0,.8)" : "rgba(160,160,160,.55)"; g2.strokeStyle = "#fff"; g2.lineWidth = 1.5; g2.fillRect(a[0], a[1], b[0] - a[0], b[1] - a[1]); g2.strokeRect(a[0], a[1], b[0] - a[0], b[1] - a[1]); }
    else { g2.globalAlpha = act.k === "hl" ? .42 : 1; g2.lineCap = act.k === "hl" ? "butt" : "round"; g2.strokeStyle = ink; g2.lineWidth = strokePx(); line(g2, act.pts); }
    g2.restore();
  }
  edStage.addEventListener("pointermove", e => {
    if (!act || e.pointerId !== act.id || act.k === "hold") return;
    const p = local(e);
    if (act.k === "move") { if (!act.far && Math.hypot(p[0] - act.p[0], p[1] - act.p[1]) < 6) return; act.far = true; const q = toPhoto(p), k = E.marks[act.i]; k.x = act.x + q[0] - act.q[0]; k.y = act.y + q[1] - act.q[1]; overDirty = true; paint(); return; }
    (e.getCoalescedEvents ? e.getCoalescedEvents() : [e]).forEach(x => { const n = local(x), l = act.pts[act.pts.length - 1]; if (Math.hypot(n[0] - l[0], n[1] - l[1]) > 1.5) act.pts.push(n); }); stroke();
  });
  function lift(e, cancel) {
    if (!act || e.pointerId !== act.id) return; const a = act; act = null; clearTimeout(holdT);
    if (a.k === "hold") { if (raw) { raw = false; panelPaint(); } return; }
    if (a.k === "move") { if (a.far) { commit(); panelPaint(); } else if (!cancel) { panelPaint(); typeText(a.i); } return; }
    if (cancel) { clearLive(); return; }
    if (a.k === "hide") {
      const s = a.pts[0], b = a.pts[a.pts.length - 1]; if (Math.abs(b[0] - s[0]) < 6 || Math.abs(b[1] - s[1]) < 6) { clearLive(); return; }
      E.marks.push({ k: "hide", mode: cover, p: [[s[0], s[1]], [b[0], s[1]], [b[0], b[1]], [s[0], b[1]]].map(toPhoto) }); baseDirty = true;
    } else { const w = strokePx() * len(basis(a.pts[0])[0]) / Math.max(W, H); E.marks.push({ k: a.k, c: ink, w, p: a.pts.map(toPhoto) }); overDirty = true; }
    commit(); paintNow(); clearLive(); $("#edHint").classList.remove("on");
  }
  edStage.addEventListener("pointerup", e => lift(e)); edStage.addEventListener("pointercancel", e => lift(e, true));

  /* ----- the crop box ----- */
  const ratioPx = () => ratio === "free" ? 0 : ratio === "orig" ? frame()[0] / frame()[1] : +ratio;
  function applyRatio() { const r = ratioPx(); if (!r) return; const [fw, fh] = frame(), k = r * fh / fw; E.crop = k > 1 ? { x: 0, w: 1, h: 1 / k, y: (1 - 1 / k) / 2 } : { y: 0, h: 1, w: k, x: (1 - k) / 2 }; }
  let bd = null;
  box.addEventListener("pointerdown", e => {
    if (!E || busy || (tab === "markup" && tool)) return;
    const h = e.target.dataset.h || "";
    if (tab !== "crop") { if (!h) return; pickTab("crop"); }
    e.stopPropagation(); box.setPointerCapture(e.pointerId); bd = { h, x: e.clientX, y: e.clientY, c: { ...E.crop } }; box.classList.add("drag");
  });
  box.addEventListener("pointermove", e => {
    if (!bd) return; const r = rectOf(FULL()), dx = (e.clientX - bd.x) / r.w, dy = (e.clientY - bd.y) / r.h, c = bd.c, MIN = .06;
    if (!bd.h) E.crop = { ...c, x: clamp(c.x + dx, 0, 1 - c.w), y: clamp(c.y + dy, 0, 1 - c.h) };
    else {
      let l = c.x, t = c.y, q = c.x + c.w, b = c.y + c.h; const has = s => bd.h.includes(s);
      if (has("l")) l = clamp(l + dx, 0, q - MIN); if (has("r")) q = clamp(q + dx, l + MIN, 1); if (has("t")) t = clamp(t + dy, 0, b - MIN); if (has("b")) b = clamp(b + dy, t + MIN, 1);
      const R = ratioPx();
      if (R && bd.h.length === 2) { const [fw, fh] = frame(), k = R * fh / fw, maxW = has("l") ? c.x + c.w : 1 - c.x, maxH = has("t") ? c.y + c.h : 1 - c.y, w = clamp(Math.max(q - l, (b - t) * k), MIN * Math.max(1, k), Math.min(maxW, maxH * k)), h = w / k; if (has("l")) l = q - w; else q = l + w; if (has("t")) t = b - h; else b = t + h; }
      else if (R) return;
      E.crop = { x: l, y: t, w: q - l, h: b - t };
    }
    paint();
  });
  const drop = () => { if (!bd) return; bd = null; box.classList.remove("drag"); commit(); };
  box.addEventListener("pointerup", drop); box.addEventListener("pointercancel", drop);

  /* ----- buttons ----- */
  function pickTab(t) { if (tab === t && !tool) return; tab = t; tool = ""; picked = -1; clearLive(); panelPaint(); goView(); }
  tabsEl.innerHTML = TABS.map(([k, n]) => `<button type="button" role="tab" data-tab="${k}">${n}</button>`).join("");
  tabsEl.addEventListener("click", e => { const b = e.target.closest("[data-tab]"); if (!b || !E || busy) return; triggerHaptic(); pickTab(b.dataset.tab); b.scrollIntoView({ inline: "center", block: "nearest", behavior: "smooth" }); });
  function turn() { const c = E.crop; E.rot = (E.rot + (E.flip ? 3 : 1)) % 4; [E.pv, E.ph] = [E.ph, -E.pv]; E.crop = { x: 1 - c.y - c.h, y: c.x, w: c.h, h: c.w }; if (ratio !== "free" && ratio !== "orig") ratio = "free"; }
  function mirror() { E.flip = !E.flip; E.angle = -E.angle; E.ph = -E.ph; E.crop.x = 1 - E.crop.x - E.crop.w; }
  panel.addEventListener("click", e => {
    if (!E || busy) return;
    const b = e.target.closest("button"); if (!b) return; const d = b.dataset; triggerHaptic();
    if (d.name) { if (tool !== "famt") openTool(d.name); return; }
    if (d.act === "done") { openTool(""); return; }
    if (d.act === "reset") { dial && dial.reset(); return; }
    if (d.act === "addtext") { typeText(-1); return; }
    if (d.act === "deltext") { if (picked >= 0) { E.marks.splice(picked, 1); picked = -1; overDirty = true; commit(); panelPaint(); } return; }
    if (d.color) { ink = d.color; if (tool === "text" && picked >= 0) { E.marks[picked].c = ink; overDirty = true; commit(); } panelPaint(); return; }
    if (d.cover) { cover = d.cover; panelPaint(); return; }
    const k = d.tool; if (!k) return;
    if (tab === "auto") { E.auto = k === "none" ? "" : k; refresh(); E.adj = k === "none" ? {} : autoAdj(k); commit(); panelPaint(); return; }
    if (tab === "filters") { const id = k === "none" ? "" : k; if (id && id === E.filter) { openTool("famt"); return; } E.filter = id; E.famt = 100; commit(); panel.querySelectorAll(".ed-tile").forEach(x => x.classList.toggle("on", x === b)); paint(); return; }
    if (tab === "crop") {
      if (k === "ratio") { openMenu(`<div class="sheet-handle"></div><div class="m-title">Shape</div>${RATIOS.map(([v, n]) => `<button type="button" class="m-item radio ${v === ratio ? "cur" : ""}" data-k="${v}"><i></i>${n}</button>`).join("")}`, "sheet-menu", v => { ratio = v; applyRatio(); commit(); panelPaint(); }); return; }
      if (k === "turn") turn(); else if (k === "flip") mirror(); else if (k === "uncrop") { ratio = "free"; Object.assign(E, { rot: 0, flip: false, angle: 0, pv: 0, ph: 0, crop: FULL() }); } else { openTool(k); return; }
      commit(); panelPaint(); return;
    }
    if (tab === "markup" && k === "unmark") { E.marks = []; touchMarks(); commit(); panelPaint(); return; }
    openTool(k); if (k === "text" && !E.marks.some(x => x.k === "text")) typeText(-1);
  });
  panel.addEventListener("input", e => { if (e.target.id !== "edSize") return; size = +e.target.value; if (tool === "text" && picked >= 0) { const r = rectOf(view); E.marks[picked].s = textPx() * len(basis([r.x + r.w / 2, r.y + r.h / 2])[1]) / Math.max(W, H); overDirty = true; paint(); } });
  panel.addEventListener("change", e => { if (e.target.id === "edSize" && tool === "text" && picked >= 0) commit(); });
  panel.addEventListener("wheel", e => { const t = panel.querySelector(".ed-tiles") || e.target.closest(".ed-names"); if (t && Math.abs(e.deltaY) > Math.abs(e.deltaX)) { t.scrollLeft += e.deltaY; } }, { passive: true });
  $("#edUndo").onclick = () => go(-1); $("#edRedo").onclick = () => go(1); $("#edClose").onclick = () => tryClose();

  /* ----- saving ----- */
  const plainCrop = () => !Object.keys(E.adj).length && !E.filter && !E.marks.length && !E.angle && !E.pv && !E.ph && !E.flip;
  async function makeJpeg() {
    const [fw, fh] = frame(), keep = E.crop.w * fw * E.crop.h * fh, k = Math.min(1, Math.sqrt(MAX_PIXELS / (W * H)), Math.min(maxTex, 8192) / Math.max(W, H));
    const big = drawBase(W * k, H * k), marks = E.marks.some(x => x.k !== "hide") ? drawOver(...(Math.max(W, H) * k > 4096 ? fitSize(4096) : [W * k, H * k])) : mkCanvas(2, 2);
    upload(texImg, 0, big, true); upload(texOv, 1, marks, false);
    const s = Math.min(1, k), w = Math.max(1, Math.round(E.crop.w * fw * s)), h = Math.max(1, Math.round(E.crop.h * fh * s));
    cv.width = w; cv.height = h; draw(E.crop, [0, 0, w, h], { final: true, tex: Math.max(big.width, big.height) });
    if (gl.isContextLost() || gl.getError() || gl.drawingBufferWidth !== w || gl.drawingBufferHeight !== h) throw new Error("This photo is too big to edit here");
    const blob = await new Promise(res => { cv.toBlob(res, "image/jpeg", .95); baseDirty = overDirty = true; paintNow(); });
    if (!blob || !keep) throw new Error("Couldn't make the photo");
    return blob;
  }
  const b64 = b => new Promise((res, rej) => { const r = new FileReader(); r.onload = () => res(String(r.result).split(",")[1]); r.onerror = () => rej(new Error("Couldn't read the photo")); r.readAsDataURL(b); });
  /* The page can only hand text to the app, so the photo goes over in pieces. */
  async function send(blob) {
    const key = (Math.random().toString(36).slice(2) + "000000").slice(0, 12), STEP = 900000;
    for (let i = 0, n = 0; i < blob.size; i += STEP, n++) await api("/api/edit/part", { key, n, data: await b64(blob.slice(i, i + STEP)) });
    return api("/api/edit/save", { key, id: item.id, title: item.title || "Photo", size: blob.size });
  }
  saveBtn.onclick = async () => {
    if (busy || !dirty()) return; triggerHaptic(); busy = true; saveBtn.textContent = "Saving…"; root.classList.add("busy"); buttons();
    try {
      const r = plainCrop() ? await api("/api/edit/crop", { id: item.id, title: item.title || "Photo", x: E.crop.x, y: E.crop.y, w: E.crop.w, h: E.crop.h, rot: E.rot * 90 }) : await send(await makeJpeg());
      libDirty = true; await refreshHistory();
      const e = libAll.find(x => x.id === r.id);
      if (e && !viewer.hidden) { vList.splice(vIdx, 0, e); showItem(vIdx); }
      busy = false; close(); toast(item.vault ? "Saved in your private vault" : "Saved as a new photo");
    } catch (err) { toast(err.message || "Couldn't save", { kind: "error" }); }
    busy = false; saveBtn.textContent = "Save copy"; root.classList.remove("busy"); if (E) buttons();
  };

  /* ----- opening and closing ----- */
  function fly(opening) {
    const s = stage.getBoundingClientRect(), t = edStage.getBoundingClientRect(), r = rectOf(view), k = Math.min(s.width / r.w, s.height / r.h), dx = s.left + s.width / 2 - t.left - t.width / 2, dy = s.top + s.height / 2 - t.top - t.height / 2, o = { duration: opening ? 480 : 300, easing: "cubic-bezier(.2,.7,.1,1)" };
    if (calmMotion || !isFinite(k)) return;
    cv.animate(opening ? [{ transform: `translate(${dx}px,${dy}px) scale(${k})` }, { transform: "none" }] : [{ transform: "none" }, { transform: `translate(${dx}px,${dy}px) scale(${k})` }], o);
  }
  /* The first opening has to build the shader and wake the graphics chip up. Doing that while the photo is just being
     looked at keeps the opening quick. (No requestIdleCallback: Android never calls it while the page sits still.) */
  let warmT = 0;
  vPhoto.addEventListener("load", () => {
    if (gl) return; clearTimeout(warmT);
    warmT = setTimeout(() => {
      if (gl || viewer.hidden || vPhoto.hidden) return;
      try {
        if (!initGl()) return;
        const c = mkCanvas(64, 64); c.getContext("2d").fillRect(0, 0, 64, 64);
        upload(texImg, 0, c, true); upload(texOv, 1, mkCanvas(2, 2), false); gl.viewport(0, 0, 1, 1); gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4); gl.flush();
      } catch { gl = null; }
    }, 700);
  });
  let waiting = 0;
  window.openEditor = startTab => {
    clearInterval(waiting);
    if (vPhoto.hidden || !vPhoto.naturalWidth) {
      /* Opened a moment too early: wait for the photo, then carry on, unless the person moves on first. */
      const it = vCur, until = Date.now() + 10000;
      waiting = setInterval(() => {
        if (viewer.hidden || vCur !== it) return clearInterval(waiting);
        if (!vPhoto.hidden && vPhoto.naturalWidth) return window.openEditor(startTab);
        if (Date.now() > until) { clearInterval(waiting); toast("This photo couldn't be opened for editing", { kind: "error" }); }
      }, 80);
      return;
    }
    try { if (!gl && !initGl()) return openCrop(); } catch (err) { gl = null; return openCrop(); }
    resetZoom(); item = vCur; src = vPhoto.cloneNode(); src.removeAttribute("id"); W = vPhoto.naturalWidth; H = vPhoto.naturalHeight;
    const id = ++openId;
    src.decode().catch(() => {}).then(() => {
      if (id !== openId || viewer.hidden || vCur !== item) return;
      E = fresh(); hist = [copy(E)]; at = 0; tab = startTab || "auto"; tool = ""; ratio = "free"; picked = -1; raw = false; busy = false; act = null; view = FULL(); touchMarks();
      root.hidden = false; root.classList.remove("out"); document.body.classList.add("editor-open"); saveBtn.textContent = "Save copy";
      buttons(); clearLive(); panel.dataset.key = ""; panelPaint(); paintNow(); fly(true);
    });
  };
  function close() {
    if (!isOpen()) return; const id = ++openId; act = null; clearTimeout(holdT); fly(false); root.classList.add("out"); document.body.classList.remove("editor-open");
    setTimeout(() => { if (id !== openId) return; root.hidden = true; root.classList.remove("out"); E = src = base = over = null; hist = []; cv.width = cv.height = live.width = live.height = 1; if (gl) [[texImg, 0], [texOv, 1]].forEach(([t, u]) => upload(t, u, mkCanvas(1, 1), false)); }, calmMotion ? 0 : 280);
  }
  let asking = false;
  async function tryClose() {
    if (busy || asking) return; triggerHaptic();
    if (dirty()) { asking = true; const yes = await confirmDialog("Discard your changes?", "The original photo stays as it is.", "Discard"); asking = false; if (!yes) return; }
    close();
  }
  const back = window.orbitBack;
  window.orbitBack = () => {
    if (!isOpen() || !menuBackdrop.hidden || root.classList.contains("out")) return back();
    if (tool) openTool(""); else tryClose();
    return true;
  };
  addEventListener("keydown", e => {
    if (!isOpen() || !menuBackdrop.hidden || !(e.ctrlKey || e.metaKey)) return; const k = e.key.toLowerCase();
    if (k === "z") { e.preventDefault(); go(e.shiftKey ? 1 : -1); } else if (k === "y") { e.preventDefault(); go(1); } else if (k === "s") { e.preventDefault(); saveBtn.click(); }
  });
  new ResizeObserver(() => { if (E && isOpen()) { clearLive(); paint(); } }).observe(edStage);
  window.orbitEditor = { get state() { return E && copy(E); }, open: isOpen, FILTERS, ADJ };
})();
