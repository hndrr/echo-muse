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

from deploy import choose_device, verify_device

WORKFLOW = (Path(__file__).resolve().parents[1] / ".github/workflows/distribute.yml").read_text()
MERGE = dedent(WORKFLOW.split("run: |\n", 1)[1].split("\n  build:", 1)[0])
DELIVER = dedent(WORKFLOW.split("shell: python\n        run: |\n", 1)[1])


class DeviceTest(unittest.TestCase):
    def test_show8_and_show5_require_android_11_and_a_physical_device(self):
        props = {"ro.kernel.qemu": "", "ro.build.version.sdk": "30"}
        def adb(*args):
            return props[args[-1]]
        for name in ("athena", "cronos"):
            props["ro.product.device"] = name
            verify_device(adb, False)
            with self.assertRaises(RuntimeError):
                verify_device(adb, True)
        props["ro.product.device"] = "other"
        with self.assertRaises(RuntimeError):
            verify_device(adb, False)
        props.update({"ro.product.device": "athena", "ro.build.version.sdk": "31"})
        with self.assertRaises(RuntimeError):
            verify_device(adb, False)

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
    sha = "abcdef1234567890" * 2 + "abcdef12"
    release = "projects/42/apps/1:42:android:abc/releases/42"

    def exercise(self, tips, latest=1, failure=None, previous=(), **overrides):
        self.uploads = []
        self.sends = []
        self.log = io.StringIO()
        heads = iter(tips)

        def github(args, **kwargs):
            if args[2].endswith("/branches/develop"):
                return next(heads)
            prefix = "repos/demo/actions/runs/123/attempts/"
            if not args[2].startswith(prefix):
                raise ValueError()
            return previous[int(args[2].removeprefix(prefix)) - 1]

        with tempfile.TemporaryDirectory() as directory:
            (Path(directory) / "signed.apk").write_bytes(b"signed")
            env = dict(CODE="2", APP_ID="1:42:android:abc",
                       ACCESS="fake-token", GH_TOKEN="fake-github", GITHUB_REPOSITORY="demo",
                       RUNNER_TEMP=directory, HOME=directory, GITHUB_SHA=self.sha, PATH=os.environ["PATH"],
                       GITHUB_RUN_ID="123", GITHUB_RUN_ATTEMPT=str(len(previous) + 1))
            release = dict(name=self.release, buildVersion="2", displayVersion="0.1.0-ci-abcdef123456",
                           binaryDownloadUri="private-url")
            release.update(overrides)

            def simulate(req, timeout):
                if req.full_url.endswith(":upload"):
                    self.uploads.append(req.data)
                    result = {"name": "projects/42/apps/1:42:android:abc/releases/-/operations/42"}
                elif "/operations/" in req.full_url:
                    if failure == "poll":
                        raise TimeoutError()
                    result = dict(done=True, response=dict(release=release, result="RELEASE_CREATED"))
                elif req.full_url.endswith(":distribute"):
                    if failure == "distribute":
                        raise error.HTTPError("private-url", 403, "private-url", {}, None)
                    self.sends.append((req.full_url, json.loads(req.data)))
                    result = {}
                else:
                    result = {"releases": [dict(release, buildVersion=str(latest))] if latest else []}
                return io.BytesIO(json.dumps(result).encode())

            with patch.dict(os.environ, env, clear=True), patch("urllib.request.urlopen", simulate), \
                    patch("subprocess.check_output", side_effect=github), patch("time.sleep"), redirect_stdout(self.log):
                exec(DELIVER, {})

    def assert_distributed(self):
        url = f"https://firebaseappdistribution.googleapis.com/v1/{self.release}:distribute"
        self.assertEqual([(url, {"groupAliases": ["echo-muse"]})], self.sends)
        self.assertEqual("Distributed build 2.\n", self.log.getvalue())

    def test_latest_only(self):
        self.exercise(["newer"])
        self.assertFalse(self.uploads)
        self.assertFalse(self.sends)
        self.exercise([self.sha, "newer"])
        self.assertEqual([b"signed"], self.uploads)
        self.assertFalse(self.sends)
        self.exercise(["newer"], latest=2, previous=("failure",))
        self.assertFalse(self.uploads)
        self.assertFalse(self.sends)
        self.exercise([self.sha], latest=3)
        self.assertFalse(self.uploads)
        self.assertFalse(self.sends)

    def test_group_only_and_sanitized_logs(self):
        self.exercise([self.sha, self.sha], latest=None)
        self.assert_distributed()
        with self.assertRaises(SystemExit) as caught:
            self.exercise([self.sha, self.sha], failure="distribute")
        self.assertEqual("Distribution failed (HTTP 403).", str(caught.exception))
        self.assertEqual("", self.log.getvalue())

    def test_retry_after_failed_distribution_or_poll_reuses_matching_release(self):
        for failure in ("distribute", "poll"):
            with self.subTest(failure=failure):
                with self.assertRaises(SystemExit):
                    self.exercise([self.sha, self.sha], failure=failure)
                self.assertEqual([b"signed"], self.uploads)
                self.assertFalse(self.sends)
                self.exercise([self.sha], latest=2, previous=("failure",))
                self.assertFalse(self.uploads)
                self.assert_distributed()

    def test_successful_run_is_not_sent_again(self):
        self.exercise([self.sha], latest=2, previous=("success", "cancelled"))
        self.assertFalse(self.uploads)
        self.assertFalse(self.sends)

    def test_existing_build_with_matching_version_is_distributed(self):
        self.exercise([self.sha], latest=2)
        self.assertFalse(self.uploads)
        self.assert_distributed()

    def test_same_number_from_another_commit_or_app_fails_closed(self):
        for mismatch in (dict(displayVersion="0.1.0-ci-000000000000"),
                         dict(name="projects/42/apps/1:42:android:other/releases/42")):
            with self.subTest(mismatch=mismatch):
                with self.assertRaises(SystemExit):
                    self.exercise([self.sha], latest=2, **mismatch)
                self.assertFalse(self.uploads)
                self.assertFalse(self.sends)
