import io
import os
import sys
import unittest
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from fastapi import HTTPException
from pydantic import ValidationError

import main


def lrclib_response(data):
    import json
    return io.BytesIO(json.dumps(data).encode())


class TestInputValidation(unittest.TestCase):

    def test_video_ids(self):
        self.assertEqual(main.StreamRequest(video_id="dQw4w9WgXcQ").video_id, "dQw4w9WgXcQ")
        for bad in ("", "short", "dQw4w9WgXcQ&list=x", "--exec=rm -rf"):
            with self.assertRaises(ValidationError, msg=bad):
                main.DownloadRequest(video_id=bad)

    def test_long_spotify_playlists_report_the_songs_that_are_missing(self):
        import json

        def pages(listed, page):
            state = {"props": {"pageProps": {"state": {"data": {"entity": {
                "name": "Mix", "trackList": [{"title": f"Song {i}", "subtitle": "A"} for i in range(listed)]}}}}}}
            embed = f'<script id="__NEXT_DATA__" type="application/json">{json.dumps(state)}</script>'

            def open_url(request, timeout):
                if "/embed/" in request.full_url:
                    return io.BytesIO(embed.encode())
                if page is None:
                    raise OSError("offline")
                return io.BytesIO(page.encode())
            return mock.patch.object(main.urllib.request, "urlopen", side_effect=open_url)

        request = main.ImportPlaylistUrlRequest(url="https://open.spotify.com/playlist/abc123")
        with pages(100, '<meta name="music:song_count" content="322"/>'):
            result = main.import_playlist_from_url(request)
            self.assertEqual((result.track_count, result.total_count), (100, 322))
        with pages(100, None):
            self.assertIsNone(main.import_playlist_from_url(request).total_count)
        with pages(12, None) as urlopen:
            self.assertEqual(main.import_playlist_from_url(request).total_count, 12)
            self.assertEqual(urlopen.call_count, 1, "a short list is complete")

    def test_playlist_import_only_opens_known_sites(self):
        urls = [
            "http://127.0.0.1:8000/?list=PL1234567890",
            "http://169.254.169.254/latest?x=spotify.com/playlist/abc",
            "https://youtube.com.evil.example/playlist?list=PL1234567890",
        ]
        with mock.patch.object(main.urllib.request, "urlopen") as urlopen, \
                mock.patch.object(main.yt_dlp, "YoutubeDL") as ydl:
            for url in urls:
                with self.assertRaises(HTTPException) as error:
                    main.import_playlist_from_url(main.ImportPlaylistUrlRequest(url=url))
                self.assertEqual(error.exception.status_code, 400, url)
            urlopen.assert_not_called()
            ydl.assert_not_called()

    def test_redirects_to_internal_addresses_are_blocked(self):
        handler = main._SafeRedirectHandler()
        request = main.urllib.request.Request("https://i.ytimg.com/a.jpg")
        with self.assertRaises(ValueError):
            handler.redirect_request(request, None, 302, "", {}, "http://127.0.0.1/secret")

    def test_music_video_titles(self):
        self.assertTrue(main.is_music_video_title("Artist - Song (Official Video)"))
        self.assertTrue(main.is_music_video_title("Artist 'Song' M/V"))
        self.assertFalse(main.is_music_video_title("Kumva"))


class TestLyrics(unittest.TestCase):

    def test_repeated_lines_and_fractions(self):
        lrc = "[ar:Someone]\n[00:10.5][01:20.25]Again\n[00:12.123]Once"
        with mock.patch.object(main.urllib.request, "urlopen", return_value=lrclib_response({"syncedLyrics": lrc})):
            result = main.get_lyrics("Song", "Artist", None, None)
        self.assertEqual([(l.time_ms, l.text) for l in result.lines],
                         [(10500, "Again"), (12123, "Once"), (80250, "Again")])

    def test_search_skips_other_versions(self):
        items = [
            {"duration": 300, "syncedLyrics": "[00:01.00]Live version"},
            {"duration": 201, "syncedLyrics": "[00:01.00]Studio version"},
        ]
        with mock.patch.object(main.urllib.request, "urlopen", side_effect=[OSError("404"), lrclib_response(items)]):
            result = main.get_lyrics("Song", "Artist", 200, None)
        self.assertEqual(result.lines[0].text, "Studio version")


if __name__ == "__main__":
    unittest.main()
