"""Runs the Windows page in a normal browser against a throwaway library: python tests/ui_server.py <folder> (files go in <folder>/saved)."""
import json, os, sys
from pathlib import Path

T = Path(sys.argv[1])
os.environ.update(ORBIT_DESKTOP="1", LOCALAPPDATA=str(T / "data"))
(T / "data/Orbit").mkdir(parents=True, exist_ok=True)
(T / "data/Orbit/settings.json").write_text(json.dumps({"save_dir": str(T / "saved"), "notify": False}))
sys.path.insert(0, str(Path(__file__).parent.parent))
import app as core, desktop_api as D  # noqa: E402

D.set_wallpaper = lambda p: True      # a test never touches the real desktop background, clipboard or notifications
D.ps = lambda *a: None
core.app.run("127.0.0.1", 4377, threaded=True)
