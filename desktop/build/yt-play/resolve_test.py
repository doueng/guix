#!/usr/bin/env python3
"""Offline unit tests for desktop/lib/yt_resolve.py."""

import json
import os
import socket
import sys
import tempfile
import threading
import time
import unittest
from unittest import mock

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "../../.."))
sys.path.insert(0, os.path.join(ROOT, "desktop/lib"))

import yt_resolve


class YtResolveTest(unittest.TestCase):
    def test_format_string_matches_yt_play(self):
        self.assertEqual(
            yt_resolve.format_string(1440),
            "bestvideo[vcodec^=vp9][height<=1440][dynamic_range!=HDR]+bestaudio[acodec^=opus]"
            "/bestvideo[vcodec^=avc1][height<=1080]+bestaudio/best[vcodec!^=av01]",
        )
        self.assertIn("height<=720", yt_resolve.format_string(720))
        self.assertIn("protocol*=m3u8", yt_resolve.hls_format_string(1440))

    def test_build_edl(self):
        self.assertIsNone(yt_resolve.build_edl([]))
        self.assertEqual(yt_resolve.build_edl(["https://v.example/a"]), "https://v.example/a")
        v = "https://v.example/video"
        a = "https://a.example/audio"
        self.assertEqual(
            yt_resolve.build_edl([v, a]),
            f"edl://!new_stream;!no_clip;!no_chapters;%{len(v)}%{v};!new_stream;!no_clip;!no_chapters;%{len(a)}%{a}",
        )

    def test_placeholder_title(self):
        self.assertTrue(yt_resolve.placeholder_title(""))
        self.assertTrue(yt_resolve.placeholder_title("youtube video #aqz-KE-bpKQ"))
        self.assertFalse(yt_resolve.placeholder_title("Big Buck Bunny"))

    def test_extract_entry(self):
        info = {
            "title": "youtube video #aqz-KE-bpKQ",
            "format_id": "308+251",
            "requested_formats": [
                {"url": "https://v.example/1", "http_headers": {"User-Agent": "UA/1"}},
                {"url": "https://a.example/2", "http_headers": {"User-Agent": "UA/1"}},
            ],
        }
        e = yt_resolve.extract_entry(info, fallback_title="Real Title")
        self.assertEqual(e["title"], "Real Title")
        self.assertEqual(e["user_agent"], "UA/1")
        self.assertEqual(e["probe_url"], "https://a.example/2")
        self.assertTrue(e["stream_url"].startswith("edl://"))

    def test_resolver_cache_and_fallback_on_403(self):
        with tempfile.TemporaryDirectory() as tmp:
            resolved_path = os.path.join(tmp, "resolved.json")
            r = yt_resolve.Resolver(resolved_path)
            r._patched = True
            r._visitor_data = "CgtTEST"
            r._visitor_at = time.time()

            fast_info = {
                "title": "youtube video #dQw4w9WgXcQ",
                "format_id": "271+251",
                "requested_formats": [
                    {"url": "https://blocked.example/v", "http_headers": {"User-Agent": "UA"}},
                    {"url": "https://blocked.example/a", "http_headers": {"User-Agent": "UA"}},
                ],
            }
            fallback_info = {
                "title": "Never Gonna Give You Up",
                "format_id": "270+234",
                "requested_formats": [
                    {"url": "https://ok.example/v.m3u8", "http_headers": {"User-Agent": "UA"}},
                    {"url": "https://ok.example/a.m3u8", "http_headers": {"User-Agent": "UA"}},
                ],
            }
            fake_fast = mock.Mock()
            fake_fast.extract_info.return_value = fast_info
            fake_fb = mock.Mock()
            fake_fb.extract_info.return_value = fallback_info

            with (
                mock.patch.object(r, "_fast_ydl", return_value=fake_fast),
                mock.patch.object(r, "_fallback_ydl", return_value=fake_fb),
                mock.patch.object(yt_resolve, "probe_playable", return_value=False),
                mock.patch.object(yt_resolve, "fetch_oembed_title", return_value="Fallback Title"),
            ):
                res = r.resolve("https://www.youtube.com/watch?v=dQw4w9WgXcQ", 1440)
                self.assertTrue(res["ok"])
                self.assertEqual(res["path"], "fallback")
                self.assertEqual(res["title"], "Never Gonna Give You Up")
                self.assertIn("https://ok.example/v.m3u8", res["stream_url"])

                # Second call hits in-memory cache without re-extracting.
                res2 = r.resolve("https://www.youtube.com/watch?v=dQw4w9WgXcQ", 1440)
                self.assertTrue(res2["cached"])
                self.assertEqual(fake_fb.extract_info.call_count, 1)

                # resolved.json was written atomically for hook.lua.
                with open(resolved_path, encoding="utf-8") as f:
                    on_disk = json.load(f)
                self.assertIn("https://www.youtube.com/watch?v=dQw4w9WgXcQ", on_disk)
                self.assertEqual(on_disk["https://www.youtube.com/watch?v=dQw4w9WgXcQ"]["title"], "Never Gonna Give You Up")
            r.close()


if __name__ == "__main__":
    unittest.main()
