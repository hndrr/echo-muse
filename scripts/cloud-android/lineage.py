"""Waydroid が配布する LineageOS 18.1 を、User-mode Linux 用の 64bit 専用 ext4 に変換する。

配布イメージには ARM 変換がなく、画面と音声も Waydroid のホスト側を前提にしている。
/vendor、VNDK、ARM 変換は redroid 11 のものを使い、/system 以下を LineageOS にする。
"""
import glob
import os
import shutil
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import rootfs

WORK = sys.argv[1]
ROOT = f"{WORK}/lineage"
PARTS = f"{WORK}/lineage-parts"
REDROID = f"{PARTS}/redroid"
BASE = "https://downloads.sourceforge.net/project/waydroid/images"
# ハッシュは https://github.com/waydroid/OTA の一覧にある値
IMAGES = {
    "system": ("system/lineage/waydroid_x86_64/lineage-18.1-20250628-VANILLA-waydroid_x86_64-system.zip",
               "662562aa718da1a584520367b39db68f001db5353ebcbf0cf93005088d284097"),
    "vendor": ("vendor/waydroid_x86_64/lineage-18.1-20250628-MAINLINE-waydroid_x86_64-vendor.zip",
               "5414a273ac972aa1a65bcca597d5d32933d846dd1628cfdc92413b7da5332189"),
}
VNDK = "system/apex/com.android.vndk.current"
HEALTH = "android.hardware.health@2.0-service.waydroid"
HEALTH_MANIFEST = """<manifest version="1.0" type="device">
    <hal format="hidl">
        <name>android.hardware.health</name>
        <transport>hwbinder</transport>
        <fqname>@2.0::IHealth/default</fqname>
    </hal>
</manifest>
"""


def run(*command):
    subprocess.run(command, check=True)


def fetch(name):
    path, sha256 = IMAGES[name]
    archive = f"{PARTS}/{name}.zip"
    run("curl", "-sSfL", "--retry", "3", "-o", archive, f"{BASE}/{path}")
    subprocess.run(["sha256sum", "-c", "--quiet", "-"], input=f"{sha256}  {archive}\n", text=True, check=True)
    run("unzip", "-qo", archive, f"{name}.img", "-d", PARTS)
    os.remove(archive)


def copy_from_image(name, *paths):
    """イメージを読み取り専用でマウントし、(元, 先) の組をコピーする。"""
    mount = f"{PARTS}/{name}"
    os.makedirs(mount)
    run("mount", "-o", "ro,loop", f"{PARTS}/{name}.img", mount)
    try:
        for source, target in paths:
            run("cp", "-a", f"{mount}/{source}", target)
    finally:
        run("umount", mount)
    os.remove(f"{PARTS}/{name}.img")


def take_from_redroid(links):
    """/vendor、VNDK、ARM 変換、su を redroid から移す。"""
    paths = ["vendor", VNDK, "system/xbin/su", "system/lib64/arm64", "system/bin/arm64", "system/etc/binfmt_misc",
             "system/etc/init/ndk_translation.rc", "system/etc/ld.config.arm64.txt"]
    for pattern in ("system/lib64/libndk_translation*", "system/bin/ndk_translation*"):
        paths += [os.path.relpath(path, REDROID) for path in glob.glob(f"{REDROID}/{pattern}")]
    os.rmdir(f"{ROOT}/vendor")
    shutil.rmtree(f"{ROOT}/{VNDK}")
    for path in paths:
        os.makedirs(os.path.dirname(f"{ROOT}/{path}"), exist_ok=True)
        run("cp", "-a", f"{REDROID}/{path}", f"{ROOT}/{path}")
    taken = []
    for link in links:
        path = link.name.removeprefix("./")
        if path == "system/lib64/libnb.so" or any(path.startswith(f"{parent}/") for parent in paths):
            if os.path.lexists(f"{ROOT}/{path}"):
                os.remove(f"{ROOT}/{path}")
            taken.append(link)
    return taken


def write(path, text):
    with open(f"{ROOT}/{path}", "w") as f:
        f.write(text)


def adapt():
    # redroid の health HAL は電池なしと報告し、LineageOS の SystemUI がそれで落ち続ける
    os.remove(f"{ROOT}/vendor/etc/init/android.hardware.health@2.1-service.rc")
    os.remove(f"{ROOT}/vendor/etc/vintf/manifest/android.hardware.health@2.1.xml")
    copy_from_image(
        "vendor",
        (f"bin/hw/{HEALTH}", f"{ROOT}/vendor/bin/hw/"),
        (f"etc/init/{HEALTH}.rc", f"{ROOT}/vendor/etc/init/"),
        ("lib64/libhidltransport.so", f"{ROOT}/vendor/lib64/"),
        ("lib64/libhwbinder.so", f"{ROOT}/vendor/lib64/"),
    )
    write("vendor/etc/vintf/manifest/android.hardware.health@2.0.xml", HEALTH_MANIFEST)

    # Waydroid のホストと連携するサービスは使わない
    for name in ("init.waydroid.rc", "vendor.waydroid.task@1.0-service.rc"):
        os.remove(f"{ROOT}/system/etc/init/{name}")
    # WebView の準備処理が読む場所を開ける（redroid と同じ設定）
    write("system/etc/init/init.webview.rc",
          "on boot\n    chmod 0755 /sys/kernel/debug\n    chmod 0755 /sys/kernel/debug/tracing\n")
    rootfs.edit(
        "system/etc/init/hw/init.rc",
        # CA 証明書を追加できるように、ルートを書き込み可能のままにする
        (r"^\s+mount rootfs rootfs / remount bind ro nodev\n", ""),
        # binder のデバイスは binderfs で用意する。この fusectl は使わない
        (r"^\s+mount fusectl none /sys/fs/fuse/connections\n",
         "    exec -- /vendor/bin/binder_alloc /dev/binderfs/binder-control binder hwbinder vndbinder\n"),
    )
    run("gcc", "-static", "-O2", "-Wall", "-o", f"{ROOT}/preinit",
        os.path.join(os.path.dirname(os.path.abspath(__file__)), "lineage-init.c"))
    os.makedirs(f"{ROOT}/metadata", exist_ok=True)


def check_links():
    """書き換える場所がホスト側を指すリンクになっていないことを確かめる。"""
    for path in ("system/etc/init/hw", "system/lib64", "system/bin", "system/xbin", "system/apex", "vendor"):
        if os.path.realpath(f"{ROOT}/{path}") != os.path.realpath(ROOT) + f"/{path}":
            raise SystemExit(f"unexpected link in the image: {path}")


for directory in (ROOT, PARTS):
    shutil.rmtree(directory, ignore_errors=True)
os.makedirs(PARTS)
rootfs.ROOT = REDROID
with ThreadPoolExecutor() as pool:
    downloads = [pool.submit(fetch, name) for name in IMAGES]
    symlinks, attributes = pool.submit(rootfs.unpack).result()
    for download in downloads:
        download.result()

copy_from_image("system", (".", ROOT))
os.rmdir(f"{ROOT}/lost+found")
check_links()
rootfs.ROOT = ROOT
rootfs.IMAGE = f"{WORK}/lineage.ext4"
symlinks = take_from_redroid(symlinks)
adapt()
rootfs.make_64bit_only()
rootfs.replace_audio_hal()
rootfs.add_settings()
rootfs.build_image(symlinks, attributes)
for directory in (ROOT, PARTS):
    shutil.rmtree(directory)
