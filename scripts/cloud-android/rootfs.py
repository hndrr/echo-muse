"""redroid の Android 11 イメージを、User-mode Linux 用の 64bit 専用 ext4 に変換する。

UML には 32bit ユーザー空間がないので 32bit の経路をすべて外し、32bit 版しか入って
いない音声 HAL サービスだけを redroid 12 (64bit 専用) のものに差し替える。
"""
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
import urllib.request
from concurrent.futures import ThreadPoolExecutor

WORK = sys.argv[1]
ROOT = f"{WORK}/rootfs"
IMAGE = f"{WORK}/android.ext4"
REGISTRY = "https://mirror.gcr.io/v2/redroid/redroid"
ANDROID_11 = "11.0.0-latest"
ANDROID_12 = "12.0.0_64only-latest"
# 展開時に Android の所有者と権限をそのまま付けるか。一般ユーザーと、root でもマウントできない
# 開発用コンテナの中では付けず、ext4 内で復元する
KEEP_OWNER = os.geteuid() == 0 and not os.environ.get("ECHO_UML_PREBUILT")
AUDIO_HAL = "vendor/bin/hw/android.hardware.audio.service"
ACCEPT = ", ".join([
    "application/vnd.oci.image.index.v1+json",
    "application/vnd.docker.distribution.manifest.list.v2+json",
    "application/vnd.oci.image.manifest.v1+json",
    "application/vnd.docker.distribution.manifest.v2+json",
])
PROPS = """
ro.boot.redroid_gpu_mode=guest
redroid.gpu.mode=guest
ro.hardware.hwcomposer=redroid
ro.boot.use_memfd=1
ro.boot.redroid_width=960
ro.boot.redroid_height=480
ro.boot.redroid_dpi=160
ro.boot.redroid_fps=15
service.adb.tcp.port=5555
persist.adb.tcp.port=5555
ro.adb.secure=0
"""


def get(path):
    request = urllib.request.Request(f"{REGISTRY}/{path}", headers={"Accept": ACCEPT})
    return urllib.request.urlopen(request, timeout=120)


def layer_urls(tag):
    index = json.load(get(f"manifests/{tag}"))
    digest = next(m["digest"] for m in index["manifests"]
                  if m["platform"]["architecture"] == "amd64")
    return [f"blobs/{layer['digest']}" for layer in json.load(get(f"manifests/{digest}"))["layers"]]


def edit(path, *subs):
    with open(f"{ROOT}/{path}") as f:
        text = f.read()
    for pattern, replacement in subs:
        text = re.sub(pattern, replacement, text, flags=re.M)
    with open(f"{ROOT}/{path}", "w") as f:
        f.write(text)


def unpack():
    """展開する。シンボリックリンクはホスト上に作らず、一覧だけ返す。"""
    links = []
    metadata = {}
    shutil.rmtree(ROOT, ignore_errors=True)
    os.makedirs(ROOT)
    for url in layer_urls(ANDROID_11):
        with tarfile.open(fileobj=get(url), mode="r|gz") as tar:
            for member in tar:
                if member.issym():
                    links.append(member)
                elif not member.isdev():
                    if KEEP_OWNER:
                        tar.extract(member, ROOT, filter=keep_owner)
                    else:
                        # ホストでは編集可能な状態で展開し、Android の属性は ext4 内で復元する。
                        checked = tarfile.data_filter(member, ROOT)
                        metadata[os.path.normpath(checked.name)] = member
                        mode = 0o700 if member.isdir() else 0o600
                        tar.extract(checked.replace(mode=mode), ROOT, filter="data")
    return links, metadata


def keep_owner(member, path):
    """data フィルターで展開先の外への書き込みを防ぎ、所有者と権限は元のまま残す。"""
    checked = tarfile.data_filter(member, path)
    return checked.replace(uid=member.uid, gid=member.gid, mode=member.mode, deep=False)


def make_64bit_only():
    abilists = [
        (r"^(ro\.(?:\w+\.)?product\.cpu\.abilist(?:64)?)=.*", r"\1=x86_64,arm64-v8a"),
        (r"^(ro\.(?:\w+\.)?product\.cpu\.abilist32)=.*", r"\1="),
        (r"^ro\.dalvik\.vm\.isa\.arm=.*\n", ""),
    ]
    for path in ("system/build.prop", "vendor/build.prop", "vendor/odm/etc/build.prop"):
        edit(path, *abilists)
    edit("vendor/default.prop", (r"^ro\.zygote=.*", "ro.zygote=zygote64"))
    for path in ("system/etc/init/hw/init.rc", "vendor/etc/init/boringssl_self_test.rc"):
        edit(path, (r"^\s+exec_start boringssl_self_test\w*32\w*\n", ""))

    init = f"{ROOT}/system/etc/init"
    with open(f"{init}/hw/init.zygote64_32.rc") as f:
        zygote = f.read().split("service zygote_secondary")[0]
    with open(f"{init}/hw/init.zygote64.rc", "w") as f:
        f.write(re.sub(r"^\s+onrestart restart (cameraserver|media)\n", "", zygote, flags=re.M))
    for name in ("cameraserver", "drmserver", "mediaserver"):
        os.remove(f"{init}/{name}.rc")
    for name in ("cas@1.2-service", "media.omx@1.0-service"):
        os.remove(f"{ROOT}/vendor/etc/init/android.hardware.{name}.rc")


def fetch_audio_hal():
    for url in layer_urls(ANDROID_12):
        with tarfile.open(fileobj=get(url), mode="r|gz") as tar:
            for member in tar:
                if member.name.removeprefix("./") == AUDIO_HAL:
                    return tar.extractfile(member).read()
    raise SystemExit(f"{AUDIO_HAL} not found in {ANDROID_12}")


def replace_audio_hal(content):
    with open(f"{ROOT}/{AUDIO_HAL}", "wb") as f:
        f.write(content)


def add_settings():
    with open(f"{ROOT}/system/build.prop", "a") as f:
        f.write(PROPS)
    # adbd は起動時に一度だけ接続方式を決めるので、TCP の設定後に再起動する
    with open(f"{ROOT}/system/etc/init/uml-adb.rc", "w") as f:
        f.write("on boot\n    setprop service.adb.tcp.port 5555\n    restart adbd\n")


def image_attributes(metadata):
    """削除済みのエントリを除き、生成したファイルも root 所有にする。"""
    for directory, dirs, files in os.walk(ROOT):
        for name in dirs + files:
            relative = os.path.relpath(os.path.join(directory, name), ROOT)
            if re.search(r'[\s"]', relative):
                raise SystemExit(f"unsupported image path: {relative}")
            member = metadata.get(relative)
            if os.path.islink(f"{ROOT}/{relative}"):
                kind, default = 0o120000, 0o777
            elif name in dirs:
                kind, default = 0o040000, 0o755
            else:
                kind, default = 0o100000, 0o644
            mode = member.mode if member else default
            yield f"sif /{relative} uid {member.uid if member else 0}"
            yield f"sif /{relative} gid {member.gid if member else 0}"
            yield f"sif /{relative} mode 0{kind | mode:o}"


def build_image(links, metadata):
    if os.path.exists(IMAGE):
        os.remove(IMAGE)
    subprocess.run(["mke2fs", "-q", "-t", "ext4", "-b", "4096", "-d", ROOT, "-F", IMAGE, "4G"], check=True)
    commands = list(image_attributes(metadata)) if metadata else []
    for link in links:
        path = "/" + link.name.removeprefix("./")
        if re.search(r'[\s"]', path + link.linkname):
            raise SystemExit(f"unsupported link name: {path}")
        commands += [f"symlink {path} {link.linkname}", f"sif {path} uid {link.uid}", f"sif {path} gid {link.gid}"]
    subprocess.run(["debugfs", "-w", "-f", "-", IMAGE], input="\n".join(commands) + "\n",
                   text=True, stdout=subprocess.DEVNULL, check=True)
    if subprocess.run(["e2fsck", "-fy", IMAGE]).returncode > 1:
        raise SystemExit("e2fsck failed")


if __name__ == "__main__":
    with ThreadPoolExecutor() as pool:
        audio_hal = pool.submit(fetch_audio_hal)
        symlinks, attributes = unpack()
    make_64bit_only()
    replace_audio_hal(audio_hal.result())
    add_settings()
    build_image(symlinks, attributes)
    shutil.rmtree(ROOT)
