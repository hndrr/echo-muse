#!/bin/bash
# Android SDK と、KVM のないクラウド環境で動く Android 11 仮想端末を用意する。
# 使い方と仕組みは README.md を参照。root・Ubuntu 24.04 (x86_64) を前提とする。
set -euo pipefail
export HERE ANDROID_HOME=/opt/android-sdk W=/opt/echo-android KERNEL=6.19.14
HERE=$(cd "$(dirname "$0")" && pwd)

sdk() {
  local tmp
  tmp=$(mktemp -d)
  curl -sSfL --retry 3 -o "$tmp/clt.zip" \
    https://dl.google.com/android/repository/commandlinetools-linux-17093898_latest.zip
  echo "004febf4fc1c08a429c3a8bb9811ce5b48c69652  $tmp/clt.zip" | sha1sum -c --quiet -
  unzip -q "$tmp/clt.zip" -d "$tmp"
  mkdir -p "$ANDROID_HOME/cmdline-tools"
  mv "$tmp/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
  rm -rf "$tmp"
  local sm=$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager
  (yes || true) | "$sm" --licenses
  "$sm" platform-tools "platforms;android-35" "build-tools;36.0.0"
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
  strip -o "$W/linux" linux
  cd "$W"
  rm -rf "$src"
}

device() {
  apt-get update -qq
  apt-get install -y -qq flex bison bc libelf-dev e2fsprogs iproute2 openssl
  local pids=() pid
  bash -euo pipefail -c kernel >"$W/kernel.log" 2>&1 & pids+=($!)
  python3 -I "$HERE/rootfs.py" "$W" >"$W/rootfs.log" 2>&1 & pids+=($!)
  for pid in "${pids[@]}"; do wait "$pid"; done
  touch "$W/.ready"
}

# Maven Central は共有 IP を制限することがあるため、Google の公式ミラーを優先する
mkdir -p "$HOME/.gradle/init.d"
cat > "$HOME/.gradle/init.d/central-mirror.gradle" <<'E'
def prefer = { r ->
    def m = r.maven { url = uri('https://maven-central.storage-download.googleapis.com/maven2/') }
    r.remove(m); r.add(0, m)
}
settingsEvaluated { s -> [s.pluginManagement, s.dependencyResolutionManagement].each { prefer(it.repositories) } }
E
install -m 755 "$HERE/echo-android" /usr/local/bin/echo-android
mkdir -p "$W"
install -m 644 "$HERE/gateway.py" "$W/gateway.py"

export -f sdk kernel device
status=0
pids=()
if [ ! -x "$ANDROID_HOME/platform-tools/adb" ]; then
  bash -euo pipefail -c sdk >/var/log/echo-android-sdk.log 2>&1 & pids+=($!)
fi
if [ ! -f "$W/.ready" ]; then
  bash -euo pipefail -c device >/var/log/echo-android-device.log 2>&1 & pids+=($!)
fi
for pid in "${pids[@]}"; do wait "$pid" || status=1; done
if [ $status = 0 ]; then
  echo "完了: echo-android で仮想端末を起動できます"
else
  echo "失敗: /var/log/echo-android-*.log と $W/*.log を確認してください" >&2
fi
exit $status
