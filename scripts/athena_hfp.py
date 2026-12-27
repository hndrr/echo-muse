#!/usr/bin/env python3
"""HFP + MT7663 audio routing for the tested LineageOS 18.1 athena build."""
import argparse
import hashlib
import shlex
import struct
import subprocess
import sys
import tempfile
import uuid
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path


def digest(data):
    return hashlib.sha256(data).hexdigest()


@dataclass(frozen=True)
class Override:
    target: str
    ram: str
    context: str
    original: str
    changed: str


PROFILE = Override(
    "/system/etc/sysconfig/lineage-sysconfig.xml", "/dev/echo-muse-hfp.xml", "system_file",
    "88ec31e83e1cfe2d9a9cd8ed5fdfa131e11b1685accac529dfd91ee54780ef8c",
    "69c4ed02bda91af385c1694e58b6ebeb087fb11ecccb897c9bf5944a3a3d4301",
)
PREVIOUS_HAL = "dab447a654b9f480e36fe16488fedb885a264646ce8b1d0ac8a39fafff7c22fa"
AUDIO = Override(
    "/vendor/lib/hw/audio.primary.mt8183.so", "/dev/echo-muse-audio2.so", "vendor_file",
    "67fbdc3ac2a464ee9db09ef1a32c7450dbe8353a57d0c8905b81ff9597f5f825",
    "dd644794d9984a5fa8a8f2bdb70f71171052bf8e4f6d91b1ac4cd0c7bf35b5dc",
)
# Empty directories on the same tmpfs as the overrides survive a disconnected
# host or framework restart, and disappear with the mounts on device reboot.
RESTART_MARKERS = {item: item.ram + ".restart-pending" for item in (PROFILE, AUDIO)}
HEADSET = b'''  <component-override package="com.android.bluetooth">
    <component class="com.android.bluetooth.hfp.HeadsetService" enabled="true" />
  </component-override>
'''

# Install only additional files. The original system configuration and the
# read-only Fire OS vendor partition remain intact. No executable boot script.
VENDOR = "Amazon/athena/athena:9/PS75751.7809N/0036811211008:user/amz-p,release-keys"
HAL_COPY = "/system/etc/echo-muse-athena-hfp.so"
SYSCONFIG = "/system/etc/sysconfig/echo-muse-athena-hfp.xml"
INIT = "/system/etc/init/echo-muse-athena-hfp.rc"
PROFILE_XML = b"<config>\n" + HEADSET + b"</config>\n"
INACTIVE_XML = b"<config/>\n"
PROFILE_COPY = "/system/etc/echo-muse-athena-profile.xml"
LEGACY_INIT_RC = (
    f"on post-fs && property:ro.product.device=athena && property:ro.vendor.build.fingerprint={VENDOR}\n"
    f"    mount none {HAL_COPY} {AUDIO.target} bind\n"
).encode()
# Android scans sysconfig even without our init rule. Keep the actual profile
# outside that directory, bind both files from the same last-published rule.
INIT_RC = LEGACY_INIT_RC + f"    mount none {PROFILE_COPY} {SYSCONFIG} bind\n".encode()
BOOT_FILES = {HAL_COPY: AUDIO.changed, PROFILE_COPY: digest(PROFILE_XML),
              SYSCONFIG: digest(INACTIVE_XML), INIT: digest(INIT_RC)}
LEGACY_FILES = {HAL_COPY: PREVIOUS_HAL, SYSCONFIG: digest(PROFILE_XML), INIT: digest(LEGACY_INIT_RC)}
BOOT_TEMPS = {path: "/system/etc/." + Path(path).name + ".new" for path in BOOT_FILES}


def route_i2s(original):
    """Change only the fallback BT config and the two BTSCO device-name references."""
    data = bytearray(original)
    # InitAudioBTInfo's fallback is used when libbluetooth_mtk_pure.so is absent.
    # Select the BTSCO provider and the wideband rate. Leave both sync fields alone.
    if struct.unpack_from("<4I", data, 0xcd390) != (3, 0, 0, 0):
        raise ValueError("Unexpected MT8183 Bluetooth configuration")
    struct.pack_into("<2I", data, 0xcd390, 2, 1)
    # These are relative data offsets from the two String8 initializers. Reuse
    # names already in the HAL. Other consumers of VOIP_Call_BT stay unchanged.
    for field, base, old, new in (
        (0x653d0, 0x64df4, b"VOIP_Call_BT_Playback", b"I2S3DL3_PLayback"),
        (0x724a0, 0x71ee4, b"VOIP_Call_BT_Capture", b"I2S0VUL2_Capture"),
    ):
        name = base + struct.unpack_from("<I", data, field)[0]
        if not data.startswith(old + b"\0", name):
            raise ValueError("Unexpected Bluetooth PCM device")
        struct.pack_into("<I", data, field, data.index(new + b"\0") - base)
    return bytes(data)


def configure_playback(routed):
    """Match the 16-bit I2S0 clock and give I2S3 eight 4 ms periods at 16 kHz."""
    if digest(routed) != PREVIOUS_HAL:
        raise ValueError("未検証の I2S 音声ライブラリです")
    data = bytearray(routed)
    # AudioALSAPlaybackHandlerBTSCO::open in this build only. Constrain both
    # the limit comparison and assignment, so smaller driver limits still win.
    for offset, old, new in (
        (0x10618c, 0xe3530a02, 0xe3530b02),  # cmp r3, 8192 -> 2048 bytes
        (0x106190, 0x23a03a02, 0x23a03b02),  # movhs r3, 8192 -> 2048
        (0x1061c4, 0xe3a00004, 0xe3a00001),  # AUDIO_FORMAT_PCM_16_BIT
        (0x106204, 0xe1a05001, 0xe3a05003),  # stereo frame count >> 3
        (0x106208, 0x13005002, 0xe3a07008),  # period_count = 8
    ):
        if struct.unpack_from("<I", data, offset)[0] != old:
            raise ValueError("Unexpected BTSCO playback format")
        struct.pack_into("<I", data, offset, new)
    if digest(data) != AUDIO.changed:
        raise ValueError("再生設定の検証に失敗しました")
    return bytes(data)


def prepare(item, original):
    if digest(original) != item.original:
        raise ValueError(f"未検証のファイルです  {item.target}")
    if item == PROFILE:
        data = original.replace(b"</config>", HEADSET + b"</config>")
    else:
        data = configure_playback(route_i2s(original))
    if digest(data) != item.changed:
        raise ValueError(f"生成結果の検証に失敗しました  {item.target}")
    return data


def mounted(item, sha, mountinfo):
    """Never replace or detach an unrelated mount, even if its contents match."""
    entries = [line.split() for line in mountinfo.splitlines() if line.split()[4] == item.target]
    if sha == item.original and not entries:
        return False
    if (sha == item.changed and len(entries) == 1
            and entries[0][3] == item.ram.removeprefix("/dev")
            and " - tmpfs " in " ".join(entries[0])):
        return True
    raise ValueError(f"未検証のバージョンまたはマウントです  {item.target}")


class Device:
    def __init__(self, serial):
        self.serial = serial

    def adb(self, *args):
        return subprocess.check_output(["adb", "-s", self.serial, *args], timeout=60)

    def shell(self, *args):
        return self.adb("shell", shlex.join(args)).decode().strip()

    def check(self, *, require_root=True):
        if (self.shell("getprop", "ro.product.device") != "athena"
                or self.shell("getprop", "ro.build.version.sdk") != "30"):
            raise ValueError("対象は Android 11 の Echo Show 8 第2世代です")
        if require_root and self.shell("id", "-u") != "0":
            raise ValueError("この実機の LineageOS で root ADB が必要です")
        paths = self.shell("cat", "/proc/asound/pcm")
        if "I2S0VUL2_Capture" not in paths or "I2S3DL3_PLayback" not in paths:
            raise ValueError("必要な I2S 音声経路がありません")

    def state(self, item):
        sha = self.shell("sha256sum", item.target).split()[0]
        return mounted(item, sha, self.shell("cat", "/proc/self/mountinfo"))

    def attach(self, item, data):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "override"
            path.write_bytes(data)
            self.adb("push", str(path), item.ram)
        self.shell("chmod", "0444", item.ram)
        self.shell("chcon", f"u:object_r:{item.context}:s0", item.ram)
        if self.shell("sha256sum", item.ram).split()[0] != item.changed:
            raise ValueError("RAM 上のファイルを検証できませんでした")
        self.shell("mount", "-o", "bind", item.ram, item.target)

    def detach(self, item):
        if self.state(item):
            self.shell("umount", "-l", item.target)

    def restart(self, changed, reservation):
        if not changed:
            return
        # The host can sleep for longer than the reservation at any time. Renew
        # and restart in ONE device-side command so a resumed host cannot stop
        # Android using an earlier acknowledgement.
        renew = shlex.join(maintenance_command("renew", reservation))
        script = [
            "set -eu",
            f"reply=$({renew})",
            """case "$reply" in *'data="reserved"'*) ;; *) echo busy; exit 0 ;; esac""",
        ]
        if PROFILE in changed:
            # system_server reads component overrides at startup.
            script.extend(["trap 'start' EXIT", "stop"])
        script.append("setprop ctl.restart vendor.audio-hal-2-0")
        if PROFILE in changed:
            script.extend(["start", "trap - EXIT"])
        script.append("echo restarted")
        try:
            result = self.shell("sh", "-c", "\n".join(script))
        except (subprocess.SubprocessError, OSError):
            # Keep the host-side recovery if the connection or shell was lost.
            if PROFILE in changed:
                self.shell("start")
            raise
        if result.splitlines()[-1:] != ["restarted"]:
            raise ValueError("保守の予約を確認できません。待機画面で再実行してください")


def pending_restarts(device):
    pending = []
    for item, path in RESTART_MARKERS.items():
        result = device.shell("sh", "-c",
                              f'if [ -L {path} ]; then echo invalid; elif [ -d {path} ]; then echo pending; '
                              f'elif [ -e {path} ]; then echo invalid; fi')
        if result == "pending":
            pending.append(item)
        elif result:
            raise ValueError(f"再起動待ちの記録を確認できませんでした  {path}")
    return pending


def require_idle(device):
    status = device.shell("am", "broadcast", "-a", "dev.hndr.echomuse.ACTION_DEPLOY_STATUS",
                          "-n", "dev.hndr.echomuse/.service.AdminCommandReceiver")
    if not any(f'data="{state}"' in status for state in ("listening", "muted", "disabled", "suspended")):
        raise ValueError("Echo Muse を待機画面に戻してから実行してください")


def maintenance_command(operation, reservation):
    return ("am", "broadcast", "-a", "dev.hndr.echomuse.ACTION_AUDIO_MAINTENANCE",
            "-n", "dev.hndr.echomuse/.service.AdminCommandReceiver",
            "--es", "operation", operation, "--es", "reservation", reservation)


@contextmanager
def audio_maintenance(device):
    reservation = uuid.uuid4().hex

    def update(operation):
        reply = device.shell(*maintenance_command(operation, reservation))
        if 'data="reserved"' not in reply:
            raise ValueError("通話の停止を確認できません。Echo Muse を最新版に更新し、待機画面で再実行してください")

    require_idle(device)
    update("acquire")
    try:
        yield reservation
    finally:
        # A framework restart may have already destroyed the process holding
        # the reservation. In the other cases it expires after two minutes.
        try:
            update("release")
        except (ValueError, subprocess.SubprocessError, OSError):
            print("保守の終了を確認できませんでした。通話の制限は最長2分で解除されます。", file=sys.stderr)


def boot_files(device):
    bound = False
    for row in device.shell("cat", "/proc/self/mountinfo").splitlines():
        fields = row.split()
        if not bound and fields[3:5] == [PROFILE_COPY, SYSCONFIG] and " - ext4 " in row:
            bound = True
            continue
        if len(fields) >= 5 and (fields[4] in BOOT_FILES or fields[4] in BOOT_TEMPS.values()):
            raise ValueError("起動設定に別のマウントが重なっています。再起動後に確認してください")
    found = {}
    for path, expected in BOOT_FILES.items():
        result = device.shell("sh", "-c",
                              f'if [ -L {path} ]; then echo symlink; '
                              f'elif [ -e {path} ]; then sha256sum {path}; fi')
        if result:
            sha = result.split()[0]
            if path == SYSCONFIG and bound:
                # Never modify this hidden mount point until after reboot.
                if sha != BOOT_FILES[PROFILE_COPY] or PROFILE_COPY not in found:
                    raise ValueError("起動時の通話プロファイルを確認できません")
                sha = expected
            if sha != expected and sha != LEGACY_FILES.get(path):
                raise ValueError(f"既存のファイルが検証結果と一致しません  {path}")
            found[path] = sha
    if bound and SYSCONFIG not in found:
        raise ValueError("起動時の通話プロファイルが見つかりません")
    return found


def boot_leftovers(device):
    leftovers = []
    for tmp in BOOT_TEMPS.values():
        result = device.shell("sh", "-c",
                              f'if [ -L {tmp} ]; then echo symlink; '
                              f'elif [ -f {tmp} ]; then echo file; elif [ -e {tmp} ]; then echo other; fi')
        if result == "file":
            leftovers.append(tmp)
        elif result:
            raise ValueError(f"一時ファイルの種類が不正です  {tmp}")
    return leftovers


def boot_mount(device):
    info = device.shell("cat", "/proc/self/mountinfo")
    entries = (row.split() for row in info.splitlines())
    roots = [fields[3] for fields in entries if fields[4:5] == [AUDIO.target]]
    if roots in ([HAL_COPY], [HAL_COPY + "//deleted"]):
        return roots[0]
    return None


def system_transaction(paths, install, *, previous_files=None, leftovers=()):
    # Use a single bounded device-side transaction. No init file becomes visible
    # until the verified HAL and profile are in place. Remove init first on undo.
    lines = [
        "set -eu",
        'grep -q "^/dev/root / ext4 ro," /proc/mounts',
        'tmp=""',
        """trap 'set +e; if [ -n "$tmp" ]; then rm -f "$tmp"; fi; sync; mount -o remount,ro /' EXIT""",
        "trap 'exit 1' HUP INT TERM",
        "mount -o remount,rw /",
    ]
    # A killed shell can leave a partial copy. Only remove ordinary files
    # with our exact staging names, never a symlink or a glob.
    cleanup = [f"test -f {tmp} && test ! -L {tmp} || exit 1\nrm {tmp}"
               for tmp in BOOT_TEMPS.values() if tmp in leftovers]
    if install:
        lines.extend(cleanup)
    previous_files = previous_files or {}
    for path in paths:
        sha = BOOT_FILES[path]
        previous = previous_files.get(path)
        if previous == sha:
            previous = None
        if previous:
            if previous != LEGACY_FILES.get(path):
                raise ValueError("不明な起動設定です")
            lines.extend([f"test ! -L {path}", f'echo "{previous}  {path}" | sha256sum -c -'])
        if install:
            if path == INIT:
                lines.append("sync")
            source = "/dev/" + Path(path).name
            tmp = BOOT_TEMPS[path]
            context = "vendor_file" if path == HAL_COPY else "system_file"
            if not previous:
                lines.append(f"test ! -e {path} && test ! -L {path} || exit 1")
            lines.extend([
                f"test ! -e {tmp} && test ! -L {tmp} || exit 1",
                f"tmp={tmp}",
                f"cp {source} {tmp}",
                f"chown 0:0 {tmp}",
                f"chmod 0644 {tmp}",
                f"chcon u:object_r:{context}:s0 {tmp}",
                f'echo "{sha}  {tmp}" | sha256sum -c -',
                f"mv {tmp} {path}",
                'tmp=""',
            ])
        else:
            if not previous:
                lines.extend([f"test ! -L {path}", f'echo "{sha}  {path}" | sha256sum -c -'])
            lines.append(f"rm {path}")
            if path in (INIT, SYSCONFIG):
                lines.append("sync")
    if not install:
        lines.extend(cleanup)
    return "\n".join(lines)


def configure_boot(device, install, found, leftovers=()):
    if device.shell("getprop", "ro.boot.veritymode") != "disabled":
        raise ValueError("検証機とシステム構成が異なります。起動設定は変更しません")
    if install and device.shell("getprop", "ro.vendor.build.fingerprint") != VENDOR:
        raise ValueError("未検証の vendor イメージです")
    upgrade = found.get(HAL_COPY) == PREVIOUS_HAL
    pending = ([p for p, sha in BOOT_FILES.items() if found.get(p) != sha]
               if install else list(reversed(found)))
    # The old XML was active by itself. Retire it before its init rule, even
    # when a live HAL forces the rest of the uninstall to wait for a reboot.
    legacy_xml = found.get(SYSCONFIG) == LEGACY_FILES[SYSCONFIG]
    if legacy_xml:
        pending.remove(SYSCONFIG)
        pending.insert(0, SYSCONFIG)
    if not pending and not leftovers:
        print("起動設定の変更は不要です")
        return
    # Unlinking an active bind source (including via rename) leaves an open
    # deleted inode. This kernel then refuses to remount ext4 read-only.
    replacing = set(pending).intersection(found, (HAL_COPY, PROFILE_COPY))
    if replacing:
        info = device.shell("cat", "/proc/self/mountinfo")
        if any(fields[3] in replacing for fields in map(str.split, info.splitlines()) if len(fields) >= 5):
            disable = ([SYSCONFIG] if legacy_xml else []) + ([INIT] if INIT in found else [])
            if disable:
                require_idle(device)
                device.shell("sh", "-c", system_transaction(disable, False, previous_files=found))
                device.shell("grep", "-q", "^/dev/root / ext4 ro,", "/proc/mounts")
                if boot_files(device) != {k: v for k, v in found.items() if k not in disable}:
                    raise ValueError("起動設定の停止を確認できませんでした")
            action = "install" if install else "uninstall"
            raise ValueError(f"音声経路は使用中です。端末を再起動し、root ADB で {action} を再実行してください")
    if install and pending:
        device.state(PROFILE)
        data = {SYSCONFIG: INACTIVE_XML, PROFILE_COPY: PROFILE_XML, INIT: INIT_RC}
        if upgrade:
            data[HAL_COPY] = configure_playback(device.adb("exec-out", "cat", HAL_COPY))
        elif HAL_COPY in pending:
            source = device.adb("exec-out", "cat", AUDIO.target)
            data[HAL_COPY] = source if device.state(AUDIO) else prepare(AUDIO, source)
        with tempfile.TemporaryDirectory() as folder:
            for path in pending:
                if digest(data[path]) != BOOT_FILES[path]:
                    raise ValueError(f"転送前の検証に失敗しました  {path}")
                local = Path(folder) / Path(path).name
                local.write_bytes(data[path])
                device.adb("push", str(local), "/dev/" + local.name)
    require_idle(device)
    device.shell("sh", "-c", system_transaction(pending, install, previous_files=found, leftovers=leftovers))
    device.shell("grep", "-q", "^/dev/root / ext4 ro,", "/proc/mounts")
    if boot_files(device) != (BOOT_FILES if install else {}) or boot_leftovers(device):
        raise ValueError("起動設定の検証に失敗しました")
    print("起動設定を変更しました。次の端末起動時に反映されます。")


def run(device, action):
    device.check(require_root=action != "status")
    found = boot_files(device)
    leftovers = boot_leftovers(device)
    mount = boot_mount(device)
    if leftovers:
        print("起動設定の一時ファイルが残っています。install で再試行、uninstall で削除できます。", *leftovers)
    # Replacing a mounted copy during an upgrade also leaves a deleted inode.
    # Only a missing on-disk copy indicates an uninstall.
    deleted = mount == HAL_COPY + "//deleted"
    live = device.shell("sha256sum", AUDIO.target).split()[0] if mount else None
    if deleted and live not in (AUDIO.changed, PREVIOUS_HAL):
        raise ValueError(f"起動時の音声経路を検証できませんでした  {AUDIO.target}")
    if deleted and HAL_COPY not in found:
        message = "起動設定は解除済み・再起動待ちです。端末を再起動してください。"
        if action not in ("status", "uninstall"):
            raise ValueError(message)
        if action == "uninstall" and (found or leftovers):
            configure_boot(device, False, found, leftovers)
        print(message)
        return
    if action in ("install", "uninstall"):
        configure_boot(device, action == "install", found, leftovers)
        return
    if action == "status" and mount == HAL_COPY and INIT not in found:
        print("起動設定の更新・解除は再起動待ちです。端末の再起動後に同じコマンドを再実行してください。")
        return
    if found or leftovers or mount:
        setting = "一部のみ" if found else "なし"
        if found == BOOT_FILES:
            setting = "あり"
        elif any(found.get(path) == sha for path, sha in LEGACY_FILES.items()):
            setting = "旧版"
        print("起動設定", setting)
        if deleted:
            print("更新済み・再起動待ちです。端末を再起動してください。")
        print("起動時の音声経路", {AUDIO.changed: "適用中", PREVIOUS_HAL: "旧版"}.get(live, "未適用"))
        if action == "status" and found == BOOT_FILES:
            info = device.shell("cat", "/proc/self/mountinfo")
            bound = any(row.split()[3:5] == [PROFILE_COPY, SYSCONFIG] for row in info.splitlines())
            print("起動時の通話プロファイル", "適用中" if bound else "未適用")
            if bound != (live == AUDIO.changed):
                print("起動設定の一部だけが有効です。端末を再起動し、両方の適用状況を確認してください。")
        if action != "status":
            raise ValueError("起動設定の解除には uninstall を使い、端末を再起動してください")
        return
    active = {item: device.state(item) for item in (PROFILE, AUDIO)}
    restart = pending_restarts(device)
    for item, enabled in active.items():
        if item in restart:
            print(item.target, "マウント済み" if enabled else "解除済み", "（サービス再起動待ち）")
        else:
            print(item.target, "適用中" if enabled else "標準")
    if action == "status":
        if restart:
            print("反映が完了していません。待機画面で apply または restore を再実行してください。")
        return
    desired = action == "apply"
    pending = [item for item in active if active[item] != desired]
    if not pending and not restart:
        return
    prepared = {}
    for item in pending:
        if desired:
            prepared[item] = prepare(item, device.adb("exec-out", "cat", item.target))
    with audio_maintenance(device) as reservation:
        # A second operator may have finished a change while we were preparing.
        if any(device.state(item) != enabled for item, enabled in active.items()) or pending_restarts(device) != restart:
            raise ValueError("準備中に音声設定が変わりました。状態を確認して再実行してください")
        changed = []
        try:
            for item in pending:
                # Record the obligation before the command: a lost reply does not
                # tell us whether the mount change reached the device.
                if item not in restart:
                    device.shell("mkdir", RESTART_MARKERS[item])
                    restart.append(item)
                if desired:
                    device.attach(item, prepared[item])
                else:
                    device.detach(item)
                changed.append(item)
                if device.state(item) != desired:
                    raise ValueError("マウントの検証に失敗しました")
        except Exception:
            if desired:
                for item in reversed(changed):
                    device.detach(item)
            raise
        require_idle(device)
        device.restart(restart, reservation)
        for item in restart:
            device.shell("rmdir", RESTART_MARKERS[item])
    print("設定を反映しました。サービス起動後に Bluetooth 音声でテストしてください。")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("action", choices=["status", "apply", "restore", "install", "uninstall"])
    args = parser.parse_args()
    try:
        run(Device(args.serial), args.action)
    except (ValueError, OSError, subprocess.SubprocessError) as error:
        sys.exit(str(error))
