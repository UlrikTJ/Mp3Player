import asyncio
import base64
import json
import os
import sys
import tempfile
import unittest
from datetime import datetime
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import main
import ytdlp_updater as updater


class TestUpdater(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.good = {None: 3}
        self.release = ("2030.1.2", 100)
        patches = [
            mock.patch.object(updater, "FOLDER", temp.name),
            mock.patch.object(updater, "installed_version", lambda: "2026.12.12"),
            mock.patch.object(updater, "latest_release", lambda: self.release),
            mock.patch.object(updater, "_install", self.install),
            mock.patch.object(updater, "count_downloads", lambda folder: self.good.get(folder and self.version_in(folder), 3)),
        ]
        for patch in patches:
            patch.start()
            self.addCleanup(patch.stop)

    def install(self, version, folder):
        os.makedirs(os.path.join(folder, "yt_dlp"))
        with open(os.path.join(folder, "yt_dlp", "__init__.py"), "w") as f:
            f.write(version)

    def version_in(self, folder):
        with open(os.path.join(folder, "yt_dlp", "__init__.py")) as f:
            return f.read()

    def folders(self):
        return sorted(n for n in os.listdir(updater.FOLDER) if os.path.isdir(os.path.join(updater.FOLDER, n)))

    def test_a_version_that_works_is_used_and_can_be_taken_back(self):
        self.assertEqual(updater.active_version(), "2026.12.12")
        self.assertEqual(updater.update(), "2030.1.2")
        self.assertEqual(self.version_in(updater.active_folder()), "2030.1.2")
        self.assertIsNone(updater.update(), "nothing newer")
        self.assertEqual(updater.rollback(), "2026.12.12")
        self.assertIsNone(updater.update(), "the user did not want this one")

    def test_only_the_version_before_is_kept(self):
        for version in ("2030.1.2", "2030.2.3", "2030.10.1"):
            self.release = (version, 100)
            self.assertEqual(updater.update(), version)
        self.assertEqual(self.folders(), ["2030.10.1", "2030.2.3"])
        self.assertEqual(updater.rollback(), "2030.2.3")

    def test_a_version_that_does_not_work_better_is_left_out(self):
        for new, old in ((2, 3), (1, 0), (0, 0)):
            self.good = {"2030.1.2": new, None: old}
            self.assertIsNone(updater.update(), (new, old))
            self.assertEqual((updater.active_version(), self.folders()), ("2026.12.12", []))
        self.good = {"2030.1.2": 2, None: 0}
        self.assertEqual(updater.update(), "2030.1.2", "better than one that no longer works at all")

    def test_new_old_and_strange_versions_wait(self):
        for release in (("2030.1.2", 3), ("2026.12.12", 999), ("2025.1.1", 999), ("../../evil", 999), ("2030.1.2.dev0", 999)):
            self.release = release
            self.assertIsNone(updater.update(), release)
        self.assertEqual(self.folders(), [])

    def test_a_missing_folder_or_damaged_state_falls_back(self):
        updater.update()
        __import__("shutil").rmtree(updater.active_folder())
        self.assertEqual(updater.active_version(), "2026.12.12")
        with open(os.path.join(updater.FOLDER, "state.json"), "w") as f:
            f.write("{broken")
        self.assertEqual(updater.active_version(), "2026.12.12")

    def test_a_version_that_cannot_be_loaded_is_not_used_again(self):
        updater.update()
        with open(os.path.join(updater.active_folder(), "yt_dlp", "__init__.py"), "w") as f:
            f.write("raise RuntimeError('broken')")
        loaded = {name: sys.modules.pop(name) for name in list(sys.modules) if name.split(".")[0] == "yt_dlp"}
        path = list(sys.path)
        try:
            updater.activate()
            self.assertEqual(sys.path, path)
        finally:
            sys.modules.update(loaded)
        self.assertEqual(updater.active_version(), "2026.12.12")
        self.assertIsNone(updater.update())

    def test_the_server_restarts_only_at_night_after_an_update_and_when_idle(self):
        class Stop(BaseException):
            pass
        times = iter([datetime(2030, 1, 5, 12)] * 4 + [datetime(2030, 1, 5, 4)] * 40)
        idle, events = iter([False, False, True]), []

        def is_idle():
            events.append("asked")
            return next(idle)

        def restart():
            raise Stop

        with mock.patch.object(updater.os, "name", "posix"), self.assertRaises(Stop):
            updater.run_nightly("2026.12.12", is_idle, restart, sleep=lambda s: None, now=lambda: next(times))
        self.assertEqual(len(events), 3)
        self.assertLess(len(list(times)), 40, "nothing happened during the day")


class TestPassword(unittest.TestCase):
    def ask(self, password, header=None):
        """The status the server answers with, and whether the request got through."""
        passed, sent = [], []

        async def app(scope, receive, send):
            passed.append(main.Gatekeeper.active)

        async def send(message):
            sent.append(message)

        headers = [(b"authorization", header)] if header else []
        asyncio.run(main.Gatekeeper(app, password)({"type": "http", "headers": headers}, None, send))
        self.assertEqual(main.Gatekeeper.active, 0)
        return (sent[0]["status"] if sent else None), bool(passed and passed[0] == 1)

    def basic(self, text):
        return b"Basic " + base64.b64encode(text.encode())

    def test_only_the_right_password_gets_through(self):
        self.assertEqual(self.ask(None), (None, True))
        self.assertEqual(self.ask("sæsom:1"), (401, False))
        self.assertEqual(self.ask("sæsom:1", self.basic("app:sæsom:1")), (None, True))
        for wrong in (self.basic("app:"), self.basic("app:other"), self.basic("sæsom:1"), b"Basic ???", b"Basic", b"Bearer s", b"\xff\xfe x"):
            self.assertEqual(self.ask("sæsom:1", wrong), (401, False), wrong)

    def test_an_empty_password_file_does_not_open_the_server(self):
        with tempfile.TemporaryDirectory() as folder, mock.patch.object(main, "__file__", os.path.join(folder, "main.py")), \
                mock.patch.dict(os.environ, {"MP3PLAYER_PASSWORD": ""}):
            self.assertIsNone(main.read_password())
            path = os.path.join(folder, "password.txt")
            for text, expected in (("secret\n", "secret"), ("  \n", None)):
                with open(path, "w") as f:
                    f.write(text)
                if expected:
                    self.assertEqual(main.read_password(), expected)
                else:
                    self.assertRaises(RuntimeError, main.read_password)


if __name__ == "__main__":
    unittest.main()
