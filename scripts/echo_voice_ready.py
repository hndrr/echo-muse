"""Optional VM hooks for an early caption and a completed, uniquely named WAV."""
import argparse
from datetime import datetime
import json
import os
from pathlib import Path
import re
import tempfile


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
    check_wav(directory, file)
    write_notice(directory, {**params, "file": file}, version=2)


def publish(directory, reply_to_message_id, file, *, invoke=None):
    """invoke, if supplied, is a host callback bound to the originating device."""
    directory = Path(directory)
    if not reply_to_message_id.strip() or len(reply_to_message_id) > 512:
        raise ValueError("Missing or invalid user message ID")
    check_wav(directory, file)
    params = {"reply_to_message_id": reply_to_message_id, "file": file}
    write_notice(directory, params)
    if invoke is not None:
        return invoke("echomuse.voice_ready", params)


if __name__ == "__main__":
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
        parser.error("Specify --init or a user message ID and WAV basename")
