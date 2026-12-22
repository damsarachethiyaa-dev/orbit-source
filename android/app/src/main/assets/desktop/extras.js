/* Viewer extras (slideshow, copy to a folder, wallpaper, text in a photo), archive, the order of collections, free up space and notification switches. */

/* ----- slideshow ----- */
const slides = (() => {
  const el = $("#slides"), imgs = [$("#slA"), $("#slB")], HOLD = 4500;
  let list = [], i = 0, side = 0, timer = 0, playing = false, run = 0, quiet = 0, lock = null;
  const url = e => onAndroid ? thumbUrl(e.id, 2048) : photoUrl(e, 2048);
  const awake = async on => { try { if (Native && Native.keepAwake) Native.keepAwake(on); else if (on && navigator.wakeLock) lock = await navigator.wakeLock.request("screen"); else if (!on && lock) { lock.release(); lock = null; } } catch {} };
  const bars = () => { el.classList.add("bars"); clearTimeout(quiet); quiet = setTimeout(() => { if (playing) el.classList.remove("bars"); }, 2200); };
  async function put(n, dir) {
    const my = ++run; clearTimeout(timer); i = (n + list.length) % list.length;
    const next = imgs[side ^ 1], old = imgs[side]; next.src = url(list[i]);
    try { await next.decode(); } catch { if (my !== run) return; list.splice(i, 1); if (!list.length) { close(); toast("Couldn't open these photos"); } else put(dir < 0 ? i - 1 : i, dir); return; }
    if (my !== run || el.hidden) return;
    side ^= 1; next.className = "on" + (i % 2 ? " b" : ""); old.classList.remove("on");
    $("#slCount").textContent = `${i + 1} of ${list.length}`; plan();
  }
  function plan() { clearTimeout(timer); if (playing && list.length > 1) timer = setTimeout(() => put(i + 1, 1), HOLD); }
  function play(on) { playing = on; el.classList.toggle("paused", !on); $("#slPlay").innerHTML = `<svg viewBox="0 0 24 24" class="fill">${on ? PAUSE_P : PLAY_P}</svg>`; $("#slPlay").setAttribute("aria-label", on ? "Pause" : "Play"); awake(on); plan(); bars(); }
  function open(items, start) {
    list = items.filter(e => kindOf(e) === "photo" && !e.trashed); if (!list.length) return toast("There are no photos here to show");
    const from = Math.max(0, list.indexOf(start)); if (Native && Native.playerPause && isPlayable(vCur)) Native.playerPause();
    imgs.forEach(m => { m.className = ""; m.removeAttribute("src"); }); el.hidden = false; document.body.classList.add("slides-open"); play(true); put(from, 1);
  }
  function close() { if (el.hidden) return false; run++; clearTimeout(timer); clearTimeout(quiet); playing = false; awake(false); el.hidden = true; document.body.classList.remove("slides-open"); return true; }
  $("#slClose").onclick = () => { triggerHaptic(); close(); }; $("#slPlay").onclick = () => { triggerHaptic(); play(!playing); };
  let x0 = null;
  el.addEventListener("pointerdown", e => { x0 = e.target.closest("button") ? null : e.clientX; });
  el.addEventListener("pointerup", e => { if (x0 === null) return; const d = e.clientX - x0; x0 = null; if (Math.abs(d) > 45) { put(i + (d < 0 ? 1 : -1), d < 0 ? 1 : -1); bars(); } else if (el.classList.contains("bars")) play(!playing); else bars(); });
  el.addEventListener("mousemove", e => { if (e.movementX || e.movementY) bars(); });
  addEventListener("keydown", e => { if (el.hidden) return; if (e.key === " ") { e.preventDefault(); play(!playing); } if (e.key === "ArrowRight") put(i + 1, 1); if (e.key === "ArrowLeft") put(i - 1, -1); });
  document.addEventListener("visibilitychange", () => { if (document.hidden && playing) play(false); });
  return { open, close, get on() { return !el.hidden; } };
})();
/* The editor and the slideshow cover the viewer: its keys and gestures must not reach it. */
window.overlayOpen = () => slides.on || !$("#editor").hidden;
{
  const back = window.orbitBack; window.orbitBack = () => slides.close() || back();
  const gesture = window.orbitBackGesture; window.orbitBackGesture = (phase, p, edge) => { if (phase === "start" && window.overlayOpen()) return; gesture(phase, p, edge); };
}

/* ----- copy to a folder, wallpaper, text in a photo ----- */
async function copyToFolder(ids) {
  const send = async (folder, name) => {
    try { const r = await api("/api/copy-to", { ids, folder }); toast(`${r.copied > 1 ? r.copied + " copies" : "Copy"} saved to ${name}`); } catch (err) { toast(err.message || "Couldn't copy", { kind: "error" }); }
  };
  if (!onAndroid) {
    const dir = window.pywebview && pywebview.api && pywebview.api.choose_folder ? await pywebview.api.choose_folder(cfg.save_dir) : prompt("Copy to folder:", "");
    if (dir) send(dir, baseName(dir)); return;
  }
  let list = []; try { list = (await api("/api/folders")).folders || []; } catch {}
  const F = '<path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"/>';
  openMenu(`<div class="sheet-handle"></div><div class="m-title">Copy to folder</div>${mi("new", '<path d="M12 5v14M5 12h14"/>', "New folder")}${list.map((f, i) => mi("f" + i, F, baseName(f))).join("")}`, "sheet-menu", async k => {
    if (k !== "new") { const f = list[+k.slice(1)]; send(f, baseName(f)); return; }
    const n = (await promptDialog("New folder", "", "Copy here")).replace(/[\\/:*?"<>|]/g, " ").replace(/^\.+/, "").trim(); if (n) send("Pictures/" + n, n);
  });
}
async function useAsWallpaper(e) {
  if (!onAndroid && !await confirmDialog("Use as desktop background?", "This replaces your current Windows background.", "Use")) return;
  try { await api("/api/wallpaper/" + e.id, {}); if (!onAndroid) toast("Desktop background changed"); } catch (err) { toast(err.message || "Couldn't set it", { kind: "error" }); }
}
async function readText(e) {
  toast("Reading the photo…");
  let text = ""; try { text = String((await api("/api/text/" + e.id)).text || "").trim(); } catch (err) { toast(err.message || "Couldn't read this photo", { kind: "error" }); return; }
  if (!text) { toast("No text found in this photo"); return; }
  if (vCur !== e || viewer.hidden) return;
  openMenu(`<div class="sheet-handle"></div><div class="m-title">Text in this photo</div><div class="ocr-text">${esc(text)}</div>${mi("copy", '<path d="M9 9h11v11H9zM5 15V4h11"/>', "Copy all")}`, "sheet-menu", () => api("/api/copy", { text }).then(() => toast("Text copied")).catch(err => toast(err.message)));
}

/* ----- archive ----- */
function setArchived(items, on) {
  items.forEach(e => on ? archived.add(e.id) : archived.delete(e.id)); saveArchived(); collSig = ""; renderedSig = ""; libDirty = true;
  const n = items.length, what = n > 1 ? n + " items" : "Item";
  toast(on ? `${what} archived` : `${what} back in Photos`, { action: "Undo", onAction: () => { items.forEach(e => on ? archived.delete(e.id) : archived.add(e.id)); saveArchived(); renderedSig = ""; libDirty = true; if (curView === "library" && viewer.hidden) renderLib(true); } });
}
$("#selArchive").onclick = () => { triggerHaptic(); if (libFilter.type === "trash" || libFilter.type === "vault") { toast("Restore these first"); return; } const items = selItems(); setArchived(items, libFilter.type !== "archive"); exitSelect(); renderLib(true); };

/* ----- the order of "Other collections" ----- */
(() => {
  const grid = $("#otherGrid"), btn = $("#otherReorder"), KEY = "orbit_coll_order"; let on = false, d = null;
  const items = () => [...grid.children], save = () => { try { localStorage.setItem(KEY, JSON.stringify(items().map(x => x.dataset.filter))); } catch {} };
  try { (JSON.parse(localStorage.getItem(KEY) || "null") || []).forEach(k => { const x = items().find(b => b.dataset.filter === k); if (x) grid.append(x); }); } catch {}
  function move(el, before) {
    const was = new Map(items().map(x => [x, x.getBoundingClientRect()])); grid.insertBefore(el, before);
    if (!calmMotion) items().forEach(x => { if (x === el && d) return; const a = was.get(x), b = x.getBoundingClientRect(); if (a.left !== b.left || a.top !== b.top) x.animate([{ transform: `translate(${a.left - b.left}px,${a.top - b.top}px)` }, { transform: "none" }], { duration: 220, easing: "cubic-bezier(.2,.7,.1,1)" }); });
  }
  const set = v => { on = v; grid.classList.toggle("sorting", on); btn.textContent = on ? "Done" : "Reorder"; btn.classList.toggle("on", on); };
  btn.onclick = () => { triggerHaptic(); set(!on); if (on) toast("Drag to change the order"); };
  grid.addEventListener("click", e => { if (on) { e.stopPropagation(); e.preventDefault(); } }, true);
  grid.addEventListener("pointerdown", e => { const el = e.target.closest(".other-item"); if (!on || !el) return; el.setPointerCapture(e.pointerId); const r = el.getBoundingClientRect(); d = { el, dx: e.clientX - r.left, dy: e.clientY - r.top }; el.classList.add("held"); triggerHaptic(); });
  grid.addEventListener("pointermove", e => {
    if (!d) return; const el = d.el; el.style.transform = ""; const r0 = el.getBoundingClientRect(), cx = e.clientX - d.dx + r0.width / 2, cy = e.clientY - d.dy + r0.height / 2;
    const over = items().find(x => { if (x === el || !x.offsetParent) return false; const r = x.getBoundingClientRect(); return cx > r.left && cx < r.right && cy > r.top && cy < r.bottom; });
    if (over) { const l = items(); move(el, l.indexOf(over) > l.indexOf(el) ? over.nextSibling : over); triggerHaptic(); }
    const r = el.getBoundingClientRect(); el.style.transform = `translate(${e.clientX - d.dx - r.left}px,${e.clientY - d.dy - r.top}px) scale(1.03)`;
  });
  const end = () => { if (!d) return; const el = d.el; d = null; el.classList.remove("held"); el.style.transform = ""; save(); };
  grid.addEventListener("pointerup", end); grid.addEventListener("pointercancel", end);
  grid.addEventListener("keydown", e => { if (!on) return; const el = e.target.closest(".other-item"), l = items(), i = l.indexOf(el), n = { ArrowLeft: -1, ArrowUp: -2, ArrowRight: 1, ArrowDown: 2 }[e.key]; if (!n || i < 0) return; e.preventDefault(); const j = Math.max(0, Math.min(l.length - 1, i + n)); if (j !== i) { move(el, j > i ? l[j].nextSibling : l[j]); el.focus(); save(); } });
  new MutationObserver(() => { if (on && curView !== "collections") set(false); }).observe(document.body, { attributes: true, attributeFilter: ["data-view"] });
})();

/* ----- free up space ----- */
let spaceSets = {}, spaceRun = 0;
const sumSize = l => l.reduce((n, e) => n + (e.size || 0), 0);
async function openSpace() {
  const my = ++spaceRun, box = $("#spaceList"), list = libAll.filter(e => !e.vault && e.exists !== false);
  stagger($("#v-space"), ".sp-top, .st-label, .st-group");
  try {
    const s = await api("/api/storage"); if (my !== spaceRun) return; const used = s.total - s.free;
    $("#spOrbit").textContent = fmtSize(s.orbit) || "0 MB"; $("#spFree").textContent = `${fmtSize(s.free)} free of ${fmtSize(s.total)}`;
    $("#spBar").style.width = 100 * used / s.total + "%"; $("#spBar").style.setProperty("--o", 100 * s.orbit / Math.max(1, used) + "%");
    $("#spCache").textContent = s.cache > 1e5 ? `${fmtSize(s.cache)} of previews. Orbit makes them again when needed.` : "Nothing to clear"; $("#spClear").disabled = !(s.cache > 1e5);
  } catch { $("#spFree").textContent = "Couldn't check the storage"; }
  const big = list.filter(e => kindOf(e) === "video" && e.size > 50e6).sort((a, b) => b.size - a.size), old = list.filter(e => e.t && Date.now() / 1000 - e.t > 365 * 86400).sort((a, b) => b.size - a.size);
  spaceSets = { big: { title: "Biggest videos", items: big, note: "Over 50 MB" }, dup: { title: "Copies", items: [], pick: [], note: "Checking…" }, old: { title: "Saved over a year ago", items: old, note: "" } };
  if (onAndroid) { await loadTrash(); if (my !== spaceRun) return; }
  const row = (k, s) => { const n = s.items.length, sz = sumSize(s.pick && s.pick.length ? s.pick : s.items); return `<button type="button" class="st-row" data-space="${k}" ${n ? "" : "disabled"}><span class="sp-thumb">${n ? `<img alt="" src="${thumbUrl(s.items[0].id, 256)}">` : ""}</span><span class="st-body"><b>${s.title}</b><small>${n ? `${n} item${n > 1 ? "s" : ""}${s.note ? " · " + s.note : ""}` : s.wait ? "Checking…" : "Nothing here"}</small></span><em>${n ? fmtSize(sz) : ""}</em></button>`; };
  const paint = () => { if (my !== spaceRun) return; box.innerHTML = ["big", "dup", "old"].map(k => row(k, spaceSets[k])).join("") + (onAndroid ? row("trash", { title: "Trash", items: trashAll, note: "Deleted after 30 days" }) : ""); };
  spaceSets.dup.wait = true; paint();
  /* Same size and length is only a hint. The contents are compared before anything is called a copy. */
  const by = new Map(); list.forEach(e => { if (e.size > 0) by.set(e.size, (by.get(e.size) || []).concat(e)); });
  const maybe = [...by.values()].filter(g => g.length > 1).flat().slice(0, 400);
  if (maybe.length) try {
    const p = (await api("/api/prints", { ids: maybe.map(e => e.id) })).prints || {}, same = new Map();
    maybe.forEach(e => { const k = p[e.id]; if (k) same.set(k, (same.get(k) || []).concat(e)); });
    const groups = [...same.values()].filter(g => g.length > 1).map(g => g.sort((a, b) => (favs.has(b.id) - favs.has(a.id)) || a.t - b.t));
    Object.assign(spaceSets.dup, { items: groups.flat(), pick: groups.flatMap(g => g.slice(1)), note: "Exactly the same" });
  } catch {}
  spaceSets.dup.wait = false; paint();
}
$("#spaceList").addEventListener("click", e => {
  const b = e.target.closest("[data-space]"); if (!b) return; const k = b.dataset.space; triggerHaptic();
  if (k === "trash") { openFilter({ type: "trash" }); return; }
  const s = spaceSets[k]; openFilter({ type: "ids", val: s.title, items: s.items });
  if (s.pick && s.pick.length) setTimeout(() => { if (libFilter.val !== s.title) return; enterSelect(); s.pick.forEach(x => sel.add(x.id)); updateSelUi(); toast("Extra copies are selected. One of each stays."); }, 450);
  else toast("Hold an item to select, then Trash");
});
$("#spClear").onclick = async () => { triggerHaptic(); $("#spClear").disabled = true; try { const r = await api("/api/cache/clear", {}); toast(`${fmtSize(r.freed) || "0 MB"} cleared`); } catch (err) { toast(err.message); } openSpace(); };
$("#spBack").onclick = () => show("account"); $("#acSpace").onclick = () => show("space"); $("#rowSpace").onclick = () => show("space");

/* ----- notification switches ----- */
$("#nsBack").onclick = () => show("settings"); $("#rowNotifSet").onclick = () => show("notifset");
[["setNfDone", "notify_done", "finished downloads"], ["setNfFail", "notify_failed", "failed downloads"], ["setNfUpd", "notify_updates", "new versions"]].forEach(([id, key, what]) => { $("#" + id).onchange = e => { triggerHaptic(); saveSetting(key, e.target.checked, `Alerts for ${what} ${e.target.checked ? "on" : "off"}`); }; });
