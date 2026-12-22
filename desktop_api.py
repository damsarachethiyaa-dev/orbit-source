"""The Windows side of Orbit's shared page: the same /api the Android app answers, on top of files on this PC.

Imported by app.py in desktop mode only. app.py keeps link reading (/api/info), settings and updates.
"""
import base64
import ctypes
import hashlib
import json
import os
import re
import secrets
import shutil
import subprocess
import sys
import threading
import time
import urllib.request
import uuid
from pathlib import Path

import yt_dlp
from flask import abort, jsonify, request, send_file

NO_WINDOW = 0x08000000
UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
VIDEO = {".mp4", ".mkv", ".webm", ".mov", ".m4v"}
PHOTO = {".jpg", ".jpeg", ".png", ".webp", ".gif", ".bmp", ".avif", ".heic"}
AUDIO = {".mp3", ".m4a", ".opus", ".wav", ".flac", ".ogg", ".aac"}
YT_CLIENTS = ("tv,web_embedded", "ios,mweb", "android_vr")   # other ways in when YouTube asks "are you a bot"
SITE_NAMES = {"youtube": "YouTube", "youtubetab": "YouTube", "tiktok": "TikTok", "wechat": "WeChat", "soundcloud": "SoundCloud", "twitter": "X"}

core = None            # the app module, set by install()
slots = threading.Semaphore(3)
tool_slot = threading.Semaphore(1)
file_lock = threading.RLock()
yt_client = None
folder_files: dict[str, Path] = {}
folder_probe: dict[str, dict] = {}
unread: list = []
reading = threading.Lock()


# ------------------------------------------------------------------ small helpers
def tool(name: str) -> str:
    return str(Path(core.FFMPEG) / f"{name}.exe") if core.FFMPEG else name


def run(cmd, **kw):
    return subprocess.run(cmd, capture_output=True, creationflags=NO_WINDOW if os.name == "nt" else 0, **kw)


def fail(message: str, code: int = 400):
    return jsonify(error=message), code


def body() -> dict:
    return request.get_json(silent=True) or {}


def load(name: str, fallback):
    return core._read(core.DATA / name, fallback)


def store(name: str, data):
    """Written to a second file first, so a crash or a full disk never leaves half a list behind."""
    path = core.DATA / name
    with file_lock:
        tmp = path.with_suffix(".tmp")
        tmp.write_text(json.dumps(data, ensure_ascii=False, indent=1), encoding="utf-8")
        os.replace(tmp, path)


def short_title(raw: str, limit: int = 40, fallback: str = "Download") -> str:
    """Same idea as ShortText.kt: a caption full of #tags becomes a few words."""
    base = re.sub(r"https?://\S+", " ", re.sub(r"\s*\(\d+ Photos\)$", "", raw or ""))
    tags = re.findall(r"(?<!\w)#(\w*[^\W\d_]\w*)", base)
    words = " ".join(re.sub(r"(?<!\w)[#@][\w.]*[^\W\d_][\w.]*", " ", base).split()).strip(" -–—|·,:;.…")
    out = words if re.search(r"\w", words) else " ".join(tags[:2]) or fallback
    if len(out) <= limit:
        return out
    cut = out[:limit - 1]
    return (cut[:cut.rfind(" ")] if cut.rfind(" ") > limit * .6 else cut).rstrip(" -–—|·,:;.…") + "…"


def friendly(raw) -> str:
    text = re.sub(r"\x1b\[[0-9;]*m", "", str(raw or "")).replace("ERROR: ", "")
    low = text.lower()
    for keys, message in (
        (("confirm you're not a bot", "confirm you’re not a bot"), "YouTube wants to confirm you're not a bot. Try again in a few minutes."),
        (("private video", "is private"), "This video is private."),
        (("age-restricted", "confirm your age"), "This video is age-restricted."),
        (("drm",), "This video is DRM protected, so it can't be downloaded."),
        (("unavailable", "has been removed", "no longer available"), "This video is unavailable. It may have been removed."),
        (("http error 404", "not found"), "That page doesn't exist (404). Check the link."),
        (("http error 429", "too many requests"), "The site is limiting downloads right now. Wait a minute and try again."),
        (("http error 403", "forbidden"), "The site blocked this download (403). Try again later."),
        (("getaddrinfo", "timed out", "connection", "unreachable", "failed to resolve", "winerror 100"), "Couldn't reach the site. Check your connection and try again."),
        (("no space left", "winerror 112", "errno 28"), "There isn't enough free space on this drive."),
        (("unsupported url", "not a valid url"), "Orbit can't download from this link. Paste the link of a video, post or song."),
        (("login", "log in", "sign in", "cookies"), "This post needs an account, so Orbit can't see it."),
    ):
        if any(k in low for k in keys):
            return message
    text = re.split(r"; please report|\s*\(caused by", text)[0]
    text = re.sub(r"^\s*\[[^\]]+\]\s*[^:\s]+:\s*", "", text)
    return (text.strip().splitlines() or ["Something went wrong."])[-1][:220]


def probe(path: Path) -> dict:
    """Length, height and codecs of a file; empty when it can't be read."""
    try:
        r = run([tool("ffprobe"), "-v", "error", "-show_entries", "stream=codec_type,codec_name,width,height,pix_fmt,profile:format=duration", "-of", "json", str(path)], timeout=20)
        d = json.loads(r.stdout or b"{}")
    except Exception:
        return {}
    v = next((s for s in d.get("streams", []) if s.get("codec_type") == "video"), {})
    a = next((s for s in d.get("streams", []) if s.get("codec_type") == "audio"), {})
    name = {"h264": "H.264", "hevc": "HEVC", "vp9": "VP9", "av1": "AV1"}.get(v.get("codec_name"), (v.get("codec_name") or "").upper())
    return {"dur": int(float(d.get("format", {}).get("duration") or 0) * 1000), "height": min(v.get("width") or 0, v.get("height") or 0), "codec": name,
            "share_ready": v.get("codec_name") == "h264" and v.get("pix_fmt") in ("yuv420p", "yuvj420p", None) and a.get("codec_name") in (None, "aac")}


def kind_of(path) -> str:
    ext = Path(path).suffix.lower()
    return "photo" if ext in PHOTO else "audio" if ext in AUDIO else "video"


def in_vault(path: Path) -> bool:
    return os.path.normcase(str(path.parent)) == os.path.normcase(str(core.DATA / "vault"))


def add_history(jid, title, site, path: Path, quality, thumb="", url="", first=True):
    entry = {"id": jid, "title": title or path.stem, "site": site, "path": str(path), "size": path.stat().st_size, "quality": quality, "thumb": thumb, "url": url, "t": int(time.time())}
    if kind_of(path) != "photo":
        entry.update(probe(path))
    if in_vault(path):
        entry["vault"] = True      # a copy made from a private item stays private
    with file_lock:
        store("history.json", ([entry] + [h for h in core.history() if h.get("id") != jid])[:2000])
    return entry


def scan_folder() -> list:
    """Files Orbit saved earlier (or that were put in its folder) that the list doesn't know."""
    known = {os.path.normcase(str(h.get("path") or "")) for h in core.history()}
    rows = []
    try:
        files = [f for f in core.save_dir().iterdir() if f.is_file() and f.suffix.lower() in VIDEO | PHOTO]
    except OSError:
        return []
    for f in files:
        if os.path.normcase(str(f)) in known or ".orbitpart" in f.name or re.search(r"\.f\d+\.\w+$", f.name):
            continue
        st = f.stat()
        hid = ("m_i_" if kind_of(f) == "photo" else "m_v_") + hashlib.sha1(os.path.normcase(str(f)).encode()).hexdigest()[:12]
        folder_files[hid] = f
        d = folder_probe.get(f"{hid}:{st.st_size}")
        if d is None and kind_of(f) == "video":
            unread.append((f"{hid}:{st.st_size}", f))
        d = d or {}
        rows.append([hid, f.stem, int(st.st_mtime), st.st_size, d.get("height", 0), d.get("height", 0), d.get("dur", 0), core.save_dir().name])
    if unread:
        threading.Thread(target=read_folder, daemon=True).start()
    return sorted(rows, key=lambda r: -r[2])


def read_folder():
    """Lengths of videos found in the folder, read once in the background and remembered."""
    if not reading.acquire(blocking=False):
        return
    try:
        while unread:
            key, f = unread.pop()
            if key not in folder_probe:
                folder_probe[key] = probe(f) or {"dur": 0, "height": 0}
        store("folder.json", folder_probe)
    finally:
        reading.release()


def path_of(hid: str) -> Path:
    j = core.jobs.get(hid)
    p = Path(j["path"]) if j and j.get("path") else folder_files.get(hid)
    if p is None:
        e = next((h for h in core.history() if h.get("id") == hid), None)
        if e is None and hid.startswith("m_"):
            scan_folder()
            p = folder_files.get(hid)
        elif e is not None:
            p = Path(e["path"])
    if p is None or not p.exists():
        abort(404, "That file isn't there any more.")
    return p


def recycle(path: Path):
    """To the Recycle Bin, so a wrong tap can be undone."""
    if sys.platform != "win32":
        path.unlink(missing_ok=True)
        return
    from ctypes import wintypes

    class Op(ctypes.Structure):
        _fields_ = [("hwnd", wintypes.HWND), ("wFunc", wintypes.UINT), ("pFrom", wintypes.LPCWSTR), ("pTo", wintypes.LPCWSTR), ("fFlags", ctypes.c_uint16),
                    ("aborted", wintypes.BOOL), ("names", ctypes.c_void_p), ("title", wintypes.LPCWSTR)]
    op = Op(None, 3, str(path) + "\0", None, 0x40 | 0x10 | 0x4 | 0x400, False, None, None)
    if ctypes.windll.shell32.SHFileOperationW(ctypes.byref(op)) != 0:
        raise OSError("Windows couldn't delete that file. It may be open in another program.")


def ps(script: str, *args) -> None:
    """Runs a PowerShell script in the background; the values travel as arguments, never inside the code."""
    env = {**os.environ, **{f"ORBIT_{i}": str(a) for i, a in enumerate(args)}}
    subprocess.Popen(["powershell", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-Command", script], env=env, creationflags=NO_WINDOW,
                     stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, stdin=subprocess.DEVNULL)


def copy_files(paths):
    ps("Set-Clipboard -LiteralPath ($env:ORBIT_0 -split '\\|')", "|".join(str(p) for p in paths))


# ------------------------------------------------------------------ notifications
def register_app_name():
    """Gives Orbit's notifications its own name and icon in Windows."""
    if sys.platform != "win32":
        return
    import winreg
    icon = core.DATA / "orbit-toast.png"
    try:
        if not icon.exists():
            from PIL import Image
            src = core.ROOT / "orbit.ico"
            Image.open(src if src.exists() else core.ROOT / "static" / "orbit.ico").resize((128, 128)).convert("RGBA").save(icon)
    except Exception:
        pass
    with winreg.CreateKey(winreg.HKEY_CURRENT_USER, r"Software\Classes\AppUserModelId\Chethiya.Orbit") as k:
        winreg.SetValueEx(k, "DisplayName", 0, winreg.REG_SZ, "Orbit")
        if icon.exists():
            winreg.SetValueEx(k, "IconUri", 0, winreg.REG_SZ, str(icon))


TOAST = r"""
[void][Windows.UI.Notifications.ToastNotificationManager,Windows.UI.Notifications,ContentType=WindowsRuntime]
[void][Windows.Data.Xml.Dom.XmlDocument,Windows.Data.Xml.Dom,ContentType=WindowsRuntime]
$x=New-Object Windows.Data.Xml.Dom.XmlDocument; $x.LoadXml($env:ORBIT_0)
$t=[Windows.UI.Notifications.ToastNotification]::new($x); $t.Tag=$env:ORBIT_1; $t.Group='orbit'
[Windows.UI.Notifications.ToastNotificationManager]::CreateToastNotifier('Chethiya.Orbit').Show($t)
"""


UNTOAST = r"""
[void][Windows.UI.Notifications.ToastNotificationManager,Windows.UI.Notifications,ContentType=WindowsRuntime]
[Windows.UI.Notifications.ToastNotificationManager]::History.Remove($env:ORBIT_0,'orbit','Chethiya.Orbit')
"""


def toast(title: str, text: str, tag: str, picture: Path | None = None, file: Path | None = None, kind: str = "notify_done"):
    """A Windows notification. Clicking it opens the file. Nothing is shown while Orbit itself is in front."""
    if sys.platform != "win32" or not core.settings().get("notify", True) or not core.settings().get(kind, True) or window_in_front():
        return
    from xml.sax.saxutils import escape, quoteattr
    launch = f' activationType="protocol" launch={quoteattr(file.as_uri())}' if file else ""
    image = f'<image placement="hero" src={quoteattr(picture.as_uri())}/>' if picture else ""
    actions = ""
    if file:
        actions = f'<actions><action content="Open" activationType="protocol" arguments={quoteattr(file.as_uri())}/><action content="Show in folder" activationType="protocol" arguments={quoteattr(file.parent.as_uri())}/></actions>'
    xml = f'<toast{launch}><visual><binding template="ToastGeneric"><text>{escape(title)}</text><text>{escape(text)}</text>{image}</binding></visual>{actions}<audio silent="true"/></toast>'
    ps(TOAST, xml, tag[:60])


def window_in_front() -> bool:
    try:
        u = ctypes.windll.user32
        pid = ctypes.c_ulong()
        u.GetWindowThreadProcessId(u.GetForegroundWindow(), ctypes.byref(pid))
        return pid.value == os.getpid()
    except Exception:
        return False


def add_notice(jid, state, title, text, thumb="", url=""):
    with file_lock:
        old = [n for n in load("notices.json", []) if not (n["id"] == jid and n["state"] == state)]
        store("notices.json", ([{"id": jid, "state": state, "title": title, "body": text, "t": int(time.time()), "read": False, "thumb": thumb, "url": url}] + old)[:100])


# ------------------------------------------------------------------ downloads
class Stopped(Exception):
    pass


def new_job(**kw) -> tuple[str, dict]:
    jid = uuid.uuid4().hex[:12]
    job = {"state": "queued", "stage": "", "percent": 0, "speed": "", "eta": "", "file": "", "path": None, "error": "", "created": time.time(), "cancel": False, "pause": False, "live": False,
           "size": 0, "quality": "best", "title": "", "site": "", "thumb": "", "url": "", "direct": "", "imageUrls": [], "type": "video", **kw}
    core.jobs[jid] = job
    return jid, job


def public(jid, j) -> dict:
    return {**{k: j.get(k) for k in ("state", "stage", "percent", "speed", "eta", "file", "error", "title", "site", "thumb", "quality", "size", "url", "imageUrls")},
            "id": jid, "isImage": j["type"] == "image", "count": len(j["imageUrls"]), "created": j["created"],
            **({"title": "Private video", "file": ""} if j.get("hidden") else {})}


def remember():
    """Unfinished downloads survive closing Orbit; they come back paused or carry on."""
    keep = ("quality", "title", "site", "thumb", "url", "direct", "imageUrls", "type", "created")
    store("pending.json", {i: {**{k: j[k] for k in keep}, "paused": j["state"] == "paused"} for i, j in list(core.jobs.items())
                           if j["state"] in ("queued", "downloading", "processing", "paused") and j["quality"] not in ("convert", "share")})


def restore():
    for jid, o in load("pending.json", {}).items():
        paused = o.pop("paused", False)
        _, job = new_job(**o)
        core.jobs[jid] = core.jobs.pop(_)
        job["state"], job["stage"] = ("paused", "Paused") if paused else ("queued", "Resuming…")
        if not paused:
            start(jid)


def check(job):
    if job["cancel"] or job["pause"]:
        raise Stopped()


def start(jid):
    job = core.jobs[jid]
    job.update(cancel=False, pause=False, live=True)
    threading.Thread(target=worker, args=(jid, job), daemon=True).start()


def worker(jid, job):
    try:
        while not slots.acquire(timeout=.4):
            check(job)
        try:
            check(job)
            job.update(state="downloading", stage="")
            remember()
            (photos if job["type"] == "image" else video)(jid, job)
        finally:
            slots.release()
        job.update(state="done", percent=100, speed="", eta="", error="")
        what = job["stage"] or {"audio": "Audio saved"}.get(job["quality"], "Photo saved" if job["type"] == "image" else "Video saved")
        name = short_title(job["title"], 44, "Saved in Orbit")
        add_notice(jid, "done", job["title"] or "Download", what, job["thumb"], job["url"])
        path = Path(job["path"])
        toast(what, f"{name}  ·  {size_text(job['size'])}", jid, thumb_file(jid, path, 720) if kind_of(path) != "audio" else None, path)
    except Stopped:
        if job["pause"] and not job["cancel"]:
            job.update(state="paused", stage="Paused", speed="", eta="")
        else:
            job.update(state="cancelled", stage="")
            clean(jid)
    except Exception as e:
        job.update(state="error", stage="", speed="", eta="", error=friendly(e))
        clean(jid)
        add_notice(jid, "error", job["title"] or "Download failed", job["error"], job["thumb"], job["url"])
        toast("Download failed", f"{short_title(job['title'], 40, 'That link')}  ·  {job['error']}", jid, kind="notify_failed")
    finally:
        job["live"] = False
        remember()


def size_text(n) -> str:
    return f"{n / 1e9:.2f} GB" if n >= 1e9 else f"{n / 1e6:.1f} MB" if n >= 1e6 else f"{max(1, n // 1000)} KB"


def clean(jid):
    for f in core.save_dir().glob(f"*[[]{jid}[]]*"):
        f.unlink(missing_ok=True)


def base_name(jid, job) -> str:
    name = re.sub(r'[\\/:*?"<>|\x00-\x1f]', "_", job["title"] or job["site"] or "Orbit").strip().rstrip(". ")[:110] or "Orbit"
    return f"{name} [{jid}]"


def open_url(url: str, start_at: int = 0):
    """Some servers want a browser, some refuse one that isn't; both are tried."""
    last = None
    for agent in (UA, f"Orbit/{core.APP_VERSION}"):
        head = {"User-Agent": agent, "Accept": "*/*"}
        host = re.sub(r"^https?://([^/]+).*", r"\1", url)
        head["Referer"] = "https://www.tiktok.com/" if "tiktok" in host else "https://www.xiaohongshu.com/" if "xhscdn" in host else f"https://{host}/"
        if start_at:
            head["Range"] = f"bytes={start_at}-"
        try:
            return urllib.request.urlopen(urllib.request.Request(url, headers=head), timeout=30)
        except urllib.error.HTTPError as e:
            last = e
            if e.code != 403:
                raise
    raise last


def fetch(job, url: str, target: Path, on_bytes=None) -> str:
    """Downloads to a partial file that a pause or a dropped connection continues from. Returns the content type."""
    ctype, speed, tries = "", 0.0, 0
    while True:
        have = target.stat().st_size if target.exists() else 0
        try:
            try:
                res = open_url(url, have)
            except urllib.error.HTTPError as e:
                if e.code == 416 and have:
                    return ctype
                raise
            with res:
                ctype = (res.headers.get_content_type() or "").lower()
                if ctype.startswith("text/") or "json" in ctype:
                    raise RuntimeError("The link did not return a file.")
                resumed = res.status == 206 and have
                total = int(res.headers.get("Content-Length") or 0) + (have if resumed else 0)
                done, mark, at = have if resumed else 0, have if resumed else 0, time.time()
                with open(target, "ab" if resumed else "wb") as f:
                    while chunk := res.read(262144):
                        check(job)
                        f.write(chunk)
                        done += len(chunk)
                        now = time.time()
                        if on_bytes:
                            on_bytes(done, total)
                        if now - at > .5:
                            speed = (speed * .6 + (done - mark) / (now - at) * .4) if speed else (done - mark) / (now - at)
                            mark, at = done, now
                            job["speed"] = f"{speed / 1e6:.1f} MB/s" if speed > 1e6 else f"{speed / 1e3:.0f} KB/s"
                            if total and not on_bytes:
                                left = int((total - done) / max(speed, 1))
                                job.update(percent=round(done * 100 / total, 1), eta=f"{left // 60}:{left % 60:02d}", stage="")
                if total and done < total:
                    raise ConnectionError("connection dropped")
                return ctype
        except (ConnectionError, TimeoutError, OSError) as e:
            if isinstance(e, urllib.error.HTTPError) or tries >= 4 or getattr(e, "winerror", 0) == 112:
                raise
            tries += 1
            if not on_bytes:
                job["stage"] = "Reconnecting…"
            for _ in range(8 * tries):
                check(job)
                time.sleep(.25)


def photos(jid, job):
    from concurrent.futures import ThreadPoolExecutor
    urls = [u for u in (job["imageUrls"] or [job["direct"] or job["url"]]) if u]
    n, share = len(urls), [0.0] * len(urls)
    folder = core.save_dir()
    folder.mkdir(parents=True, exist_ok=True)

    def one(i):
        part = folder / f"{base_name(jid, job)} ({i + 1}).orbitpart"

        def seen(done, total):
            share[i] = done / total if total else .5
            job["percent"] = min(99, round(sum(share) * 100 / n, 1))
        ctype = fetch(job, urls[i], part, seen)
        ext = core.image_ext(ctype, part.read_bytes()[:32], urls[i])
        out = folder / (base_name(jid, job) + (f" ({i + 1} of {n})" if n > 1 else "") + f".{ext}")
        os.replace(part, out)
        share[i] = 1
        return out
    saved, first_error = [], None
    if n > 1:
        job["stage"] = f"0 of {n} photos"
    with ThreadPoolExecutor(3) as pool:
        for task in [pool.submit(one, i) for i in range(n)]:
            try:
                saved.append(task.result())
                if n > 1:
                    job["stage"] = f"{len(saved)} of {n} photos"
            except Stopped:
                raise
            except Exception as e:
                first_error = first_error or e
    check(job)
    if not saved:
        raise first_error or RuntimeError("No photo found at that link.")
    for i in reversed(range(len(saved))):
        add_history(jid if i == 0 else f"{jid}_{i + 1}", job["title"], job["site"], saved[i], "photo", job["thumb"] if i == 0 else "", job["url"])
    job.update(path=str(saved[0]), file=saved[0].name, size=sum(f.stat().st_size for f in saved),
               stage="" if n == 1 else f"{len(saved)} photos saved" if len(saved) == n else f"{len(saved)} of {n} photos saved")


def is_stream(url: str) -> bool:
    clean_url = url.split("?")[0].lower()
    return clean_url.endswith((".mp4", ".webm", ".mov", ".m4v")) or any(k in url for k in ("sns-video", "xhscdn.com", "pinimg.com/videos/"))


def video(jid, job):
    folder = core.save_dir()
    folder.mkdir(parents=True, exist_ok=True)
    direct = job["direct"] or job["url"]
    if is_stream(direct) or direct != job["url"]:
        try:
            part = folder / f"{base_name(jid, job)}.orbitpart"
            ctype = fetch(job, direct, part)
            out = folder / f"{base_name(jid, job)}.{'webm' if 'webm' in ctype else 'mov' if 'quicktime' in ctype else 'mp4'}"
            os.replace(part, out)
            if job["quality"] == "audio":
                mp3 = out.with_suffix(".mp3")
                job.update(state="processing", stage="Saving the sound…")
                if run([tool("ffmpeg"), "-y", "-i", str(out), "-vn", "-q:a", "0", str(mp3)]).returncode == 0:
                    out.unlink()
                    out = mp3
            return finish(jid, job, core.remux_to_mp4(out) if job["quality"] != "audio" else out)
        except Stopped:
            raise
        except Exception:
            if direct == job["url"]:
                raise
            clean(jid)   # the address ran out: read the post again below
            job["direct"] = ""
    try:
        path = with_ytdlp(jid, job, folder)
    except Stopped:
        raise
    except Exception:
        # TikTok, Instagram, X... change often: read the post the other way before giving up.
        found = other_way(job["url"])
        check(job)
        if not found:
            raise
        for key in ("title", "site"):
            job[key] = job[key] or found.get(key) or ""
        job["thumb"] = job["thumb"] or found.get("thumbnail") or ""
        if found.get("type") == "image":
            job.update(type="image", quality="photo", imageUrls=found["imageUrls"])
            return photos(jid, job)
        part = folder / f"{base_name(jid, job)}.orbitpart"
        fetch(job, found["directUrl"], part)
        path = part.with_suffix(".mp4")
        os.replace(part, path)
        if job["quality"] == "audio":
            mp3 = path.with_suffix(".mp3")
            if run([tool("ffmpeg"), "-y", "-i", str(path), "-vn", "-q:a", "0", str(mp3)]).returncode == 0:
                path.unlink()
                path = mp3
    finish(jid, job, path)


def other_way(url: str) -> dict | None:
    for read in (core.resolve_tiktok, core.resolve_instagram, core.resolve_twitter, core.resolve_xiaohongshu, core.resolve_pinterest):
        try:
            got = read(url)
        except Exception:
            continue
        if got and (got.get("directUrl") if got.get("type") != "image" else got.get("imageUrls")):
            return got
    return None


def with_ytdlp(jid, job, folder) -> Path:
    global yt_client
    parts = {"now": 0, "two": False}

    def hook(d):
        check(job)
        if d["status"] == "downloading":
            total = d.get("total_bytes") or d.get("total_bytes_estimate") or 0
            here = d["downloaded_bytes"] / total if total else 0
            if d.get("fragment_count"):
                here = (d.get("fragment_index") or 0) / d["fragment_count"]
            whole = here * 92 if parts["two"] and parts["now"] == 0 else 92 + here * 8 if parts["two"] else here * 100
            speed, eta = d.get("speed") or 0, d.get("eta")
            job.update(state="downloading", stage="", percent=max(job["percent"], round(min(whole, 99), 1)),
                       speed=f"{speed / 1e6:.1f} MB/s" if speed > 1e6 else f"{speed / 1e3:.0f} KB/s" if speed else "", eta=f"{int(eta) // 60}:{int(eta) % 60:02d}" if eta else "")
        elif d["status"] == "finished":
            parts["now"] += 1

    def post(d):
        check(job)
        job.update(state="processing", stage="Finishing…", speed="", eta="")

    s = core.settings()
    opts = {"format": core.QUALITY.get(job["quality"], core.QUALITY["best"]), "format_sort": core.FORMAT_SORT, "outtmpl": str(folder / (base_name(jid, job).replace("%", "%%") + ".%(ext)s")),
            "noplaylist": True, "quiet": True, "no_warnings": True, "noprogress": True, "windowsfilenames": True, "merge_output_format": "mp4", "continuedl": True, "retries": 10, "fragment_retries": 10,
            "concurrent_fragment_downloads": 8, "socket_timeout": 30, "progress_hooks": [hook], "postprocessor_hooks": [post]}
    if core.FFMPEG:
        opts["ffmpeg_location"] = core.FFMPEG
    if job["quality"] == "audio":
        codec = "m4a" if s.get("audio_format") == "m4a" else "mp3"
        opts.pop("merge_output_format")
        # Without a sound-only stream a small video carries the same sound; no need to fetch it in 4K.
        opts.update(format=("ba[acodec^=mp4a]/" if codec == "m4a" else "") + "ba/b[height<=480]/b", writethumbnail=True,
                    postprocessors=[{"key": "FFmpegExtractAudio", "preferredcodec": codec, "preferredquality": "0"}, {"key": "FFmpegMetadata", "add_metadata": True}, {"key": "EmbedThumbnail", "already_have_thumbnail": False}])
    else:
        opts["postprocessors"] = [{"key": "FFmpegVideoRemuxer", "preferedformat": "mp4"}, {"key": "FFmpegMetadata", "add_metadata": True}]
        if s.get("subtitles"):
            opts.update(writesubtitles=True, subtitleslangs=["en.*"])
            opts["postprocessors"].append({"key": "FFmpegEmbedSubtitle"})
    is_yt = re.search(r"//([^/]+\.)?(youtube\.com|youtu\.be)/", job["url"])
    order = [yt_client] + [c for c in (None, *YT_CLIENTS) if c != yt_client] if is_yt else [None]
    error = None
    for client in order:
        if client:
            opts["extractor_args"] = {"youtube": {"player_client": client.split(",")}}
        else:
            opts.pop("extractor_args", None)
        parts["now"] = 0
        try:
            with yt_dlp.YoutubeDL(opts) as ydl:
                job["stage"] = "Starting…"
                info = ydl.extract_info(job["url"], download=False)
                check(job)
                parts["two"] = len(info.get("requested_formats") or []) > 1
                if not job["title"]:
                    job.update(title=info.get("title") or "", site=job["site"] or info.get("extractor_key") or "", thumb=job["thumb"] or info.get("thumbnail") or "")
                meta = ydl.process_ie_result(info, download=True)
            yt_client = client if is_yt else yt_client
            done = Path((meta.get("requested_downloads") or [{}])[-1].get("filepath") or "")
            if not done.is_file():
                raise RuntimeError("Download finished, but the file could not be found.")
            return done
        except Stopped:
            raise
        except Exception as e:
            check(job)
            error = e
            if "not a bot" not in str(e):
                break
            job["stage"] = "Trying another way…"
    raise error


def finish(jid, job, path: Path):
    job.update(path=str(path), file=path.name, size=path.stat().st_size, stage="")
    add_history(jid, job["title"], job["site"], path, job["quality"], job["thumb"], job["url"])


# ------------------------------------------------------------------ converting, trimming
def ffmpeg_job(jid, job, src: Path, out: Path, args, label, pre=()):
    seconds = max(.1, probe(src).get("dur", 0) / 1000)
    p = subprocess.Popen([tool("ffmpeg"), "-y", "-v", "error", *pre, "-i", str(src), *args, "-progress", "pipe:1", "-nostats", str(out)], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, creationflags=NO_WINDOW)
    try:
        for line in p.stdout:
            check(job)
            if line.startswith("out_time_ms=") and line[12:].strip().isdigit():
                pct = min(99, int(line[12:]) / 1e6 / seconds * 100)
                job.update(state="processing", percent=round(pct, 1), stage=f"{label} · {int(pct)}%")
        if p.wait() != 0:
            raise RuntimeError("That didn't finish. The original file is untouched.")
    except BaseException:
        p.kill()
        p.wait()
        out.unlink(missing_ok=True)
        raise
    finally:
        p.stdout.close()


def convert_worker(jid, job, src: Path, mode: str):
    try:
        with tool_slot:
            check(job)
            job.update(state="processing", stage="Starting…")
            tag, label = {"chat": ("smaller", "Making it smaller"), "trim": ("trimmed", "Trimming")}.get(mode.split(":")[0], ("share-ready", "Converting"))
            out = src.with_name(f"{src.stem} ({tag}){'' if not src.with_name(f'{src.stem} ({tag}).mp4').exists() else ' ' + jid[:4]}.mp4")
            aac = ["-c:a", "aac", "-b:a", "192k", "-ac", "2", "-movflags", "+faststart"]
            if mode.startswith("trim:"):
                a, b = (int(x) / 1000 for x in mode.split(":")[1:3])
                ffmpeg_job(jid, job, src, out, ["-t", f"{b - a:.3f}", "-c", "copy", "-avoid_negative_ts", "make_zero", "-movflags", "+faststart"], label, ("-ss", f"{a:.3f}"))
            elif mode == "chat":
                ffmpeg_job(jid, job, src, out, ["-vf", "scale='if(gt(iw,ih),-2,min(720,iw))':'if(gt(iw,ih),min(720,ih),-2)'", "-c:v", "libx264", "-crf", "28", "-preset", "faster", "-pix_fmt", "yuv420p", *aac], label)
            else:
                ffmpeg_job(jid, job, src, out, ["-vf", "scale=trunc(iw/2)*2:trunc(ih/2)*2", "-c:v", "libx264", "-crf", "19", "-preset", "veryfast", "-pix_fmt", "yuv420p", *aac], label)
            title = f"{job['title'] or src.stem} ({tag})"
            add_history(jid, title, job["site"], out, "best")
            job.update(state="done", percent=100, stage="Saved as a new copy", path=str(out), file=out.name, size=out.stat().st_size, title=title)
            if not job.get("hidden"):
                toast("Copy saved", f"{short_title(title)}  ·  {size_text(job['size'])}", jid, thumb_file(jid, out, 720), out)
    except Stopped:
        job.update(state="cancelled", stage="")
    except Exception as e:
        job.update(state="error", stage="", error=friendly(e))
    finally:
        job["live"] = False


# ------------------------------------------------------------------ pictures
def thumb_file(hid: str, src: Path, size: int) -> Path | None:
    folder = core.DATA / "thumbs"
    folder.mkdir(exist_ok=True)
    size = min((s for s in (256, 512, 768, 1280) if s >= size), default=1280)
    st = src.stat()
    out = folder / f"{hashlib.sha1(f'{os.path.normcase(str(src))}|{st.st_mtime_ns}|{st.st_size}'.encode()).hexdigest()[:20]}_{size}.jpg"
    if out.exists():
        return out
    tmp = out.with_suffix(f".{secrets.token_hex(4)}.tmp.jpg")
    try:
        kind = kind_of(src)
        if kind == "photo":
            from PIL import Image, ImageOps
            with Image.open(src) as im:
                im.draft("RGB", (size, size))
                im = ImageOps.exif_transpose(im).convert("RGB")
                im.thumbnail((size, size))
                im.save(tmp, "JPEG", quality=86)
        else:
            for at in (("1",) if kind == "video" else ()) + ("0",):
                run([tool("ffmpeg"), "-y", "-v", "error", "-ss", at, "-i", str(src), "-frames:v", "1", "-vf", ("thumbnail=60," if at == "1" else "") + f"scale='min({size},iw)':-2", "-q:v", "4", str(tmp)], timeout=25)
                if tmp.exists() and tmp.stat().st_size:
                    break
        os.replace(tmp, out)
        return out
    except Exception:
        tmp.unlink(missing_ok=True)
        return None


def free_name(folder: Path, stem: str, ext: str) -> Path:
    out, n = folder / f"{stem}{ext}", 2
    while out.exists():
        out, n = folder / f"{stem} ({n}){ext}", n + 1
    return out


def cache_files() -> list:
    folder = core.DATA / "thumbs"
    return [f for f in folder.iterdir() if f.is_file()] if folder.is_dir() else []


def fingerprint(path: Path) -> str:
    """Whole small files, and the start, middle and end of big ones: enough to say two files of the same size are the same."""
    size, h, step = path.stat().st_size, hashlib.sha256(), 1 << 20
    h.update(str(size).encode())
    with open(path, "rb") as f:
        for at in ([0] if size <= 3 * step else [0, size // 2, size - step]):
            f.seek(at)
            h.update(f.read(3 * step if size <= 3 * step else step))
    return h.hexdigest()[:32]


def set_wallpaper(path: Path) -> bool:
    return bool(sys.platform == "win32" and ctypes.windll.user32.SystemParametersInfoW(20, 0, str(path), 3))


# Windows' own text recognition. It runs on this PC; the picture goes nowhere.
OCR = """
$ErrorActionPreference = 'Stop'; [Console]::OutputEncoding = [Text.Encoding]::UTF8
Add-Type -AssemblyName System.Runtime.WindowsRuntime
$null = [Windows.Storage.StorageFile, Windows.Storage, ContentType = WindowsRuntime]
$null = [Windows.Media.Ocr.OcrEngine, Windows.Foundation, ContentType = WindowsRuntime]
$null = [Windows.Graphics.Imaging.BitmapDecoder, Windows.Graphics, ContentType = WindowsRuntime]
$task = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' })[0]
function Wait-Op($op, $type) { $t = $task.MakeGenericMethod($type).Invoke($null, @($op)); $t.Wait(); $t.Result }
$file = Wait-Op ([Windows.Storage.StorageFile]::GetFileFromPathAsync($env:ORBIT_0)) ([Windows.Storage.StorageFile])
$stream = Wait-Op ($file.OpenAsync([Windows.Storage.FileAccessMode]::Read)) ([Windows.Storage.Streams.IRandomAccessStream])
$decoder = Wait-Op ([Windows.Graphics.Imaging.BitmapDecoder]::CreateAsync($stream)) ([Windows.Graphics.Imaging.BitmapDecoder])
$bitmap = Wait-Op ($decoder.GetSoftwareBitmapAsync()) ([Windows.Graphics.Imaging.SoftwareBitmap])
$engine = [Windows.Media.Ocr.OcrEngine]::TryCreateFromUserProfileLanguages()
if (-not $engine) { exit 3 }
$result = Wait-Op ($engine.RecognizeAsync($bitmap)) ([Windows.Media.Ocr.OcrResult])
($result.Lines | ForEach-Object { $_.Text }) -join "`n"
"""


def read_text(src: Path) -> str:
    from PIL import Image, ImageOps
    if sys.platform != "win32":
        raise ValueError("Reading text needs Windows 10 or newer.")
    tmp = core.DATA / f"read-{secrets.token_hex(4)}.png"
    try:
        with Image.open(src) as im:
            im = ImageOps.exif_transpose(im).convert("RGB")
            im.thumbnail((2600, 2600))
            if max(im.size) < 1000:      # small print reads better enlarged
                im = im.resize((im.width * 2, im.height * 2), Image.LANCZOS)
            im.save(tmp, "PNG", compress_level=1)
        r = subprocess.run(["powershell", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-Command", OCR], env={**os.environ, "ORBIT_0": str(tmp)},
                           creationflags=NO_WINDOW, capture_output=True, stdin=subprocess.DEVNULL, timeout=60)
    finally:
        tmp.unlink(missing_ok=True)
    if r.returncode == 3:
        raise ValueError("Windows has no text recognition for your language. Add a language pack in Windows settings.")
    if r.returncode:
        raise ValueError("Windows couldn't read this photo.")
    return r.stdout.decode("utf-8", "replace").strip()


# ------------------------------------------------------------------ vault PIN
def pin_hash(pin: str, salt: str) -> str:
    return hashlib.pbkdf2_hmac("sha256", pin.encode(), bytes.fromhex(salt), 200_000).hex()


# ------------------------------------------------------------------ routes
def install(module):
    global core
    core = module
    app = module.app
    core.DEFAULTS.update(audio_format="mp3", subtitles=False, notify=True)
    folder_probe.update(load("folder.json", {}))
    ok = lambda: jsonify(ok=True)   # noqa: E731

    @app.errorhandler(404)
    def missing(e):
        return fail(e.description if request.path.startswith("/api/") and "requested URL" not in (e.description or "") else "Not found.", 404)

    @app.errorhandler(OSError)
    def os_error(e):
        return fail(friendly(e), 500)

    # ---- downloads
    @app.post("/api/download")
    def d_download():
        b = body()
        url = str(b.get("url") or "").strip()
        quality = str(b.get("quality") or "best")
        image = b.get("type") == "image" or quality in ("image", "photo")
        if not core.valid_url(url):
            return fail("That isn't a link Orbit can use.")
        if quality not in core.QUALITY:
            quality = "best"
        jid, _ = new_job(url=url, direct=str(b.get("directUrl") or "") if core.valid_url(str(b.get("directUrl") or "")) else "", quality="photo" if image else quality, title=str(b.get("title") or "")[:300],
                         site=str(b.get("site") or "")[:40], thumb=str(b.get("thumb") or "")[:900], imageUrls=[u for u in (b.get("imageUrls") or []) if core.valid_url(u)] if image else [], type="image" if image else "video")
        remember()
        start(jid)
        return jsonify(id=jid)

    @app.get("/api/jobs")
    def d_jobs():
        return jsonify(sorted((public(k, v) for k, v in list(core.jobs.items())), key=lambda x: -x["created"]))

    def job_or_404(jid):
        return core.jobs.get(jid) or abort(404, "That download is no longer in the list.")

    @app.post("/api/pause/<jid>")
    def d_pause(jid):
        j = job_or_404(jid)
        if j["state"] in ("queued", "downloading") and j["quality"] != "convert":
            j["pause"] = True
        return ok()

    @app.post("/api/resume/<jid>")
    def d_resume(jid):
        j = job_or_404(jid)
        for _ in range(50):          # the paused run has to end first, or two would write the same file
            if not j["live"]:
                break
            time.sleep(.1)
        if j["state"] == "paused" and not j["live"]:
            j.update(state="queued", stage="Resuming…")
            start(jid)
        return ok()

    @app.post("/api/cancel/<jid>")
    def d_cancel(jid):
        j = job_or_404(jid)
        j["cancel"] = True
        if not j["live"]:
            j.update(state="cancelled", stage="")
            clean(jid)
            remember()
        return ok()

    @app.post("/api/retry/<jid>")
    def d_retry(jid):
        j = job_or_404(jid)
        core.jobs.pop(jid, None)
        new, _ = new_job(**{k: j[k] for k in ("url", "direct", "quality", "title", "site", "thumb", "imageUrls", "type")})
        start(new)
        return jsonify(id=new)

    @app.post("/api/dismiss/<jid>")
    def d_dismiss(jid):
        j = core.jobs.get(jid)
        if j and j["state"] in ("done", "error", "cancelled"):
            core.jobs.pop(jid, None)
        return ok()

    @app.post("/api/convert/<hid>")
    def d_convert(hid):
        mode = str(body().get("mode") or "share")
        if mode.startswith("send"):
            copy_files([path_of(hid)])
            return ok()
        return convert(hid, mode)

    @app.post("/api/trim/<hid>")
    def d_trim(hid):
        b = body()
        a, z = int(b.get("start") or 0), int(b.get("end") or 0)
        return convert(hid, f"trim:{a}:{z}") if z > a >= 0 else fail("Pick a start and an end.")

    def convert(hid, mode):
        src = path_of(hid)
        e = next((h for h in core.history() if h.get("id") == hid), {})
        jid, job = new_job(quality="convert", title=str(body().get("title") or e.get("title") or src.stem), site=e.get("site", ""), thumb="" if in_vault(src) else e.get("thumb", ""), live=True, hidden=in_vault(src))
        threading.Thread(target=convert_worker, args=(jid, job, src, mode), daemon=True).start()
        return jsonify(ok=True, id=jid)

    @app.post("/api/edit/crop")
    def d_crop():
        from PIL import Image, ImageOps
        b = body()
        src = path_of(str(b.get("id")))
        x, y, w, h = (min(1.0, max(0.0, float(b.get(k) or 0))) for k in "xywh")
        with Image.open(src) as im:
            im = ImageOps.exif_transpose(im)
            if int(b.get("rot") or 0) % 360:
                im = im.rotate(-int(b["rot"]), expand=True)
            box = (round(x * im.width), round(y * im.height), round(min(1, x + w) * im.width), round(min(1, y + h) * im.height))
            if box[2] - box[0] < 8 or box[3] - box[1] < 8:
                return fail("That crop is too small.")
            out = free_name(src.parent, f"{src.stem} (cropped)", ".jpg")
            im.crop(box).convert("RGB").save(out, "JPEG", quality=95)
        hid = uuid.uuid4().hex[:12]
        add_history(hid, f"{b.get('title') or 'Photo'} (cropped)", "Edited", out, "photo")
        return jsonify(ok=True, id=hid)

    # ---- the photo editor sends its picture in pieces
    @app.post("/api/edit/part")
    def d_edit_part():
        b = body()
        key, n = str(b.get("key") or ""), int(b.get("n") or 0)
        if not re.fullmatch(r"[a-z0-9]{6,20}", key) or not 0 <= n < 400:
            return fail("That edit couldn't be saved.")
        try:
            data = base64.b64decode(str(b.get("data") or ""), validate=True)
        except ValueError:
            return fail("That edit couldn't be saved.")
        folder = core.DATA / "edits"
        folder.mkdir(exist_ok=True)
        if n == 0:
            for old in folder.glob("*.part"):
                if time.time() - old.stat().st_mtime > 3600:
                    old.unlink(missing_ok=True)
        with open(folder / f"{key}.part", "wb" if n == 0 else "ab") as f:
            f.write(data)
        return ok()

    @app.post("/api/edit/save")
    def d_edit_save():
        from PIL import Image
        b = body()
        key = str(b.get("key") or "")
        tmp = core.DATA / "edits" / f"{key}.part"
        if not re.fullmatch(r"[a-z0-9]{6,20}", key) or not tmp.is_file():
            return fail("That edit couldn't be saved.")
        try:
            src = path_of(str(b.get("id")))
            if tmp.stat().st_size != int(b.get("size") or 0):
                return fail("Part of the photo was lost. Please try again.")
            try:
                with Image.open(tmp) as im:
                    good = im.format == "JPEG"
                    im.verify()
            except Exception:
                good = False
            if not good:
                return fail("That edit couldn't be saved.")
            out = free_name(src.parent, f"{src.stem} (edited)", ".jpg")
            shutil.move(tmp, out)
        finally:
            tmp.unlink(missing_ok=True)
        hid = uuid.uuid4().hex[:12]
        add_history(hid, f"{b.get('title') or 'Photo'} (edited)", "Edited", out, "photo")
        return jsonify(ok=True, id=hid)

    # ---- viewer extras
    @app.post("/api/copy-to")
    def d_copy_to():
        b = body()
        folder = Path(str(b.get("folder") or ""))
        if not folder.is_absolute() or not folder.is_dir():
            return fail("That folder isn't there any more.")
        files = [path_of(str(i)) for i in (b.get("ids") or [])[:500]]
        for f in files:
            shutil.copy2(f, free_name(folder, f.stem, f.suffix))
        return jsonify(ok=True, copied=len(files))

    @app.post("/api/wallpaper/<hid>")
    def d_wallpaper(hid):
        from PIL import Image, ImageOps
        src = path_of(hid)
        if kind_of(src) != "photo":
            return fail("Only photos can be a desktop background.")
        # Windows keeps pointing at the file, so it gets its own copy.
        out = core.DATA / "wallpaper.jpg"
        with Image.open(src) as im:
            ImageOps.exif_transpose(im).convert("RGB").save(out, "JPEG", quality=95)
        return ok() if set_wallpaper(out) else fail("Windows didn't accept that picture.")

    @app.get("/api/text/<hid>")
    def d_text(hid):
        src = path_of(hid)
        if kind_of(src) != "photo":
            return fail("Only photos can be read.")
        try:
            return jsonify(text=read_text(src))
        except ValueError as e:
            return fail(str(e))
        except subprocess.TimeoutExpired:
            return fail("Reading this photo took too long.")

    @app.post("/api/prints")
    def d_prints():
        out = {}
        for i in (body().get("ids") or [])[:400]:
            try:
                out[str(i)] = fingerprint(path_of(str(i)))
            except Exception:
                pass
        return jsonify(prints=out)

    @app.post("/api/cache/clear")
    def d_cache_clear():
        freed = 0
        for f in cache_files():
            try:
                size = f.stat().st_size
                f.unlink()
                freed += size
            except OSError:
                pass
        return jsonify(ok=True, freed=freed)

    # ---- library
    @app.get("/api/history")
    def d_history():
        return jsonify([{**e, "file": e.get("path", ""), "exists": Path(e.get("path") or "?").exists()} for e in core.history()])

    @app.delete("/api/history/<hid>")
    def d_delete(hid):
        e = next((x for x in core.history() if x.get("id") == hid), None)
        if e and Path(e["path"]).exists():
            recycle(Path(e["path"]))
        with file_lock:
            store("history.json", [x for x in core.history() if x.get("id") != hid])
        return ok()

    @app.delete("/api/history")
    def d_clear():
        with file_lock:
            store("history.json", [x for x in core.history() if x.get("vault")])   # hidden files would be lost for good
        return ok()

    app.get("/api/media/list")(lambda: jsonify(scan_folder()))
    app.get("/api/media/all", endpoint="m_all")(lambda: jsonify([]))
    app.get("/api/media/permission", endpoint="m_perm")(lambda: jsonify(state="full"))
    app.get("/api/media/trashed", endpoint="m_trashed")(lambda: jsonify([]))

    @app.post("/api/media/trash")
    def d_trash():
        for hid in body().get("ids") or []:
            recycle(path_of(hid))
        return jsonify(ok=True, done=True)

    @app.post("/api/media/vault")
    def d_media_vault():
        for hid in body().get("ids") or []:
            p = path_of(hid)
            new = uuid.uuid4().hex[:12]
            add_history(new, p.stem, "Orbit", p, "photo" if kind_of(p) == "photo" else "best")
            move_vault(new, True)
        return jsonify(ok=True, done=True)

    def move_vault(hid, hide):
        p = path_of(hid)
        folder = core.DATA / "vault" if hide else core.save_dir()
        folder.mkdir(parents=True, exist_ok=True)
        target = folder / p.name
        if target.exists() and target != p:
            target = folder / f"{p.stem} {hid[:4]}{p.suffix}"
        shutil.move(str(p), str(target))
        with file_lock:
            store("history.json", [{**x, "path": str(target), "vault": hide} if x.get("id") == hid else x for x in core.history()])
            if hide:      # its name and picture also leave the Updates list, the finished downloads and Windows' own list
                store("notices.json", [n for n in load("notices.json", []) if n["id"] != hid])
        if hide:
            if core.jobs.get(hid, {}).get("state") == "done":
                core.jobs.pop(hid, None)
            if sys.platform == "win32" and core.settings().get("notify", True):
                ps(UNTOAST, hid[:60])
        if hid in core.jobs:
            core.jobs[hid]["path"] = str(target)

    @app.post("/api/vault/<any(hide, restore):action>/<hid>")
    def d_vault(action, hid):
        move_vault(hid, action == "hide")
        return ok()

    @app.get("/api/vault/pin/status")
    def d_pin_status():
        v = load("vault.json", {})
        return jsonify(hasPin=bool(v.get("hash")), wait=max(0, int(v.get("until", 0) - time.time())), auth=False)

    @app.post("/api/vault/pin/set")
    def d_pin_set():
        pin = str(body().get("pin") or "")
        if load("vault.json", {}).get("hash"):
            return fail("The vault already has a PIN.")
        if not re.fullmatch(r"\d{4}", pin):
            return fail("Use 4 digits.")
        salt = secrets.token_hex(16)
        store("vault.json", {"salt": salt, "hash": pin_hash(pin, salt), "bad": 0})
        return ok()

    @app.post("/api/vault/pin/verify")
    def d_pin_verify():
        v = load("vault.json", {})
        if v.get("until", 0) > time.time():
            return jsonify(ok=False, wait=int(v["until"] - time.time()) + 1)
        good = bool(v.get("hash")) and secrets.compare_digest(pin_hash(str(body().get("pin") or ""), v["salt"]), v["hash"])
        v["bad"] = 0 if good else v.get("bad", 0) + 1
        v["until"] = time.time() + 30 * (v["bad"] - 4) if v["bad"] >= 5 else 0
        store("vault.json", v)
        return jsonify(ok=good, wait=max(0, int(v["until"] - time.time())))

    @app.get("/api/thumb/<hid>")
    def d_thumb(hid):
        t = thumb_file(hid, path_of(hid), request.args.get("s", 384, int))
        return send_file(t, max_age=604800) if t else abort(404)

    @app.get("/api/stream/<hid>")
    def d_stream(hid):
        return send_file(path_of(hid), conditional=True)

    @app.post("/api/open/<hid>")
    def d_open(hid):
        os.startfile(str(path_of(hid)))
        return ok()

    @app.post("/api/reveal/<hid>")
    def d_reveal(hid):
        core.explorer_select(path_of(hid))
        return ok()

    @app.post("/api/share/<hid>")
    def d_share(hid):
        copy_files([path_of(hid)])
        return ok()

    @app.post("/api/share-many")
    def d_share_many():
        copy_files([path_of(i) for i in body().get("ids") or []])
        return ok()

    app.get("/api/apps", endpoint="m_apps")(lambda: jsonify({}))
    app.get("/api/smart", endpoint="m_smart")(lambda: jsonify(items={}, done=0, total=0, running=False))
    app.get("/api/accounts", endpoint="m_accounts")(lambda: jsonify(sites=[]))
    app.get("/api/ai/status", endpoint="m_ai")(lambda: jsonify(hasKey=False, ownKey=False, shared=False, model=""))

    @app.get("/api/albums")
    def d_albums():
        return jsonify(albums=load("albums.json", []))

    @app.post("/api/albums")
    def d_albums_save():
        store("albums.json", body().get("albums") or [])
        return ok()

    @app.get("/api/storage")
    def d_storage():
        folder = core.save_dir()
        while not folder.exists():
            folder = folder.parent
        use = shutil.disk_usage(folder)
        mine = sum(e.get("size") or 0 for e in core.history()) + sum(r[3] for r in scan_folder())
        return jsonify(total=use.total, free=use.free, orbit=mine, cache=sum(f.stat().st_size for f in cache_files()))

    # ---- notices
    @app.get("/api/notices")
    def d_notices():
        return jsonify(items=load("notices.json", []), enabled=core.settings().get("notify", True))

    @app.post("/api/notices/<any(read, clear, remove, settings):what>")
    def d_notices_do(what):
        n = load("notices.json", [])
        if what == "read":
            store("notices.json", [{**x, "read": True} for x in n])
        elif what == "clear":
            store("notices.json", [])
        elif what == "remove":
            b = body()
            store("notices.json", [x for x in n if not (x["id"] == b.get("id") and x["t"] == b.get("t"))])
        else:
            s = core.settings()
            s["notify"] = not s.get("notify", True)
            core._write(core.SETTINGS_FILE, s)
        return ok()

    # ---- search, playlists, clipboard
    @app.post("/api/search")
    def d_search():
        q = str(body().get("query") or "").strip()[:200]
        if not q:
            return jsonify(results=[])
        try:
            with yt_dlp.YoutubeDL({"quiet": True, "no_warnings": True, "extract_flat": True, "socket_timeout": 15}) as y:
                found = y.extract_info(f"ytsearch10:{q}", download=False).get("entries") or []
        except Exception as e:
            return fail(friendly(e), 502)
        out = []
        for v in found:
            if v and v.get("id"):
                s = int(v.get("duration") or 0)
                out.append({"title": v.get("title") or "Video", "uploader": v.get("channel") or v.get("uploader") or "", "duration": (f"{s // 3600}:{s % 3600 // 60:02d}:{s % 60:02d}" if s >= 3600 else f"{s // 60}:{s % 60:02d}") if s else "",
                            "url": f"https://www.youtube.com/watch?v={v['id']}", "thumb": f"https://i.ytimg.com/vi/{v['id']}/hqdefault.jpg"})
        return jsonify(results=out)

    @app.post("/api/playlist")
    def d_playlist():
        try:
            with yt_dlp.YoutubeDL({"quiet": True, "no_warnings": True, "extract_flat": True, "playlistend": 200, "socket_timeout": 20}) as y:
                d = y.extract_info(str(body().get("url") or ""), download=False)
        except Exception as e:
            return fail(friendly(e), 502)
        items = [{"url": e.get("webpage_url") or e.get("url"), "title": e.get("title") or f"Item {i + 1}", "duration": e.get("duration") or 0, "thumb": e.get("thumbnail") or ((e.get("thumbnails") or [{}])[-1].get("url") or "")}
                 for i, e in enumerate(d.get("entries") or []) if e and str(e.get("webpage_url") or e.get("url") or "").startswith("http")]
        return jsonify(title=d.get("title") or "", site=d.get("extractor_key") or "", items=items)

    @app.post("/api/copy")
    def d_copy():
        ps("Set-Clipboard -Value $env:ORBIT_0", str(body().get("text") or "")[:4000])
        return ok()

    def warm_up():
        try:
            register_app_name()
        except OSError:
            pass
        restore()
        # Older entries don't have a length or size stored yet.
        for e in core.history():
            p = Path(e.get("path") or "?")
            if "dur" not in e and e.get("quality") not in ("photo", "image") and p.exists():
                got = {"dur": 0, **probe(p)}
                with file_lock:
                    store("history.json", [{**x, **got} if x.get("id") == e.get("id") else x for x in core.history()])
    threading.Thread(target=warm_up, daemon=True).start()
