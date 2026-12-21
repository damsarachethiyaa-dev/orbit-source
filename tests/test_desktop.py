"""Windows backend: downloads, pause, resume, vault, trimming... against a small local web server. No internet needed."""
import http.server, json, os, shutil, subprocess, sys, tempfile, threading, time, unittest
from pathlib import Path
from unittest import mock

TMP = Path(tempfile.mkdtemp(prefix="orbit-test-"))
os.environ.update(ORBIT_DESKTOP="1", LOCALAPPDATA=str(TMP / "data"))
(TMP / "data/Orbit").mkdir(parents=True)
(TMP / "data/Orbit/settings.json").write_text(json.dumps({"save_dir": str(TMP / "saved"), "notify": False}))
(TMP / "web").mkdir()
sys.path.insert(0, str(Path(__file__).parent.parent))
import app as core, desktop_api as D  # noqa: E402
from PIL import Image  # noqa: E402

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


if __name__ == "__main__":
    try: unittest.main(verbosity=1)
    finally: srv.shutdown(); shutil.rmtree(TMP, ignore_errors=True)
