"""Muse VM voice replies and optional notification hooks for existing renderers."""
import argparse
from bisect import bisect_left, bisect_right
from datetime import datetime
import hashlib
from itertools import accumulate
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
import time
import wave


def write_notice(directory, params, *, version=1):
    """Publish a complete notice in one rename, including on concurrent replies."""
    with tempfile.NamedTemporaryFile("wb", dir=directory, delete=False) as tmp:
        try:
            data = json.dumps({"version": version, **params}, ensure_ascii=False).encode()
            if len(data) > 4096:
                raise ValueError("Oversized notice")
            tmp.write(data)
            tmp.close()
            os.replace(tmp.name, directory / "echo-voice-ready.json")
        finally:
            Path(tmp.name).unlink(missing_ok=True)


def check_wav(directory, file):
    if not re.fullmatch(r"[A-Za-z0-9_-][A-Za-z0-9_.-]{0,159}\.[wW][aA][vV]", file):
        raise ValueError("Expected an irodori WAV basename")
    path = directory / file
    if path.is_symlink() or not path.is_file():
        raise ValueError("Expected a regular file")
    with path.open("rb") as wav:
        header = wav.read(12)
        size = os.fstat(wav.fileno()).st_size
    if not (44 <= size <= 6 * 1024 * 1024 and header[:4] == b"RIFF" and
            header[8:12] == b"WAVE" and int.from_bytes(header[4:8], "little") + 8 == size):
        raise ValueError("Incomplete or invalid WAV")


def check_audio(directory, file):
    if file.lower().endswith(".wav"):
        return check_wav(directory, file)
    if not re.fullmatch(r"[A-Za-z0-9_-][A-Za-z0-9_.-]{0,159}\.[mM][pP]3", file):
        raise ValueError("Expected an irodori MP3 or WAV basename")
    path = directory / file
    if path.is_symlink() or not path.is_file() or not 44 <= path.stat().st_size <= 6 * 1024 * 1024:
        raise ValueError("Invalid MP3 file")
    # Validate frame boundaries even for an existing renderer without ffmpeg.
    with path.open("rb") as stream:
        data = stream.read(6 * 1024 * 1024 + 1)
    if len(data) > 6 * 1024 * 1024:
        raise ValueError("Oversized MP3")
    pos = 0
    if data.startswith(b"ID3"):
        if data[3] not in (2, 3, 4) or max(data[6:10]) >= 128:
            raise ValueError("Invalid ID3")
        pos = 10 + sum(b << (7 * i) for i, b in enumerate(reversed(data[6:10])))
        if data[3] == 4 and data[5] & 16:
            pos += 10
    samples = 0
    layout = None
    while pos < len(data):
        if len(data) - pos == 128 and data[pos:pos+3] == b"TAG":
            break
        if pos + 4 > len(data):
            raise ValueError("Truncated MP3")
        sync, flags, params, mode = data[pos:pos+4]
        ver = (flags >> 3) & 3
        freq, index = (params >> 2) & 3, params >> 4
        if sync != 255 or flags & 0xe6 != 0xe2 or ver == 1 or freq == 3 or index in (0, 15):
            raise ValueError("Invalid MPEG Layer III frame")
        hz = (44100, 48000, 32000)[freq] // {3: 1, 2: 2, 0: 4}[ver]
        rates = ((0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320) if ver == 3 else
                 (0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160))
        count = 1152 if ver == 3 else 576
        samples += count
        pos += count * 125 * rates[index] // hz + ((params >> 1) & 1)
        current = hz, mode >> 6 == 3
        if layout not in (None, current) or samples > 60 * hz or pos > len(data):
            raise ValueError("Incomplete, inconsistent or overlong MP3")
        layout = current
    if not samples:
        raise ValueError("Missing MP3 frames")


def timed_params(device_id, utterance_time):
    """Use the original chat tag, never the generation time or local clock."""
    if not device_id or device_id != device_id.strip() or len(device_id) > 128:
        raise ValueError("Missing or invalid device ID")
    if not re.fullmatch(r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:Z|[+-][0-9]{2}:[0-9]{2})", utterance_time):
        raise ValueError("Expected ISO 8601 with whole seconds and offset")
    datetime.fromisoformat(utterance_time.replace("Z", "+00:00"))
    return {"device_id": device_id, "utterance_time": utterance_time}


def publish_caption(directory, device_id, utterance_time, text):
    """Best effort, before synthesis. Never advertise an unfinished WAV."""
    try:
        params = timed_params(device_id, utterance_time)
        if not isinstance(text, str) or not text.strip():
            return False
        write_notice(Path(directory), {**params, "text": text}, version=2)
        return True
    except (ValueError, OSError, TypeError, AttributeError):
        return False


def publish_timed(directory, device_id, utterance_time, file):
    directory = Path(directory)
    params = timed_params(device_id, utterance_time)
    check_audio(directory, file)
    write_notice(directory, {**params, "file": file}, version=2)


def publish(directory, reply_to_message_id, file, *, invoke=None):
    """invoke, if supplied, is a host callback bound to the originating device."""
    directory = Path(directory)
    if not reply_to_message_id.strip() or len(reply_to_message_id) > 512:
        raise ValueError("Missing or invalid user message ID")
    check_audio(directory, file)
    params = {"reply_to_message_id": reply_to_message_id, "file": file}
    write_notice(directory, params)
    if invoke is not None:
        return invoke("echomuse.voice_ready", params)


# Standalone path for a VM without a custom speech daemon. Keep the hooks
# above importable so an existing renderer can publish the same notices.
DEFAULT_MODEL = "irodori-tts-v5-mf"
# Use the upstream install layout so its signed "update" can replace the CLI.
INSTALLER = "https://raw.githubusercontent.com/nyosegawa/irodori-cpu/v0.2.1/install.sh"
INSTALLER_SHA256 = "e6bba4e886ae479351ccea18352fa9881f0b19bbafe3f461ec3ea353d90a54cd"
# Echo Show plays up to eight WAVs of 60 seconds per reply and waits 120 seconds
# for the links. Measured with the default model, Japanese, digits, capitals and
# symbols take up to 0.28 seconds each, English small letters up to 0.08.
# Count them as 3 and 1: 540 is about 180 Japanese characters or 50 seconds.
MAX_PARTS = 8
PART_LENGTH = 540
PART_LENGTH_MAX = 585
SYNTHESIS_SECONDS = 90
FASTER = ("--speed", "1.2")  # More can drop the end of a sentence.
SENTENCE_END = re.compile(r"(?:[。！？!?]+|\.(?=\s))[」』）)]*|\n+")
COMMA = re.compile(r"、|，(?!\d)|,(?=\s)")
SPACE = re.compile(r"\s+")
# The last resort, between characters: not inside a word or a number, nor before its unit.
UNBROKEN = r"[0-9０-９A-Za-zＡ-Ｚａ-ｚ.,．，:：/%+-]"
NUMBER_END = r"[0-9０-９〇一二三四五六七八九十百千万億兆]"
APOSTROPHE = r"(?<=[A-Za-z])['’][A-Za-z]|(?<=[A-Za-z]['’])[A-Za-z]"  # As in "don't".
ANYWHERE = re.compile(rf"(?<=.)(?!(?<={UNBROKEN}){UNBROKEN}|{APOSTROPHE})(?<!{NUMBER_END})", re.DOTALL)
TAG = re.compile(
    r"\[(?:Mon|Tue|Wed|Thu|Fri|Sat|Sun) (\d{4}-\d\d-\d\d) (\d\d:\d\d:\d\d) "
    r"(JST|UTC|Z|[+-]\d\d:\d\d)\]\s*\[device_id=([a-zA-Z0-9_-]{1,128})\]"
)


def parse_tag(tag):
    match = TAG.fullmatch(tag.strip())
    if not match:
        raise ValueError("Pass the original timestamp and device tag")
    day, clock, zone, device = match.groups()
    weekday = ("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")[datetime.fromisoformat(day).weekday()]
    if not tag.strip().startswith(f"[{weekday} "):
        raise ValueError("Weekday does not match the original timestamp")
    offset = {"JST": "+09:00", "UTC": "+00:00"}.get(zone, zone)
    return timed_params(device, f"{day}T{clock}{offset}")


def find_cli(explicit, *, install=False):
    if explicit:
        return explicit.absolute()
    cli = Path.home() / ".local/bin/irodori-cpu"
    if cli.exists():
        return cli
    other = shutil.which("irodori-cpu")
    if other:
        return Path(other).absolute()
    if cli.is_symlink() or (Path.home() / ".local/share/irodori-cpu").exists():
        raise ValueError("Check the previous installation or specify --cli")
    if not install:
        raise ValueError("irodori-cpu not found. Use an approved installation or specify --cli")
    script = subprocess.check_output(
        ["curl", "-fsSL", "--proto", "=https", "--proto-redir", "=https", INSTALLER], timeout=60)
    if hashlib.sha256(script).hexdigest() != INSTALLER_SHA256:
        raise ValueError("Installer checksum mismatch")
    subprocess.run(["sh", "-s", "--", "--version", "0.2.1", "--no-modify-path"],
                   input=script, check=True, timeout=180)
    return cli


def run_cli(config, *arguments, timeout=1800):
    # No shell. The caller receives only the final caption and links on stdout.
    subprocess.run([config["cli"], *arguments], check=True, stdout=subprocess.DEVNULL, timeout=timeout)


def is_v2(marker):
    data = json.loads(marker.read_bytes())
    return isinstance(data, dict) and data.get("version") == 2


def check_mp3_encoder():
    hint = "Install ffmpeg with the libmp3lame encoder for MP3, or use --format wav."
    try:
        encoders = subprocess.check_output(["ffmpeg", "-hide_banner", "-encoders"],
                                           stderr=subprocess.DEVNULL, timeout=10)
    except (OSError, subprocess.SubprocessError) as error:
        raise ValueError(f"Cannot run ffmpeg. {hint}") from error
    if not re.search(rb"^\s*A\S*\s+libmp3lame(?:\s|$)", encoders, re.MULTILINE):
        raise ValueError(f"ffmpeg lacks libmp3lame. {hint}")


def prepare(directory, config, audio_format="mp3", *, update=False):
    if audio_format == "mp3":
        check_mp3_encoder()
    if update:
        subprocess.run([config["cli"], "update"], check=True)
    run_cli(config, "pull", config["model"])
    run_cli(config, "options", config["model"], "--json")
    directory.mkdir(parents=True, exist_ok=True)
    marker = directory / "echo-voice-ready.json"
    if not marker.exists():
        write_notice(directory, {}, version=2)
    elif not is_v2(marker):
        raise ValueError("Existing notification is not version 2. Check the current integration first.")


def spoken_length(text):
    return sum(1 if c.isspace() or "a" <= c <= "z" or c in ".,'\"!?" else 3 for c in text)


def split_reply(text):
    """Cut into parts well under one minute, at the most natural places that fit MAX_PARTS."""
    text = text.strip()
    end = len(text)
    # Where the next part starts and how long the text is without spaces around a cut.
    total = [0, *accumulate(map(spoken_length, text))]
    spoken, following = [0] * (end + 1), [end] * (end + 1)
    for i, c in enumerate(text):
        spoken[i + 1] = spoken[i] if c.isspace() else total[i + 1]
    for i in reversed(range(end)):
        following[i] = following[i + 1] if text[i].isspace() else i
    natural = [[m.end() for m in boundary.finditer(text)] for boundary in (SENTENCE_END, COMMA, SPACE)]
    allowed = sorted({end, *(m.end() for m in ANYWHERE.finditer(text)), *(cut for cuts in natural for cut in cuts)})

    def last(cuts, low, high):
        i = bisect_right(cuts, high) - 1
        return cuts[i] if i >= 0 and cuts[i] >= low else None

    for limit in (PART_LENGTH, PART_LENGTH_MAX):
        def farthest(start):
            high = bisect_right(spoken, total[start] + limit) - 1
            return last(allowed, start + 1, high) or high  # Only an endless word is cut inside.

        # The fewest parts that can hold the text from each position on.
        needed = [0] * (end + 1)
        for i in reversed(range(end)):
            needed[i] = 1 + needed[following[farthest(i)]] if following[i] == i else needed[following[i]]
        if needed[0] <= MAX_PARTS:
            break

    parts, start, files = [], 0, max(MAX_PARTS, needed[0])
    while start < end:
        files -= 1
        cut = high = farthest(start)
        if high < end:
            low = bisect_left(spoken, total[start] + limit // 3)
            for cuts in natural:
                choice = last(cuts, low, high)
                if choice and needed[following[choice]] <= files:
                    cut = choice
                    break
        parts.append(text[start:cut].strip())
        start = following[cut]
    return parts


def seconds_left(deadline):
    left = deadline - time.monotonic()
    if left <= 0:
        raise TimeoutError("Out of time")
    return left


def synthesize(config, voice, pace, text, pending, target, deadline):
    result = pending.with_suffix(target.suffix)

    def generate():
        say(config, voice, pace, text, pending, deadline)
        if target.suffix == ".mp3":
            subprocess.run(["ffmpeg", "-nostdin", "-loglevel", "error", "-n", "-i", str(pending),
                            "-map_metadata", "-1", "-ac", "1", "-ar", "24000", "-c:a", "libmp3lame",
                            "-b:a", "64k", "-write_xing", "0", "-id3v2_version", "0", str(result)],
                           check=True, timeout=seconds_left(deadline), stdout=subprocess.DEVNULL)
            check_audio(result.parent, result.name)

    try:
        generate()
    except (ValueError, subprocess.CalledProcessError):
        if pace:
            raise
        # MP3 padding can push even a valid WAV past one minute. Clear the
        # private files before retrying, since ffmpeg -n will not overwrite them.
        for path in {pending, result}:
            path.unlink(missing_ok=True)
        pace += FASTER
        generate()
    # Only the selected format is published. The first WAV can still seed later parts.
    os.link(result, target)


def say(config, voice, pace, text, pending, deadline):
    run_cli(config, "say", config["model"], "--voice", voice, "--text", text, "-o", str(pending), *pace,
            timeout=seconds_left(deadline))
    check_wav(pending.parent, pending.name)
    with wave.open(str(pending), "rb") as audio:
        frames = audio.getnframes()
        if not 0 < frames <= 60 * audio.getframerate():
            raise ValueError("Empty or overlong WAV")
        expected = frames * audio.getnchannels() * audio.getsampwidth()
        if expected > 6 * 1024 * 1024 or len(audio.readframes(frames)) != expected:
            raise ValueError("Empty, truncated or overlong WAV")


def render(directory, config, tag, text, audio_format="mp3"):
    """Yield the text with its first link, then each further link once its WAV is ready."""
    turn = parse_tag(tag)
    if turn["device_id"] != config["device"]:
        raise ValueError("This turn belongs to a different device")
    if not text or "\x00" in text or len(text.encode()) > 4096 or re.search(r"(?:https?|sandbox)://", text, re.I):
        raise ValueError("Expected a reply of up to 4096 bytes without attachments")

    # Avoid guessing the next sequence of a pre-existing renderer. Reserve
    # the caption name exclusively before starting the first transfer.
    stem = f"reply_voice{time.time_ns()}"
    caption = directory / (stem + ".txt")
    if audio_format not in ("mp3", "wav"):
        raise ValueError("Unsupported voice format")
    if audio_format == "mp3" and not shutil.which("ffmpeg"):
        print("MP3 needs ffmpeg with libmp3lame", file=sys.stderr)
        raise FileNotFoundError("ffmpeg")
    target = directory / f"{stem}.{audio_format}"
    if target.exists() or target.is_symlink():
        raise FileExistsError("Voice filename in use")
    with caption.open("x", encoding="utf-8") as output:
        output.write(text)
    publish_caption(directory, **turn, text=text)

    deadline = time.monotonic() + SYNTHESIS_SECONDS
    parts = split_reply(text)
    voice, pace = config["voice"], []
    done = 1
    with tempfile.TemporaryDirectory(dir=directory) as tmp:
        pending = Path(tmp) / f"{stem}.wav"
        synthesize(config, voice, pace, parts[0], pending, target, deadline)
        try:
            publish_timed(directory, **turn, file=target.name)
        except (ValueError, OSError):
            print("Audio ready, using the normal link only", file=sys.stderr)
        yield f"{text}\n{link(target.name)}"
        try:
            if len(parts) > 1 and voice == "none":
                # "none" draws another speaker for each request. Keep the first one.
                voice = str(Path(tmp) / "reply.voice.gguf")
                run_cli(config, "voice", str(pending), voice, "--model", config["model"],
                        timeout=seconds_left(deadline))
            for number, part in enumerate(parts[1:MAX_PARTS], 2):
                name = f"{stem}_{number}.{audio_format}"
                synthesize(config, voice, pace, part, Path(tmp) / f"{stem}_{number}.wav", directory / name, deadline)
                done = number
                yield link(name)
        except (OSError, ValueError, subprocess.SubprocessError, wave.Error, EOFError) as error:
            # The first part may already be playing. Keep every finished part.
            print(f"Voice stopped: {type(error).__name__}", file=sys.stderr)
    if done < len(parts):
        print(f"Voice covers {done} of {len(parts)} parts", file=sys.stderr)


def link(name):
    return f"[voice](sandbox://irodori/{name})"


def instructions(config, audio_format="mp3"):
    script = shlex.quote(str(Path(__file__).resolve()))
    override = " --format wav" if audio_format == "wav" else ""
    return f"""Echo Show（device_id={config["device"]}）限定。メイン、サイド、キャラトークの返信に {audio_format.upper()} を付ける。
ユーザー発話の先頭にある日時と device_id のタグをそのまま使う。時刻の推測や補完はしない。
各返信につき1回、次のコマンドの TAG に元のタグ全体を1引数で渡し、標準入力にリンクを含まない返信本文を渡す。
本文は UTF-8 で4096バイト（日本語で約1300文字）以内。長い本文はコマンドが分割して合成するため、自分では分けない。
python3 -I {script} reply --tag TAG{override}
標準出力の本文と音声リンクを、複数行あればすべて順番どおりに同じスレッドに返す。ほかの読み上げ処理は重ねない。
コマンドが途中で止まったときも、出力済みの本文と音声リンクは返す。
タグを特定できないときや音声リンクが1つも出力されないときは本文のみ返す。"""


def voice_command():
    parser = argparse.ArgumentParser(description="Set up and run Echo Show voice replies")
    commands = parser.add_subparsers(dest="command", required=True)
    setup = commands.add_parser("setup")
    setup.add_argument("--device-id", required=True)
    setup.add_argument("--cli", type=Path)
    setup.add_argument("--install", action="store_true", help="Allow the pinned irodori-cpu installer")
    setup.add_argument("--voice", type=Path)
    setup.add_argument("--model", default=DEFAULT_MODEL)
    rules = commands.add_parser("rules")
    reply = commands.add_parser("reply")
    reply.add_argument("--tag", required=True)
    update = commands.add_parser("update")
    update.add_argument("--check", action="store_true")
    for command in (setup, rules, reply, update):
        command.add_argument("--format", choices=("mp3", "wav"), default="mp3",
                             help="Reply format for this command only (default: mp3)")
    args = parser.parse_args()
    directory = Path.home() / "irodori"
    settings = Path.home() / ".local/share/echo-muse/voice.json"
    if args.command == "setup":
        if not re.fullmatch(r"[a-zA-Z0-9_-]{1,128}", args.device_id):
            raise ValueError("Invalid device ID")
        if args.voice and not args.voice.is_file():
            raise ValueError("Expected a local voice file")
        cli = find_cli(args.cli, install=args.install)
        # Keep the installer's symlink: update replaces its versioned target.
        config = dict(device=args.device_id, cli=str(cli), model=args.model,
                      voice=str(args.voice.resolve(strict=True)) if args.voice else "none")
        if settings.exists() and json.loads(settings.read_bytes()) != config:
            raise ValueError("Existing configuration differs. Check voice.json before replacing it.")
        prepare(directory, config, args.format)
        settings.parent.mkdir(parents=True, exist_ok=True)
        if not settings.exists():
            with settings.open("x", encoding="utf-8") as output:
                json.dump(config, output)
        print(f"Ready: {args.format.upper()} replies, model and version 2 notification checked")
        return
    config = json.loads(settings.read_bytes())
    if args.command == "rules":
        print(instructions(config, args.format))
        return
    if args.command == "update":
        if args.check:
            subprocess.run([config["cli"], "update", "--check"], check=True)
        else:
            prepare(directory, config, args.format, update=True)
        return
    text = sys.stdin.read().strip()
    printed = False
    try:
        for lines in render(directory, config, args.tag, text, args.format):
            # Whatever stops this command later, the finished links are already out.
            printed = True
            print(lines, flush=True)
    except (OSError, ValueError, subprocess.SubprocessError, wave.Error, EOFError) as error:
        print(f"{'Voice stopped' if printed else 'Text only'}: {type(error).__name__}", file=sys.stderr)
        if not printed:
            print(text)


if __name__ == "__main__":
    if len(sys.argv) > 1 and sys.argv[1] in ("setup", "reply", "rules", "update"):
        os.umask(0o077)
        try:
            voice_command()
        except (OSError, ValueError, subprocess.SubprocessError) as error:
            sys.exit(f"Voice setup or update failed: {error}")
        sys.exit(0)

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path, help="Directory served as sandbox://irodori/")
    parser.add_argument("message_id", nargs="?")
    parser.add_argument("file", nargs="?")
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--init", action="store_true", help="Enable message ID polling before the first turn")
    modes.add_argument("--init-timed", action="store_true", help="Enable timestamp polling before the first turn")
    modes.add_argument("--timed", nargs=3, metavar=("DEVICE_ID", "UTTERANCE_TIME", "FILE"))
    args = parser.parse_args()
    if (args.init or args.init_timed or args.timed) and (args.message_id or args.file):
        parser.error("Unexpected extra arguments")
    if args.init or args.init_timed:
        write_notice(args.directory, {}, version=2 if args.init_timed else 1)
    elif args.timed:
        publish_timed(args.directory, *args.timed)
    elif args.message_id and args.file:
        publish(args.directory, args.message_id, args.file)
    else:
        parser.error("Specify --init or a user message ID and MP3 or WAV basename")
