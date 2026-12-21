/* Ask Orbit's own search: plain words in, your photos and videos out. Runs entirely on this device, no key and no network.
   Shared by the Android app and the Windows app, and covered by tests (tests/smart.test.mjs). */
(function (root) {
  const MONTHS = ["january", "february", "march", "april", "may", "june", "july", "august", "september", "october", "november", "december"];
  const DAYS = ["sunday", "monday", "tuesday", "wednesday", "thursday", "friday", "saturday"];
  const SITES = ["tiktok", "instagram", "youtube", "facebook", "twitter", "x", "wechat", "whatsapp", "telegram", "douyin", "pinterest", "reddit", "vimeo", "xiaohongshu", "snapchat", "soundcloud", "twitch", "bilibili", "threads"];
  const NICK = { insta: "instagram", ig: "instagram", yt: "youtube", fb: "facebook", tt: "tiktok", rednote: "xiaohongshu", xhs: "xiaohongshu" };
  const STOP = new Set(("a an and any are at be can could did do find for from get give had has have i in is it its like list look looking me my mine of off old on one ones or orbit our out please pls " +
    "saved save see seen show some something stuff that the their them there these thing things this those to us want was we were what when where which who with you your all ever file files downloaded download downloads media " +
    "item items library gallery phone taken made about need help open search day time times very really just also too im i'm wanna whats what's full fully every everything").split(" "));
  // Everyday words → the names the recognition model uses.
  const SAME = {
    anime: ["cartoon", "comics", "fiction"], cartoon: ["cartoon"], manga: ["comics", "cartoon"], bike: ["bicycle", "motorcycle", "cycling"], motorbike: ["motorcycle"], people: ["crowd", "selfie", "team", "person", "smile"],
    person: ["selfie", "smile", "beard", "hair", "person"], friend: ["selfie", "team", "crowd", "party"], friends: ["selfie", "team", "crowd", "party"], girl: ["selfie", "dress", "hair", "lipstick", "eyelash"], boy: ["selfie", "beard", "hair"],
    kid: ["baby", "child"], kids: ["baby", "child"], nature: ["mountain", "forest", "plant", "sky", "river", "lake", "waterfall", "flower"], tree: ["forest", "plant", "branch", "bonsai"], trees: ["forest", "plant"],
    sea: ["ocean", "beach", "surfboard", "boat"], ocean: ["beach", "sea"], food: ["food", "cuisine", "meal", "lunch", "fast food", "pizza", "bread", "cake", "vegetable", "fruit"], pet: ["dog", "cat", "pet"], pets: ["dog", "cat", "pet"], puppy: ["dog"], kitten: ["cat"],
    birthday: ["party", "cake", "event", "balloon"], city: ["building", "skyscraper", "skyline", "road", "neon", "metropolitan area"], house: ["building", "room", "roof"], sunset: ["sunset", "sky", "dawn"], night: ["neon", "fireworks", "star", "lights"],
    laptop: ["computer"], pc: ["computer", "desk"], game: ["games", "gamepad", "video game"], gaming: ["games", "gamepad"], gym: ["muscle", "exercise"], clothes: ["dress", "jacket", "jeans", "shoe", "fashion"], christmas: ["christmas", "santa claus", "event"],
    document: ["paper", "receipt", "handwriting"], documents: ["paper", "receipt"], note: ["paper", "handwriting"], notes: ["paper"], meme: ["font", "poster", "cartoon"], memes: ["font", "poster"], wedding: ["bride", "wedding", "gown"], sports: ["soccer", "sports", "stadium", "ball"]
  };
  /* The model often names a second animal with less certainty; only the surest one counts. */
  const ANIMALS = new Set(["dog", "cat", "bird", "horse", "cow", "cattle", "bear", "duck", "penguin", "turtle", "butterfly", "dinosaur", "pet"]);
  const DAY = 86400;
  const stem = w => w.length > 4 && w.endsWith("ies") ? w.slice(0, -3) + "y" : w.length > 4 && /(ches|shes|xes|sses)$/.test(w) ? w.slice(0, -2) : w.length > 3 && w.endsWith("s") && !w.endsWith("ss") ? w.slice(0, -1) : w;
  /* One wrong, missing, extra or swapped letter still counts for longer words ("tiktk", "instgram"). */
  function near(a, b) {
    if (a === b) return true;
    if (Math.min(a.length, b.length) < 5 || Math.abs(a.length - b.length) > 1) return false;
    let i = 0; while (i < a.length && a[i] === b[i]) i++;
    const A = a.slice(i), B = b.slice(i);
    return A.slice(1) === B.slice(1) || A.slice(1) === B || A === B.slice(1) || (A[0] === B[1] && A[1] === B[0] && A.slice(2) === B.slice(2));
  }
  const cap = s => s.charAt(0).toUpperCase() + s.slice(1);
  const startOf = (y, m, d) => new Date(y, m, d || 1).getTime() / 1000;

  function parse(text, now) {
    let s = " " + String(text || "").toLowerCase().replace(/[“”"?!,;()]/g, " ").replace(/\s+/g, " ").trim() + " ";
    const q = { kind: "", sites: [], from: 0, to: 0, when: "", sort: "", words: [], minSize: 0, maxSize: 0, minDur: 0, maxDur: 0, minH: 0, fav: false, dup: false, anniversary: false, youtube: false, said: [] };
    const d = new Date(now * 1000), y = d.getFullYear(), m = d.getMonth(), today = startOf(y, m, d.getDate());
    const eat = (re, fn) => { s = s.replace(re, (...a) => { fn(...a); return " "; }); };
    const range = (a, b, label) => { q.from = a; q.to = b; q.when = label; };
    eat(/ (?:on|from|in) youtube | youtube (?=search)/, () => { q.youtube = true; q.sites.push("youtube"); });
    const unit = u => /^g/.test(u) ? 1e9 : /^k/.test(u) ? 1e3 : 1e6;
    eat(/ (?:over|above|bigger than|larger than|more than|>) ?(\d+(?:\.\d+)?) ?(gb|mb|kb|gigs?|megs?) /, (_, n, u) => { q.minSize = n * unit(u); q.said.push(`over ${n} ${u.toUpperCase()}`); });
    eat(/ (?:under|below|smaller than|less than|<) ?(\d+(?:\.\d+)?) ?(gb|mb|kb|gigs?|megs?) /, (_, n, u) => { q.maxSize = n * unit(u); q.said.push(`under ${n} ${u.toUpperCase()}`); });
    const sec = u => /^h/.test(u) ? 3600 : /^m/.test(u) ? 60 : 1;
    eat(/ (?:over|above|longer than|more than) ?(\d+) ?(hours?|hrs?|h|minutes?|mins?|m|seconds?|secs?|s) /, (_, n, u) => { q.minDur = n * sec(u); q.kind = "video"; q.said.push(`longer than ${n} ${u}`); });
    eat(/ (?:under|below|shorter than|less than) ?(\d+) ?(hours?|hrs?|h|minutes?|mins?|m|seconds?|secs?|s) /, (_, n, u) => { q.maxDur = n * sec(u); q.kind = "video"; q.said.push(`shorter than ${n} ${u}`); });
    eat(/ on this day | this day (?:last|in) \w+ /, () => { q.anniversary = true; });
    eat(/ today /, () => range(today, now + 60, "today"));
    eat(/ yesterday /, () => range(today - DAY, today, "yesterday"));
    eat(/ this week /, () => range(today - ((d.getDay() + 6) % 7) * DAY, now + 60, "this week"));
    eat(/ last week /, () => { const w = today - ((d.getDay() + 6) % 7) * DAY; range(w - 7 * DAY, w, "last week"); });
    eat(/ this month /, () => range(startOf(y, m), now + 60, "this month"));
    eat(/ last month /, () => range(startOf(y, m - 1), startOf(y, m), "last month"));
    eat(/ this year /, () => range(startOf(y, 0), now + 60, "this year"));
    eat(/ last year /, () => range(startOf(y - 1, 0), startOf(y, 0), "last year"));
    eat(/ (?:last|past) (\d+) (day|week|month|year)s? /, (_, n, u) => range(now - n * { day: 1, week: 7, month: 30.5, year: 365 }[u] * DAY, now + 60, `in the last ${n} ${u}s`));
    eat(/ (\d+|a|an|one|two|three) (day|week|month|year)s? ago /, (_, n, u) => {
      const k = { a: 1, an: 1, one: 1, two: 2, three: 3 }[n] || +n, len = { day: 1, week: 7, month: 30.5, year: 365 }[u] * DAY, mid = now - k * len;
      range(mid - (u === "day" ? 0.5 : u === "week" ? 0.6 : 0.5) * len, mid + 0.5 * len, `${k} ${u}${k > 1 ? "s" : ""} ago`);
    });
    MONTHS.forEach((name, i) => {
      if (name === "may" && !/ (?:in|from|during|of|last) may | may 20\d\d /.test(s)) return;
      eat(new RegExp(` (?:last )?(?:${name}|${name.slice(0, 3)}${name === "september" ? "|sept" : ""})(?: (20\\d\\d))? `), (_, yr) => {
        const Y = yr ? +yr : i > m ? y - 1 : y; range(startOf(Y, i), startOf(Y, i + 1), `in ${cap(name)}${Y !== y ? " " + Y : ""}`);
      });
    });
    eat(/ (20\d\d) /, (_, yr) => { if (!q.when) range(startOf(+yr, 0), startOf(+yr + 1, 0), "in " + yr); });
    DAYS.forEach((name, i) => eat(new RegExp(` (?:last |on )?${name} `), () => { const back = ((d.getDay() - i + 7) % 7) || 7, a = today - back * DAY; range(a, a + DAY, "on " + cap(name)); }));
    eat(/ (?:biggest|largest|heaviest|most space|big|large|huge)(?: ones)? /, () => { q.sort = "size"; });
    eat(/ (?:smallest|lightest|tiny) /, () => { q.sort = "small"; });
    eat(/ longest /, () => { q.sort = "long"; q.kind = "video"; }); eat(/ shortest /, () => { q.sort = "short"; q.kind = "video"; });
    eat(/ short (?=video|clip|reel|one)/, () => { q.maxDur = 30; q.kind = "video"; q.said.push("under 30 seconds"); });
    eat(/ long (?=video|clip|movie|one)/, () => { q.minDur = 300; q.kind = "video"; q.said.push("over 5 minutes"); });
    eat(/ (?:oldest|earliest|first|older|old) /, () => { q.sort = "old"; });
    eat(/ (?:newest|latest|recent|recently|new|last) /, () => { q.sort = q.sort || "new"; });
    eat(/ (?:4k|2160p|ultra hd|uhd) /, () => { q.minH = 2000; q.kind = "video"; q.said.push("in 4K"); });
    eat(/ (?:full hd|1080p|hd) /, () => { q.minH = 1000; q.kind = "video"; q.said.push("in HD"); });
    eat(/ (?:favou?rites?|starred|loved) /, () => { q.fav = true; });
    eat(/ (?:duplicates?|copies|twice|same) /, () => { q.dup = true; });
    for (const raw of s.trim().split(" ").filter(Boolean)) {
      const w = raw.replace(/^[#@']+|[.':]+$/g, "");
      if (!w) continue;
      if (/^(videos?|vids?|clips?|movies?|reels?|vidoes?|vedios?)$/.test(w)) { q.kind = q.kind || "video"; continue; }
      if (/^(photos?|pics?|pictures?|images?|imgs?|pixs?)$/.test(w)) { q.kind = q.kind || "photo"; continue; }
      if (/^(songs?|music|audios?|mp3s?|tracks?)$/.test(w)) { q.kind = q.kind || "audio"; continue; }
      const site = NICK[w] || SITES.find(x => x === w) || (w.length > 4 && SITES.find(x => x.length > 5 && near(w, x)));
      if (site) { q.sites.push(site); continue; }
      if (STOP.has(w) || (w.length < 2 && !/[^\x00-\x7f]/.test(w))) continue;
      q.words.push(w);
    }
    return q;
  }

  /* 0 = no match; more = better. Title and seen-in-picture count most, text inside the picture less. */
  function scoreWord(w, it, ix) {
    const st = stem(w), title = (it.title || "").toLowerCase(), site = (it.site || "").toLowerCase(), bucket = (it.bucket || "").toLowerCase();
    const labels = ix ? String(ix[0] || "").split(",") : [], text = ix ? String(ix[1] || "").toLowerCase() : "";
    const has = (hay, x) => /[^\x00-\x7f]/.test(x) ? hay.includes(x) : new RegExp("(^|[^a-z0-9])" + x.replace(/[^a-z0-9]/g, "\\$&")).test(hay);
    if (has(title, st)) return 5;
    const pos = labels.findIndex(l => l === w || l === st || stem(l) === st || l.split(" ").some(p => stem(p) === st) || near(st, l));
    if (pos > 0 && ANIMALS.has(labels[pos]) && labels[pos] !== "pet" && labels.slice(0, pos).some(l => ANIMALS.has(l) && l !== "pet")) return 0;
    if (pos >= 0) return 5 - pos * 0.25;
    const same = SAME[w] || SAME[st];
    if (same) { const p = labels.findIndex(l => same.includes(l)); if (p > 0 && ANIMALS.has(labels[p]) && labels.slice(0, p).some(l => ANIMALS.has(l) && l !== "pet") && !same.includes("pet")) return 0; if (p >= 0) return 3.5 - p * 0.25; }
    if (has(bucket, st) || has(site, st)) return 3;
    if (st.length > 2 && has(text, st)) return 2.5;
    if (title.split(/[^\p{L}\p{N}]+/u).some(p => near(st, p))) return 2;
    return 0;
  }

  function run(text, items, opt) {
    const now = opt.now || Date.now() / 1000, index = opt.index || {}, q = parse(text, now), D = new Date(now * 1000);
    let list = items.filter(it => {
      if (it.vault) return false;
      if (q.kind && opt.kindOf(it) !== q.kind) return false;
      if (q.sites.length && !q.sites.some(s => { const v = String(it.site || it.bucket || "").toLowerCase(); return s === "x" ? /^(x|twitter)/.test(v) : v.startsWith(s) || (it.device && String(it.bucket || "").toLowerCase().includes(s)); })) return false;
      if (q.from && !(it.t >= q.from && it.t < q.to)) return false;
      if (q.anniversary) { const t = new Date(it.t * 1000); if (t.getDate() !== D.getDate() || now - it.t < 25 * DAY) return false; }
      if (q.minSize && !(it.size > q.minSize)) return false;
      if (q.maxSize && !(it.size > 0 && it.size < q.maxSize)) return false;
      if (q.minDur && !(it.dur > q.minDur)) return false;
      if (q.maxDur && !(it.dur > 0 && it.dur <= q.maxDur)) return false;
      if (q.minH && !(it.height >= q.minH)) return false;
      if (q.fav && !(opt.favs && opt.favs.has(it.id))) return false;
      return true;
    });
    if (q.dup) {
      const by = new Map(); list.forEach(it => { if (it.size > 0) { const k = it.size + ":" + Math.round(it.dur || 0); by.set(k, (by.get(k) || []).concat(it)); } });
      list = [...by.values()].filter(g => g.length > 1).flat();
    }
    let loose = false;
    if (q.words.length) {
      const scored = list.map(it => { const p = q.words.map(w => scoreWord(w, it, index[it.id])); return { it, hit: p.filter(Boolean).length, sum: p.reduce((a, b) => a + b, 0) }; });
      let best = scored.filter(x => x.hit === q.words.length);
      if (!best.length && q.words.length > 1) { best = scored.filter(x => x.hit > 0); loose = best.length > 0; }
      best.sort((a, b) => b.hit - a.hit || b.sum - a.sum || b.it.t - a.it.t);
      list = best.map(x => x.it);
    }
    const by = { size: (a, b) => (b.size || 0) - (a.size || 0), small: (a, b) => (a.size || 1e15) - (b.size || 1e15), long: (a, b) => (b.dur || 0) - (a.dur || 0), short: (a, b) => (a.dur || 1e9) - (b.dur || 1e9), old: (a, b) => a.t - b.t, new: (a, b) => b.t - a.t }[q.sort];
    if (by) list = list.slice().sort(by); else if (!q.words.length) list = list.slice().sort((a, b) => b.t - a.t);
    const understood = !!(q.kind || q.sites.length || q.when || q.sort || q.fav || q.dup || q.anniversary || q.said.length);
    if (!understood && !q.words.length) list = [];
    return { q, list, understood, loose, title: describe(q, list.length, loose) };
  }

  function describe(q, n, loose) {
    const noun = { video: "video", photo: "photo", audio: "song" }[q.kind] || "item";
    const bits = [`${n.toLocaleString("en-US")} ${q.fav ? "favorite " : q.dup ? "duplicate " : ""}${noun}${n === 1 ? "" : "s"}`];
    if (q.words.length) bits.push(`${loose ? "close to" : "matching"} “${q.words.join(" ")}”`);
    if (q.sites.length) bits.push("from " + q.sites.map(s => ({ tiktok: "TikTok", youtube: "YouTube", wechat: "WeChat", whatsapp: "WhatsApp" }[s] || cap(s))).join(" or "));
    if (q.when) bits.push(q.when);
    if (q.anniversary) bits.push("saved on this day");
    bits.push(...q.said);
    const order = { size: "biggest first", small: "smallest first", long: "longest first", short: "shortest first", old: "oldest first" }[q.sort];
    return bits.join(" ") + (order && n > 1 ? ", " + order : "");
  }

  /* Suggestions that always lead somewhere: each one is tried on the real library and dropped when it finds nothing. */
  function suggest(items, opt, max) {
    const count = new Map(), sites = new Map();
    const dull = new Set(["font", "pattern", "fun", "event", "cool", "poster", "room", "leisure", "hand", "paper", "screenshot", "chair", "wall", "flesh", "skin", "hair", "eyelash", "musical instrument", "mobile phone", "metal", "presentation", "space", "icicle", "logo", "web page", "wing", "petal", "sky", "toy", "comics", "tile", "flap", "monochrome", "cutlery", "tableware", "textile", "infrastructure", "asphalt", "sitting", "standing", "tints and shades", "receipt", "document", "interaction", "product", "goggles", "jacket", "vehicle", "standing", "wood", "newspaper", "handwriting", "id card", "menu", "stairs", "prom", "singer", "graduation", "beard", "moustache", "muscle", "hat", "piercing", "nail", "lipstick", "ear", "mouth", "foot", "hand", "blond", "bangs", "clown", "superman"]);
    items.forEach(it => {
      if (it.vault) return;
      const s = String(it.site || "").toLowerCase(); if (s && !it.device) sites.set(s, (sites.get(s) || 0) + 1);
      const ix = (opt.index || {})[it.id]; if (ix) String(ix[0] || "").split(",").slice(0, 3).forEach(l => { if (l && !dull.has(l)) count.set(l, (count.get(l) || 0) + 1); });
    });
    const now = new Date((opt.now || Date.now() / 1000) * 1000), last = cap(MONTHS[(now.getMonth() + 11) % 12]);
    const things = [...count].filter(x => x[1] > 2).sort((a, b) => b[1] - a[1]).slice(0, 8).map(x => x[0]);
    const site = [...sites].sort((a, b) => b[1] - a[1]).map(x => cap(x[0]));
    const say = { tiktok: "TikTok", youtube: "YouTube", wechat: "WeChat" };
    const ideas = [["On this day", "calendar"], things[0] && [`Photos of ${things[0]}`, "eye"], ["Biggest videos", "size"], site[0] && [`Oldest ${say[site[0].toLowerCase()] || site[0]} videos`, "clock"], things[1] && [`${cap(things[1])} photos`, "eye"],
      [`What did I save in ${last}?`, "calendar"], ["Short videos under 15 seconds", "video"], things[2] && [`Videos with ${things[2]}`, "eye"], ["Duplicate videos", "copy"], ["My favorites", "star"], site[1] && [`${say[site[1].toLowerCase()] || site[1]} photos`, "photo"],
      ["Longest videos", "clock"], ["4K videos", "video"], ["Yesterday", "calendar"], ["Oldest photos", "clock"]].filter(Boolean);
    const out = [];
    for (const [t, icon] of ideas) { if (out.length >= (max || 6)) break; const r = run(t, items, opt); if (r.list.length) out.push({ text: t, icon, n: r.list.length, cover: r.list[0] }); }
    return { ideas: out, things: [...count].filter(x => x[1] > 2).sort((a, b) => b[1] - a[1]).slice(0, 14).map(([name, n]) => ({ name: cap(name), n })) };
  }
  const api = { parse, run, suggest, near, stem };
  if (typeof module !== "undefined" && module.exports) module.exports = api; else root.OrbitSmart = api;
})(typeof window !== "undefined" ? window : globalThis);
