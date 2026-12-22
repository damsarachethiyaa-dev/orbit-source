"""Windows backend: downloads, pause, resume, vault, trimming... against a small local web server. No internet needed."""
import base64, http.server, io, json, os, shutil, subprocess, sys, tempfile, threading, time, unittest
from pathlib import Path
from unittest import mock

TMP = Path(tempfile.mkdtemp(prefix="orbit-test-"))
os.environ.update(ORBIT_DESKTOP="1", LOCALAPPDATA=str(TMP / "data"))
(TMP / "data/Orbit").mkdir(parents=True)
(TMP / "data/Orbit/settings.json").write_text(json.dumps({"save_dir": str(TMP / "saved"), "notify": False}))
(TMP / "web").mkdir()
sys.path.insert(0, str(Path(__file__).parent.parent))
import app as core, desktop_api as D  # noqa: E402
from PIL import Image, ImageDraw, ImageFont  # noqa: E402

subprocess.run(["ffmpeg", "-y", "-v", "error", "-f", "lavfi", "-i", "testsrc=s=640x360:d=6", "-f", "lavfi", "-i", "sine=d=6", "-c:v", "libx264", "-g", "15", "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest", str(TMP / "web/clip.mp4")], check=True)
for i in range(3):
    Image.new("RGB", (300, 200 + i), (i * 80, 90, 120)).save(TMP / f"web/p{i}.jpg")
(TMP / "web/big.mp4").write_bytes(os.urandom(3_000_000))


class Web(http.server.BaseHTTPRequestHandler):
    slow = False
    def log_message(self, *a): pass
    def do_GET(self):
        f = TMP / "web" / self.path.strip("/").split("?")[0]
        if not f.is_file():
            return self.send_error(404)
        data, start = f.read_bytes(), 0
        if self.headers.get("Range"):
            start = int(self.headers["Range"][6:].split("-")[0])
        self.send_response(206 if start else 200)
        self.send_header("Content-Type", "video/mp4" if f.suffix == ".mp4" else "image/jpeg"); self.send_header("Content-Length", str(len(data) - start)); self.end_headers()
        try:
            for i in range(start, len(data), 65536):
                self.wfile.write(data[i:i + 65536])
                if Web.slow: time.sleep(.05)
        except OSError: pass


srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Web)
threading.Thread(target=srv.serve_forever, daemon=True).start()
URL = f"http://127.0.0.1:{srv.server_port}/"
c = core.app.test_client()
H = {"X-Orbit": "1", "Host": "127.0.0.1"}
def post(p, b=None): return c.post(p, json=b or {}, headers=H)
def get(p): return c.get(p, headers=H)
def wait(jid, *states, t=25):
    end = time.time() + t
    while time.time() < end:
        j = next((x for x in get("/api/jobs").json if x["id"] == jid), None)
        if j and j["state"] in states: return j
        time.sleep(.05)
    raise AssertionError(f"still {j}")
def save(name="clip.mp4", title="Night drive #fyp", **k): return post("/api/download", {"url": URL + name, "title": title, "site": "TikTok", **k}).json["id"]


class Desktop(unittest.TestCase):
    def tearDown(self): Web.slow = False
    def test_video_saved_with_details(self):
        jid = save(); j = wait(jid, "done", "error"); self.assertEqual(j["state"], "done", j)
        h = next(x for x in get("/api/history").json if x["id"] == jid)
        self.assertTrue(h["exists"]); self.assertEqual((h["height"], h["codec"], h["share_ready"]), (360, "H.264", True)); self.assertGreater(h["dur"], 5000)
        t = get(f"/api/thumb/{jid}?s=384"); self.assertEqual((t.status_code, t.mimetype), (200, "image/jpeg")); t.close()
        r = c.get(f"/api/stream/{jid}", headers={**H, "Range": "bytes=10-19"}); self.assertEqual((r.status_code, len(r.data)), (206, 10)); r.close()
    def test_pause_resume_quickly_keeps_the_file_whole(self):
        Web.slow = True; jid = save("big.mp4", "Big"); time.sleep(.6)
        for _ in range(3): post(f"/api/pause/{jid}"); post(f"/api/resume/{jid}"); time.sleep(.3)
        post(f"/api/pause/{jid}"); p = wait(jid, "paused"); self.assertIn(jid, json.loads((core.DATA / "pending.json").read_text()))
        Web.slow = False; post(f"/api/resume/{jid}")
        with mock.patch.object(core, "remux_to_mp4", lambda p: p): j = wait(jid, "done", "error")
        self.assertEqual(j["state"], "done", j); self.assertEqual(D.path_of(jid).read_bytes(), (TMP / "web/big.mp4").read_bytes())
    def test_cancel_leaves_nothing(self):
        Web.slow = True; jid = save("big.mp4", "Gone"); time.sleep(.5); post(f"/api/cancel/{jid}"); wait(jid, "cancelled"); self.assertEqual(list(core.save_dir().glob(f"*{jid}*")), [])
    def test_photo_post_keeps_good_ones(self):
        jid = post("/api/download", {"url": URL + "post", "type": "image", "title": "#only #tags", "site": "TikTok", "imageUrls": [URL + "p0.jpg", URL + "nope.jpg", URL + "p1.jpg", URL + "p2.jpg"]}).json["id"]
        j = wait(jid, "done", "error"); self.assertEqual(j["stage"], "3 of 4 photos saved"); self.assertEqual(len([h for h in get("/api/history").json if h["id"].startswith(jid)]), 3)
    def test_error_is_readable_and_retry_works(self):
        jid = save("missing.mp4"); self.assertIn("404", wait(jid, "error")["error"]); n = post(f"/api/retry/{jid}").json["id"]; wait(n, "error"); post(f"/api/dismiss/{n}"); self.assertFalse([x for x in get("/api/jobs").json if x["id"] == n])
    def test_vault_round_trip_and_pin(self):
        jid = save(title="Hide me"); wait(jid, "done"); self.assertEqual(post(f"/api/vault/hide/{jid}").status_code, 200); self.assertIn("vault", str(D.path_of(jid)))
        c.delete("/api/history", headers=H); self.assertTrue([h for h in core.history() if h["id"] == jid], "clearing the list must not lose vault files")
        post(f"/api/vault/restore/{jid}"); self.assertEqual(D.path_of(jid).parent, core.save_dir())
        post("/api/vault/pin/set", {"pin": "1234"}); self.assertFalse(post("/api/vault/pin/verify", {"pin": "1111"}).json["ok"]); self.assertTrue(post("/api/vault/pin/verify", {"pin": "1234"}).json["ok"]); self.assertEqual(post("/api/vault/pin/set", {"pin": "9999"}).status_code, 400)
        for _ in range(5): r = post("/api/vault/pin/verify", {"pin": "0000"}).json
        self.assertGreater(r["wait"], 0); self.assertFalse(post("/api/vault/pin/verify", {"pin": "1234"}).json["ok"])
    def test_trim_and_smaller_copy(self):
        jid = save(title="Cut"); wait(jid, "done")
        t = post(f"/api/trim/{jid}", {"start": 1000, "end": 3000}).json["id"]; j = wait(t, "done", "error"); self.assertEqual(j["state"], "done", j); self.assertLess(D.probe(D.path_of(t))["dur"], 3600)
        s = post(f"/api/convert/{jid}", {"mode": "chat"}).json["id"]; j = wait(s, "done", "error"); self.assertEqual(j["state"], "done", j); self.assertTrue(D.path_of(jid).exists())
    def test_crop(self):
        jid = post("/api/download", {"url": URL + "p0.jpg", "type": "image", "title": "Crop", "imageUrls": [URL + "p0.jpg"]}).json["id"]; wait(jid, "done")
        n = post("/api/edit/crop", {"id": jid, "x": 0, "y": 0, "w": .5, "h": .5, "rot": 90}).json["id"]
        with Image.open(D.path_of(n)) as im: self.assertEqual(im.size, (100, 150))
    def test_folder_files_show_and_delete_goes_to_the_bin(self):
        core.save_dir().mkdir(exist_ok=True); shutil.copy(TMP / "web/p1.jpg", core.save_dir() / "older.jpg"); r = next(x for x in get("/api/media/list").json if x[1] == "older"); self.assertTrue(r[0].startswith("m_i_"))
        with mock.patch.object(D, "recycle") as bin_: post("/api/media/trash", {"ids": [r[0]]}); bin_.assert_called_once()
    def test_share_copies_files(self):
        jid = save(title="Share"); wait(jid, "done")
        with mock.patch.object(D, "copy_files") as cp: post("/api/share-many", {"ids": [jid]}); self.assertEqual(cp.call_args[0][0], [D.path_of(jid)])
    def test_only_the_app_window_may_command(self):
        self.assertEqual(c.post("/api/cancel/x", headers={"Host": "127.0.0.1"}).status_code, 403); self.assertEqual(c.get("/api/history", headers={"Host": "evil.example"}).status_code, 403)
    def test_page_and_helpers(self):
        r = get("/"); self.assertIn(b"win.js", r.data); r.close()
        for p in ("settings", "albums", "storage", "notices", "smart", "ai/status", "vault/pin/status", "media/permission"): self.assertEqual(get("/api/" + p).status_code, 200, p)
        self.assertEqual(D.short_title("Night drive 🔥 #fyp #cars @me"), "Night drive 🔥"); self.assertEqual(D.short_title("#blackclover #Asta #Yuno"), "blackclover Asta"); self.assertEqual(D.short_title("The #1 trick"), "The #1 trick")
        self.assertIn("404", D.friendly("ERROR: HTTP Error 404: Not Found"))


class Extras(unittest.TestCase):
    """The photo editor, copy to folder, wallpaper, text, copies, cache and notification switches."""
    @classmethod
    def setUpClass(cls):
        cls.dir = TMP / "saved"; cls.dir.mkdir(exist_ok=True)
        Image.new("RGB", (640, 480), (10, 120, 200)).save(cls.dir / "pic.jpg")
        cls.id = next(r[0] for r in get("/api/media/list").json if r[1] == "pic")

    def send(self, data, key, size=None, step=1000):
        for n, i in enumerate(range(0, len(data), step)):
            r = post("/api/edit/part", {"key": key, "n": n, "data": base64.b64encode(data[i:i + step]).decode()}); self.assertEqual(r.status_code, 200, r.json)
        return post("/api/edit/save", {"key": key, "id": self.id, "title": "pic", "size": size or len(data)})

    def test_edit_saved_as_new_photo(self):
        before = (self.dir / "pic.jpg").read_bytes(); buf = io.BytesIO(); Image.effect_noise((300, 200), 60).convert("RGB").save(buf, "JPEG")
        r = self.send(buf.getvalue(), "abcdef12"); self.assertEqual(r.status_code, 200, r.json)
        e = next(x for x in get("/api/history").json if x["id"] == r.json["id"]); self.assertEqual((e["site"], e["title"]), ("Edited", "pic (edited)"))
        self.assertEqual(Path(e["path"]).read_bytes(), buf.getvalue()); self.assertEqual((self.dir / "pic.jpg").read_bytes(), before)
        self.assertFalse(list((core.DATA / "edits").glob("*.part")))

    def test_bad_edits_refused(self):
        self.assertEqual(self.send(b"not a photo" * 9, "abcdef13").status_code, 400)
        buf = io.BytesIO(); Image.new("RGB", (30, 20)).save(buf, "JPEG"); self.assertEqual(self.send(buf.getvalue(), "abcdef14", size=5).status_code, 400)
        for key in ("../../evil", "", "a/b"): self.assertEqual(post("/api/edit/part", {"key": key, "n": 0, "data": "AAAA"}).status_code, 400)
        self.assertEqual(post("/api/edit/part", {"key": "abcdef15", "n": 0, "data": "!!"}).status_code, 400)

    def test_copies_of_private_items_stay_private(self):
        """Edit, crop and trim of a vault item: the copy lands in the vault, never in the library, and nothing shows its name."""
        Image.new("RGB", (400, 300), (200, 40, 40)).save(self.dir / "secret.jpg"); subprocess.run([shutil.which("ffmpeg"), "-v", "error", "-f", "lavfi", "-i", "testsrc=size=320x240:rate=15:duration=3", "-pix_fmt", "yuv420p", str(self.dir / "secretclip.mp4")], check=True)
        ids = {r[1]: r[0] for r in get("/api/media/list").json}; seen = {h["id"] for h in core.history()}; self.assertEqual(post("/api/media/vault", {"ids": [ids["secret"], ids["secretclip"]]}).status_code, 200)
        mine = {h["title"]: h["id"] for h in core.history() if h["id"] not in seen}; buf = io.BytesIO(); Image.effect_noise((300, 200), 60).convert("RGB").save(buf, "JPEG"); data = buf.getvalue()
        self.assertEqual(post("/api/edit/part", {"key": "abcdef21", "n": 0, "data": base64.b64encode(data).decode()}).status_code, 200)
        new = [post("/api/edit/save", {"key": "abcdef21", "id": mine["secret"], "title": "secret", "size": len(data)}).json["id"], post("/api/edit/crop", {"id": mine["secret"], "title": "secret", "x": 0, "y": 0, "w": .5, "h": .5}).json["id"]]
        with mock.patch.object(D, "toast") as t: jid = post(f"/api/trim/{mine['secretclip']}", {"start": 0, "end": 1500}).json["id"]; wait(jid, "done"); time.sleep(.3); t.assert_not_called()
        for i in new + [jid]:
            e = next(h for h in core.history() if h["id"] == i); self.assertTrue(e.get("vault"), e["title"]); self.assertEqual(Path(e["path"]).parent, core.DATA / "vault")
        self.assertNotIn("secret", str(next(j for j in get("/api/jobs").json if j["id"] == jid)["title"]))
        self.assertFalse([f.name for f in self.dir.iterdir() if "secret" in f.name]); self.assertFalse([r for r in get("/api/media/list").json if "secret" in r[1]])
        post(f"/api/vault/restore/{new[0]}"); e = next(h for h in core.history() if h["id"] == new[0]); self.assertFalse(e.get("vault")); self.assertEqual(Path(e["path"]).parent, core.save_dir())

    def test_hiding_clears_its_notifications(self):
        jid = save(title="Quiet one"); wait(jid, "done"); D.add_notice(jid, "done", "Quiet one", "Video saved"); D.add_notice("other", "done", "Other", "Video saved"); core._write(core.SETTINGS_FILE, {**core.settings(), "notify": True})
        try:
            with mock.patch.object(D, "ps") as p: self.assertEqual(post(f"/api/vault/hide/{jid}").status_code, 200)
        finally: core._write(core.SETTINGS_FILE, {**core.settings(), "notify": False})
        p.assert_called_once_with(D.UNTOAST, jid); ids = [n["id"] for n in get("/api/notices").json["items"]]; self.assertNotIn(jid, ids); self.assertIn("other", ids)
        self.assertFalse([j for j in get("/api/jobs").json if j["id"] == jid]); self.assertIn("vault", str(D.path_of(jid)))

    def test_copy_to_folder_never_overwrites(self):
        to = TMP / "trip"; to.mkdir()
        for _ in range(2): self.assertEqual(post("/api/copy-to", {"ids": [self.id], "folder": str(to)}).json["copied"], 1)
        self.assertEqual(sorted(f.name for f in to.iterdir()), ["pic (2).jpg", "pic.jpg"]); self.assertEqual(post("/api/copy-to", {"ids": [self.id], "folder": "nowhere"}).status_code, 400)

    def test_wallpaper(self):
        with mock.patch.object(D, "set_wallpaper", return_value=True) as w: self.assertEqual(post("/api/wallpaper/" + self.id).status_code, 200)
        self.assertEqual(Image.open(w.call_args[0][0]).size, (640, 480))

    def test_text_in_photo(self):
        im = Image.new("RGB", (900, 300), "white"); ImageDraw.Draw(im).text((40, 90), "INVOICE 4471", fill="black", font=ImageFont.truetype("arial.ttf", 90)); im.save(self.dir / "words.png")
        i = next(r[0] for r in get("/api/media/list").json if r[1] == "words"); self.assertIn("4471", get("/api/text/" + i).json["text"])

    def test_only_true_copies_match(self):
        a = os.urandom(5_000_000); (self.dir / "c1.mp4").write_bytes(a); (self.dir / "c2.mp4").write_bytes(a); (self.dir / "c3.mp4").write_bytes(a[:-1] + bytes([a[-1] ^ 1]))
        ids = {r[1]: r[0] for r in get("/api/media/list").json}; p = post("/api/prints", {"ids": [ids[k] for k in ("c1", "c2", "c3")] + ["nope"]}).json["prints"]
        self.assertEqual(p[ids["c1"]], p[ids["c2"]]); self.assertNotEqual(p[ids["c1"]], p[ids["c3"]]); self.assertEqual(len(p), 3)

    def test_cache_cleared_but_photos_stay(self):
        self.assertEqual(get("/api/thumb/" + self.id).status_code, 200); self.assertGreater(get("/api/storage").json["cache"], 0)
        self.assertGreater(post("/api/cache/clear").json["freed"], 0); self.assertEqual(get("/api/storage").json["cache"], 0); self.assertTrue((self.dir / "pic.jpg").exists())

    def test_notification_switches(self):
        post("/api/settings", {"notify_failed": False}); s = core.settings(); s["notify"] = True; core._write(core.SETTINGS_FILE, s)
        with mock.patch.object(D, "ps") as p, mock.patch.object(D, "window_in_front", return_value=False):
            D.toast("a", "b", "t", kind="notify_failed"); p.assert_not_called(); D.toast("a", "b", "t"); p.assert_called_once()
        s["notify"] = False; core._write(core.SETTINGS_FILE, s); self.assertIs(get("/api/settings").json["notify_failed"], False)


if __name__ == "__main__":
    try: unittest.main(verbosity=1)
    finally: srv.shutdown(); shutil.rmtree(TMP, ignore_errors=True)
