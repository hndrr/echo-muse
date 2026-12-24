import tempfile
import unittest
from pathlib import Path
from zipfile import ZipFile

from ci.check_personal_chat import verify


class PersonalChatTest(unittest.TestCase):
    def test_private_files_and_incomplete_builds_are_rejected(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            (root / "chat").mkdir()
            apk = root / "personal.apk"
            with ZipFile(apk, "w") as out:
                for name in ("chat/device.html", "chat/react-license.txt"):
                    (root / name).write_bytes(b"offline")
                    out.write(root / name, "assets/" + name)
            verify(apk, root)
            (root / "chat/device.html").write_bytes(b"changed")
            with self.assertRaises(ValueError):
                verify(apk, root)
            (root / "chat/device.html").write_bytes(b"offline")
            valid = apk.read_bytes()
            for name in ("assets/web-chat.json", "assets/.local/token",
                         "voices.local.json", "assets/voice.gguf", "assets/ca.pem", "assets/opening-topics.json",
                         "assets/chat/extra.txt"):
                with self.subTest(name=name):
                    apk.write_bytes(valid)
                    with ZipFile(apk, "a") as out:
                        out.writestr(name, b"test")
                    with self.assertRaises(ValueError):
                        verify(apk, root)


class AdbWebChatTest(unittest.TestCase):
    def test_deploy_prepares_embedded_chat_page(self):
        from deploy import prepare_chat_ui
        from unittest.mock import patch
        with patch("deploy.Path.is_file", return_value=True), patch("deploy.run") as cmd:
            prepare_chat_ui()
        self.assertEqual(cmd.call_count, 1)
        self.assertEqual(cmd.call_args.args, ("npm", "--prefix", "web", "run", "device"))
