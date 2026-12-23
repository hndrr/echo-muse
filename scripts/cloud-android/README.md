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

### LineageOS 18.1 で動かす

実機の Echo Show 5 と同じ LineageOS 18.1 の `/system` でも確認できます。画面、入力、音声まわりと ARM 変換は redroid のものを使います。

```bash
bash scripts/cloud-android/setup.sh lineage   # 初回のみ。約1GBをダウンロードします
echo-android stop                             # redroid が起動中の場合
echo-android lineage                          # 起動して adb に接続
```

接続先、`demo`、`weather`、`stop` の使い方は redroid と同じです。同時に起動できるのは1台だけで、アプリとデータは端末ごとに別です。

| | redroid 11 | LineageOS 18.1 |
| --- | --- | --- |
| `/system`（フレームワーク、設定画面、ランチャー） | AOSP ベース | LineageOS |
| `/vendor`（画面、入力、音声） | redroid | redroid（電池の HAL だけ Waydroid） |
| Bluetooth アプリ | あり（クラウドでは使えません） | なし |

Waydroid 向けの配布版なので、実機用のビルドそのものではありません。機種固有の設定、SELinux の制限、ハードウェアは実機で確認してください。通常の画面確認は、準備が軽い redroid で足ります。

### 待機画面・天気・カレンダーを確認する

Muse の登録がなくても、アプリをインストールした後に次のコマンドで待機画面まで進めます。天気は [#2](https://github.com/hndrr/echo-muse/pull/2)、カレンダーは [#3](https://github.com/hndrr/echo-muse/pull/3) の変更を含むアプリで確認できます。

```bash
echo-android demo             # ダミーの登録情報とサンプルの予定を入れてアプリを開く
echo-android weather error    # 天気の取得を失敗させる（sample でサンプル、live で実際の予報）
```

- **予定**は端末内の「demo」カレンダーに入ります。通常・終日・毎週・日をまたぐ予定と、表示されないはずの取り消し済みの予定があります。もう一度実行すると、当日の日付で入れ直します。
- **天気予報**は既定でサンプルを返します。Open-Meteo の無料枠は接続元 IP ごとのため、クラウドの共有 IP では `live` にしても上限超過で取得できないことがあります。地名検索は常に実際の API を使います。
- **現在地**は端末イメージに組み込まれた固定の位置（カリフォルニア）になります。
- ダミーの登録情報の接続先は存在しないホストです。Muse には接続しないため、画面には未接続と表示されます。

`root` 権限の Ubuntu 24.04（x86_64）で実行します。仮想端末の起動には `/dev/net/tun` と `CAP_NET_ADMIN` が必要です。`dl.google.com`、`mirror.gcr.io`、`github.com` と、アプリのビルド用に `jitpack.io` への接続が必要です。LineageOS 版では `sourceforge.net` とそのダウンロード用サーバーも使います。天気の確認には `api.open-meteo.com` と `geocoding-api.open-meteo.com` も使います。

## 確認できること・できないこと

| 確認できる | 実機で確認する |
| --- | --- |
| 960×480 の画面表示とタッチ操作 | マイク入力、「Hey Muse」の検知精度、スピーカー出力 |
| 待機画面、天気、カレンダー | BLE ペアリング、Wi-Fi、Muse への接続と通話 |
| Android 11 での権限・サービスの動作 | 実際の予定の同期、現在地の取得 |
| arm64 版ネイティブライブラリの読み込み（ARM 変換） | `armeabi-v7a` 版ライブラリ、処理速度 |
| ログとクラッシュの調査 | カメラ、`MediaPlayer` を使う再生（32bit の `mediaserver` は動きません） |

既定の仮想端末は redroid 11 です。LineageOS 18.1 固有の画面やサービスは `echo-android lineage` で、機種のハードウェアに依存する機能は実機で確認してください。

端末内からの HTTPS 通信は `gateway.py` を通り、コンテナのネットワーク設定で許可されたホストにだけ届きます。ここでビルドした Debug APK は署名が異なるため、実機の Echo Muse には上書きできません。

## 仕組み

Linux カーネルを通常のプロセスとして動かす User-mode Linux の上で、[redroid](https://github.com/remote-android/redroid-doc) の Android 11 を起動します。方式とカーネルの変更点は [petebaker17/android-without-kvm](https://github.com/petebaker17/android-without-kvm)（MIT License）に基づきます。

| ファイル | 内容 |
| --- | --- |
| `setup.sh` | Android SDK の導入、カーネルのビルド、端末イメージの作成 |
| `kernel.config` / `kernel.patch` | Linux 6.19.14（`ARCH=um`）の設定と変更。Android 11 の `init` に必要な `mmap_rnd_compat_bits` と、seccomp で拒否される `time` システムコールを使わない vDSO を追加しています |
| `rootfs.py` | redroid 11 を 64bit 専用に変換。32bit 版しかない音声 HAL サービスは redroid 12 のものを使います |
| `lineage.py` / `lineage-init.c` | [Waydroid](https://waydro.id/) が配布する LineageOS 18.1 と redroid 11 を組み合わせた端末イメージの作成 |
| `echo-android` | 仮想端末の起動・停止、確認用データの投入 |
| `gateway.py` | 仮想端末からの HTTPS の中継と、天気予報のサンプル応答 |
