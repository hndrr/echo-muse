# クラウド用 Android 11 仮想端末

KVM のないクラウドコンテナ（Claude Code on the web など）で、Echo Muse をビルドして Android 11 上で動かすための一式です。アプリのコードやビルド設定は変更しないため、実機向けの手順はそのまま使えます。

## 開発環境に irodori-cpu を用意する

音声合成の開発には、Linux 側の [irodori-cpu](https://github.com/nyosegawa/irodori-cpu) と日本語モデル `irodori-tts-v5-mf` を使います。Android 仮想端末の起動や Muse の登録は不要です。ここで準備したものは APK や Muse 本体の VM には入りません。

### Codex Cloud と Linux

リポジトリのルートで実行します。**Codex Cloud では、環境のセットアップスクリプトに次の1行を追加**すると、ネットワークが使える準備段階で本体とモデルがそろいます。Docker は不要です。

```bash
scripts/cloud-android/irodori-cpu setup
```

Android も一緒に用意する場合は `scripts/cloud-android/echo-uml setup --irodori` を使います。LineageOS は `setup lineage --irodori` です。通常の `setup` と `smoke` ではモデルを取得しません。

### Docker と Dev Containers

Dev Containers は初回作成時に自動で準備します。Docker Compose の場合や作成済みの環境では、次のコマンドで準備できます。

```bash
docker compose run --rm android irodori-cpu setup
```

起動済みなら `docker compose exec android echo-uml irodori setup` でも同じ結果になります。モデルは名前付きボリューム `echo-uml` に残るため、コンテナの作り直しで再取得する必要はありません。

### 確認と更新

以下は Linux での例です。Docker では `scripts/cloud-android/irodori-cpu` の部分を `docker compose run --rm android irodori-cpu` に置き換えます。

```bash
scripts/cloud-android/irodori-cpu --version
scripts/cloud-android/irodori-cpu options irodori-tts-v5-mf --json
scripts/cloud-android/irodori-cpu update --check  # 新しい版の有無だけ確認
scripts/cloud-android/irodori-cpu update          # 署名を検証して更新し、モデルも確認
```

- 初回は Linux x86_64 / arm64 用の 0.2.1 を SHA-256 で照合し、モデル（Q8_0、約 1.65 GB）を取得します。以後はインストール済みの版を使い、更新は明示的に行います。準備や更新で音声は生成しません。
- 保存先は `~/.local/share/echo-uml/irodori/` です。`ECHO_UML_HOME` があれば、その下の `irodori/` を使います。初回と開発時で、同じユーザーと保存先を使ってください。ユーザーの既存の irodori-cpu や声の設定には触れません。
- Linux で音声合成だけを使う場合は glibc 2.34 以降、Bash、curl、CA 証明書、tar、gzip、sha256sum、flock が必要です。初回と更新時には GitHub Releases と Hugging Face のモデル配布先への通信が必要です。モデル取得が中断したら同じ `setup` を再実行できます。
- 音声合成用のコマンドは `scripts/cloud-android/echo-uml irodori` からも実行できます。Linux arm64 に対応するのは音声合成部分だけです。Android 仮想端末は従来どおり x86_64 が必要です。

## Docker で使う

開発、検証、PR のレビューに使えるコンテナです。x86_64 の環境で Docker と Docker Compose を使えれば動き、`--privileged`、KVM、TAP は不要です。Apple Silicon などの ARM 環境では動きません。

最初にコンテナを起動します。イメージ（`ghcr.io/hndrr/echo-muse-dev`）を取得できない場合は、その場でビルドします。

```bash
docker compose up -d
```

**検証:** APK のビルド、端末の起動、アプリの表示確認、画面の保存、停止までをまとめて行います。

```bash
docker compose exec android echo-uml smoke
docker compose cp android:/var/lib/echo-uml/smoke.png .
```

**レビュー:** PR のブランチをチェックアウトしてから、同じ `smoke` を実行します。操作して確かめる場合は、次の開発用の手順で起動します。

**開発:** 端末を起動したままにして、別のターミナルでコードを直し、ビルドとインストールを繰り返します。

```bash
docker compose exec android echo-uml setup    # 初回のみ
docker compose exec android echo-uml run      # このターミナルは開いたままにする
```

```bash
docker compose exec android echo-uml gradle :app:testDebugUnitTest :app:assembleDebug
docker compose exec android echo-uml adb install -r -d -g app/build/outputs/apk/debug/app-debug.apk
docker compose exec android echo-uml adb shell am start -W -n dev.hndr.echomuse/.ui.MainActivity
docker compose exec -T android echo-uml adb exec-out screencap -p > screen.png
docker compose exec android echo-uml stop
```

端末は redroid 11 です。`setup`、`run`、`smoke` のあとに `lineage` を付けると、[LineageOS 18.1](#lineageos-181-で動かす) を使います（例: `echo-uml smoke lineage`）。同時に起動できるのは1台です。

- イメージには、ビルド済みのカーネル、JDK、起動に使うツールが入っています。Android SDK と端末イメージは入れていません。初回に `echo-uml` が配布元からダウンロードし、Docker のボリュームに保存します。[Android SDK の利用条件](https://developer.android.com/studio/terms)を確認してから使ってください。
- 端末は `adb` で root を取れ、SELinux も許可モードです。本物の Muse の SDK トークンは登録しないでください。
- ソースの所有者が UID 1000 でない場合は、`HOST_UID=$(id -u) HOST_GID=$(id -g) docker compose up -d` で起動します。あとから UID を変えるときは、先に `docker compose down -v` でボリュームを消してください。端末のデータも消えます。
- カーネル関連のファイルとイメージの内容が違うと、`echo-uml` は起動前に止まり、イメージの更新方法を表示します。
- `docker compose down` でコンテナを消しても、SDK と端末のデータは残ります。端末の起動中は、先に `echo-uml stop` を実行してください。
- VS Code の Dev Containers と Codespaces でも、同じコンテナを使えます。
- 端末から外部への通信は、既定では無効です。`echo-uml run --proxy` で起動すると、アプリから HTTPS で外部に接続できます。`HTTPS_PROXY` をコンテナに渡している場合は、そのプロキシを通ります。
- `echo-uml demo` と `echo-uml weather` で、[待機画面・天気・カレンダー](#待機画面天気カレンダーを確認する)を確認できます。天気には `run --proxy` での起動が必要です。

### Claude Code のクラウドで使う

`claude-cloud` が、Docker の起動、セッションのプロキシと証明書の引き継ぎ（[`compose.claude.yaml`](../../compose.claude.yaml)）、端末の起動をまとめて行います。Claude は `.claude/skills/android-device` の手順に従ってこれを使います。

環境のセットアップスクリプトで `claude-cloud setup` を実行しておくと、イメージ、SDK、端末が次のセッションから用意済みになります。許可先には、既定のものに加えて `dl.google.com`、`maven.google.com`、`jitpack.io`、`pkg-containers.githubusercontent.com` が必要です。天気の確認には `api.open-meteo.com` と `geocoding-api.open-meteo.com` も使います。

## Codex Cloud で一般ユーザーとして使う

Debian 13（amd64、OpenJDK 21 の JRE、GCC、make、patch、Python 3.13、curl、unzip、apt がある環境）向けです。root、KVM、TAP は不要です。UML が子プロセスに対して ptrace を使える必要があります。

リポジトリのルートで実行します。SDK の利用条件を確認のうえ、初回は依存パッケージ、Linux ソース、Android SDK、redroid 11 と音声 HAL 用の 12 をダウンロードします。

### 1 コマンドで起動確認する

```bash
scripts/cloud-android/echo-uml smoke
```

初回の準備、Debug APK のビルド、仮想端末の起動、APK のインストールを順番に行います。Android 11（SDK 30）で Echo Muse の `MainActivity` が前面にあること、960×480 の画面でシステムバーを除く領域に明暗差があること、端末が停止したことを確認します。成功すると `~/.local/share/echo-uml/smoke.png` に画面を保存します。

Codex Cloud の Debian 13（5 コア）では、初回の準備に約 8 分、APK のビルドに約 4 分、端末の初回起動に約 80 秒かかりました。キャッシュの使用量は約 3.8 GiB で、ビルド中は追加の作業領域が必要です。

再実行時は同じ端末データとビルドキャッシュを使います。起動中の端末がある場合は先に `scripts/cloud-android/echo-uml stop` で停止してください。新規端末で試す場合は `ECHO_UML_HOME` に専用の空ディレクトリを指定します。ゲストの外部通信は無効で、トークン登録は不要です。

### 手動で起動して操作する

```bash
scripts/cloud-android/echo-uml setup
scripts/cloud-android/echo-uml run
```

`起動完了` と表示されたら、同じ VM の別のシェルで実行します。`run` は端末が停止するまでフォアグラウンドで動きます。

```bash
uml=scripts/cloud-android/echo-uml
"$uml" adb shell getprop sys.boot_completed  # 1
"$uml" adb shell getprop ro.build.version.sdk  # 30
"$uml" gradle :app:assembleDebug
"$uml" adb install -r -g app/build/outputs/apk/debug/app-debug.apk
"$uml" adb shell am start -W -n dev.hndr.echomuse/.ui.MainActivity
"$uml" adb exec-out screencap -p > screen.png
"$uml" stop
```

- 作業先は `~/.local/share/echo-uml` です。変更する場合は両方のシェルで `ECHO_UML_HOME` に専用の短い絶対パスを指定します。設定や端末データを分けたい場合も別の空ディレクトリを使ってください。
- `setup` は Debian のパッケージを作業先に展開し、Android の所有者とモードを ext4 内に復元します。失敗時は作業先の `packages.log`、`sdk.log`、`kernel.log`、`image.log`、起動時は `boot.log`、`net.log`、`adb.log` を確認してください。
- UML の `vec0` と libslirp を BESS の Unix ソケットでつなぎ、`127.0.0.1:15555` を端末の 5555 番へ転送します。ADB は認証なしなので専用 VM で使い、ポートを公開しないでください。既定ではゲストからの外部接続は無効です。

### ゲストから HTTPS に接続する

起動時に `--proxy` を指定すると、Android のシステムプロキシに対応したアプリから VM の標準プロキシ経由で HTTP/HTTPS を利用できます。既に起動中なら先に `scripts/cloud-android/echo-uml stop` で停止してください。

```bash
scripts/cloud-android/echo-uml run --proxy
```

- VM の `HTTPS_PROXY` または `https_proxy` にプロキシが必要です。設定がない場合や、`http://ホスト:ポート` の形になっていない場合は起動を中止します。直接接続への切り替えはありません。
- 天気予報（`api.open-meteo.com`）だけは、既定でサンプルを返します。実際の予報を使うには、起動後に `scripts/cloud-android/echo-uml weather live` を実行します。
- ゲストの `127.0.0.1:3128` を `adb reverse` と専用 Unix ソケットで中継します。ゲストのアプリは VM のプロキシで許可された宛先に接続できます。独自の通信経路を使うアプリ、UDP、任意の TCP 接続は対象外です。
- VM に追加された公開 CA（`/usr/local/share/ca-certificates/*.crt`）がある場合は、ゲスト内の `su` で一時的にシステム CA に追加します。TLS 検証は有効です。証明書ピンニングを使うアプリは接続できない場合があります。
- `起動完了` の後にアプリを起動します。別シェルで `scripts/cloud-android/echo-uml adb shell settings get global http_proxy` が `127.0.0.1:3128` を返すことを確認できます。`stop` で設定を解除し、CA は電源断で消えます。中継のエラーは作業先の `proxy.log` に記録されます。

## root と TAP を使える環境での使い方

```bash
# 初回のみ。/opt/android-sdk と /opt/echo-android を作成します
bash scripts/cloud-android/setup.sh

echo-android        # 起動して adb に接続
ANDROID_HOME=/opt/android-sdk ./gradlew :app:assembleDebug
adb -s 192.168.100.50:5555 install -r -g app/build/outputs/apk/debug/app-debug.apk
adb -s 192.168.100.50:5555 shell am start -n dev.hndr.echomuse/.ui.MainActivity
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

Muse の登録がなくても、アプリをインストールした後に次のコマンドで待機画面まで進めます。Docker と一般ユーザーの環境では、`echo-android` を `echo-uml` に読み替えてください。天気は [#2](https://github.com/hndrr/echo-muse/pull/2)、カレンダーは [#3](https://github.com/hndrr/echo-muse/pull/3) の変更を含むアプリで確認できます。

```bash
echo-android demo             # ダミーの登録情報とサンプルの予定を入れてアプリを開く
echo-android demo 5           # ダミーのアカウントを5つ登録する（アカウントの切り替え画面の確認用）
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
| `echo-android` | root と TAP を使う仮想端末の起動・停止 |
| `echo-uml` | 一般ユーザーと Docker 向けの準備・ビルド・起動・確認 |
| `irodori-cpu` / `workspace.sh` | Linux 開発用の音声合成コマンドと、仮想端末と共通の保存先の確認 |
| `claude-cloud` | Claude Code のクラウドで Docker 版を使うための準備と起動 |
| `demo.sh` | `echo-android` と `echo-uml` で共通の、確認用データの投入 |
| [`Dockerfile.dev`](../../Dockerfile.dev) / [`compose.yaml`](../../compose.yaml) | ビルド済みのカーネルと JDK を入れた開発環境 |
| `gateway.py` | 仮想端末からの HTTPS の中継と、天気予報のサンプル応答 |
