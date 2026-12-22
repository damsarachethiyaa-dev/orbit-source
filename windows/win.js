/* Windows layer for the shared page. Loaded before app.js: gives it a player and mouse/keyboard handling.
   Everything else (screens, search, library, queue) is the same code the Android app runs. */
document.documentElement.classList.add("win");
window.OrbitWin = (() => {
  let v = null, ticking = 0, audio = false, loop = false;
  const send = o => window.orbitPlayerEvent && window.orbitPlayerEvent(o);
  const state = () => v && v.src && send({ ev: "state", playing: !v.paused && !v.ended && v.readyState > 2, want: !v.paused && !v.ended, pos: v.currentTime * 1000, dur: isFinite(v.duration) ? v.duration * 1000 : 0, buffering: !v.paused && v.readyState < 3, ended: v.ended, rate: v.playbackRate });
  function make() {
    if (v) return v;
    v = document.createElement("video"); v.id = "winVideo"; v.playsInline = true; v.preload = "auto";
    document.getElementById("pgCur").prepend(v);
    try { v.volume = +(localStorage.getItem("orbit_vol") ?? 1); } catch {}
    ["play", "pause", "playing", "waiting", "seeked", "ended", "durationchange", "ratechange"].forEach(e => v.addEventListener(e, state));
    v.addEventListener("loadeddata", () => send({ ev: "first", w: v.videoWidth, h: v.videoHeight }));
    v.addEventListener("error", () => { if (v.getAttribute("src")) send({ ev: "error", msg: String(v.error && v.error.code) }); });
    return v;
  }
  const noop = () => {};
  return {
    playerOpen(id, isAudio) { make(); audio = isAudio; v.style.display = audio ? "none" : ""; v.muted = false; v.loop = loop; v.src = "/api/stream/" + id; v.playbackRate = 1; v.play().catch(state); clearInterval(ticking); ticking = setInterval(state, 250); },
    playerStop() { if (!v) return; clearInterval(ticking); v.pause(); v.removeAttribute("src"); v.load(); v.style.display = "none"; },
    playerClose() { this.playerStop(); if (window.winFull) window.setWinFull(false); },
    playerPlay() { if (v) { if (v.ended) v.currentTime = 0; v.play().catch(noop); } }, playerPause() { if (v) v.pause(); },
    playerSeek(ms) { if (v) v.currentTime = Math.max(0, ms / 1000); }, playerRate(r) { if (v) v.playbackRate = r; }, playerMuted(m) { if (v) v.muted = m; },
    playerLoop(on) { loop = on; if (v) v.loop = on; }, playerLandscape(on) { window.setWinFull(on); },
    getMediaVolume() { return v ? v.volume : 1; }, setMediaVolume(x) { if (v) { v.volume = x; v.muted = false; try { localStorage.setItem("orbit_vol", x); } catch {} } },
    playerRect: noop, playerOffset: noop, playerSnapshot: noop, playerPip() { if (v && v.requestPictureInPicture) v.requestPictureInPicture().catch(noop); }, viewerOpen: noop, setBackEnabled: noop,
  };
})();

document.addEventListener("DOMContentLoaded", () => {
  const q = s => document.querySelector(s), all = s => [...document.querySelectorAll(s)];
  /* ----- full screen ----- */
  window.winFull = false;
  window.setWinFull = on => {
    if (on === window.winFull) return; window.winFull = on;
    document.documentElement.classList.toggle("full", on);
    if (window.pywebview && pywebview.api && pywebview.api.fullscreen) pywebview.api.fullscreen(on);
    else if (on) document.documentElement.requestFullscreen?.().catch(() => {}); else if (document.fullscreenElement) document.exitFullscreen();
    vLand = on; q("#vRotate").classList.toggle("on", on);
  };

  /* ----- words that only fit a phone ----- */
  const say = (sel, text) => { const e = q(sel); if (e) e.textContent = text; };
  const row = id => q(id)?.closest(".st-row");
  [row("#setSmart"), q("#rowAiKey"), q("#rowAiLib"), row("#setWifiOnly"), q("#setBatteryCard"), row("#setPip"), q("#rowMemories"), q("#rowAccounts"), q("#setFixSound"), row("#setAutoplay")].forEach(e => { if (e) e.style.display = "none"; });
  all(".st-label").forEach(l => { const g = l.nextElementSibling; if (g && g.classList.contains("st-group") && g.children.length && ![...g.children].some(c => c.style.display !== "none")) l.style.display = g.style.display = "none"; });
  all('[data-filter="trash"]').forEach(e => { e.style.display = "none"; });
  say("#askSub", "Ask in your own words: names, sites, dates, sizes. Everything is searched on this PC.");
  say("#setClear small", "Saved files stay on your PC"); say("#libEmptySub", "Everything you download is saved on this PC."); say("#vaultLockDesc", "Enter your 4-digit PIN. Vault items are moved out of your Orbit folder.");
  say("#v-account [data-go=search] small", "Find old downloads in your own words"); say(".pv-hint", "Hold Ctrl and turn the mouse wheel over the grid to switch layouts."); say("#rowNotif b", "Windows notifications");
  q("#qEmpty .empty-sub").textContent = "Paste a link above, or press Ctrl+V anywhere in Orbit";
  const notices = window.loadNotices;
  window.loadNotices = async () => { await notices(); say("#notifInfo", noticesOn ? "On. Shown when a download finishes and Orbit isn't in front." : "Off. Click to turn on."); };
  window.loadNotices();
  q("#scIdle").innerHTML = '<rect x="3" y="4" width="18" height="12" rx="2"/><path d="M8 20h8M12 16v4"/>';
  setTimeout(() => loadDevice().then(c => { if (curView === "library") renderLib(true); }), 4000);
  q("#rowNotif").addEventListener("click", () => setTimeout(() => window.loadNotices(), 200));

  /* ----- sharing: the files go to the clipboard, ready to paste into any app ----- */
  const call = window.api;
  window.api = async (path, body, method) => {
    const r = await call(path, body, method);
    if (/^\/api\/share(-many)?\b/.test(path)) toast("Copied. Paste it anywhere with Ctrl+V", { duration: 4200 });
    return r;
  };
  const menu = window.openMenu;
  window.openMenu = (html, cls, pick) => menu(String(html).replace(/On this phone/g, "On this PC").replace(/on this phone/g, "on this PC"), cls, pick);
  /* A right click offers what a long press does on a phone, plus Explorer. */
  const find = id => libAll.find(e => e.id === id);
  q("#lib").addEventListener("contextmenu", e => {
    const c = e.target.closest(".cell"); if (!c || selMode) return; e.preventDefault();
    const it = find(c.dataset.id); if (!it) return;
    window.openMenu(`<div class="m-title">${esc(shortTitle(it.title, 48))}</div>${mi("open", I_PLAY, "Open")}${mi("copy", '<path d="M9 9h11v11H9zM5 15V4h11"/>', "Copy file")}${mi("show", '<path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"/>', "Show in folder")}${mi("sel", '<path d="M4 12.5l5 5L20 6.5"/>', "Select")}${mi("del", '<path d="M4 7h16M10 11v6M14 11v6M6 7l1 13h10l1-13M9 7V4h6v3"/>', "Delete")}`, "pop", async k => {
      if (k === "open") openViewer(libView, +c.dataset.i, c.getBoundingClientRect());
      if (k === "copy") window.api("/api/share/" + it.id, {}).catch(err => toast(err.message));
      if (k === "show") window.api("/api/reveal/" + it.id, {}).catch(err => toast(err.message));
      if (k === "sel") enterSelect(it.id);
      if (k === "del") { await removeItems([it]); renderLib(); }
    });
    const m = q("#menu"); m.style.position = "fixed"; m.style.left = Math.min(e.clientX, innerWidth - 270) + "px"; m.style.top = Math.min(e.clientY, innerHeight - 320) + "px";
  }, true);
  const I_PLAY = '<path d="M8 5l11 7-11 7z"/>';
  /* Ctrl or Shift click selects, like everywhere in Windows. */
  let anchor = -1;
  q("#lib").addEventListener("click", e => {
    const c = e.target.closest(".cell"); if (!c || !(e.ctrlKey || e.shiftKey)) { if (c) anchor = +c.dataset.i; return; }
    e.stopImmediatePropagation(); e.preventDefault(); const i = +c.dataset.i;
    if (e.shiftKey && anchor >= 0) { if (!selMode) enterSelect(); for (let k = Math.min(anchor, i); k <= Math.max(anchor, i); k++) sel.add(libView[k].id); updateSelUi(); }
    else if (selMode) toggleSel(c.dataset.id); else enterSelect(c.dataset.id);
    anchor = i;
  }, true);

  /* ----- viewer with a mouse ----- */
  const st = q("#vStage"), ctl = ".v-overlay, .v-center button, .v-vol-pop, .win-nav, .crop-box";
  st.insertAdjacentHTML("beforeend", '<button type="button" class="win-nav prev" aria-label="Previous"><svg viewBox="0 0 24 24"><path d="M15 5l-7 7 7 7"/></svg></button><button type="button" class="win-nav next" aria-label="Next"><svg viewBox="0 0 24 24"><path d="M9 5l7 7-7 7"/></svg></button>');
  const go = d => { const i = vIdx + d; if (viewer.hidden || viewer.classList.contains("editing") || i < 0 || i >= vList.length) return; const W = st.clientWidth + 16; animateTo(0, 0, -d * W, 0, () => showItem(i, { swipe: true })); };
  q(".win-nav.prev").onclick = () => go(-1); q(".win-nav.next").onclick = () => go(1);
  let one = 0, pan = null, moved = false;
  st.addEventListener("click", e => {
    if (e.target.closest(ctl) || viewer.classList.contains("editing") || moved) { moved = false; return; }
    clearTimeout(one);
    if (e.detail > 1) return;
    one = setTimeout(() => { if (isPlayable(vCur)) q("#vPlay").click(); else viewer.classList.toggle("hide-ui"); }, 230);
  });
  st.addEventListener("dblclick", e => {
    if (e.target.closest(ctl)) return; clearTimeout(one);
    if (kindOf(vCur || {}) === "photo") zoomAt(e, zoom > 1 ? 1 : 2.5); else window.setWinFull(!window.winFull);
  });
  function zoomAt(e, z) { const b = st.getBoundingClientRect(), k = z / zoom, x = e.clientX - b.left - b.width / 2, y = e.clientY - b.top - b.height / 2; panX = x - (x - panX) * k; panY = y - (y - panY) * k; zoom = z; if (z <= 1) resetZoom(); else { clampPan(); applyZoom(); } }
  st.addEventListener("wheel", e => {
    e.preventDefault();
    if (kindOf(vCur || {}) === "photo") zoomAt(e, Math.max(1, Math.min(8, zoom * (e.deltaY < 0 ? 1.18 : 1 / 1.18))));
    else { const n = OrbitWin.getMediaVolume() + (e.deltaY < 0 ? .05 : -.05); OrbitWin.setMediaVolume(Math.max(0, Math.min(1, n))); vS.muted = false; showVolPop(); }
  }, { passive: false });
  st.addEventListener("mousedown", e => { if (zoom > 1 && e.button === 0 && !e.target.closest(ctl)) { pan = { x: e.clientX - panX, y: e.clientY - panY }; moved = false; } });
  addEventListener("mousemove", e => {
    if (pan) { panX = e.clientX - pan.x; panY = e.clientY - pan.y; moved = true; clampPan(); applyZoom(); }
    if (!viewer.hidden && (e.movementX || e.movementY)) { viewer.classList.remove("hide-ui"); keepUi(); }
  });
  addEventListener("mouseup", () => { pan = null; });

  /* ----- keyboard ----- */
  addEventListener("keydown", e => {
    const typing = /INPUT|TEXTAREA|SELECT/.test(e.target.tagName) && e.target.type !== "checkbox";
    if (e.key === "Escape") { if (window.winFull) window.setWinFull(false); else if (typing) e.target.blur(); else window.orbitBack(); return; }
    if (typing || window.overlayOpen()) return;
    if (!viewer.hidden) {
      const play = isPlayable(vCur), k = e.key;
      if (k === " " && play) q("#vPlay").click(); else if (k === "ArrowRight") e.shiftKey || !play ? go(1) : skipBy(5000); else if (k === "ArrowLeft") e.shiftKey || !play ? go(-1) : skipBy(-5000);
      else if (k === "PageDown") go(1); else if (k === "PageUp") go(-1); else if (k === "f" || k === "F11") window.setWinFull(!window.winFull); else if (k === "m" && play) q("#vVol").click(); else if (k === "Delete") q("#vTrash").click(); else return;
      e.preventDefault(); return;
    }
    if (e.ctrlKey && e.key === "a" && curView === "library") { e.preventDefault(); if (!selMode) enterSelect(); libView.forEach(x => sel.add(x.id)); updateSelUi(); }
    else if (e.key === "Delete" && selMode) q("#selDelete").click();
    else if ((e.ctrlKey && (e.key === "f" || e.key === "k")) || e.key === "/") { e.preventDefault(); show("search"); q("#searchInput").focus(); }
    else if (e.ctrlKey && e.key === "n") { e.preventDefault(); show("download"); q("#url").focus(); }
    else if (e.key === "F11") { e.preventDefault(); window.setWinFull(!window.winFull); }
  });
  addEventListener("paste", e => {
    if (/INPUT|TEXTAREA/.test(e.target.tagName) || !viewer.hidden || window.overlayOpen()) return;
    const u = normalizeUrl(e.clipboardData.getData("text") || ""); if (!u) return;
    show("download"); q("#url").value = u; fetchInfo();
  });
  /* Rows that scroll sideways follow the wheel; Ctrl + wheel over the grid changes its size. */
  addEventListener("wheel", e => {
    if (e.ctrlKey) { e.preventDefault(); if (curView === "library" && viewer.hidden) { const o = ["comfortable", "day", "month"], b = q("#layoutPick .on"), i = o.indexOf(b ? b.dataset.layout : "day") + (e.deltaY > 0 ? 1 : -1); if (o[i] && !wheelWait) { wheelWait = true; setTimeout(() => { wheelWait = false; }, 350); changeLayout(o[i]); } } return; }
    const r = e.target.closest?.(".hrail, .memories, .ask-things"); if (!r || Math.abs(e.deltaX) > Math.abs(e.deltaY) || !e.shiftKey) return;
    e.preventDefault(); r.scrollBy({ left: e.deltaY * 2, behavior: "smooth" });
  }, { passive: false });
  let wheelWait = false;
  all(".hrail, .memories, .ask-things").forEach(r => {
    let d = null, far = false;
    r.addEventListener("mousedown", e => { d = { x: e.clientX, l: r.scrollLeft }; far = false; });
    addEventListener("mousemove", e => { if (d) { if (Math.abs(e.clientX - d.x) > 5) far = true; r.scrollLeft = d.l - (e.clientX - d.x); } }); addEventListener("mouseup", () => { d = null; });
    r.addEventListener("click", e => { if (far) { e.stopPropagation(); e.preventDefault(); far = false; } }, true);
    r.addEventListener("dragstart", e => e.preventDefault());
  });
});
