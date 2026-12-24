"""Keeps yt-dlp up to date. YouTube changes often, and an old yt-dlp then fails to download more and more songs.

A new version goes into a folder of its own (ytdlp/<version>), so the installed one is never touched. It is only used
after it has downloaded a few songs at least as well as the version in use. By hand:

    python ytdlp_updater.py             look for a new version now
    python ytdlp_updater.py rollback    go back to the version before, and never install the current one again
"""
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import urllib.request
from datetime import datetime, timezone
from importlib import metadata

FOLDER = os.path.join(os.path.dirname(os.path.abspath(__file__)), "ytdlp")
TEST_VIDEOS = ("dQw4w9WgXcQ", "kJQP7kiw5Fk", "9bZkp7q19f0")
REMOTE_COMPONENTS = "ejs:github"
NIGHT_HOURS = range(3, 6)
MIN_AGE_HOURS = 24  # leaves time for a broken release to be withdrawn

_update_lock = threading.Lock()


def _key(version):
    return tuple(int(n) for n in re.findall(r"\d+", version or ""))


def _state():
    try:
        with open(os.path.join(FOLDER, "state.json"), encoding="utf-8") as f:
            return json.load(f)
    except (OSError, ValueError):
        return {}


def _save(state):
    os.makedirs(FOLDER, exist_ok=True)
    path = os.path.join(FOLDER, "state.json")
    with open(path + ".new", "w", encoding="utf-8") as f:
        json.dump(state, f, indent=2)
    os.replace(path + ".new", path)


def _log(message):
    print(f"[yt-dlp] {message}", flush=True)
    os.makedirs(FOLDER, exist_ok=True)
    with open(os.path.join(FOLDER, "updates.log"), "a", encoding="utf-8") as f:
        f.write(f"{datetime.now():%Y-%m-%d %H:%M} {message}\n")


def installed_version():
    """The version in the Python environment, whichever one is in use."""
    paths = [p for p in sys.path if not os.path.abspath(p or ".").startswith(FOLDER)]
    return next((d.version for d in metadata.distributions(name="yt-dlp", path=paths)), "")


def active_folder():
    """The folder of the downloaded version to use, or None for the one in the Python environment."""
    version = _state().get("current")
    if not version or _key(version) <= _key(installed_version()):
        return None
    folder = os.path.join(FOLDER, version)
    return folder if os.path.isfile(os.path.join(folder, "yt_dlp", "__init__.py")) else None


def active_version():
    folder = active_folder()
    return os.path.basename(folder) if folder else installed_version()


def activate():
    """Call before the first `import yt_dlp`. A version that cannot even be loaded is left out."""
    folder = active_folder()
    if not folder:
        return
    sys.path.insert(0, folder)
    try:
        import yt_dlp  # noqa: F401
    except Exception as e:
        sys.path.remove(folder)
        for name in [m for m in sys.modules if m.split(".")[0] == "yt_dlp"]:
            del sys.modules[name]
        _log(f"{os.path.basename(folder)} cannot be loaded: {e}")
        rollback()  # otherwise the server would restart for it again and again
        activate()


def _environment(folder):
    env = dict(os.environ)
    env.pop("PYTHONPATH", None)
    if folder:
        env["PYTHONPATH"] = folder
    return env


def command(folder=None):
    """How to start yt-dlp as a program of its own, and the environment it needs."""
    return [sys.executable, "-m", "yt_dlp", "--remote-components", REMOTE_COMPONENTS], _environment(folder or active_folder())


def count_downloads(folder):
    """How many of the test songs a version can download."""
    base = [sys.executable, "-m", "yt_dlp", "--remote-components", REMOTE_COMPONENTS]
    good = 0
    for video in TEST_VIDEOS:
        with tempfile.TemporaryDirectory(prefix="ytdlp-test-") as temp:
            try:
                subprocess.run(
                    [*base, "-f", "bestaudio/best", "--quiet", "--no-warnings", "--no-playlist", "--socket-timeout", "15",
                     "-o", os.path.join(temp, "song.%(ext)s"), f"https://www.youtube.com/watch?v={video}"],
                    env=_environment(folder), stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=180
                )
            except subprocess.TimeoutExpired:
                continue
            good += any(f.startswith("song.") and not f.endswith(".part") and os.path.getsize(os.path.join(temp, f)) > 100_000
                        for f in os.listdir(temp))
    return good


def latest_release():
    """The newest stable version on PyPI and its age in hours."""
    with urllib.request.urlopen("https://pypi.org/pypi/yt-dlp/json", timeout=30) as response:
        release = json.load(response)
    uploaded = min(datetime.fromisoformat(f["upload_time_iso_8601"].replace("Z", "+00:00")) for f in release["urls"])
    return release["info"]["version"], (datetime.now(timezone.utc) - uploaded).total_seconds() / 3600


def _install(version, folder):
    subprocess.run(
        [sys.executable, "-m", "pip", "install", "--quiet", "--disable-pip-version-check", "--no-deps", "--only-binary", ":all:",
         "--target", folder, f"yt-dlp=={version}"],
        check=True, timeout=300, capture_output=True, text=True
    )


def update():
    """Installs and tests a new version. Returns the version if it was taken into use."""
    with _update_lock:
        version, age = latest_release()
        state = _state()
        before = active_version()
        if not re.fullmatch(r"\d+(\.\d+)+", version) or _key(version) <= _key(before) or version in state.get("blocked", []):
            return None
        if age < MIN_AGE_HOURS:
            _log(f"{version} is only {age:.0f} hours old, waiting")
            return None

        os.makedirs(FOLDER, exist_ok=True)
        temp = tempfile.mkdtemp(prefix="new-", dir=FOLDER)
        try:
            _install(version, temp)
            old_folder = active_folder()
            new, old = count_downloads(temp), count_downloads(old_folder)
            if new < 2 or new < old:
                _log(f"{version} downloaded {new} of {len(TEST_VIDEOS)} test songs and {before} {old}, so {before} stays")
                return None
            folder = os.path.join(FOLDER, version)
            shutil.rmtree(folder, ignore_errors=True)
            os.rename(temp, folder)
        except subprocess.CalledProcessError as e:
            _log(f"{version} could not be installed: {(e.stderr or '').strip()[-300:]}")
            return None
        finally:
            shutil.rmtree(temp, ignore_errors=True)

        previous = os.path.basename(old_folder) if old_folder else None
        _save({**state, "current": version, "previous": previous})
        for name in os.listdir(FOLDER):  # keep only the version before, for going back
            if re.fullmatch(r"\d+(\.\d+)+", name) and name not in (version, previous):
                shutil.rmtree(os.path.join(FOLDER, name), ignore_errors=True)
        _log(f"{version} replaces {before}: {new} of {len(TEST_VIDEOS)} test songs, the old one {old}")
        return version


def rollback():
    state = _state()
    current = active_folder()
    if not current:
        return None
    version = os.path.basename(current)
    _save({**state, "current": state.get("previous"), "previous": None, "blocked": [*state.get("blocked", []), version]})
    _log(f"Went back from {version} to {active_version()}")
    return active_version()


def _restart():
    """Starts this process again from the beginning. It keeps its process id, so systemd does not notice."""
    sys.stdout.flush()
    sys.stderr.flush()
    os.execv(sys.executable, [sys.executable, *sys.orig_argv[1:]])


def run_nightly(loaded_version, is_idle, restart=_restart, sleep=time.sleep, now=datetime.now):
    """Looks for a new version every night. Restarts the server when another one is to be used and nobody is busy."""
    checked_on = None
    while True:
        sleep(60)
        try:
            if now().hour in NIGHT_HOURS and checked_on != now().date():
                checked_on = now().date()
                update()
            if os.name == "posix" and _key(active_version()) != _key(loaded_version) and is_idle():
                _log(f"Restarting the server to use {active_version()}")
                restart()
        except Exception as e:
            _log(f"Looking for an update failed: {e}")


def start(loaded_version, is_idle):
    if os.environ.get("YTDLP_AUTO_UPDATE", "on").lower() in ("off", "0", "no", "false"):
        return
    threading.Thread(target=run_nightly, args=(loaded_version, is_idle), daemon=True, name="ytdlp-updater").start()


if __name__ == "__main__":
    if sys.argv[1:] == ["rollback"]:
        print(f"In use: {rollback() or active_version()}")
    elif not sys.argv[1:]:
        updated = update()
        print(f"In use: {active_version()}" + (". A running server switches by itself within a minute, once it is idle." if updated else ", nothing to change"))
    else:
        sys.exit(__doc__)
