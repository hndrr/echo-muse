"""Exercise the normal cloud entrypoints without fetching a model or starting Android."""
import hashlib
import json
import os
from pathlib import Path
import platform
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]
TOOLS = ROOT / "scripts/cloud-android"
MODEL = "irodori-tts-v5-mf"


@unittest.skipUnless(platform.system() == "Linux", "Linux development tools")
class DevelopmentVoiceTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.work = self.root / "work"
        self.log = self.root / "calls"
        self.env = dict(HOME=str(self.root), ECHO_UML_HOME=str(self.work),
                        PATH=f"{self.root}:/usr/bin:/bin", LOG=str(self.log))
        self.helper("curl", 'echo curl >> "$LOG"; exit 22')
        self.home = self.work / "irodori" / ("x64" if platform.machine() == "x86_64" else "arm64")

    def helper(self, name, script):
        path = self.root / name
        path.write_text("#!/bin/sh\nset -eu\n" + script + "\n")
        path.chmod(0o700)

    def cache(self):
        self.work.mkdir()
        (self.work / ".echo-uml").touch()
        self.helper("cli", '''echo "$* $SPEECH_MODEL_DIR" >> "$LOG"
[ "$1" != "update" ] || exit "${UPDATE_STATUS:-0}"''')
        link = self.home / ".local/bin/irodori-cpu"
        link.parent.mkdir(parents=True)
        link.symlink_to(self.root / "cli")

    def tool(self, *args, check=True):
        return subprocess.run([TOOLS / args[0], *args[1:]], env=self.env, cwd=self.root,
                              text=True, capture_output=True, check=check)

    def test_dev_container_and_codex_share_cached_runtime(self):
        self.cache()
        cmd = json.loads((ROOT / ".devcontainer/devcontainer.json").read_text())["postCreateCommand"]
        subprocess.run([ROOT / cmd[0], *cmd[1:]], env=self.env, cwd=ROOT, check=True)
        self.tool("echo-uml", "irodori", "setup")
        expected = ["--version", f"pull {MODEL}", f"options {MODEL} --json"]
        self.assertEqual(self.log.read_text().splitlines(),
                         [f"{cmd} {self.work}/irodori/models" for cmd in expected * 2])

    def test_android_only_setup_skips_voice_until_requested(self):
        self.cache()
        prebuilt = self.root / "prebuilt"
        prebuilt.mkdir()
        digest = hashlib.sha256((TOOLS / "kernel.config").read_bytes()).hexdigest()
        (prebuilt / "source.sha256").write_text(f"{digest}  kernel.config\n")
        self.env["ECHO_UML_PREBUILT"] = str(prebuilt)
        for directory in ("platforms/android-35", "build-tools/36.0.0", "platform-tools"):
            (self.work / "sdk" / directory).mkdir(parents=True)
        for name in (".image-ready", "android.ext4", ".lineage-ready", "lineage.ext4"):
            (self.work / name).touch()
        self.tool("echo-uml", "setup")
        self.assertFalse(self.log.exists())
        self.tool("echo-uml", "setup", "lineage", "--irodori")
        self.assertIn(f"pull {MODEL} {self.work}/irodori/models", self.log.read_text())

    def test_check_only_and_failed_update_do_not_download_models(self):
        self.cache()
        self.tool("irodori-cpu", "update", "--check")
        self.env["UPDATE_STATUS"] = "3"
        self.assertEqual(self.tool("irodori-cpu", "update", check=False).returncode, 3)
        self.env.pop("UPDATE_STATUS")
        self.tool("echo-uml", "irodori", "update")
        calls = [line.rsplit(" ", 1)[0] for line in self.log.read_text().splitlines()]
        self.assertEqual(["update --check", "update", "update", f"pull {MODEL}",
                          f"options {MODEL} --json"], calls)

    def test_rejects_bad_download_and_preserves_unrelated_directory(self):
        self.work.mkdir()
        other = self.work / "existing"
        other.write_text("untouched")
        self.assertNotEqual(self.tool("echo-uml", "irodori", "setup", check=False).returncode, 0)
        self.assertEqual([other], list(self.work.iterdir()))
        self.work = self.root / "clean"
        self.env["ECHO_UML_HOME"] = str(self.work)
        self.helper("curl", 'echo corrupt > release.tar.gz')
        self.assertNotEqual(self.tool("irodori-cpu", "--version", check=False).returncode, 0)
        self.assertFalse(list(self.work.rglob(".install.*")))
        self.assertFalse(list(self.work.rglob("irodori-cpu")))
