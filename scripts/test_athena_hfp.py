import io
import struct
import subprocess
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import Mock, call, patch

from athena_hfp import (AUDIO, BOOT_FILES, BOOT_TEMPS, HAL_COPY, INIT, INIT_RC, PREVIOUS_HAL, PROFILE,
                        INACTIVE_XML, LEGACY_FILES, PROFILE_COPY, PROFILE_XML, RESTART_MARKERS, SYSCONFIG, VENDOR, Device, boot_mount,
                        boot_files, configure_boot, configure_playback, mounted,
                        prepare, require_idle, route_i2s, run,
                        system_transaction)


class AthenaHfpTest(unittest.TestCase):
    def test_only_the_known_playback_layout_gets_16bit_and_short_periods(self):
        sample = bytearray(0x106210)
        with self.assertRaises(ValueError):
            configure_playback(sample)
        with patch("athena_hfp.digest", return_value=PREVIOUS_HAL), self.assertRaises(ValueError):
            configure_playback(sample)
        struct.pack_into("<II", sample, 0x10618c, 0xe3530a02, 0x23a03a02)
        struct.pack_into("<I", sample, 0x1061c4, 0xe3a00004)
        struct.pack_into("<II", sample, 0x106204, 0xe1a05001, 0x13005002)
        expected = sample.copy()
        struct.pack_into("<II", expected, 0x10618c, 0xe3530b02, 0x23a03b02)
        struct.pack_into("<I", expected, 0x1061c4, 0xe3a00001)
        struct.pack_into("<II", expected, 0x106204, 0xe3a05003, 0xe3a07008)
        with patch("athena_hfp.digest", side_effect=[PREVIOUS_HAL, AUDIO.changed]):
            self.assertEqual(configure_playback(sample), expected)

    def test_temporary_mount_must_not_be_mistaken_for_a_boot_upgrade(self):
        device = Mock(spec=Device)
        device.shell.return_value = f"1 2 0:15 /temporary {HAL_COPY} rw - tmpfs tmpfs rw"
        with self.assertRaises(ValueError):
            boot_files(device)
        device.shell.return_value = (
            f"1 2 179:21 {HAL_COPY} {AUDIO.target} ro - ext4 /dev/root ro\n"
            f"3 1 0:15 /temporary {AUDIO.target} rw - tmpfs tmpfs rw"
        )
        self.assertFalse(boot_mount(device))

    def test_upgrade_rechecks_old_copy_and_only_replaces_that_file(self):
        device = Mock(spec=Device)
        device.shell.side_effect = ["", PREVIOUS_HAL, BOOT_FILES[PROFILE_COPY], BOOT_FILES[SYSCONFIG], BOOT_FILES[INIT]]
        found = boot_files(device)
        self.assertEqual(found, {**BOOT_FILES, HAL_COPY: PREVIOUS_HAL})
        script = system_transaction([HAL_COPY], True, previous_files=found)
        self.assertLess(script.index(PREVIOUS_HAL), script.index("cp "))
        self.assertLess(script.index(AUDIO.changed), script.index("mv "))
        self.assertNotIn(AUDIO.target, script)
        self.assertNotIn(f"rm {HAL_COPY}", script)
        self.assertNotIn(f"rm -f {HAL_COPY}", script)
        self.assertIn(PREVIOUS_HAL, system_transaction([HAL_COPY], False, previous_files=found))

    def test_unknown_vendor_or_sysconfig_is_untouched(self):
        for item in (PROFILE, AUDIO):
            with self.assertRaises(ValueError):
                prepare(item, b"different image")

    def test_only_btsco_references_and_config_change(self):
        original = bytearray(0xce000)
        original[0xcd390] = 3
        for field, base, old, new in (
            (0x653d0, 0x64df4, b"VOIP_Call_BT_Playback", b"I2S3DL3_PLayback"),
            (0x724a0, 0x71ee4, b"VOIP_Call_BT_Capture", b"I2S0VUL2_Capture"),
        ):
            struct.pack_into("<I", original, field, len(original) - base)
            original.extend(old + b"\0" + new + b"\0")
        result = route_i2s(original)
        self.assertEqual(struct.unpack_from("<4I", result, 0xcd390), (2, 1, 0, 0))
        for field, base, name in ((0x653d0, 0x64df4, b"I2S3DL3_PLayback"),
                                  (0x724a0, 0x71ee4, b"I2S0VUL2_Capture")):
            offset = base + struct.unpack_from("<I", result, field)[0]
            self.assertTrue(result.startswith(name + b"\0", offset))
        expected = bytearray(original)
        for offset in (0xcd390, 0xcd394, 0x653d0, 0x724a0):
            expected[offset:offset+4] = result[offset:offset+4]
        self.assertEqual(result, expected)
        with self.assertRaises(ValueError):
            route_i2s(result)

    def test_only_our_single_verified_ram_mount_can_be_removed(self):
        info = f"271 22 0:15 /echo-muse-audio2.so {AUDIO.target} rw - tmpfs tmpfs rw\n"
        self.assertTrue(mounted(AUDIO, AUDIO.changed, info))
        self.assertFalse(mounted(PROFILE, PROFILE.original, info))
        for other in ("", info * 2, info.replace("echo-muse", "other"), info.replace("tmpfs", "ext4")):
            with self.assertRaises(ValueError):
                mounted(AUDIO, AUDIO.changed, other)
        with self.assertRaises(ValueError):
            mounted(AUDIO, AUDIO.original, info)

    def test_show5_is_never_modified(self):
        device = Device("test")
        device.shell = Mock(return_value="cronos")
        with self.assertRaises(ValueError):
            run(device, "apply")
        device.shell.assert_called_once_with("getprop", "ro.product.device")

    def test_status_after_reboot_does_not_require_root(self):
        device = Device("test")
        device.shell = Mock(side_effect=["athena", "30", "I2S0VUL2_Capture I2S3DL3_PLayback"])
        device.check(require_root=False)
        self.assertNotIn(call("id", "-u"), device.shell.call_args_list)
        device.shell.side_effect = ["athena", "30", "2000"]
        with self.assertRaises(ValueError):
            run(device, "install")

    def test_idle_check_works_during_muse_suspension_or_mute(self):
        device = Mock(spec=Device)
        for state in ("listening", "muted", "disabled", "suspended"):
            device.shell.return_value = f'Broadcast completed: result=0, data="{state}"'
            require_idle(device)
        for state in ("call", "starting", "setup", ""):
            device.shell.return_value = f'data="{state}"'
            with self.assertRaises(ValueError):
                require_idle(device)

    def test_repeat_apply_does_not_restart(self):
        device = Mock(spec=Device)
        device.state.return_value = True
        device.shell.return_value = ""
        run(device, "apply")
        device.attach.assert_not_called()
        device.restart.assert_not_called()

    def ram_device(self, mounted):
        # Each invocation has a fresh Device. Only the simulated files and
        # mounts survive a lost connection to the previous host process.
        markers = set()
        active = {PROFILE: mounted, AUDIO: mounted}

        def connect(state="listening"):
            device = Device("test")
            device.check = Mock()
            device.adb = Mock()
            device.state = Mock(side_effect=active.__getitem__)
            device.attach = Mock(side_effect=lambda item, data: active.__setitem__(item, True))
            device.detach = Mock(side_effect=lambda item: active.__setitem__(item, False))

            def shell(*args):
                if args[0] == "am":
                    if "reservation" in args:
                        return 'data="reserved"'
                    return f'data="{state}"'
                if args[0] == "sh" and "operation renew" in args[-1]:
                    return "restarted"
                if args[0] == "mkdir":
                    markers.add(args[1])
                if args[0] == "rmdir":
                    markers.remove(args[1])
                if args[0] == "sh" and any(path in args[-1] for path in markers):
                    return "pending"
                return ""

            device.shell = Mock(side_effect=shell)
            return device

        return connect, active, markers

    @patch("athena_hfp.prepare", return_value=b"verified")
    def test_apply_retries_failed_framework_restart_without_remounting(self, _):
        connect, active, markers = self.ram_device(False)
        first = connect()
        shell = first.shell.side_effect

        def disconnect(*args):
            if "operation renew" in args[-1]:
                raise subprocess.TimeoutExpired("stop", 60)
            return shell(*args)

        first.shell.side_effect = disconnect
        with self.assertRaises(subprocess.TimeoutExpired):
            run(first, "apply")
        self.assertTrue(all(active.values()))
        self.assertEqual(markers, set(RESTART_MARKERS.values()))
        with redirect_stdout(io.StringIO()) as output:
            run(connect(), "status")
        self.assertIn("サービス再起動待ち", output.getvalue())
        self.assertNotIn("適用中", output.getvalue())

        busy = connect("call")
        with self.assertRaisesRegex(ValueError, "待機画面"):
            run(busy, "apply")
        self.assertFalse(any("operation renew" in c.args[-1] for c in busy.shell.call_args_list))
        self.assertEqual(markers, set(RESTART_MARKERS.values()))

        retry = connect()
        run(retry, "apply")
        retry.attach.assert_not_called()
        self.assert_one_restart(retry)
        self.assertFalse(markers)
        done = connect()
        run(done, "apply")
        self.assertFalse(any("operation renew" in c.args[-1] for c in done.shell.call_args_list))

    @patch("athena_hfp.prepare", return_value=b"verified")
    def test_new_call_or_expired_reservation_prevents_restart(self, _):
        for action in ("apply", "restore"):
            for reason in ("busy", "expired"):
                with self.subTest(action=action, reason=reason):
                    connect, _, markers = self.ram_device(action == "restore")
                    device = connect()
                    original = device.shell.side_effect
                    reservations = []

                    def changed(*args):
                        if "reservation" in args:
                            reservations.append((args[-4], args[-1]))
                        elif reason == "expired" and "operation renew" in args[-1]:
                            return "busy"
                        elif args[0] == "am" and reservations and reason == "busy":
                            return 'data="call"'
                        return original(*args)

                    device.shell.side_effect = changed
                    with self.assertRaises(ValueError):
                        run(device, action)
                    self.assertEqual(reason == "expired",
                                     any("operation renew" in c.args[-1] for c in device.shell.call_args_list))
                    self.assertEqual(len({key for _, key in reservations}), 1)
                    self.assertEqual(reservations[0][0], "acquire")
                    self.assertEqual(reservations[-1][0], "release")
                    self.assertTrue(markers)
                    run(connect(), action)
                    self.assertFalse(markers)

    @patch("athena_hfp.prepare", return_value=b"verified")
    def test_no_reservation_support_does_not_touch_mounts(self, _):
        connect, _, markers = self.ram_device(False)
        device = connect()
        original = device.shell.side_effect
        device.shell.side_effect = lambda *args: "result=0" if "reservation" in args else original(*args)
        with self.assertRaisesRegex(ValueError, "最新版"):
            run(device, "apply")
        device.attach.assert_not_called()
        self.assertFalse(markers)

    def test_partial_restore_retries_framework_restart_even_when_only_audio_remains(self):
        connect, active, markers = self.ram_device(True)
        first = connect()

        def partial_detach(item):
            if item == AUDIO:
                raise OSError("disconnected")
            active[item] = False

        first.detach.side_effect = partial_detach
        with self.assertRaises(OSError):
            run(first, "restore")
        self.assertEqual(active, {PROFILE: False, AUDIO: True})
        self.assertIn(RESTART_MARKERS[PROFILE], markers)
        retry = connect()
        run(retry, "restore")
        retry.detach.assert_called_once_with(AUDIO)
        self.assert_one_restart(retry)
        self.assertFalse(any(active.values()))
        self.assertFalse(markers)

    @patch("athena_hfp.prepare", return_value=b"verified")
    def test_busy_device_is_not_restarted(self, _):
        device = Mock(spec=Device)
        device.state.return_value = False
        device.shell.side_effect = lambda *args: 'data="call"' if args[0] == "am" else ""
        with self.assertRaises(ValueError):
            run(device, "apply")
        device.attach.assert_not_called()
        device.restart.assert_not_called()

    @patch("athena_hfp.prepare", return_value=b"verified")
    def test_partial_failure_undoes_only_new_mounts(self, _):
        device = Mock(spec=Device)
        device.state.side_effect = [False, False, False, False, True]
        device.shell.side_effect = lambda *args: ('data="reserved"' if "reservation" in args else
                                                  'data="listening"' if args[0] == "am" else "")
        device.attach.side_effect = [None, OSError()]
        with self.assertRaises(OSError):
            run(device, "apply")
        self.assertEqual(device.detach.call_args_list, [call(PROFILE)])
        device.restart.assert_not_called()

    def test_startup_uses_the_verified_athena_vendor_and_profile(self):
        from xml.etree import ElementTree
        root = ElementTree.fromstring(PROFILE_XML)
        entry = root.find("component-override")
        self.assertEqual(entry.get("package"), "com.android.bluetooth")
        self.assertEqual(entry.find("component").attrib,
                         {"class": "com.android.bluetooth.hfp.HeadsetService", "enabled": "true"})
        trigger, mount, profile = INIT_RC.decode().splitlines()
        self.assertIn("on post-fs && property:ro.product.device=athena", trigger)
        self.assertIn(VENDOR, trigger)
        self.assertEqual(mount.split(), ["mount", "none", HAL_COPY, AUDIO.target, "bind"])

        self.assertEqual(profile.split(), ["mount", "none", PROFILE_COPY, SYSCONFIG, "bind"])
        self.assertIsNone(ElementTree.fromstring(INACTIVE_XML).find("component-override"))

    def test_unknown_file_prevents_install_and_removal(self):
        device = Mock(spec=Device)
        device.shell.return_value = "unknown file"
        for action in ("install", "uninstall"):
            with self.assertRaises(ValueError):
                run(device, action)
        device.adb.assert_not_called()

    def test_boot_mount_is_distinct_from_ram_or_stock(self):
        device = Mock(spec=Device)
        device.shell.return_value = f"271 22 0:15 /echo-muse-audio2.so {AUDIO.target} rw - tmpfs tmpfs rw"
        self.assertFalse(boot_mount(device))
        device.shell.return_value = f"271 22 179:21 {HAL_COPY} {AUDIO.target} ro - ext4 /dev/root ro"
        self.assertTrue(boot_mount(device))

    def test_deleted_boot_mount_requires_a_reboot_not_a_new_install(self):
        device = Mock(spec=Device)
        info = f"271 22 179:21 {HAL_COPY}//deleted {AUDIO.target} ro - ext4 /dev/root ro"
        device.shell.side_effect = lambda *args: {"cat": info, "sha256sum": AUDIO.changed}.get(args[0], "")
        for action in ("status", "uninstall"):
            with redirect_stdout(io.StringIO()) as output:
                run(device, action)
            self.assertIn("解除済み・再起動待ち", output.getvalue())
        with self.assertRaisesRegex(ValueError, "再起動待ち"):
            run(device, "install")
        device.state.assert_not_called()
        device.adb.assert_not_called()
        device.shell.side_effect = lambda *args: {"cat": info, "sha256sum": "other"}.get(args[0], "")
        with self.assertRaises(ValueError):
            run(device, "status")

    def test_deleted_old_mount_with_a_new_copy_is_an_upgrade(self):
        device = Mock(spec=Device)
        info = f"271 22 179:21 {HAL_COPY}//deleted {AUDIO.target} ro - ext4 /dev/root ro"
        device.shell.side_effect = lambda *args: {"cat": info, "sha256sum": PREVIOUS_HAL}.get(args[0], "")
        with patch("athena_hfp.boot_files", return_value=BOOT_FILES), redirect_stdout(io.StringIO()) as output:
            run(device, "status")
        self.assertIn("更新済み・再起動待ち", output.getvalue())
        self.assertIn("起動時の音声経路 旧版", output.getvalue())
        self.assertNotIn("解除済み", output.getvalue())

    def assert_one_restart(self, device):
        scripts = [c.args[-1] for c in device.shell.call_args_list if "operation renew" in c.args[-1]]
        self.assertEqual(len(scripts), 1)
        steps = scripts[0].splitlines()
        self.assertLess(steps.index("stop"), steps.index("setprop ctl.restart vendor.audio-hal-2-0"))
        self.assertLess(steps.index("setprop ctl.restart vendor.audio-hal-2-0"), steps.index("start"))

    def test_device_rechecks_expiry_after_host_sleep_before_either_restart(self):
        # Run the actual guarded shell command against stubs. The host received
        # the reservation before sleep, but it now belongs to a different call.
        for changed in ([PROFILE, AUDIO], [AUDIO]):
            for response in ("busy", "reserved"):
                with self.subTest(changed=changed, response=response):
                    device = Device("test")
                    output = []
                    reservation = "a" * 32

                    def shell(*args):
                        self.assertEqual(args[:2], ("sh", "-c"))
                        self.assertIn("operation renew --es reservation " + reservation, args[-1])
                        stubs = """
am() { echo 'data="RESPONSE"'; }
stop() { echo stopped; }
setprop() { echo property; }
start() { echo started; }
""".replace("RESPONSE", response)
                        result = subprocess.run(["/bin/sh", "-c", stubs + args[-1]], text=True, capture_output=True,
                                                check=True, env={"PATH": "/nonexistent"})
                        output.extend(result.stdout.splitlines())
                        return result.stdout.strip()

                    device.shell = shell
                    if response == "busy":
                        with self.assertRaisesRegex(ValueError, "予約"):
                            device.restart(changed, reservation)
                        self.assertEqual(output, ["busy"])
                    else:
                        device.restart(changed, reservation)
                        expected = ["stopped", "property", "started"] if PROFILE in changed else ["property"]
                        self.assertEqual(output, expected + ["restarted"])

    def test_restart_attempts_start_even_if_stop_times_out_or_disconnects(self):
        device = Device("test")
        for error in (subprocess.TimeoutExpired("stop", 60), subprocess.CalledProcessError(1, "stop")):
            device.shell = Mock(side_effect=[error, ""])
            with self.assertRaises(type(error)):
                device.restart([PROFILE], "a" * 32)
            self.assertIn("operation renew", device.shell.call_args_list[0].args[-1])
            self.assertEqual(device.shell.call_args_list[-1], call("start"))

    def test_failed_install_cleans_before_remount_and_can_retry_and_uninstall(self):
        # Run the actual copy/check/rename/trap in a scratch directory. No
        # device, privileges, system paths or real mount operations are used.
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            staged = root / "dev" / Path(SYSCONFIG).name
            installed = root / SYSCONFIG.lstrip("/")
            tmp = root / BOOT_TEMPS[SYSCONFIG].lstrip("/")
            staged.parent.mkdir()
            installed.parent.mkdir(parents=True)

            def execute(install, leftovers=()):
                script = system_transaction([SYSCONFIG], install, leftovers=leftovers)
                script = script.replace("/system/etc/", "system/etc/").replace("cp /dev/", "cp dev/")
                stubs = """
grep() { :; }
chown() { :; }
chcon() { :; }
sync() { :; }
mount() {
    if [ "$2" = remount,ro ] && [ ! -e "$staging" ]; then echo clean; fi
}
"""
                return subprocess.run(["sh", "-c", stubs + script], cwd=root, capture_output=True,
                                      text=True, env={"PATH": "/usr/bin:/bin:/sbin", "staging": str(tmp)})

            staged.write_bytes(b"incomplete")
            result = execute(True)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("clean", result.stdout)
            self.assertFalse(installed.exists())
            self.assertFalse(tmp.exists())
            staged.write_bytes(INACTIVE_XML)
            self.assertEqual(execute(True).returncode, 0)
            self.assertEqual(installed.read_bytes(), INACTIVE_XML)
            self.assertEqual(execute(False).returncode, 0)
            self.assertFalse(installed.exists())
            tmp.write_bytes(b"interrupted")
            self.assertNotEqual(execute(True).returncode, 0)
            self.assertEqual(tmp.read_bytes(), b"interrupted")  # not created by this transaction
            self.assertEqual(execute(True, [BOOT_TEMPS[SYSCONFIG]]).returncode, 0)
            self.assertFalse(tmp.exists())
            tmp.symlink_to(staged)
            self.assertNotEqual(execute(False, [BOOT_TEMPS[SYSCONFIG]]).returncode, 0)
            self.assertTrue(tmp.is_symlink())
            self.assertEqual(staged.read_bytes(), INACTIVE_XML)

    def test_status_and_uninstall_find_orphan_even_without_installed_files(self):
        device = Mock(spec=Device)
        tmp = BOOT_TEMPS[HAL_COPY]
        scripts = []

        def shell(*args):
            if args[0] == "getprop":
                return "disabled"
            if args[0] == "am":
                return 'data="muted"'
            if args[0] == "sh" and tmp in args[-1]:
                if args[-1].startswith("set -eu"):
                    scripts.append(args[-1])
                elif not scripts:
                    return "file"
            return ""
        device.shell.side_effect = shell
        with redirect_stdout(io.StringIO()) as output:
            run(device, "status")
        self.assertIn(tmp, output.getvalue())
        self.assertIn("uninstall", output.getvalue())
        self.assertFalse(scripts)
        run(device, "uninstall")
        self.assertEqual(len(scripts), 1)
        self.assertIn(f"rm {tmp}", scripts[0])
        self.assertNotIn(f"rm {HAL_COPY}", scripts[0])

    def test_reinstall_is_read_only_and_new_vendor_refused(self):
        device = Mock(spec=Device)
        device.shell.side_effect = ["disabled", VENDOR, "disabled", "other"]
        configure_boot(device, True, BOOT_FILES)
        with self.assertRaises(ValueError):
            configure_boot(device, True, {})
        device.adb.assert_not_called()

    def test_interrupted_boot_update_never_publishes_the_profile_alone(self):
        for installing in (True, False):
            files = set() if installing else set(BOOT_FILES)
            script = system_transaction(BOOT_FILES if installing else reversed(BOOT_FILES), installing)
            for line in script.splitlines():
                if line.startswith("mv "):
                    files.add(line.split()[-1])
                elif line.startswith("rm "):
                    files.remove(line.split()[-1])
                if INIT in files:
                    self.assertEqual(files, set(BOOT_FILES))
                if SYSCONFIG in files:
                    self.assertNotEqual(BOOT_FILES[SYSCONFIG], LEGACY_FILES[SYSCONFIG])
            self.assertEqual(files, set(BOOT_FILES) if installing else set())

    def test_legacy_profile_is_disabled_before_removing_old_rule(self):
        device = Mock(spec=Device)
        info = f"60 22 179:21 {HAL_COPY} {AUDIO.target} ro - ext4 /dev/root ro"
        device.shell.side_effect = ["disabled", info, 'data="disabled"', "", ""]
        found = {**LEGACY_FILES, HAL_COPY: AUDIO.changed}
        with patch("athena_hfp.boot_files", return_value={HAL_COPY: AUDIO.changed}), self.assertRaisesRegex(ValueError, "再起動"):
            configure_boot(device, False, found)
        script = device.shell.call_args_list[-2].args[-1]
        self.assertLess(script.index("rm " + SYSCONFIG), script.index("rm " + INIT))
        self.assertIn(LEGACY_FILES[SYSCONFIG], script)
        self.assertIn(LEGACY_FILES[INIT], script)

    def test_only_one_known_active_profile_bind_is_accepted(self):
        device = Mock(spec=Device)
        info = f"60 22 179:21 {PROFILE_COPY} {SYSCONFIG} ro - ext4 /dev/root ro"
        active = {**BOOT_FILES, SYSCONFIG: BOOT_FILES[PROFILE_COPY]}
        device.shell.side_effect = [info, *active.values()]
        self.assertEqual(boot_files(device), BOOT_FILES)
        for invalid in (info + "\n" + info, info.replace(PROFILE_COPY, "/other")):
            device.shell.side_effect = [invalid]
            with self.assertRaises(ValueError):
                boot_files(device)
        device.shell.side_effect = [info, *BOOT_FILES.values()]
        with self.assertRaises(ValueError):
            boot_files(device)

    @patch("athena_hfp.boot_files", return_value=BOOT_FILES)
    def test_status_reports_a_partial_runtime_bind(self, _):
        hal = f"60 22 179:21 {HAL_COPY} {AUDIO.target} ro - ext4 /dev/root ro"
        profile = f"61 22 179:21 {PROFILE_COPY} {SYSCONFIG} ro - ext4 /dev/root ro"
        for info, partial in (("", False), (hal, True), (profile, True), (hal + "\n" + profile, False)):
            device = Mock(spec=Device)
            device.shell.side_effect = lambda *args: {"cat": info, "sha256sum": AUDIO.changed}.get(args[0], "")
            with redirect_stdout(io.StringIO()) as output:
                run(device, "status")
            self.assertIn("起動時の通話プロファイル", output.getvalue())
            self.assertEqual(partial, "一部だけが有効" in output.getvalue())

    def test_order_and_restore_read_only_on_exit(self):
        self.assertEqual(list(BOOT_FILES), [HAL_COPY, PROFILE_COPY, SYSCONFIG, INIT])
        install = system_transaction(BOOT_FILES, True)
        undo = system_transaction(reversed(BOOT_FILES), False)
        self.assertLess(install.index("mv "), install.index("mv /system/etc/.echo-muse-athena-hfp.rc"))
        self.assertLess(undo.index("rm " + INIT), undo.index("rm " + HAL_COPY))
        for script in (install, undo):
            self.assertLess(script.index("remount,ro"), script.index("remount,rw"))
            self.assertNotIn(AUDIO.target, script)
            self.assertNotIn(PROFILE.target, script)
            for sha in BOOT_FILES.values():
                self.assertIn(sha, script)

    def test_status_explains_reboot_between_boot_update_or_removal_steps(self):
        info = f"60 22 179:21 {HAL_COPY} {AUDIO.target} ro - ext4 /dev/root ro"
        for sha in (AUDIO.changed, PREVIOUS_HAL):
            remaining = {HAL_COPY: sha, SYSCONFIG: BOOT_FILES[SYSCONFIG]}
            for files, mount, waiting in (
                ({**remaining, INIT: BOOT_FILES[INIT]}, info, False),
                (remaining, info, True),
                (remaining, "", False),
            ):
                with self.subTest(sha=sha, mounted=bool(mount), init=INIT in files):
                    device = Mock(spec=Device)
                    device.shell.side_effect = lambda *args: {"cat": mount, "sha256sum": sha}.get(args[0], "")
                    with patch("athena_hfp.boot_files", return_value=files), redirect_stdout(io.StringIO()) as output:
                        run(device, "status")
                    self.assertEqual(waiting, "再起動待ち" in output.getvalue())
                    self.assertEqual(waiting, "再起動後に同じコマンドを再実行" in output.getvalue())
                    device.check.assert_called_once_with(require_root=False)
                    device.adb.assert_not_called()

    def test_disable_init_before_replacing_or_removing_a_live_bind_source(self):
        info = f"60 22 179:21 {HAL_COPY} {AUDIO.target} ro - ext4 /dev/root ro"
        for install, sha in ((True, PREVIOUS_HAL), (False, AUDIO.changed)):
            found = {**BOOT_FILES, HAL_COPY: sha}
            remaining = {p: value for p, value in found.items() if p != INIT}
            device = Mock(spec=Device)
            responses = ["disabled"] + ([VENDOR] if install else []) + [info]
            device.shell.side_effect = responses + ['data="listening"', "", ""]
            with patch("athena_hfp.boot_files", return_value=remaining), self.assertRaisesRegex(ValueError, "再起動"):
                configure_boot(device, install, found)
            self.assertEqual(device.shell.call_args_list[-2], call("sh", "-c", system_transaction([INIT], False)))
            device.shell.side_effect = responses
            with self.assertRaisesRegex(ValueError, "再起動"):
                configure_boot(device, install, remaining)
            device.adb.assert_not_called()
