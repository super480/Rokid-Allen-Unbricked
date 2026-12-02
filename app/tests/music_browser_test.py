"""Stage 2 tests for the gesture record-shelf music browser.

Covers:
- Host stable browsing session & track_key -> raw item contract
- Empty library, single track, duplicate titles in different files/folders
- Locating currently playing track vs fallback to first track
- Start/end clamping, cross-page window & paging queries, rapid back-and-forth
- On-demand cover thumbnail compression + LRU/negative cache, strictly never
  triggering audio preparation, transcoding, full-library scan, or lyrics
- Uninterrupted current playback and continuous play history (next/prev)
- 1:1 math/animation parity between VinylCarouselModel.java and Stage 1 JS
"""
import io
import json
import os
import struct
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer
from pathlib import Path
from unittest import mock

from PIL import Image

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "app" / "host"))

import config as config_module  # noqa: E402
import music as music_module  # noqa: E402
import server as server_module  # noqa: E402
from engine import Engine  # noqa: E402


def _make_jpeg_bytes(width=800, height=600, color=(220, 80, 50)):
    buf = io.BytesIO()
    img = Image.new("RGB", (width, height), color)
    img.save(buf, format="JPEG", quality=92)
    return buf.getvalue()


def _make_png_bytes(width=600, height=600, color=(40, 140, 220, 255)):
    buf = io.BytesIO()
    img = Image.new("RGBA", (width, height), color)
    img.save(buf, format="PNG")
    return buf.getvalue()


def _syncsafe_bytes(value: int) -> bytes:
    return bytes([
        (value >> 21) & 0x7F,
        (value >> 14) & 0x7F,
        (value >> 7) & 0x7F,
        value & 0x7F,
    ])


def _make_mp3_with_apic(jpeg_bytes: bytes, title: str = "", artist: str = "",
                        album: str = "") -> bytes:
    """Minimal valid ID3v2.3 MP3 carrying APIC (and optional TIT2/TPE1/TALB)."""
    frames = bytearray()
    if title:
        body = b"\x03" + title.encode("utf-8")
        frames += b"TIT2" + struct.pack(">I", len(body)) + b"\x00\x00" + body
    if artist:
        body = b"\x03" + artist.encode("utf-8")
        frames += b"TPE1" + struct.pack(">I", len(body)) + b"\x00\x00" + body
    if album:
        body = b"\x03" + album.encode("utf-8")
        frames += b"TALB" + struct.pack(">I", len(body)) + b"\x00\x00" + body
    if jpeg_bytes:
        apic = b"\x00image/jpeg\x00\x03\x00" + jpeg_bytes
        frames += b"APIC" + struct.pack(">I", len(apic)) + b"\x00\x00" + apic
    header = b"ID3\x03\x00\x00" + _syncsafe_bytes(len(frames))
    # Minimal MPEG audio frame sync bytes after ID3 tag
    return header + bytes(frames) + b"\xff\xfb\x90\x00" + b"\x00" * 128


def _make_hires_flac_stub(picture_bytes: bytes = b"") -> bytes:
    """Minimal FLAC header claiming 96kHz/24-bit (needs_transcode == True)."""
    # STREAMINFO (34 bytes): rate=96000, channels=2, bits=24
    packed = (96000 << 44) | ((2 - 1) << 41) | ((24 - 1) << 36) | 1000
    streaminfo = b"\x00" * 10 + packed.to_bytes(8, "big") + b"\x00" * 16
    if picture_bytes:
        si_hdr = bytes([0x00]) + len(streaminfo).to_bytes(3, "big")
        mime = b"image/jpeg"
        pic = (struct.pack(">I", 3)
               + struct.pack(">I", len(mime)) + mime
               + struct.pack(">I", 0)
               + struct.pack(">IIII", 0, 0, 0, 0)
               + struct.pack(">I", len(picture_bytes)) + picture_bytes)
        pic_hdr = bytes([0x86]) + len(pic).to_bytes(3, "big")
        return b"fLaC" + si_hdr + streaminfo + pic_hdr + pic
    si_hdr = bytes([0x80]) + len(streaminfo).to_bytes(3, "big")
    return b"fLaC" + si_hdr + streaminfo


class MusicBrowserApiTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.config = config_module.create_config(self.root / "config.json")
        self.config["_root"] = self.tmp.name
        self.config["roon_bridge_url"] = "http://127.0.0.1:1"
        self.config["audio_runtime"] = str(self.root / "runtime")
        self.engine = Engine(self.config, state_file=str(self.root / "state.json"))
        self.token = self.config["token"]
        handler = server_module.make_handler(self.engine, self.token)
        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), handler)
        self.port = self.httpd.server_address[1]
        self.thread = threading.Thread(
            target=self.httpd.serve_forever,
            kwargs={"poll_interval": 0.02},
            daemon=True,
        )
        self.thread.start()

    def tearDown(self):
        self.httpd.shutdown()
        self.httpd.server_close()
        self.engine.close()
        self.tmp.cleanup()

    def _request(self, method, path, body=None):
        data = None
        headers = {"Authorization": "Bearer " + self.token}
        if body is not None:
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json"
        req = urllib.request.Request(
            "http://127.0.0.1:%d%s" % (self.port, path),
            data=data,
            headers=headers,
            method=method,
        )
        try:
            with urllib.request.urlopen(req, timeout=10) as resp:
                return resp.status, resp.headers, resp.read()
        except urllib.error.HTTPError as err:
            return err.code, err.headers, err.read()

    def get_json(self, path):
        status, _, raw = self._request("GET", path)
        return status, json.loads(raw.decode("utf-8"))

    def post_json(self, path, body):
        status, _, raw = self._request("POST", path, body)
        return status, json.loads(raw.decode("utf-8"))

    def configure_folders(self, folders):
        status, res = self.post_json("/api/music/folders",
                                     {"folders": [str(f) for f in folders]})
        self.assertEqual(status, 200)
        self.assertTrue(res["ok"], res)
        for _ in range(300):
            _, info = self.get_json("/api/music/folders")
            if info["index"]["state"] == "ready":
                return info
            time.sleep(0.01)
        self.fail("index never became ready")

    def test_empty_library_and_single_track_boundaries(self):
        # Empty local library (without built-ins)
        empty_dir = self.root / "empty_music"
        empty_dir.mkdir()
        self.configure_folders([empty_dir])

        status, opened = self.post_json(
            "/api/music/browser/open", {"include_builtin": False})
        self.assertEqual(status, 200)
        self.assertEqual(opened["total"], 0)
        self.assertEqual(opened["current_index"], -1)
        self.assertEqual(opened["initial_index"], -1)
        self.assertFalse(opened["matched_current"])
        self.assertEqual(opened["items"], [])
        self.assertFalse(opened["has_prev"])
        self.assertFalse(opened["has_next"])

        # Moving in an empty session stays safely at -1
        sid = opened["session_id"]
        status, moved = self.post_json(
            "/api/music/browser/move", {"session_id": sid, "delta": 1})
        self.assertEqual(status, 200)
        self.assertEqual(moved["current_index"], -1)
        self.assertEqual(moved["items"], [])

        # Single track library
        single_dir = self.root / "single_music"
        single_dir.mkdir()
        (single_dir / "王菲 - 红豆.mp3").write_bytes(
            _make_mp3_with_apic(b"", title="红豆", artist="王菲"))
        self.configure_folders([single_dir])

        status, single = self.post_json(
            "/api/music/browser/open", {"include_builtin": False})
        self.assertEqual(status, 200)
        self.assertEqual(single["total"], 1)
        self.assertEqual(single["current_index"], 0)
        self.assertEqual(len(single["items"]), 1)
        self.assertEqual(single["items"][0]["name"], "红豆")
        self.assertFalse(single["has_prev"])
        self.assertFalse(single["has_next"])

        sid1 = single["session_id"]
        for delta in (-1, +1, +5, -5):
            st, mv = self.post_json(
                "/api/music/browser/move", {"session_id": sid1, "delta": delta})
            self.assertEqual(st, 200)
            self.assertEqual(mv["current_index"], 0)

    def test_duplicate_titles_different_files_distinct_keys_and_playback(self):
        dir_a = self.root / "album_a"
        dir_b = self.root / "album_b"
        dir_a.mkdir()
        dir_b.mkdir()

        # Identical song name & artist in two different files with distinct covers
        cover_red = _make_jpeg_bytes(600, 600, (230, 30, 30))
        cover_blue = _make_jpeg_bytes(600, 600, (30, 60, 230))
        (dir_a / "周杰伦 - 晴天.mp3").write_bytes(
            _make_mp3_with_apic(cover_red, title="晴天", artist="周杰伦"))
        (dir_b / "周杰伦 - 晴天.mp3").write_bytes(
            _make_mp3_with_apic(cover_blue, title="晴天", artist="周杰伦"))
        self.configure_folders([dir_a, dir_b])

        st, opened = self.post_json(
            "/api/music/browser/open", {"include_builtin": False})
        self.assertEqual(st, 200)
        self.assertEqual(opened["total"], 2)
        items = opened["items"]
        self.assertEqual(items[0]["name"], "晴天")
        self.assertEqual(items[1]["name"], "晴天")
        self.assertNotEqual(items[0]["track_key"], items[1]["track_key"])

        # Each track_key fetches its own distinct compressed cover
        c0_st, c0_hdr, c0_bytes = self._request("GET", items[0]["cover_url"])
        c1_st, c1_hdr, c1_bytes = self._request("GET", items[1]["cover_url"])
        self.assertEqual(c0_st, 200)
        self.assertEqual(c1_st, 200)
        self.assertEqual(c0_hdr["Content-Type"], "image/jpeg")
        img0 = Image.open(io.BytesIO(c0_bytes))
        img1 = Image.open(io.BytesIO(c1_bytes))
        self.assertEqual(img0.size, (256, 256))
        self.assertEqual(img1.size, (256, 256))
        # Red vs Blue dominant channel
        p0 = img0.getpixel((128, 128))
        p1 = img1.getpixel((128, 128))
        self.assertGreater(p0[0], 180)
        self.assertGreater(p1[2], 180)

        # Confirming playback by track_key resolves the exact underlying file
        sid = opened["session_id"]
        st, play1 = self.post_json("/api/music/play", {
            "browser_session_id": sid,
            "track_key": items[1]["track_key"],
        })
        self.assertEqual(st, 200)
        self.assertTrue(play1["ok"], play1)

        # Re-opening browser locates the SECOND "晴天" (index 1), not index 0!
        st, reopened = self.post_json(
            "/api/music/browser/open", {"include_builtin": False})
        self.assertEqual(st, 200)
        self.assertTrue(reopened["matched_current"])
        self.assertEqual(reopened["initial_index"], 1)
        self.assertEqual(reopened["current_index"], 1)

    def test_locate_current_track_and_fallback_to_first(self):
        folder = self.root / "locate_songs"
        folder.mkdir()
        for idx in range(6):
            (folder / ("歌手 - 第%02d首.mp3" % idx)).write_bytes(
                _make_mp3_with_apic(b"", title="第%02d首" % idx, artist="歌手"))
        self.configure_folders([folder])

        # Idle -> starts at index 0
        st, idle_open = self.post_json(
            "/api/music/browser/open", {"include_builtin": False})
        self.assertEqual(st, 200)
        self.assertFalse(idle_open["matched_current"])
        self.assertEqual(idle_open["initial_index"], 0)
        self.assertEqual(idle_open["current_index"], 0)

        # Play track index 4, then open browser -> expands at index 4
        target_key = idle_open["items"][4]["track_key"]
        st, played = self.post_json("/api/music/play", {
            "browser_session_id": idle_open["session_id"],
            "track_key": target_key,
        })
        self.assertTrue(played["ok"])

        st, active_open = self.post_json(
            "/api/music/browser/open", {"include_builtin": False})
        self.assertEqual(st, 200)
        self.assertTrue(active_open["matched_current"])
        self.assertEqual(active_open["initial_index"], 4)
        self.assertEqual(active_open["current_index"], 4)

        # Stop playback -> falls back to index 0
        self.post_json("/api/music/stop", {})
        st, stopped_open = self.post_json(
            "/api/music/browser/open", {"include_builtin": False})
        self.assertFalse(stopped_open["matched_current"])
        self.assertEqual(stopped_open["initial_index"], 0)

    def test_cross_page_windows_boundaries_and_rapid_reverse(self):
        folder = self.root / "large_shelf"
        folder.mkdir()
        for idx in range(25):
            (folder / ("艺术家 - Track_%02d.mp3" % idx)).write_bytes(
                _make_mp3_with_apic(b"", title="Track_%02d" % idx, artist="艺术家"))
        self.configure_folders([folder])

        st, opened = self.post_json(
            "/api/music/browser/open", {"include_builtin": False, "radius": 3})
        self.assertEqual(st, 200)
        sid = opened["session_id"]
        self.assertEqual(opened["total"], 25)
        self.assertEqual([x["index"] for x in opened["items"]], [0, 1, 2, 3])
        self.assertFalse(opened["has_prev"])
        self.assertTrue(opened["has_next"])

        # Left boundary clamp
        st, clamped_low = self.post_json(
            "/api/music/browser/move", {"session_id": sid, "delta": -3, "radius": 3})
        self.assertEqual(clamped_low["current_index"], 0)

        # Cross-page window query at index 14
        st, win14 = self.get_json(
            "/api/music/browser/window?session_id=%s&center=14&radius=3" % sid)
        self.assertEqual(st, 200)
        self.assertEqual([x["index"] for x in win14["items"]],
                         [11, 12, 13, 14, 15, 16, 17])
        self.assertTrue(win14["has_prev"])
        self.assertTrue(win14["has_next"])

        # Sequential paging covers all 25 items in deterministic order
        seen_keys = []
        for off in (0, 10, 20):
            st, page = self.get_json(
                "/api/music/browser/page?session_id=%s&offset=%d&limit=10" % (sid, off))
            self.assertEqual(st, 200)
            seen_keys.extend(item["track_key"] for item in page["items"])
        self.assertEqual(len(seen_keys), 25)
        self.assertEqual(len(set(seen_keys)), 25)

        # Rapid forward/reverse movements settle cleanly and clamp at tail
        st, mv = self.post_json(
            "/api/music/browser/move", {"session_id": sid, "index": 23, "radius": 3})
        self.assertEqual(mv["current_index"], 23)
        st, mv = self.post_json(
            "/api/music/browser/move", {"session_id": sid, "delta": 5, "radius": 3})
        self.assertEqual(mv["current_index"], 24)
        self.assertFalse(mv["has_next"])
        for delta, expected in ((-1, 23), (-1, 22), (+1, 23), (-2, 21), (+1, 22)):
            st, mv = self.post_json(
                "/api/music/browser/move", {"session_id": sid, "delta": delta, "radius": 3})
            self.assertEqual(mv["current_index"], expected)

    def test_on_demand_cover_never_prepares_audio_transcodes_or_scans(self):
        folder = self.root / "covers_test"
        folder.mkdir()
        # 1) Hi-res FLAC with embedded large JPEG (needs_transcode == True!)
        large_jpg = _make_jpeg_bytes(1200, 900, (90, 180, 110))
        (folder / "乐队 - 高解析度.flac").write_bytes(_make_hires_flac_stub(large_jpg))
        # 2) Sibling cover fallback in a subfolder
        sub = folder / "album_sibling"
        sub.mkdir()
        (sub / "cover.png").write_bytes(_make_png_bytes(700, 700, (50, 120, 240, 255)))
        (sub / "歌手 - 文件夹封面.mp3").write_bytes(b"ID3" + b"\x00" * 64)
        # 3) No cover at all
        no_cover_sub = folder / "no_cover"
        no_cover_sub.mkdir()
        (no_cover_sub / "歌手 - 纯歌名占位.mp3").write_bytes(b"ID3" + b"\x00" * 64)
        self.configure_folders([folder])

        calls = {"prepare": 0, "transcode": 0, "scan": 0, "rebuild": 0,
                 "resolve": 0, "lyrics": 0, "read_tags": 0}

        orig_prepare = music_module.MusicProvider.prepare_local_clip
        orig_transcode = music_module.transcode_for_device
        orig_scan = music_module.LocalIndex._scan
        orig_rebuild = music_module.LocalIndex.rebuild
        orig_resolve = music_module.MusicProvider.resolve
        orig_lyrics = music_module.MusicProvider.lyrics
        orig_read_tags = music_module.MusicProvider.read_tags

        def spy(name, fn):
            def wrapped(*args, **kwargs):
                calls[name] += 1
                return fn(*args, **kwargs)
            return wrapped

        with mock.patch.object(music_module.MusicProvider, "prepare_local_clip",
                               spy("prepare", orig_prepare)), \
             mock.patch.object(music_module, "transcode_for_device",
                               spy("transcode", orig_transcode)), \
             mock.patch.object(music_module.LocalIndex, "_scan",
                               spy("scan", orig_scan)), \
             mock.patch.object(music_module.LocalIndex, "rebuild",
                               spy("rebuild", orig_rebuild)), \
             mock.patch.object(music_module.MusicProvider, "resolve",
                               spy("resolve", orig_resolve)), \
             mock.patch.object(music_module.MusicProvider, "lyrics",
                               spy("lyrics", orig_lyrics)), \
             mock.patch.object(music_module.MusicProvider, "read_tags",
                               spy("read_tags", orig_read_tags)):

            st, opened = self.post_json(
                "/api/music/browser/open", {"include_builtin": True})
            self.assertEqual(st, 200)
            sid = opened["session_id"]

            # Flip across all items
            for _ in range(opened["total"]):
                self.post_json("/api/music/browser/move",
                               {"session_id": sid, "delta": 1})

            # Opening and flipping alone must not read a single file's tags
            self.assertEqual(calls["read_tags"], 0)

            by_name = {}
            _, page = self.get_json(
                "/api/music/browser/page?session_id=%s&offset=0&limit=50" % sid)
            for row in page["items"]:
                by_name[row["name"]] = row

            # 1) Embedded hi-res FLAC cover -> compressed 256x256 JPEG, cached
            st1, hdr1, data1 = self._request("GET", by_name["高解析度"]["cover_url"])
            self.assertEqual(st1, 200)
            self.assertEqual(hdr1["Content-Type"], "image/jpeg")
            thumb1 = Image.open(io.BytesIO(data1))
            self.assertEqual(thumb1.size, (256, 256))
            self.assertLess(len(data1), len(large_jpg))
            tags_after_first = calls["read_tags"]
            self.assertEqual(tags_after_first, 1)

            # Second request hits cache -> zero extra read_tags
            st1b, _, data1b = self._request("GET", by_name["高解析度"]["cover_url"])
            self.assertEqual(st1b, 200)
            self.assertEqual(data1, data1b)
            self.assertEqual(calls["read_tags"], tags_after_first)

            # 2) Sibling cover.png fallback -> compressed 256x256 JPEG
            st2, _, data2 = self._request("GET", by_name["文件夹封面"]["cover_url"])
            self.assertEqual(st2, 200)
            self.assertEqual(Image.open(io.BytesIO(data2)).size, (256, 256))

            # 3) Track with no cover -> 404, and repeat hits negative cache
            st3, _, _ = self._request("GET", by_name["纯歌名占位"]["cover_url"])
            self.assertEqual(st3, 404)
            tags_after_miss = calls["read_tags"]
            st3b, _, _ = self._request("GET", by_name["纯歌名占位"]["cover_url"])
            self.assertEqual(st3b, 404)
            self.assertEqual(calls["read_tags"], tags_after_miss)

            # 4) Built-in track -> 404 without hitting resolve() or network
            builtin_row = next(r for r in page["items"] if r["kind"] == "builtin")
            st4, _, _ = self._request("GET", builtin_row["cover_url"])
            self.assertEqual(st4, 404)

            # Strict invariants: ZERO audio prep, transcoding, scanning, lyrics
            self.assertEqual(calls["prepare"], 0)
            self.assertEqual(calls["transcode"], 0)
            self.assertEqual(calls["scan"], 0)
            self.assertEqual(calls["rebuild"], 0)
            self.assertEqual(calls["resolve"], 0)
            self.assertEqual(calls["lyrics"], 0)

    def test_browsing_preserves_playback_and_play_history_and_next_prev(self):
        folder = self.root / "history_songs"
        folder.mkdir()
        for name in ("A_第一首.mp3", "B_第二首.mp3", "C_第三首.mp3", "D_第四首.mp3"):
            (folder / name).write_bytes(
                _make_mp3_with_apic(b"", title=name[:-4], artist="测试歌手"))
        self.configure_folders([folder])

        # Play A, then play B -> play history is [A, B], currently playing B
        _, lib = self.get_json("/api/music/library?offset=0&limit=50")
        locals_only = [x for x in lib["items"] if x["kind"] == "local"]
        self.assertEqual(len(locals_only), 4)

        res_a = self.post_json("/api/music/play", {"item": locals_only[0]})[1]
        res_b = self.post_json("/api/music/play", {"item": locals_only[1]})[1]
        self.assertTrue(res_a["ok"])
        self.assertTrue(res_b["ok"])
        self.assertEqual(self.engine.audio_state, "playing")
        self.assertEqual(self.engine.audio_title, "B_第二首")
        audio_cmds_before = len([c for c in self.engine.pending(0)
                                 if c["type"] in ("audio", "stop_audio")])

        # Open browser, flip back and forth, fetch covers, close browser
        st, opened = self.post_json(
            "/api/music/browser/open", {"include_builtin": False})
        self.assertEqual(st, 200)
        self.assertTrue(opened["matched_current"])
        self.assertEqual(opened["current_index"], 1)
        sid = opened["session_id"]

        self.post_json("/api/music/browser/move", {"session_id": sid, "delta": 1})
        self.post_json("/api/music/browser/move", {"session_id": sid, "delta": 1})
        self.post_json("/api/music/browser/move", {"session_id": sid, "delta": -1})
        self._request("GET", opened["items"][2]["cover_url"])
        self.post_json("/api/music/browser/close", {"session_id": sid})

        # Original song is still playing untouched, no extra audio commands emitted
        self.assertEqual(self.engine.audio_state, "playing")
        self.assertEqual(self.engine.audio_title, "B_第二首")
        audio_cmds_after = len([c for c in self.engine.pending(0)
                                if c["type"] in ("audio", "stop_audio")])
        self.assertEqual(audio_cmds_before, audio_cmds_after)

        # Existing prev/next immediate skip semantics stay intact
        st, prev_res = self.post_json("/api/music/control", {"action": "prev"})
        self.assertEqual(st, 200)
        self.assertTrue(prev_res["applied"], prev_res)
        self.assertEqual(prev_res["title"], "A_第一首")

        st, next_res = self.post_json("/api/music/control", {"action": "next"})
        self.assertEqual(st, 200)
        self.assertTrue(next_res["applied"], next_res)
        self.assertTrue(next_res["title"])

    def test_invalid_or_closed_track_key_and_device_commands(self):
        folder = self.root / "cmd_songs"
        folder.mkdir()
        for idx in range(3):
            (folder / ("歌手 - 歌曲%d.mp3" % idx)).write_bytes(
                _make_mp3_with_apic(b"", title="歌曲%d" % idx, artist="歌手"))
        self.configure_folders([folder])

        st, opened = self.post_json("/api/music/browser/open", {
            "include_builtin": False,
            "show_device": True,
        })
        self.assertEqual(st, 200)
        sid = opened["session_id"]

        st, moved = self.post_json("/api/music/browser/move", {
            "session_id": sid,
            "delta": 1,
            "show_device": True,
        })
        self.assertEqual(st, 200)
        self.assertEqual(moved["current_index"], 1)

        # Invalid track_key fails cleanly
        st, bad_play = self.post_json("/api/music/play", {
            "browser_session_id": sid,
            "track_key": "trk_nonexistent0000",
        })
        self.assertEqual(st, 200)
        self.assertFalse(bad_play["ok"])

        # Close session emits close command and rejects subsequent resolve
        st, closed = self.post_json("/api/music/browser/close", {
            "session_id": sid,
            "hide_device": True,
        })
        self.assertEqual(st, 200)
        self.assertTrue(closed["closed"])

        st, stale_play = self.post_json("/api/music/play", {
            "browser_session_id": sid,
            "track_key": opened["items"][0]["track_key"],
        })
        self.assertEqual(st, 200)
        self.assertFalse(stale_play["ok"])

        browser_cmds = [c for c in self.engine.pending(0)
                        if c["type"] == "music_browser"]
        self.assertEqual([c["action"] for c in browser_cmds],
                         ["open", "step", "close"])

    def test_album_field_from_path_embedded_tag_and_graceful_empty(self):
        root_dir = self.root / "album_lib"
        # 1) Artist/FLAC/Ablums/Artist - Year - Album/track.mp3
        d1 = root_dir / "张学友" / "FLAC" / "Ablums" / "张学友 - 2009 - REMIX & 罕见单曲"
        d1.mkdir(parents=True)
        (d1 / "张学友 - 一起走过的日子.mp3").write_bytes(
            _make_mp3_with_apic(b"", title="一起走过的日子", artist="张学友"))

        # 2) Nested Disc subfolder skipped cleanly -> parent album folder
        d2 = root_dir / "谢霆锋" / "谢霆锋 - 2000 - Viva Live (2CD)" / "Disc 1"
        d2.mkdir(parents=True)
        (d2 / "01. 谢霆锋 - 活着Viva.mp3").write_bytes(
            _make_mp3_with_apic(b"", title="活着Viva", artist="谢霆锋"))

        # 3) Root-level file with embedded TALB + cover: initially empty without disk read,
        #    enriched cleanly after on-demand cover load caches the tag.
        (root_dir / "王菲 - 红豆.mp3").write_bytes(
            _make_mp3_with_apic(_make_jpeg_bytes(400, 400, (120, 80, 180)),
                                title="红豆", artist="王菲", album="唱游"))

        # 4) Root-level file with no album at all -> empty string (gracefully hidden)
        (root_dir / "无专辑歌手 - 孤单单曲.mp3").write_bytes(
            _make_mp3_with_apic(b"", title="孤单单曲", artist="无专辑歌手"))

        self.configure_folders([root_dir])

        st, opened = self.post_json("/api/music/browser/open",
                                    {"include_builtin": True, "radius": 10})
        self.assertEqual(st, 200)
        sid = opened["session_id"]
        by_name = {item["name"]: item for item in opened["items"]}

        self.assertEqual(by_name["一起走过的日子"]["album"], "REMIX & 罕见单曲")
        self.assertEqual(by_name["活着Viva"]["album"], "Viva Live (2CD)")
        self.assertEqual(by_name["孤单单曲"]["album"], "")
        self.assertEqual(by_name["红豆"]["album"], "")
        builtin_row = next(x for x in opened["items"] if x["kind"] == "builtin")
        self.assertEqual(builtin_row["album"], "")

        # On-demand cover load reads ID3 tags once and caches TALB -> subsequent window returns "唱游"
        c_st, _, _ = self._request("GET", by_name["红豆"]["cover_url"])
        self.assertEqual(c_st, 200)
        st_win, win = self.get_json(
            "/api/music/browser/window?session_id=%s&center=%d&radius=4"
            % (sid, by_name["红豆"]["index"]))
        self.assertEqual(st_win, 200)
        win_by_name = {item["name"]: item for item in win["items"]}
        self.assertEqual(win_by_name["红豆"]["album"], "唱游")


class CoverThumbnailCacheUnitTest(unittest.TestCase):
    def test_lru_eviction_by_item_count_and_bytes(self):
        cache = music_module.CoverThumbnailCache(max_items=3, max_bytes=128 * 1024)
        for idx in range(5):
            cache.put(("k", idx), (b"x" * 1024, "image/jpeg"))
        self.assertEqual(cache.stats()["items"], 3)
        self.assertFalse(cache.get(("k", 0))[0])
        self.assertFalse(cache.get(("k", 1))[0])
        self.assertTrue(cache.get(("k", 2))[0])

        # Negative entry is cached with 0 bytes
        cache.put(("miss", 9), None)
        found, val = cache.get(("miss", 9))
        self.assertTrue(found)
        self.assertIsNone(val)


class VinylCarouselJavaParityTest(unittest.TestCase):
    """Verify VinylCarouselModel.java matches Stage 1 carousel-model.js 1:1."""

    def _find_jdk_bin(self):
        for base in (
            REPO_ROOT / "tools" / "jdk" / "Contents" / "Home" / "bin",
            Path.home() / "WorkBuddy/Rokid/tools/jdk-17.0.21+9/Contents/Home/bin",
        ):
            if (base / "javac").exists() and (base / "java").exists():
                return base
        return None

    def test_java_model_matches_stage1_js_frozen_parameters_and_animation(self):
        jdk_bin = self._find_jdk_bin()
        if jdk_bin is None:
            self.skipTest("JDK not available on this machine")

        js_model = REPO_ROOT / "design" / "gesture-music-browser" / "carousel-model.js"
        java_model = (REPO_ROOT / "app" / "android" / "src" / "cn" / "rokid"
                      / "bridge" / "VinylCarouselModel.java")
        # Public build ships no design/ drafts; the JS parity reference is private.
        if not js_model.is_file():
            self.skipTest("design/ carousel-model.js not shipped in public build")
        self.assertTrue(java_model.is_file())

        # Compute reference values directly from Stage 1 JS model
        js_script = r"""
const M = require(process.argv[1]);
const p = M.createParams();
const rest = M.computeRenderList(8, 3.0, p);

const a = new M.CarouselAnimator(8, 3, p);
a.step(1, 0);
const midPos = a.tick(150);
const settlePos = a.tick(300);

const r = new M.CarouselAnimator(8, 3, p);
r.step(1, 0);
const revStart = r.tick(85);
r.step(-1, 85);
const revMid = r.tick(210);
const revEnd = r.tick(650);

console.log(JSON.stringify({
  order: rest.map(x => x.index),
  center: rest[rest.length - 1],
  right1: rest.find(x => x.index === 4),
  left2: rest.find(x => x.index === 1),
  midPos, settlePos, revStart, revMid, revEnd,
  revInterrupts: r.getState().interruptedCount
}));
"""
        js_out = subprocess.check_output(
            ["node", "-e", js_script, str(js_model)], text=True)
        ref = json.loads(js_out)

        harness_src = r"""
package cn.rokid.bridge;
import java.util.List;
import java.util.Locale;

public final class ParityHarness {
    public static void main(String[] args) {
        List<VinylCarouselModel.CardPose> rest = VinylCarouselModel.computeRenderList(8, 3.0);
        VinylCarouselModel.CardPose center = rest.get(rest.size() - 1);
        VinylCarouselModel.CardPose right1 = null, left2 = null;
        StringBuilder order = new StringBuilder();
        for (int i = 0; i < rest.size(); i++) {
            VinylCarouselModel.CardPose c = rest.get(i);
            if (i > 0) order.append(",");
            order.append(c.index);
            if (c.index == 4) right1 = c;
            if (c.index == 1) left2 = c;
        }

        VinylCarouselModel.Animator a = new VinylCarouselModel.Animator(8, 3);
        a.step(1, 0L);
        double midPos = a.tick(150L);
        double settlePos = a.tick(300L);

        VinylCarouselModel.Animator r = new VinylCarouselModel.Animator(8, 3);
        r.step(1, 0L);
        double revStart = r.tick(85L);
        r.step(-1, 85L);
        double revMid = r.tick(210L);
        double revEnd = r.tick(650L);

        // Zero-allocation pool render list must match computeRenderList 1:1
        VinylCarouselModel.MutableCardPose[] pool =
                new VinylCarouselModel.MutableCardPose[VinylCarouselModel.MAX_VISIBLE_CARDS];
        for (int i = 0; i < pool.length; i++) {
            pool[i] = new VinylCarouselModel.MutableCardPose();
        }
        int poolCount = VinylCarouselModel.fillRenderList(8, 3.0, pool);
        if (poolCount != rest.size()) {
            throw new AssertionError("poolCount mismatch: " + poolCount + " vs " + rest.size());
        }
        for (int i = 0; i < poolCount; i++) {
            VinylCarouselModel.CardPose expected = rest.get(i);
            VinylCarouselModel.MutableCardPose gotPose = pool[i];
            if (expected.index != gotPose.index
                    || Math.abs(expected.centerX - gotPose.centerX) > 1e-4f
                    || Math.abs(expected.centerY - gotPose.centerY) > 1e-4f
                    || Math.abs(expected.tlX - gotPose.tlX) > 1e-4f
                    || Math.abs(expected.brY - gotPose.brY) > 1e-4f) {
                throw new AssertionError("pool pose mismatch at " + i);
            }
        }

        // Continuous scrub + stop-to-snap: zero inertial overshoot past nearest integer
        VinylCarouselModel.Animator scrub = new VinylCarouselModel.Animator(10, 3);
        scrub.scrubBy(1.38, 0L); // target = 4.38
        for (long t = 16L; t <= 320L; t += 16L) {
            scrub.tick(t);
        }
        double beforeSnap = scrub.getPosition();
        if (Math.abs(beforeSnap - 4.38) > 0.02) {
            throw new AssertionError("scrub follow did not converge near 4.38: " + beforeSnap);
        }
        scrub.snapToNearest(320L);
        double maxPosDuringSnap = beforeSnap;
        for (long t = 336L; t <= 600L; t += 16L) {
            double p = scrub.tick(t);
            if (p > maxPosDuringSnap) maxPosDuringSnap = p;
        }
        if (Math.abs(scrub.getPosition() - 4.0) > 1e-6 || maxPosDuringSnap > beforeSnap + 1e-4) {
            throw new AssertionError("snap overshot or missed 4: final=" + scrub.getPosition()
                    + " max=" + maxPosDuringSnap);
        }

        // Continuous CrystalTreeFace-style velocity drive:
        // 1) Sustained left pull (+2.4 tracks/sec) scrolls smoothly across multiple tracks.
        VinylCarouselModel.Animator drive = new VinylCarouselModel.Animator(12, 2);
        drive.setDriveVelocity(2.4, 0L);
        for (long t = 16L; t <= 1000L; t += 16L) {
            if (t % 64L == 0L) drive.setDriveVelocity(2.4, t);
            drive.tick(t);
        }
        double afterLeft = drive.getPosition();
        if (!drive.isDriving() || afterLeft < 3.8 || afterLeft > 5.0) {
            throw new AssertionError("sustained left drive unexpected pos=" + afterLeft);
        }
        // 2) Return to deadzone -> setDriveVelocity(0) brakes immediately and snaps cleanly without overshoot.
        drive.setDriveVelocity(0.0, 1000L);
        if (drive.isDriving()) {
            throw new AssertionError("zero velocity must exit driving state immediately");
        }
        int expectedSnap = (int) Math.round(afterLeft);
        double maxSnapErr = 0.0;
        for (long t = 1016L; t <= 1300L; t += 16L) {
            double p = drive.tick(t);
            if (expectedSnap < afterLeft && p > afterLeft + 1e-4) maxSnapErr = Math.max(maxSnapErr, p - afterLeft);
            if (expectedSnap > afterLeft && p > expectedSnap + 1e-4) maxSnapErr = Math.max(maxSnapErr, p - expectedSnap);
        }
        if (Math.abs(drive.getPosition() - expectedSnap) > 1e-6 || maxSnapErr > 1e-4) {
            throw new AssertionError("drive snap missed or overshot: pos=" + drive.getPosition()
                    + " expected=" + expectedSnap + " err=" + maxSnapErr);
        }
        // 3) Stale-hand watchdog (>620ms without update) automatically brakes & snaps safely.
        drive.setDriveVelocity(-2.0, 2000L);
        for (long t = 2016L; t <= 2500L; t += 16L) {
            drive.tick(t);
        }
        if (!drive.isDriving()) {
            throw new AssertionError("drive should stay active before stale timeout");
        }
        for (long t = 2516L; t <= 3100L; t += 16L) {
            drive.tick(t);
        }
        if (drive.isDriving() || drive.isAnimating()) {
            throw new AssertionError("stale watchdog must stop drive and finish snap");
        }
        double watchdogPos = drive.getPosition();
        if (Math.abs(watchdogPos - Math.round(watchdogPos)) > 1e-5) {
            throw new AssertionError("watchdog must settle on integer track, got " + watchdogPos);
        }
        // 4) Lower/upper bounds clamp cleanly without NaN or out-of-range position.
        VinylCarouselModel.Animator bound = new VinylCarouselModel.Animator(5, 4);
        bound.setDriveVelocity(4.0, 0L);
        for (long t = 16L; t <= 500L; t += 16L) {
            if (t % 64L == 0L) bound.setDriveVelocity(4.0, t);
            bound.tick(t);
        }
        if (bound.getPosition() != 4.0) {
            throw new AssertionError("upper bound clamp failed: " + bound.getPosition());
        }

        // Edge cases: empty & single track
        VinylCarouselModel.Animator empty = new VinylCarouselModel.Animator(0, 0);
        boolean emptyStep = empty.step(1, 10L);
        VinylCarouselModel.Animator single = new VinylCarouselModel.Animator(1, 0);
        single.step(1, 0L);
        single.tick(400L);
        single.step(-1, 400L);
        single.tick(800L);

        System.out.printf(Locale.US,
            "{\"order\":[%s],\"center\":{\"centerX\":%.3f,\"centerY\":%.3f,\"tlX\":%.5f,\"tlY\":%.5f,\"brX\":%.5f,\"brY\":%.5f,\"shade\":%.5f},"
            + "\"nowPlayingRadius\":%.3f,\"nowPlayingDiameter\":%.3f,"
            + "\"right1\":{\"tlX\":%.5f,\"tlY\":%.5f,\"trX\":%.5f,\"trY\":%.5f,\"yawDeg\":%.5f,\"shade\":%.5f},"
            + "\"left2\":{\"tlX\":%.5f,\"brX\":%.5f,\"alpha\":%.5f,\"shade\":%.5f},"
            + "\"midPos\":%.6f,\"settlePos\":%.6f,\"revStart\":%.6f,\"revMid\":%.6f,\"revEnd\":%.6f,"
            + "\"revInterrupts\":%d,\"emptyStep\":%s,\"emptyNearest\":%d,\"singleNearest\":%d}%n",
            order.toString(),
            center.centerX, center.centerY,
            center.tlX, center.tlY, center.brX, center.brY, center.shade,
            VinylCarouselModel.NOW_PLAYING_COVER_RADIUS,
            VinylCarouselModel.NOW_PLAYING_COVER_DIAMETER,
            right1.tlX, right1.tlY, right1.trX, right1.trY, right1.yawDeg, right1.shade,
            left2.tlX, left2.brX, left2.alpha, left2.shade,
            midPos, settlePos, revStart, revMid, revEnd,
            r.getInterruptedCount(), emptyStep ? "true" : "false",
            empty.getNearestIndex(), single.getNearestIndex()
        );
    }
}
"""
        with tempfile.TemporaryDirectory(prefix="vinyl-java-test-") as td:
            td_path = Path(td)
            pkg = td_path / "src" / "cn" / "rokid" / "bridge"
            pkg.mkdir(parents=True)
            (pkg / "VinylCarouselModel.java").write_text(
                java_model.read_text(encoding="utf-8"), encoding="utf-8")
            (pkg / "ParityHarness.java").write_text(harness_src, encoding="utf-8")
            out_dir = td_path / "classes"
            out_dir.mkdir()
            subprocess.check_call([
                str(jdk_bin / "javac"), "-encoding", "UTF-8",
                "-d", str(out_dir),
                str(pkg / "VinylCarouselModel.java"),
                str(pkg / "ParityHarness.java"),
            ])
            java_out = subprocess.check_output([
                str(jdk_bin / "java"), "-cp", str(out_dir),
                "cn.rokid.bridge.ParityHarness",
            ], text=True)

        got = json.loads(java_out)
        self.assertEqual(got["order"], ref["order"])
        # Verify pixel-exact alignment with NowPlayingView.java circular cover center (320, 224) & radius 168
        now_playing_src = (REPO_ROOT / "app" / "android" / "src" / "cn" / "rokid"
                           / "bridge" / "NowPlayingView.java").read_text(encoding="utf-8")
        self.assertIn("CENTER_X = 320f;", now_playing_src)
        self.assertIn("COVER_CY = 224f;", now_playing_src)
        self.assertIn("COVER_RADIUS = 168f;", now_playing_src)
        self.assertAlmostEqual(got["center"]["centerX"], 320.0, places=3)
        self.assertAlmostEqual(got["center"]["centerY"], 224.0, places=3)
        self.assertAlmostEqual(got["nowPlayingRadius"], 168.0, places=3)
        self.assertAlmostEqual(got["nowPlayingDiameter"], 336.0, places=3)
        self.assertAlmostEqual(got["center"]["tlX"], ref["center"]["quad"]["tl"]["x"], places=3)
        self.assertAlmostEqual(got["center"]["brY"], ref["center"]["quad"]["br"]["y"], places=3)
        self.assertAlmostEqual(got["center"]["shade"], ref["center"]["shade"], places=4)
        self.assertAlmostEqual(got["right1"]["tlX"], ref["right1"]["quad"]["tl"]["x"], places=3)
        self.assertAlmostEqual(got["right1"]["trY"], ref["right1"]["quad"]["tr"]["y"], places=3)
        self.assertAlmostEqual(got["right1"]["yawDeg"], ref["right1"]["yawDeg"], places=3)
        self.assertAlmostEqual(got["right1"]["shade"], ref["right1"]["shade"], places=4)
        self.assertAlmostEqual(got["left2"]["tlX"], ref["left2"]["quad"]["tl"]["x"], places=3)
        self.assertAlmostEqual(got["left2"]["alpha"], ref["left2"]["alpha"], places=4)
        self.assertAlmostEqual(got["midPos"], ref["midPos"], places=5)
        self.assertAlmostEqual(got["settlePos"], ref["settlePos"], places=5)
        self.assertAlmostEqual(got["revStart"], ref["revStart"], places=5)
        self.assertAlmostEqual(got["revMid"], ref["revMid"], places=5)
        self.assertAlmostEqual(got["revEnd"], ref["revEnd"], places=5)
        self.assertEqual(got["revInterrupts"], ref["revInterrupts"])
        self.assertFalse(got["emptyStep"])
        self.assertEqual(got["emptyNearest"], -1)
        self.assertEqual(got["singleNearest"], 0)


if __name__ == "__main__":
    unittest.main()
