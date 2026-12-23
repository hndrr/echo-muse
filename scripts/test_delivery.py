"""Exercise the actual inline workflow gates with no credentials or network."""
from contextlib import redirect_stdout
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
from textwrap import dedent
import unittest
from unittest.mock import patch
from urllib import error

from deploy import choose_device

WORKFLOW = (Path(__file__).resolve().parents[1] / ".github/workflows/distribute.yml").read_text()
MERGE = dedent(WORKFLOW.split("run: |\n", 1)[1].split("\n  build:", 1)[0])
DELIVER = dedent(WORKFLOW.split("shell: python\n        run: |\n", 1)[1])


class DeviceTest(unittest.TestCase):
    def test_only_one_explicit_target(self):
        devices = "List of devices attached\none\tdevice\ntwo\tdevice\nold\toffline"
        for serial in (None, "old", "unknown"):
            with self.assertRaises(RuntimeError):
                choose_device(devices, serial, False)
        with self.assertRaises(RuntimeError):
            choose_device("", None, False)
        self.assertEqual("two", choose_device(devices, "two", False))
        with self.assertRaises(RuntimeError):
            choose_device("one device", None, True)


class MergeTest(unittest.TestCase):
    def eligible(self, pr, head="abc"):
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory) / "outputs"
            output.touch()
            env = dict(PATH=os.environ["PATH"], GITHUB_RUN_NUMBER="15", BASE="42",
                       GITHUB_SHA="abc", GITHUB_REPOSITORY="example/repo", GITHUB_OUTPUT=str(output),
                       TIP=head, PR=json.dumps(pr))
            stub = """
            gh() {
              if [[ "$2" == */pulls ]]; then echo "$PR"; else echo "$TIP"; fi
            }
            sleep() { :; }
            """
            subprocess.run(["bash", "-c", stub + MERGE], env=env, check=True, capture_output=True)
            return output.read_text().strip()

    def test_only_merged_tip(self):
        pr = dict(merged_at="now", base=dict(ref="develop", repo=dict(id=1508056507)), merge_commit_sha="abc")
        self.assertEqual("code=57", self.eligible([pr]))
        self.assertFalse(self.eligible([]))
        self.assertFalse(self.eligible([pr], head="newer"))
        self.assertFalse(self.eligible([dict(pr, merged_at=None)]))
        self.assertFalse(self.eligible([dict(pr, merge_commit_sha="older")]))
        for ref, repo in (("other", 1508056507), ("develop", 42)):
            self.assertFalse(self.eligible([dict(pr, base=dict(ref=ref, repo=dict(id=repo)))]))


class DistributionTest(unittest.TestCase):
    def exercise(self, tips, latest=1, failure=False):
        self.uploads = []
        self.sends = []
        self.log = io.StringIO()
        with tempfile.TemporaryDirectory() as directory:
            (Path(directory) / "signed.apk").write_bytes(b"signed")
            env = dict(CODE="2", APP_ID="1:42:android:abc",
                       ACCESS="fake-token", GH_TOKEN="fake-github", GITHUB_REPOSITORY="demo",
                       RUNNER_TEMP=directory, HOME=directory, GITHUB_SHA="abc", PATH=os.environ["PATH"])

            def simulate(req, timeout):
                if req.full_url.endswith(":upload"):
                    self.uploads.append(req.data)
                    result = {"name": "projects/42/apps/1:42:android:abc/releases/-/operations/42"}
                elif "/operations/" in req.full_url:
                    release = dict(name="projects/42/apps/1:42:android:abc/releases/42",
                                   buildVersion="2", binaryDownloadUri="private-url")
                    result = dict(done=True, response=dict(release=release, result="RELEASE_CREATED"))
                elif req.full_url.endswith(":distribute"):
                    if failure:
                        raise error.HTTPError("private-url", 403, "private-url", {}, None)
                    self.sends.append(json.loads(req.data))
                    result = {}
                else:
                    result = {"releases": [{"buildVersion": str(latest)}]}
                return io.BytesIO(json.dumps(result).encode())

            with patch.dict(os.environ, env, clear=True), patch("urllib.request.urlopen", simulate), \
                    patch("subprocess.check_output", side_effect=tips), patch("time.sleep"), redirect_stdout(self.log):
                exec(DELIVER, {})

    def test_latest_only(self):
        self.exercise(["newer"])
        self.assertFalse(self.uploads)
        self.assertFalse(self.sends)
        self.exercise(["abc", "newer"])
        self.assertEqual([b"signed"], self.uploads)
        self.assertFalse(self.sends)
        for latest in (2, 3):
            self.exercise([], latest=latest)
            self.assertFalse(self.uploads)
            self.assertFalse(self.sends)

    def test_group_only_and_sanitized_logs(self):
        self.exercise(["abc", "abc"])
        self.assertEqual([{"groupAliases": ["echo-muse"]}], self.sends)
        self.assertEqual("Distributed build 2.\n", self.log.getvalue())
        with self.assertRaises(SystemExit) as caught:
            self.exercise(["abc", "abc"], failure=True)
        self.assertEqual("Distribution failed (HTTP 403).", str(caught.exception))
        self.assertEqual("", self.log.getvalue())
