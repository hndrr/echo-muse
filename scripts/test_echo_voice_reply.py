import hashlib
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
import threading
import unittest
from unittest.mock import patch

import echo_voice_ready as voice


class VoiceReplyTest(unittest.TestCase):
    tag = "[Mon 2024-01-01 09:00:30 JST] [device_id=gadget-example]"
    binding = dict(version=2, device_id="gadget-example", utterance_time="2024-01-01T09:00:30+09:00")

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.home = Path(tmp.name).resolve()
        self.directory = self.home / "irodori"
        self.marker = self.directory / "echo-voice-ready.json"
        self.cli = self.home / "test-cli"
        self.cli.write_text(r'''#!/usr/bin/env python3
from pathlib import Path
import json
import sys
import time

args = sys.argv[1:]
with (Path.home() / 'calls').open('a') as log:
    print(json.dumps(args), file=log)
if args[0] == 'say':
    folder = Path.home() / 'irodori'
    text = args[args.index('--text') + 1]
    marker = folder / 'echo-voice-ready.json'
    target = Path(args[args.index('-o') + 1])
    first = '_' not in target.stem.removeprefix('reply_voice')
    if first and marker.is_file():
        (Path.home() / 'before').write_bytes(marker.read_bytes())
    caption = target.stem if first else target.stem.rsplit('_', 1)[0]
    assert text in (folder / (caption + '.txt')).read_text()
    if not first:
        # Playback of the first part does not wait for the others.
        assert Path(json.loads(marker.read_bytes())['file']).stem == caption
        voice = args[args.index('--voice') + 1]
        assert voice != 'none' and Path(voice).is_file()
    assert not (folder / target.name).exists()
    if text.startswith('fail'):
        sys.exit(1)
    if text.startswith('hang'):
        time.sleep(60)
    # 100 ms so that libmp3lame can resample even the shortest test clip.
    data = bytes.fromhex('52494646 26000000 57415645 666d7420 10000000 0100 0100 80bb0000 00770100 0200 1000 64617461 02000000 0000')
    frames = 48000 * 61 if text.startswith('slow') and '--speed' not in args else 4800
    if text == 'minute':
        frames = 48000 * (50 if '--speed' in args else 60)
    samples = bytes(2 * frames)
    data = data[:4] + (36 + len(samples)).to_bytes(4, 'little') + data[8:40] + len(samples).to_bytes(4, 'little') + samples
    target.write_bytes(data[:-1] if text == 'truncated' else data)
if args[0] == 'voice':
    assert Path(args[1]).is_file()
    Path(args[2]).touch()
''', encoding="utf-8")
        self.cli.chmod(0o700)
        self.setup_args = ["setup", "--device-id", self.binding["device_id"], "--cli", str(self.cli)]
        self.wav_setup = [*self.setup_args, "--format", "wav"]

    def call(self, *args, text="", check=True):
        return subprocess.run([sys.executable, "-I", voice.__file__, *args],
                              text=True, capture_output=True, check=check, input=text,
                              env=dict(os.environ, HOME=str(self.home)))

    def calls(self):
        return [json.loads(line) for line in (self.home / "calls").read_text().splitlines()]

    def test_mp3_setup_and_update_require_ffmpeg_with_libmp3lame(self):
        (self.home / "python3").symlink_to(sys.executable)
        ffmpeg = self.home / "ffmpeg"

        def install_encoder(name):
            ffmpeg.write_text(f'#!/bin/sh\n[ "$*" = "-hide_banner -encoders" ] || exit 1\n'
                              f'echo " A....D {name} MP3"\n')
            ffmpeg.chmod(0o700)

        def expect_failure(args, reason):
            result = self.call(*args, check=False)
            self.assertNotEqual(0, result.returncode)
            self.assertNotIn("Ready", result.stdout)
            self.assertIn(reason, result.stderr)
            self.assertIn("ffmpeg with the libmp3lame encoder", result.stderr)
            self.assertIn("--format wav", result.stderr)

        with patch.dict(os.environ, PATH=str(self.home)):
            for args in (self.setup_args, ["update"]):
                with self.subTest(command=args[0]):
                    ffmpeg.unlink(missing_ok=True)
                    expect_failure(args, "Cannot run ffmpeg")
                    install_encoder("libmp3lame_other")
                    expect_failure(args, "ffmpeg lacks libmp3lame")
                    if args[0] == "setup":
                        self.assertFalse(self.marker.exists())
                    install_encoder("libmp3lame")
                    self.call(*args)
        self.assertEqual(["pull", "options", "update", "pull", "options"], [c[0] for c in self.calls()])

    def test_wav_and_check_only_work_without_ffmpeg(self):
        (self.home / "python3").symlink_to(sys.executable)
        with patch.dict(os.environ, PATH=str(self.home)):
            self.call(*self.wav_setup)
            self.call("update", "--check")
            self.assertNotEqual(0, self.call("update", check=False).returncode)
            self.call("update", "--format", "wav")
            self.assertIn("--format wav", self.call("rules", "--format", "wav").stdout)
            result = self.call("reply", "--format", "wav", "--tag", self.tag, text="こんにちは。")
            self.assertIn(".wav)", result.stdout)

    def setup_mp3(self):
        try:
            voice.check_mp3_encoder()
        except ValueError as error:
            self.skipTest(str(error))
        self.call(*self.setup_args)

    def test_default_reply_only_publishes_mp3(self):
        self.setup_mp3()
        result = self.call("reply", "--tag", self.tag, text="今日は晴れだよ。" * 30)
        links = result.stdout.strip().split("\n")[1:]
        files = sorted(self.directory.glob("*.mp3"))
        self.assertEqual(2, len(files), result.stderr)
        self.assertEqual([voice.link(f.name) for f in files], links)
        self.assertEqual(files[0].name, json.loads(self.marker.read_bytes())["file"])
        for file in files:
            voice.check_audio(self.directory, file.name)
            self.assertFalse(file.read_bytes().startswith(b"RIFF"))
        self.assertFalse(list(self.directory.glob("*.wav")))
        self.assertTrue(files[0].with_suffix(".txt").is_file())

    def test_mp3_padding_on_a_sixty_second_wav_retries_at_faster_speed(self):
        self.setup_mp3()
        result = self.call("reply", "--tag", self.tag, text="minute")
        paces = [c[8:] for c in self.calls() if c[0] == "say"]
        self.assertEqual([[], ["--speed", "1.2"]], paces, result.stderr)
        [file] = self.directory.glob("*.mp3")
        self.assertEqual(f"minute\n{voice.link(file.name)}\n", result.stdout)
        self.assertEqual(file.name, json.loads(self.marker.read_bytes())["file"])
        voice.check_audio(self.directory, file.name)
        # Tagless 64 kbps at 24 kHz uses 192 bytes per 576-sample frame.
        frames, remainder = divmod(file.stat().st_size, 192)
        self.assertEqual(0, remainder)
        self.assertLessEqual(frames * 576, 60 * 24000)

    def test_sixty_second_wav_needs_no_speed_change(self):
        links, stderr = self.reply_parts("minute")
        self.assertEqual(1, len(links), stderr)
        self.assertEqual([[]], [c[8:] for c in self.calls() if c[0] == "say"])

    def test_no_download_when_cli_is_missing(self):
        with patch.object(Path, "home", return_value=self.home), patch.object(voice.shutil, "which", return_value=None), \
                patch.object(subprocess, "check_output") as download:
            with self.assertRaisesRegex(ValueError, "not found"):
                voice.find_cli(None)
            download.assert_not_called()

    def test_complete_flow_preserves_voice_and_reuses_terminal_marker(self):
        speaker = self.home / "local.voice.gguf"
        speaker.touch()
        options = [*self.wav_setup, "--voice", str(speaker), "--model", "irodori-tts-v5-pdd2"]
        self.call(*options)
        self.assertEqual({"version": 2}, json.loads(self.marker.read_bytes()))
        rules = self.call("rules").stdout
        self.assertIn("device_id=gadget-example", rules)
        self.assertIn("reply --tag TAG", rules)
        text = "こんにちは。' \" $HOME"
        result = self.call("reply", "--format", "wav", "--tag", self.tag, text=text)
        self.assertEqual({**self.binding, "text": text}, json.loads((self.home / "before").read_bytes()))
        notice = json.loads(self.marker.read_bytes())
        self.assertEqual({**self.binding, "file": notice["file"]}, notice)
        self.assertRegex(notice["file"], r"^reply_voice[0-9]{1,20}\.wav$")
        self.assertEqual(result.stdout, f"{text}\n[voice](sandbox://irodori/{notice['file']})\n")
        self.assertTrue((self.directory / notice["file"]).exists())
        self.assertEqual(self.calls()[-1][:4], ["say", "irodori-tts-v5-pdd2", "--voice", str(speaker)])
        self.call(*options)
        self.assertEqual(notice, json.loads(self.marker.read_bytes()))
        self.assertNotEqual(self.call(*self.wav_setup, check=False).returncode, 0)
        self.call("update", "--check")
        self.assertEqual(["update", "--check"], self.calls()[-1])
        self.call("update", "--format", "wav")
        self.assertEqual(["update", "pull", "options"], [c[0] for c in self.calls()[-3:]])
        self.assertEqual(notice, json.loads(self.marker.read_bytes()))

    def reply_parts(self, text, *options):
        self.call(*self.wav_setup, *options)
        result = self.call("reply", "--format", "wav", "--tag", self.tag, text=text)
        body, *links = result.stdout.rstrip("\n").rsplit("\n[voice](sandbox://irodori/")
        self.assertEqual(text, body)
        return [link.removesuffix(")") for link in links], result.stderr

    def test_long_reply_keeps_one_voice_across_ordered_parts(self):
        text = "今日は朝からよく晴れているよ。" * 30
        links, _ = self.reply_parts(text)
        stem = links[0].removesuffix(".wav")
        self.assertEqual([f"{stem}.wav", f"{stem}_2.wav", f"{stem}_3.wav"], links)
        for link in links:
            voice.check_wav(self.directory, link)
        self.assertEqual(links[0], json.loads(self.marker.read_bytes())["file"])
        calls = self.calls()[2:]
        self.assertEqual(["say", "voice", "say", "say"], [c[0] for c in calls])
        self.assertEqual("none", calls[0][3])
        self.assertEqual({calls[1][2]}, {c[3] for c in calls[2:]})
        self.assertEqual(text, "".join(c[5] for c in calls if c[0] == "say"))

    def test_long_reply_uses_the_configured_voice(self):
        speaker = self.home / "local.voice.gguf"
        speaker.touch()
        links, _ = self.reply_parts("今日は晴れだよ。" * 30, "--voice", str(speaker))
        self.assertEqual(2, len(links))
        self.assertEqual([str(speaker)] * 2, [c[3] for c in self.calls()[2:]])

    def test_failed_later_part_keeps_the_finished_voice(self):
        links, stderr = self.reply_parts("あ" * 170 + "。" + "fail" + "い" * 100)
        self.assertEqual(1, len(links))
        self.assertIn("Voice covers 1 of 2 parts", stderr)

    def test_overlong_part_and_the_rest_are_spoken_faster(self):
        links, stderr = self.reply_parts("あ" * 170 + "。slow" + "い" * 160 + "。" + "う" * 100)
        self.assertEqual(3, len(links))
        self.assertNotIn("Voice", stderr)
        paces = [c[8:] for c in self.calls()[2:] if c[0] == "say"]
        self.assertEqual([[], [], ["--speed", "1.2"], ["--speed", "1.2"]], paces)

    def test_killed_command_has_already_output_finished_links(self):
        self.call(*self.wav_setup)
        text = "あ" * 170 + "。hang" + "い" * 160
        process = subprocess.Popen(
            [sys.executable, "-I", voice.__file__, "reply", "--format", "wav", "--tag", self.tag], start_new_session=True,
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True,
            env=dict(os.environ, HOME=str(self.home)))
        timer = threading.Timer(20, os.killpg, (process.pid, signal.SIGKILL))
        timer.start()
        self.addCleanup(timer.cancel)
        process.stdin.write(text)
        process.stdin.close()
        output = [process.stdout.readline(), process.stdout.readline()]
        timer.cancel()
        self.assertIsNone(process.poll())
        os.killpg(process.pid, signal.SIGKILL)
        output.append(process.stdout.read())
        process.stdout.close()
        process.wait()
        file = json.loads(self.marker.read_bytes())["file"]
        self.assertEqual([text + "\n", f"[voice](sandbox://irodori/{file})\n", ""], output)

    def test_expired_deadline_starts_no_further_work(self):
        with patch.object(voice.time, "monotonic", return_value=100.0):
            self.assertEqual(0.5, voice.seconds_left(100.5))
            for deadline in [100.0, 99.0]:
                with self.assertRaises(TimeoutError):
                    voice.seconds_left(deadline)

    def test_voice_never_exceeds_eight_files(self):
        text = "12345、" * 450
        self.assertGreater(len(voice.split_reply(text)), 8)
        links, stderr = self.reply_parts(text)
        self.assertEqual(8, len(links))
        self.assertIn("Voice covers 8 of ", stderr)

    def check_split(self, text, most=8):
        parts = voice.split_reply(text)
        self.assertLessEqual(len(parts), most)
        self.assertLessEqual(max(map(voice.spoken_length, parts)), voice.PART_LENGTH_MAX)
        self.assertEqual("".join(text.split()), "".join("".join(parts).split()))
        return parts

    def test_split_respects_the_player_limits(self):
        sentence = "明日の天気は、晴れのち曇りだよ。"
        for text in ["短い返信。", sentence * 85, "あ" * 1365, "、".join(["あ" * 100] * 13),
                     ("い" * 61 + "。") * 22, ("い" * 61 + "。" + "う" * 121 + "a") * 7, "Hello there. " * 300, "a" * 4096]:
            self.check_split(text)
        self.assertEqual(["短い返信。"], voice.split_reply("短い返信。"))
        self.assertTrue(all(p.endswith("。") for p in voice.split_reply(sentence * 85)))
        quoted = "「" + "あ" * 150 + "。」と言っていたよ。" + "う" * 60
        self.assertTrue(voice.split_reply(quoted)[0].endswith("いたよ。"))

    def test_trailing_english_does_not_lengthen_the_japanese(self):
        japanese = "明日の天気は、晴れのち曇りだよ。" * 24
        english = ("The quick brown fox jumps over the lazy dog. " * 52).strip()
        for text in [japanese + "\n" + english, english + "\n" + japanese]:
            parts = self.check_split(text)
            self.assertLessEqual(max(len(p) for p in parts if "明日" in p and "fox" not in p), 195)
            self.assertGreater(max(len(p) for p in parts if "明日" not in p), 400)

    def test_split_keeps_numbers_and_words_whole(self):
        prices = [f"{n}円" for n in range(10001, 10033)]
        parts = self.check_split("本日の利用金額は次のとおりです。\n" + " ".join(prices))
        self.assertGreater(len(parts), 1)
        self.assertEqual(prices, " ".join(parts).split()[1:])
        # Early line ends must not leave too little room for the rest.
        for low, high, row in [(100, 460, 30), (10001, 10209, 16)]:
            prices = [f"{n}円" for n in range(low, high)]
            lines = [" ".join(prices[i:i + row]) for i in range(0, len(prices), row)]
            self.assertEqual(prices, " ".join(self.check_split("\n".join(lines))).split())
        for unit in ["12,345円と", "１２，３４５円と", "3.5%と", "irodoriで", "二千二十四年に"]:
            for shift in range(len(unit)):
                parts = self.check_split("あ" * shift + unit * 60)
                self.assertGreater(len(parts), 1)
                self.assertEqual(60, sum(part.count(unit[:-1]) for part in parts), unit)
        for word in ["don't", "it’s", "rock'n'roll"]:
            for shift in range(170, 182):
                parts = self.check_split("あ" * shift + word + "い" * 40)
                self.assertEqual(1, sum(part.count(word) for part in parts), (word, shift, parts))

    def test_no_unbound_notice(self):
        self.call(*self.wav_setup)
        for tag in ["", self.tag.replace("JST", "unknown"), self.tag.replace("example", "other"),
                    self.tag.replace("Mon", "Tue"), self.tag.replace("01-01", "02-31")]:
            result = self.call("reply", "--tag", tag, text="answer")
            self.assertEqual("answer\n", result.stdout)
        self.assertEqual({"version": 2}, json.loads(self.marker.read_bytes()))
        self.assertEqual(["pull", "options"], [c[0] for c in self.calls()])

    def test_only_valid_wav_can_trigger_playback(self):
        self.call(*self.wav_setup)
        for text in ["fail", "truncated"]:
            result = self.call("reply", "--format", "wav", "--tag", self.tag, text=text)
            self.assertEqual(text + "\n", result.stdout)
            self.assertEqual({**self.binding, "text": text}, json.loads(self.marker.read_bytes()))
            self.assertFalse(list(self.directory.glob("*.wav")))

    def test_notice_failure_keeps_the_regular_link(self):
        self.call(*self.wav_setup)
        self.marker.unlink()
        self.marker.mkdir()
        result = self.call("reply", "--format", "wav", "--tag", self.tag, text="answer")
        self.assertIn("answer\n[voice](sandbox://irodori/", result.stdout)

    def test_published_setup_matches_the_tested_script(self):
        script = Path(voice.__file__)
        docs = script.parents[1] / "docs"
        guide = (docs / "irodori-setup.md").read_text(encoding="utf-8")
        reference = (docs / "irodori-reference.md").read_text(encoding="utf-8")
        digest = hashlib.sha256(script.read_bytes()).hexdigest()
        self.assertIn(f'SHA-256 は {digest}', reference)
        self.assertIn("echo_voice_ready.py rules", reference)
        request = guide.split("```text\n")[1].split("```")[0]
        self.assertIn("[voice](sandbox://irodori/", request)
        self.assertIn(".mp3)", request)
        for token in ("https://", "curl ", "python3 ", ".py "):
            self.assertNotIn(token, request)

    def test_bootstrap_rejects_changed_installer(self):
        with patch.object(Path, "home", return_value=self.home), patch.object(voice.shutil, "which", return_value=None), \
                patch.object(subprocess, "check_output", return_value=b"untrusted"), patch.object(subprocess, "run") as run:
            with self.assertRaises(ValueError):
                voice.find_cli(None, install=True)
            run.assert_not_called()
