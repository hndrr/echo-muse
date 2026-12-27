#!/usr/bin/env python3
"""HFP + MT7663 audio routing for the tested LineageOS 18.1 athena build."""
import argparse
import hashlib
import shlex
import struct
import subprocess
import sys
import tempfile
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
AUDIO = Override(
    "/vendor/lib/hw/audio.primary.mt8183.so", "/dev/echo-muse-audio2.so", "vendor_file",
    "67fbdc3ac2a464ee9db09ef1a32c7450dbe8353a57d0c8905b81ff9597f5f825",
    "dab447a654b9f480e36fe16488fedb885a264646ce8b1d0ac8a39fafff7c22fa",
)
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
INIT_RC = (
    f"on post-fs && property:ro.product.device=athena && property:ro.vendor.build.fingerprint={VENDOR}\n"
    f"    mount none {HAL_COPY} {AUDIO.target} bind\n"
).encode()
BOOT_FILES = {HAL_COPY: AUDIO.changed, SYSCONFIG: digest(PROFILE_XML), INIT: digest(INIT_RC)}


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


def prepare(item, original):
    if digest(original) != item.original:
        raise ValueError(f"未検証のファイルです  {item.target}")
    if item == PROFILE:
        data = original.replace(b"</config>", HEADSET + b"</config>")
    else:
        data = route_i2s(original)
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

    def restart(self, changed):
        if PROFILE in changed:
            # Android reads component overrides in system_server at startup.
            # Stop the framework before restarting the HAL to avoid active clients.
            self.shell("stop")
            try:
                self.shell("setprop", "ctl.restart", "vendor.audio-hal-2-0")
            finally:
                self.shell("start")
        elif AUDIO in changed:
            self.shell("setprop", "ctl.restart", "vendor.audio-hal-2-0")


def require_idle(device):
    status = device.shell("am", "broadcast", "-a", "dev.hndr.echomuse.ACTION_DEPLOY_STATUS",
                          "-n", "dev.hndr.echomuse/.service.AdminCommandReceiver")
    if not any(f'data="{state}"' in status for state in ("listening", "muted", "disabled", "suspended")):
        raise ValueError("Echo Muse を待機画面に戻してから実行してください")


def boot_files(device):
    found = []
    for path, expected in BOOT_FILES.items():
        result = device.shell("sh", "-c",
                              f'if [ -L {path} ]; then echo symlink; '
                              f'elif [ -e {path} ]; then sha256sum {path}; fi')
        if result:
            if result.split()[0] != expected:
                raise ValueError(f"既存のファイルが検証結果と一致しません  {path}")
            found.append(path)
    return found


def boot_active(device):
    info = device.shell("cat", "/proc/self/mountinfo")
    return any(row.split()[3:5] == [HAL_COPY, AUDIO.target] for row in info.splitlines())


def system_transaction(paths, install):
    # Use a single bounded device-side transaction. No init file becomes visible
    # until the verified HAL and profile are in place. Remove init first on undo.
    lines = [
        "set -eu",
        'grep -q "^/dev/root / ext4 ro," /proc/mounts',
        'trap "sync; mount -o remount,ro /" EXIT',
        "mount -o remount,rw /",
    ]
    for path in paths:
        sha = BOOT_FILES[path]
        if install:
            source = "/dev/" + Path(path).name
            tmp = "/system/etc/." + Path(path).name + ".new"
            context = "vendor_file" if path == HAL_COPY else "system_file"
            lines.extend([
                f"test ! -e {path} && test ! -L {path} || exit 1",
                f"test ! -e {tmp} && test ! -L {tmp} || exit 1",
                f"cp {source} {tmp}",
                f"chown 0:0 {tmp}",
                f"chmod 0644 {tmp}",
                f"chcon u:object_r:{context}:s0 {tmp}",
                f'echo "{sha}  {tmp}" | sha256sum -c -',
                f"mv {tmp} {path}",
            ])
        else:
            lines.extend([f'echo "{sha}  {path}" | sha256sum -c -', f"rm {path}"])
    return "\n".join(lines)


def configure_boot(device, install, found):
    if device.shell("getprop", "ro.boot.veritymode") != "disabled":
        raise ValueError("検証機とシステム構成が異なります。起動設定は変更しません")
    if install and device.shell("getprop", "ro.vendor.build.fingerprint") != VENDOR:
        raise ValueError("未検証の vendor イメージです")
    pending = [p for p in BOOT_FILES if p not in found] if install else list(reversed(found))
    if not pending:
        print("起動設定の変更は不要です")
        return
    if install:
        device.state(PROFILE)
        source = device.adb("exec-out", "cat", AUDIO.target)
        if not device.state(AUDIO):
            source = prepare(AUDIO, source)
        data = {HAL_COPY: source, SYSCONFIG: PROFILE_XML, INIT: INIT_RC}
        with tempfile.TemporaryDirectory() as folder:
            for path in pending:
                if digest(data[path]) != BOOT_FILES[path]:
                    raise ValueError(f"転送前の検証に失敗しました  {path}")
                local = Path(folder) / Path(path).name
                local.write_bytes(data[path])
                device.adb("push", str(local), "/dev/" + local.name)
    require_idle(device)
    device.shell("sh", "-c", system_transaction(pending, install))
    device.shell("grep", "-q", "^/dev/root / ext4 ro,", "/proc/mounts")
    if boot_files(device) != (list(BOOT_FILES) if install else []):
        raise ValueError("起動設定の検証に失敗しました")
    print("起動設定を変更しました。次の端末起動時に反映されます。")


def run(device, action):
    device.check(require_root=action != "status")
    found = boot_files(device)
    if action in ("install", "uninstall"):
        configure_boot(device, action == "install", found)
        return
    if found or boot_active(device):
        installed = found == list(BOOT_FILES)
        live = boot_active(device) and device.shell("sha256sum", AUDIO.target).split()[0] == AUDIO.changed
        print("起動設定", "あり" if installed else "一部のみ" if found else "なし")
        print("起動時の音声経路", "適用中" if live else "未適用")
        if action != "status":
            raise ValueError("起動設定の解除には uninstall を使い、端末を再起動してください")
        return
    active = {item: device.state(item) for item in (PROFILE, AUDIO)}
    for item, enabled in active.items():
        print(item.target, "適用中" if enabled else "標準")
    if action == "status":
        return
    desired = action == "apply"
    pending = [item for item in active if active[item] != desired]
    if not pending:
        return
    prepared = {}
    for item in pending:
        if desired:
            prepared[item] = prepare(item, device.adb("exec-out", "cat", item.target))
    require_idle(device)
    changed = []
    try:
        for item in pending:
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
    device.restart(changed)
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
