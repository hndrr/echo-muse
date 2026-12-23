---
name: android-device
description: Echo Muse を Android 11 の仮想端末で動かし、ビルド、テスト、画面の確認、スクリーンショットの取得、PR の動作確認を行う。アプリを起動・操作するとき、画面を見たい・見せたいとき、UI や動作の変更を確かめるときに使う。
---

# 仮想端末で Echo Muse を動かす

Claude Code のクラウドでは、開発用の Docker コンテナの中で仮想端末を動かす。リポジトリのルートで実行する。

```bash
c=scripts/cloud-android/claude-cloud
$c start                                    # Docker、コンテナ、端末を起動する。初回は数分かかる
$c gradle :app:testDebugUnitTest :app:assembleDebug
$c adb install -r -d -g app/build/outputs/apk/debug/app-debug.apk
$c demo                                     # ダミーの登録情報と予定を入れて、待機画面を開く
$c adb exec-out screencap -p > /tmp/screen.png    # 保存先はリポジトリの外にする
$c stop
```

- `start` と `gradle` は時間がかかるので、バックグラウンドで並行して実行する。`gradle` は端末がなくても動くが、初回だけは SDK を用意する `start` が終わってから実行する。
- 撮った画像は必ず自分で開いて確かめ、ユーザーにも送る。起動直後は描画前のことがあるので、空の画面なら数秒待って撮り直す。
- 操作は `$c adb shell input tap X Y`、ログは `$c adb logcat -d`、アプリの起動は `$c adb shell am start -W -n jp.nuits.echomuse/.ui.MainActivity`。`Status: timeout` は遅いだけのことが多いので、画面で判断する。
- 登録前の画面を見るときは `demo` を使わずに起動する。`demo` のあとに戻すには `$c adb shell pm clear jp.nuits.echomuse` を実行し、権限を付けるためにインストールし直す。サンプルの予定は OS 側に残るので、`$c adb shell pm clear com.android.providers.calendar` で消す（カレンダーの予定がすべて消える）。

## 状態を変える

- 天気予報は、既定ではサンプルを返す。`$c weather error` で取得失敗、`$c weather live` で実際の予報、`$c weather sample` で元に戻る。アプリの「更新」を押すと反映される。`live` はクラウドの共有 IP が利用上限に達していると失敗する。
- Muse への接続や通話が必要な画面は、`demo` のあとに見た目だけを表示できる。`MODE` を下の表から選び、見終わったら `reset` で実際の状態に戻す。表示中は Muse への接続を止める。`alarm` だけは `reset` では閉じないので、画面のボタンで閉じる。実際の動作の確認にはならない。

  ```bash
  $c adb shell am broadcast -n jp.nuits.echomuse/.service.AdminCommandReceiver -a jp.nuits.echomuse.ACTION_PREVIEW_UI --es mode MODE
  ```

  | 画面 | `MODE` |
  |---|---|
  | 接続済みの待機 | `standby` |
  | 通話 | `connecting` `waking` `listening` `countdown`（まもなく終了） `thinking` `speaking` |
  | ペアリング | `pairing`（受付中） `paired`（接続完了） `auth`（認証切れ） |
  | その他 | `suspended`（Muse の休止中） `accounts`（ほかのアカウントに接続できるかの表示。先に `$c demo 5` で、すべての状態が出る数のアカウントを登録する） `alarm`（鳴動） |

- LineageOS 18.1 で見るときは、`$c stop` のあとに `$c start lineage` を実行する。設定画面など、OS 側の挙動を確かめるときに使う。同時に動かせるのは1台だけで、アプリとデータは端末ごとに別。

## うまくいかないとき

- **接続が拒否される:** 環境の許可先に `dl.google.com`、`maven.google.com`、`jitpack.io`、`pkg-containers.githubusercontent.com` が必要。天気には `api.open-meteo.com` と `geocoding-api.open-meteo.com` も使う。足りなければ、環境の設定変更としてユーザーに承認してもらう。
- **「コンテナのイメージと…内容が違います」と表示される:** 手元のイメージが古ければ `docker pull ghcr.io/hndrr/echo-muse-dev:latest` のあとに `$c start` をやり直す。それでも出るなら、そのブランチがカーネル関連のファイルを変えているので、変更が意図したものか確かめる。
- **インストールで署名が一致しないと言われる:** 別の環境でビルドしたアプリが入っている。`$c adb uninstall jp.nuits.echomuse` のあとに入れ直す。
- ログは `/var/log/dockerd.log` と、コンテナの `/var/lib/echo-uml/*.log` にある。

Claude Code のクラウド以外での使い方と仕組みは、`scripts/cloud-android/README.md` にある。
