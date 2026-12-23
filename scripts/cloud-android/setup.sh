#!/bin/bash
# Android SDK と、KVM のないクラウド環境で動く Android 11 仮想端末を用意する。
#   setup.sh          redroid 11
#   setup.sh lineage  LineageOS 18.1
# 使い方と仕組みは README.md を参照。root・Ubuntu 24.04 (x86_64) を前提とする。
set -euo pipefail
export HERE ANDROID_HOME=/opt/android-sdk W=/opt/echo-android KERNEL=6.19.14
HERE=$(cd "$(dirname "$0")" && pwd)
case "${1:-redroid}" in
  redroid) export SCRIPT=rootfs.py READY=$W/.ready ;;
  lineage) export SCRIPT=lineage.py READY=$W/.ready-lineage ;;
  *) echo "使い方: setup.sh [redroid|lineage]" >&2; exit 1 ;;
esac
KERNEL_ID=$(cat "$HERE/kernel.patch" "$HERE/kernel.config" | sha256sum)
export KERNEL_ID
PACKAGES=(ca-certificates curl unzip git make gcc libc6-dev flex bison bc libelf-dev
  e2fsprogs iproute2 openssl procps python3 openjdk-21-jdk-headless)

sdk() {
  local tmp package missing=() sm=$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager
  # sdkmanager は導入を終えたパッケージにだけ package.xml を置く
  for package in platform-tools "platforms;android-35" "build-tools;36.0.0"; do
    [ -f "$ANDROID_HOME/${package//;//}/package.xml" ] || missing+=("$package")
  done
  if [ ${#missing[@]} -gt 0 ]; then
    if ! "$sm" --version; then
      tmp=$(mktemp -d)
      curl -sSfL --retry 3 -o "$tmp/clt.zip" \
        https://dl.google.com/android/repository/commandlinetools-linux-17093898_latest.zip
      echo "004febf4fc1c08a429c3a8bb9811ce5b48c69652  $tmp/clt.zip" | sha1sum -c --quiet -
      unzip -q "$tmp/clt.zip" -d "$tmp"
      rm -rf "$ANDROID_HOME/cmdline-tools/latest"
      mkdir -p "$ANDROID_HOME/cmdline-tools"
      mv "$tmp/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
      rm -rf "$tmp"
    fi
    (yes || true) | "$sm" --licenses
    "$sm" "${missing[@]}"
  fi
  ln -sf "$ANDROID_HOME/platform-tools/adb" /usr/local/bin/adb
}

kernel() {
  local src=$W/linux-$KERNEL
  rm -rf "$src"
  git -c advice.detachedHead=false clone -q --depth 1 -b "v$KERNEL" \
    https://github.com/gregkh/linux "$src"
  cd "$src"
  git apply "$HERE/kernel.patch"
  cp "$HERE/kernel.config" .config
  make ARCH=um olddefconfig
  make ARCH=um -j"$(nproc)" linux
  strip -o "$W/linux.new" linux
  mv "$W/linux.new" "$W/linux"  # 起動中の端末があっても置き換えられる
  cd "$W"
  rm -rf "$src"
  echo "$KERNEL_ID" >"$W/.kernel"
}

device() {
  local pids=() pid status=0
  # カーネルはどちらの端末でも共通で、変更点が変わったときだけ作り直す
  if [ "$(cat "$W/.kernel" 2>/dev/null)" != "$KERNEL_ID" ]; then
    bash -euo pipefail -c kernel >"$W/kernel.log" 2>&1 & pids+=($!)
  fi
  if [ ! -f "$READY" ]; then
    { python3 -I "$HERE/$SCRIPT" "$W" && touch "$READY"; } >"$W/${SCRIPT%.py}.log" 2>&1 & pids+=($!)
  fi
  for pid in "${pids[@]}"; do wait "$pid" || status=1; done
  return $status
}

# SDK と端末の処理は並列に進むので、両方が使うツールを先に揃える
if ! dpkg -s "${PACKAGES[@]}" >/dev/null 2>&1; then
  if ! { apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq "${PACKAGES[@]}"; } \
    >/var/log/echo-android-apt.log 2>&1; then
    echo "失敗: /var/log/echo-android-apt.log を確認してください" >&2
    exit 1
  fi
fi

# Maven Central は共有 IP を制限することがあるため、Echo Muse のビルドだけ Google の公式ミラーを優先する
mkdir -p "$HOME/.gradle/init.d"
cat > "$HOME/.gradle/init.d/central-mirror.gradle" <<'E'
def prefer = { r ->
    def m = r.maven { url = uri('https://maven-central.storage-download.googleapis.com/maven2/') }
    r.remove(m); r.add(0, m)
}
settingsEvaluated { s ->
    if (s.rootProject.name == 'echo-muse') {
        [s.pluginManagement, s.dependencyResolutionManagement].each { prefer(it.repositories) }
    }
}
E
install -m 755 "$HERE/echo-android" /usr/local/bin/echo-android
mkdir -p "$W"
install -m 644 "$HERE/gateway.py" "$W/gateway.py"

export -f sdk kernel device
status=0
pids=()
bash -euo pipefail -c sdk >/var/log/echo-android-sdk.log 2>&1 & pids+=($!)
bash -euo pipefail -c device >/var/log/echo-android-device.log 2>&1 & pids+=($!)
for pid in "${pids[@]}"; do wait "$pid" || status=1; done
if [ $status = 0 ]; then
  echo "完了: echo-android${1:+ $1} で仮想端末を起動できます"
else
  echo "失敗: /var/log/echo-android-*.log と $W/*.log を確認してください" >&2
fi
exit $status
