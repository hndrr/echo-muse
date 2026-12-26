import json
from pathlib import Path
import tempfile
import unittest

from echo_voice_ready import publish, publish_caption, publish_timed, write_notice


class VoiceNoticeTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.directory = Path(tmp.name)
        self.marker = self.directory / "echo-voice-ready.json"
        self.wav = self.directory / "turn-1.wav"
        write_notice(self.directory, {})

    def test_callback_and_marker_identify_the_same_file_and_turn(self):
        self.wav.write_bytes(b"RIFF" + (36).to_bytes(4, "little") + b"WAVE" + bytes(32))
        calls = []
        publish(self.directory, "mine", self.wav.name, invoke=lambda *args: calls.append(args))
        expected = {"reply_to_message_id": "mine", "file": self.wav.name}
        self.assertEqual([("echomuse.voice_ready", expected)], calls)
        self.assertEqual({"version": 1, **expected}, json.loads(self.marker.read_bytes()))

    def test_mp3_notifications_require_a_complete_local_clip(self):
        file = self.directory / "voice.mp3"
        frame = bytes.fromhex("fff384c0") + bytes(188)
        file.write_bytes(frame * 2)
        publish(self.directory, "mine", file.name)
        self.assertEqual(file.name, json.loads(self.marker.read_bytes())["file"])
        publish_timed(self.directory, "echo", "2024-01-01T09:00:30+09:00", file.name)
        previous = self.marker.read_bytes()
        for bad in (frame[:-1], frame + b"!", bytes(192), frame * 2501):
            file.write_bytes(bad)
            with self.assertRaises(ValueError):
                publish(self.directory, "mine", file.name)
            self.assertEqual(previous, self.marker.read_bytes())
        with self.assertRaises(ValueError):
            publish(self.directory, "mine", "../voice.mp3")

    def test_bad_notice_cannot_replace_the_marker(self):
        self.wav.write_bytes(b"RIFF" + (120).to_bytes(4, "little") + b"WAVE" + bytes(32))
        for parent, name in [("mine", self.wav.name), (" ", "a.wav"), ("mine", "../x.wav")]:
            with self.assertRaises(ValueError):
                publish(self.directory, parent, name, invoke=lambda *_: self.fail())
        self.assertEqual({"version": 1}, json.loads(self.marker.read_bytes()))

    def test_timed_marker_uses_exact_user_tag(self):
        self.wav.write_bytes(b"RIFF" + (36).to_bytes(4, "little") + b"WAVE" + bytes(32))
        stamp = "2024-01-01T09:00:30+09:00"
        publish_timed(self.directory, "echo", stamp, self.wav.name)
        expected = {"version": 2, "device_id": "echo", "utterance_time": stamp, "file": self.wav.name}
        for bad in [stamp[:-6], "2024-01-01T09:00:30.900+09:00", "2026-02-31T09:10:11+09:00"]:
            with self.assertRaises(ValueError):
                publish_timed(self.directory, "echo", bad, self.wav.name)
        self.assertEqual(expected, json.loads(self.marker.read_bytes()))

    def test_caption_precedes_synthesis_and_ready_marker_replaces_it(self):
        stamp = "2024-01-01T09:00:30+09:00"
        self.assertFalse(self.wav.exists())
        self.assertTrue(publish_caption(self.directory, "echo", stamp, "先に字幕。"))
        params = {"version": 2, "device_id": "echo", "utterance_time": stamp}
        self.assertEqual({**params, "text": "先に字幕。"}, json.loads(self.marker.read_bytes()))
        self.wav.write_bytes(b"RIFF" + (36).to_bytes(4, "little") + b"WAVE" + bytes(32))
        publish_timed(self.directory, "echo", stamp, self.wav.name)
        self.assertEqual({**params, "file": self.wav.name}, json.loads(self.marker.read_bytes()))

    def test_invalid_caption_does_not_block_or_replace_notifications(self):
        stamp = "2024-01-01T09:00:30+09:00"
        for text in ["", " ", None, "文" * 1500]:
            self.assertFalse(publish_caption(self.directory, "echo", stamp, text))
        self.assertFalse(publish_caption(self.directory, "echo", None, "無効"))
        self.assertEqual({"version": 1}, json.loads(self.marker.read_bytes()))
