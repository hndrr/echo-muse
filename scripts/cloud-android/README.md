# クラウド用 Android 11 仮想端末

KVM のないクラウドコンテナ（Claude Code on the web など）で、Echo Muse をビルドして Android 11 上で動かすための一式です。アプリのコードやビルド設定は変更しないため、実機向けの手順はそのまま使えます。

## 使い方

```bash
# 初回のみ。/opt/android-sdk と /opt/echo-android を作成します
bash scripts/cloud-android/setup.sh

echo-android        # 起動して adb に接続
ANDROID_HOME=/opt/android-sdk ./gradlew :app:assembleDebug
adb -s 192.168.100.50:5555 install -r -g app/build/outputs/apk/debug/app-debug.apk
adb -s 192.168.100.50:5555 shell am start -n jp.nuits.echomuse/.ui.MainActivity
adb -s 192.168.100.50:5555 exec-out screencap -p > screen.png
echo-android stop   # 停止
```

`root` 権限の Ubuntu 24.04（x86_64）で実行します。`dl.google.com`、`mirror.gcr.io`、`github.com` と、アプリのビルド用に `jitpack.io` への接続が必要です。

## 確認できること・できないこと

| 確認できる | 実機で確認する |
| --- | --- |
| 960×480 の画面表示とタッチ操作 | マイク入力、「Hey Muse」の検知精度、スピーカー出力 |
| Android 11 での権限・サービスの動作 | BLE ペアリング、Wi-Fi |
| arm64 版ネイティブライブラリの読み込み（ARM 変換） | `armeabi-v7a` 版ライブラリ、処理速度 |
| ログとクラッシュの調査 | カメラ、`MediaPlayer` を使う再生（32bit の `mediaserver` は動きません） |

端末内からインターネットには接続できません。ここでビルドした Debug APK は署名が異なるため、実機の Echo Muse には上書きできません。

## 仕組み

Linux カーネルを通常のプロセスとして動かす User-mode Linux の上で、[redroid](https://github.com/remote-android/redroid-doc) の Android 11 を起動します。方式とカーネルの変更点は [petebaker17/android-without-kvm](https://github.com/petebaker17/android-without-kvm)（MIT License）に基づきます。

| ファイル | 内容 |
| --- | --- |
| `setup.sh` | Android SDK の導入、カーネルのビルド、端末イメージの作成 |
| `kernel.config` / `kernel.patch` | Linux 6.19.14（`ARCH=um`）の設定と変更。Android 11 の `init` に必要な `mmap_rnd_compat_bits` を追加しています |
| `rootfs.py` | redroid 11 を 64bit 専用に変換。32bit 版しかない音声 HAL サービスは redroid 12 のものを使います |
| `echo-android` | 仮想端末の起動・停止 |
