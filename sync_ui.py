"""Copies the shared page from the Android app into static/ and adds the Windows layer. Run by build.bat; run it after UI edits.

The one place to edit screens is android/app/src/main/assets/desktop; Windows-only parts are in windows/.
"""
import shutil
from pathlib import Path

ROOT = Path(__file__).parent
SRC, OUT = ROOT / "android/app/src/main/assets", ROOT / "static"

for name in ("app.js", "app.css", "smart.js", "editor.js", "extras.js", "video.svg"):
    shutil.copy2(SRC / "desktop" / name, OUT / "desktop" / name)
for name in ("win.js", "win.css"):
    shutil.copy2(ROOT / "windows" / name, OUT / "desktop" / name)
for icon in (SRC / "icons").glob("*.svg"):
    shutil.copy2(icon, OUT / "icons" / icon.name)
html = (SRC / "desktop/index.html").read_text("utf-8")
css, js = '<link rel="stylesheet" href="/desktop/app.css">', '<script src="/desktop/smart.js"></script>'
assert html.count(css) == 1 and html.count(js) == 1
html = html.replace(css, css + '\n<link rel="stylesheet" href="/desktop/win.css">').replace(js, '<script src="/desktop/win.js"></script>\n' + js)
(OUT / "desktop/index.html").write_text(html, "utf-8", newline="\n")
print("Shared page copied to static/desktop")
