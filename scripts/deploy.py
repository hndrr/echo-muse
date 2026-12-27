"""Install or update Echo Muse. Never uninstall, downgrade or grant permissions."""
import argparse
import getpass
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import time

PACKAGE = "dev.hndr.echomuse"
MAIN = PACKAGE + "/.ui.MainActivity"
SERVICE = PACKAGE + "/.service.EchoMuseService"


def run(*args, timeout=60, env=None, stage=None):
    try:
        result = subprocess.run(args, capture_output=True, text=True, timeout=timeout, env=env)
    except (OSError, subprocess.TimeoutExpired):
        raise RuntimeError(f"{stage or Path(args[0]).name} を実行できませんでした") from None
    if result.returncode:
        raise RuntimeError(f"{stage or Path(args[0]).name} に失敗しました")
    return result.stdout.strip()


def choose_device(devices, serial, emulator):
    online = [line.split()[0] for line in devices.splitlines()
              if len(line.split()) >= 2 and line.split()[1] == "device"]
    if emulator and not serial:
        raise RuntimeError("--emulator には --serial が必要です")
    if serial:
        if serial not in online:
            raise RuntimeError("指定端末が未接続または未承認です")
        return serial
    if len(online) != 1:
        raise RuntimeError("ADB 接続を確認してください。複数の場合は --serial で指定してください")
    return online[0]


def verify_device(adb, emulator):
    virtual = adb("shell", "getprop", "ro.kernel.qemu") == "1"
    if (virtual != emulator or adb("shell", "getprop", "ro.build.version.sdk") != "30"
            or (not virtual and adb("shell", "getprop", "ro.product.device") not in ("cronos", "athena"))):
        raise RuntimeError("対象は Android 11 の Echo Show 5 / 8 第2世代です")


def verify_apk(tools, apk, pin):
    output = run(tools / "apksigner", "verify", "--min-sdk-version", "30",
                 "--max-sdk-version", "30", "--print-certs", apk, stage="署名の検証")
    digests = re.findall(r"^Signer #\d+ certificate SHA-256 digest: (\w+)$", output, re.M)
    if digests != [pin]:
        raise RuntimeError("専用鍵の署名と一致しません。アンインストールせずに鍵を確認してください")
    return apk_version(tools, apk)


def apk_version(tools, apk):
    info = run(tools / "aapt", "dump", "badging", apk)
    match = re.search(r"^package: name='([^']+)' versionCode='(\d+)'", info, re.M)
    if not match or match[1] != PACKAGE or int(match[2]) < 1:
        raise RuntimeError("対象アプリとビルド番号を確認できません")
    return int(match[2])


def check_start(adb):
    for attempt in range(30):
        activities = adb("shell", "dumpsys", "activity", "activities")
        services = adb("shell", "dumpsys", "activity", "services", PACKAGE)
        if (any("mResumedActivity" in line and MAIN in line for line in activities.splitlines())
                and any("ServiceRecord{" in line and SERVICE in line for line in services.splitlines())):
            status = adb("shell", "am", "broadcast", "-n", PACKAGE + "/.service.AdminCommandReceiver",
                         "-a", PACKAGE + ".ACTION_DEPLOY_STATUS")
            match = re.search(r'data="([a-z]+)"', status)
            state = match[1] if match else None
            if state in ("listening", "disabled", "muted", "suspended"):
                print("待機画面とサービスの起動を確認しました。", {
                    "listening": "音声検知が動作中です。Hey Muse への応答も実機で確認してください。",
                    "disabled": "音声待機は設定でオフです。",
                    "muted": "マイクはミュート中です。",
                    "suspended": "Muse は休止中です。",
                }[state])
                return
            if state == "permission":
                raise RuntimeError("更新済みです。マイク権限がないため音声検知を確認できません")
            if state == "setup" and attempt >= 2:
                raise RuntimeError("更新済みです。端末のセットアップ画面を確認してください")
        time.sleep(1)
    raise RuntimeError("更新済みですが、待機画面・サービス・音声待機の復帰を確認できません")


def prepare_chat_ui():
    """Build the embedded UI."""
    if not Path("web/node_modules/.bin/esbuild").is_file():
        run("npm", "--prefix", "web", "ci", "--ignore-scripts", "--no-audit", "--no-fund", timeout=300)
    run("npm", "--prefix", "web", "run", "device", timeout=120, stage="Webチャット画面の作成")


def deploy(options):
    # Don't pass signing passwords to Gradle, adb, or git.
    password = os.environ.pop("ECHO_STORE_PASSWORD", None)
    key_password = os.environ.pop("ECHO_KEY_PASSWORD", None)
    sdk = Path(os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT") or
               Path.home() / ("Library/Android/sdk" if sys.platform == "darwin" else "Android/Sdk"))
    os.environ["ANDROID_HOME"] = str(sdk)
    versions = [d for d in (sdk / "build-tools").glob("*") if re.fullmatch(r"\d+\.\d+\.\d+", d.name)]
    if not versions:
        raise RuntimeError("ANDROID_HOME と Android SDK Build Tools を確認してください")
    tools = max(versions, key=lambda d: tuple(map(int, d.name.split("."))))
    binary = sdk / "platform-tools/adb"
    serial = choose_device(run(binary, "devices"), options.serial, options.emulator)

    def adb(*args):
        return run(binary, "-s", serial, *args, timeout=120, stage="ADB " + args[0])

    verify_device(adb, options.emulator)
    pin = os.getenv("ECHO_CERT_SHA256", "").replace(":", "").lower()
    home = Path.home() / ".config" / "echo-muse"
    keystore = Path(os.getenv("ECHO_KEYSTORE", home / "owner.p12")).expanduser().resolve()
    if not pin and (home / "cert.sha256").is_file():
        pin = (home / "cert.sha256").read_text().strip()
    alias = os.getenv("ECHO_KEY_ALIAS", "owner")
    if (not re.fullmatch("[a-f0-9]{64}", pin) or not keystore.is_file()
            or keystore.name == "debug.keystore" or alias.lower() == "androiddebugkey"):
        raise RuntimeError("Echo Muse 専用の ECHO_KEYSTORE と ECHO_CERT_SHA256 を設定してください")

    def installed():
        packages = adb("shell", "pm", "list", "packages", "-u", PACKAGE).splitlines()
        if "package:" + PACKAGE not in packages:
            if options.first_install and not packages:
                return None
            raise RuntimeError("未導入です。新規インストールに限り --first-install を指定してください")
        if options.first_install:
            raise RuntimeError("すでに導入済みです。--first-install を外してください")
        paths = adb("shell", "pm", "path", PACKAGE).splitlines()
        if len(paths) != 1 or not re.fullmatch(r"package:/data/app/[\w=~/+.-]+/base\.apk", paths[0]):
            raise RuntimeError("既存の単一 APK を確認できないため上書きを中止します")
        return paths[0][8:]

    with tempfile.TemporaryDirectory() as directory:
        current = Path(directory) / "current.apk"
        signed = Path(directory) / "signed.apk"
        previous = installed()
        code = 1
        if previous:
            adb("pull", previous, current)
            code = verify_apk(tools, current, pin)
        unsigned = Path(directory) / "unsigned.apk"
        if options.apk:
            shutil.copyfile(options.apk, unsigned)
        else:
            prepare_chat_ui()
            commit = run("git", "rev-parse", "--short=12", "HEAD") if Path(".git").exists() else "snapshot"
            print(f"専用鍵と端末を確認しました。ローカル版 {code} をビルドします", flush=True)
            build = subprocess.run(["./gradlew", ":app:assemblePersonal", f"-PechoVersionCode={code}",
                                    f"-PechoVersionLabel=local-{commit}"])
            if build.returncode:
                raise RuntimeError("ビルドに失敗したためインストールを中止します")
            shutil.copyfile("app/build/outputs/apk/personal/app-personal-unsigned.apk", unsigned)
            run(sys.executable, "scripts/ci/check_personal_chat.py", stage="Webチャット用 APK の内容確認")
        if apk_version(tools, unsigned) != code:
            raise RuntimeError(f"端末と同じ -PechoVersionCode={code} でビルドしてください")
        if not password and sys.platform == "darwin" and keystore == home / "owner.p12":
            password = run("/usr/bin/security", "find-generic-password", "-s", PACKAGE + ".signing",
                           "-a", "owner", "-w", stage="キーチェーンの読み出し")
        password = password or getpass.getpass("専用鍵のパスワード: ")
        run(tools / "apksigner", "sign", "--ks", keystore, "--ks-key-alias", alias,
            "--ks-pass", "env:STORE", "--key-pass", "env:KEY", "--out", signed,
            unsigned,
            env=dict(os.environ, STORE=password, KEY=key_password or password), stage="専用鍵での署名")
        if verify_apk(tools, signed, pin) != code or installed() != previous:
            raise RuntimeError("ビルド番号または端末の APK が変わったため中止します")
        flags = ["-r"] if previous else []
        if "Success" not in adb("install", "--no-incremental", *flags, signed):
            raise RuntimeError("上書きに失敗しました。既存のアプリを削除しないでください")
        adb("shell", "am", "start", "-W", "-n", MAIN)
        if options.first_install:
            print("初回インストールが完了しました。Echo Muse (hndr) で権限とペアリングを設定してください。")
            return
        check_start(adb)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", help="adb devices の対象端末")
    parser.add_argument("--apk", type=Path, help="信頼できるコンテナでビルドした本人用 APK を署名して使う")
    parser.add_argument("--first-install", action="store_true", help="新規導入時のみ指定する")
    parser.add_argument("--emulator", action="store_true", help="Android 11 仮想端末でテストする")
    try:
        deploy(parser.parse_args())
    except (RuntimeError, OSError, EOFError) as error:
        sys.exit(str(error))
