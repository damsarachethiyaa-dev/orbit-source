import { createRequire } from "node:module"; import assert from "node:assert/strict"; import test from "node:test";
const S = createRequire(import.meta.url)("../android/app/src/main/assets/desktop/smart.js");
const now = new Date(2026, 11, 22, 12).getTime() / 1000, at = (y, m, d) => new Date(y, m - 1, d, 10).getTime() / 1000;
const items = [
  { id: "a", title: "Black dog running #fyp", site: "TikTok", k: "video", t: at(2026, 11, 22), size: 30e6, dur: 11, height: 1080 },
  { id: "b", title: "IMG_2041", bucket: "Camera", device: true, k: "photo", t: at(2025, 12, 22), size: 4e6 },
  { id: "c", title: "Sunset drive", site: "Instagram", k: "video", t: at(2026, 12, 21), size: 220e6, dur: 400, height: 2160 },
  { id: "d", title: "Lofi mix", site: "YouTube", k: "audio", t: at(2026, 10, 3), size: 9e6 },
  { id: "e", title: "secret", site: "TikTok", k: "video", t: at(2026, 12, 1), size: 1e6, dur: 5, vault: true },
  { id: "f", title: "IMG_9", bucket: "Camera", device: true, k: "photo", t: at(2024, 5, 2), size: 2e6 },
  { id: "g", title: "IMG_77", bucket: "Camera", device: true, k: "photo", t: at(2026, 2, 2), size: 3e6 },
];
const opt = { now, kindOf: i => i.k, favs: new Set(["b"]), index: { g: ["cat,pet,dog", ""], b: ["dog,pet,grass", ""], f: ["paper,font", "invoice number 4471"], c: ["sky,sunset", ""] } };
const ids = q => S.run(q, items, opt).list.map(i => i.id).join("");
const cases = { "find my dog photos": "b", "dogs": "ab", "cat photos": "g", "puppy": "b", "tiktok videos": "a", "tiktk videos": "a", "dog pics": "b", "biggest videos": "ca", "videos over 100 mb": "c", "photos from 2024": "f", "my old photos": "fbg", "what did i save in november?": "a",
  "yesterday": "c", "on this day": "ab", "4k videos": "c", "videos longer than 5 minutes": "c", "invoice": "f", "favorites": "b", "songs": "d", "insta vids": "c", "secret": "", "last year": "b", "short videos": "a", "zebra": "", "pets": "bg", "find our old video": "ac", "hello": "" };
for (const [q, want] of Object.entries(cases)) test(q, () => assert.equal([...ids(q)].sort().join(""), [...want].sort().join("")));
test("order", () => { assert.equal(ids("oldest photos"), "fbg"); assert.equal(ids("biggest videos"), "ca"); });
test("vault never shows", () => assert.ok(!ids("tiktok").includes("e")));
test("suggestions always find something", () => { const r = S.suggest(items, opt, 8); assert.ok(r.ideas.length >= 5); r.ideas.forEach(i => assert.ok(S.run(i.text, items, opt).list.length, i.text)); });
test("reads well", () => assert.equal(S.run("biggest tiktok videos in november", items, opt).title, "1 video from TikTok in November"));
