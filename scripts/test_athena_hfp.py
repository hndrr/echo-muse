import struct
import unittest
from unittest.mock import Mock, call, patch

from athena_hfp import (AUDIO, BOOT_FILES, HAL_COPY, INIT, INIT_RC, PREVIOUS_HAL, PROFILE,
                        PROFILE_XML, SYSCONFIG, VENDOR, Device, boot_active,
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
        self.assertFalse(boot_active(device))

    def test_upgrade_rechecks_old_copy_and_only_replaces_that_file(self):
        device = Mock(spec=Device)
        device.shell.side_effect = ["", PREVIOUS_HAL, BOOT_FILES[SYSCONFIG], BOOT_FILES[INIT]]
        found = boot_files(device)
        self.assertEqual(found, {**BOOT_FILES, HAL_COPY: PREVIOUS_HAL})
        script = system_transaction([HAL_COPY], True, upgrade=True)
        self.assertLess(script.index(PREVIOUS_HAL), script.index("cp "))
        self.assertLess(script.index(AUDIO.changed), script.index("mv "))
        self.assertNotIn(AUDIO.target, script)
        self.assertNotIn("rm ", script)
        self.assertIn(PREVIOUS_HAL, system_transaction([HAL_COPY], False, upgrade=True))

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
        device.state.side_effect = [False, False, True]
        device.shell.side_effect = lambda *args: 'data="listening"' if args[0] == "am" else ""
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
        trigger, mount = INIT_RC.decode().splitlines()
        self.assertIn("on post-fs && property:ro.product.device=athena", trigger)
        self.assertIn(VENDOR, trigger)
        self.assertEqual(mount.split(), ["mount", "none", HAL_COPY, AUDIO.target, "bind"])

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
        self.assertFalse(boot_active(device))
        device.shell.return_value = f"271 22 179:21 {HAL_COPY} {AUDIO.target} ro - ext4 /dev/root ro"
        self.assertTrue(boot_active(device))

    def test_reinstall_is_read_only_and_new_vendor_refused(self):
        device = Mock(spec=Device)
        device.shell.side_effect = ["disabled", VENDOR, "disabled", "other"]
        configure_boot(device, True, BOOT_FILES)
        with self.assertRaises(ValueError):
            configure_boot(device, True, {})
        device.adb.assert_not_called()

    def test_order_and_restore_read_only_on_exit(self):
        self.assertEqual(list(BOOT_FILES), [HAL_COPY, SYSCONFIG, INIT])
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
