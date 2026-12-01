"""Exercise the gesture command and private preview without turning on a camera."""
import base64
import http.client
from http.server import ThreadingHTTPServer
import json
from pathlib import Path
import sys
import tempfile
import threading
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "host"))
import config
from engine import Engine
from server import make_handler


class GestureSessionTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        root = Path(work.name)
        cfg = config.create_config(root / "config.json")
        cfg["_root"] = work.name
        cfg["_path"] = str(root / "config.json")
        self.engine = Engine(cfg, state_file=str(root / "state.json"))
        self.addCleanup(self.engine.close)

    def utterance(self, words):
        return self.engine.handle_event({"type": "asr_final", "text": words,
                                         "source": "host_logcat", "request_id": words})

    def test_duration_setting_and_exit_during_conversation_pause(self):
        self.assertTrue(self.engine.clock.gesture_continuous)
        self.engine.clock.set_gesture_continuous(False)
        self.assertFalse(self.engine.clock.gesture_continuous)
        self.assertEqual(self.utterance("若琪，看我")["action"], "start")
        self.assertFalse(self.engine.commands[-1]["continuous"])
        self.engine.handle_event({"type": "gesture_camera_state", "active": True})
        self.assertEqual(self.utterance("若琪，最近有什么新闻")["intent"], "gesture_voice_paused")
        self.assertEqual(self.engine.handle_event({"type":"wake_word", "word":"若琪"})["intent"],
                         "gesture_voice_paused")
        self.assertEqual(self.utterance("若琪，别看了")["action"], "stop")
        self.engine.handle_event({"type": "gesture_camera_state", "active": False})
        self.assertFalse(self.engine.gesture_active())

    def test_dance_voice_uses_existing_video_player_and_deduplicates(self):
        with patch("video_play.control") as play:
            result = self.utterance("若琪，跳个舞")
            self.assertEqual(result, {"accepted": True, "intent": "video_play", "applied": True})
            play.assert_called_once_with(self.engine, "play")
            replay = self.engine.handle_event({"type": "asr_final", "text": "跳个舞",
                                               "source": "rokid", "request_id": "second-event"})
            self.assertTrue(replay["duplicate"])
            self.assertEqual(play.call_count, 1)

    def test_debug_preview_requires_auth_and_clears_when_camera_closes(self):
        handler = make_handler(self.engine, "test-token")
        server = ThreadingHTTPServer(("127.0.0.1", 0), handler)
        thread = threading.Thread(target=server.serve_forever)
        thread.start()
        self.addCleanup(server.server_close)
        self.addCleanup(thread.join)
        self.addCleanup(server.shutdown)
        client = http.client.HTTPConnection("127.0.0.1", server.server_port, timeout=2)
        self.addCleanup(client.close)

        def request(method, path, data=None, auth=True):
            headers = {"Authorization": "Bearer test-token"} if auth else {}
            client.request(method, path, data, headers)
            reply = client.getresponse()
            return reply.status, reply.getheader("Cache-Control"), json.loads(reply.read())

        self.assertEqual(request("GET", "/api/gesture/debug", auth=False)[0], 401)
        with patch.object(handler, "_from_this_machine", return_value=False):
            # Public build's _auth_ok() falls back to device_token for
            # off-machine requests, so the host token alone is rejected
            # before the route's own 403 check. Still verified: non-local
            # debug access is refused.
            self.assertIn(request("GET", "/api/gesture/debug")[0], (401, 403))
        self.assertFalse(request("GET", "/api/gesture/debug")[2]["active"])
        request("GET", "/api/commands?after=latest&gesture_active=1")
        with patch("gestures.recognize", return_value={"gesture": "Victory", "label": "比 V", "palm_x": .3}):
            self.assertEqual(request("POST", "/api/gesture/frame", b"jpeg-placeholder")[0], 200)
        code, header, frame = request("GET", "/api/gesture/debug")
        self.assertEqual((code, header), (200, "no-store"))
        self.assertEqual((frame["gesture"], frame["palm_x"]), ("Victory", .3))
        self.assertEqual(base64.b64decode(frame["jpeg"]), b"jpeg-placeholder")
        self.assertNotIn("jpeg", request("GET", "/api/gesture/debug?after=" + frame["sequence"])[2])
        request("GET", "/api/commands?after=latest&gesture_active=0")
        self.assertEqual(request("GET", "/api/gesture/debug")[2], {"active": False})
