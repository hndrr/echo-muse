# echo-muse

[Echo Muse](https://echo-muse.dev/) · [開発ノート・AI 用プロンプト](https://echo-muse.dev/notes) · [RSS](https://echo-muse.dev/rss.xml) · [更新情報（JSON・プロンプトなし）](https://echo-muse.dev/updates.json)

LineageOS 18.1 を搭載した Amazon Echo Show 5（第2世代 / `C76N8S` / `cronos`）と Echo Show 8（第2世代 / `athena`）で Meta の [muse-gadget-sdk](https://github.com/meta/muse-gadget-sdk) プロトコルおよび「Hey Muse」ウェイクワードエンジンをネイティブ動作させ、Alexa のようにハンズフリー音声対話とリアルタイム字幕・公式アバター表示を行う Android スマートディスプレイ実装です。

> このリポジトリは [`nuitsjp/echo-muse`](https://github.com/nuitsjp/echo-muse) のフォークです。フォーク独自の機能やクラウド仮想端末での動作確認手順は [docs/fork.md](docs/fork.md) を参照してください。

待機、通話、初期設定、感度調整などの表示は Android の言語に合わせて日本語・英語で切り替わります。フォーク独自の機能には日本語のみの表示もあります。

## 2台で Muse と暮らす

同じ Wi-Fi に接続した2台の Echo Show に別々の Muse を登録し、「設定」→「[Muse同居モード](docs/fork.md#muse同居モード)」から接続できます。2人の対談を聞いたり、片方の画面に遊びに来てもらったり、別の部屋へ伝言を送ったりできます。

## Muse に YouTube の再生を頼む

ペアリング後、歯車 →「YouTube」から準備できます。

- **好きな曲や公開プレイリストを名前で探す**　[Google Cloud で YouTube Data API v3 を有効化](https://console.cloud.google.com/apis/library/youtube.googleapis.com)し、同じプロジェクトの[認証情報](https://console.cloud.google.com/apis/credentials)で作成した API キーを「検索キーを設定」に一度入力します。キーは YouTube Data API v3 に制限してください。Android アプリ制限にはパッケージ名 `dev.hndr.echomuse` とインストールした APK の署名証明書の SHA-1 を指定できます。署名が異なるビルドへの入れ替えに注意してください。キーは Muse に伝える必要がありません。
- **いつも同じ動画やリストを開く**　「リンクを登録」で共有 URL と「朝のジャズ」などの呼び名を入力します。検索キーは不要です。プレイリスト全体には `https://www.youtube.com/playlist?list=…` を使います。

「Hey Muse」と呼びかけ、「朝のジャズをかけて」「プレイリストの散歩を流して」などと頼みます。登録名があればそちらを優先し、なければ YouTube の公開検索の先頭候補を開きます。個人の非公開リストにはログインできません。「一時停止」「再開」「次の曲」「前の曲」「YouTube を閉じて」にも対応します。前後への移動はプレイリスト内で使えます。

再生を頼むと、音声通話では「調べるね」などの前置きの後も処理の完了を待ちます。Muse の返答後に約1.5秒間発話がなければ会話を終え、画面中央の公式プレーヤーで再生を試みます。続けて話している間や Web チャットが録音している間は待ちます。動画通話で返答が始まらない場合は、[無音が8秒続くと会話を終えます](docs/youtube-interruptions.md#操作後に会話を終える条件)。動画右側の黒い余白の下部には、待受と同じ Muse のアバターが表示されます。アニメーションがない場合は、登録済みの静止画を使います。

動画を見ているときに呼びかけると、会話中は動画と音声を止め、会話後に曲と再生位置を復元します。「一時停止」と頼んだ場合は停止したまま戻ります。アラームが鳴ったときやアプリがバックグラウンドに移ったときは、プレーヤーを閉じます。

通話や Web チャットに失敗すると、動画に戻ったときに理由をタイトル欄に5秒間表示します。

Muse が休止したときや通話の終了を確認できないときも、動画は再生を続けます。一時停止中ならその位置で止まったままです。タイトル欄にお知らせが出たら、動画を閉じて詳しい案内を確認できます。通話終了を確認できない間は起動語の待受を止めます。Muse 側で通話が終わっていることを確かめてから「通話終了を確認」を押してください。[状態別の動作と案内](docs/youtube-interruptions.md#プレーヤーの状態とお知らせ)

WebView が自動再生を制限した場合は「再生」を押してください。埋め込みが制限された動画でも、プレイリストの曲順が分かれば前後の曲へ移動できます。[動作の詳細とデータの扱い](docs/muse-protocol-scope.md#youtube)

## Bluetooth ヘッドフォンで聴く

「設定」→「Bluetooth 音声」で、接続先、音量、使用中のマイクを確認できます。「通話設定」や初期設定の「Bluetooth 音声」からも開けます。

1. 受信モードで「モード変更」が表示される端末では「モード変更」→「Mode」→「Source」を選びます。「Speaker」は別の機器の音を Echo Show で再生するモードです。モード選択画面がない端末では右上の「音の設定」から Android の音量設定が開きます。検証した Show 8 では送信モードへの変更に ADB を使いました。
2. アプリに戻り、Bluetooth がオフなら「オンにする」を押します。「接続先を選ぶ」で Android の設定を開き、初回は「新しいデバイスとペア設定する」からヘッドフォンを選びます。
3. 「機器の設定」で「メディアの音声」を確認します。ヘッドフォンマイクも使う場合は「電話」を確認します。機器の詳細を直接開けない場合は Bluetooth の接続先一覧が開きます。「Muse のペアリング」はアカウント連携用です。

### 音声をテストする

「通話音テスト」と「Webチャット音」は、それぞれの再生設定で短い確認音を2回鳴らし、再生中に Android が選んだ出力先を画面下に表示します。接続先が変わると本体から音が出ることがあります。実際に通話を始める必要はありません。

ヘッドフォンが「電話」で接続されていれば、「本体マイク」のまま「マイクテスト」を開始できます。ヘッドフォンに話しかけると、マイクを検出できるか、音声が届くかを確認できます。テスト音声は保存も送信もせず、終了時に元のマイク設定に戻ります。

### マイクを選ぶ

「Bluetooth 音声」の「マイク入力」で、初期値の「本体マイク」と「自動切り替え」を選べます。「自動切り替え」では、通話用の Bluetooth 接続（HFP/SCO）でマイク入力を確認できると、待ち受けとすべての会話でヘッドフォンを使います。「Hey Muse」の待ち受け中も再生音質が下がる場合があります。

切断時や入力が確認できないときは、本体マイクに戻って画面下部に通知します。録音中に切り替わった場合は、前後に録れた音声を一つの発話として扱います。切り替え中に拾えなかった声は復元できません。入力が無音で切り替えに失敗した場合も、間隔を延ばしながら再試行します。

アラームの鳴動中と試聴中は、本体からも音を出すために通話用の接続を解除し、本体マイクに戻します。終了後は元の設定に従います。

本体のミュートを検出すると、ヘッドフォンの入力も止めます。通常の Web チャットは録音中の音声を送らずに終了します。本体マイクの無音からミュートと判断した場合は、本体の入力が戻るまで切り替えません。**「本体のミュートが効かない場合があります」と表示されたら、ヘッドフォン側でもミュートしてください。** ヘッドフォン使用中は、本体のボタン操作を検出できないことがあります。

**Echo Show 8 第2世代の検証状況**　検証機の LineageOS 18.1 では HFP の有効化と音声経路の修正が必要です。修正後、Bose QuietComfort Ultra Headphones でマイク入力と通話用の再生が同時に動作しました。起動設定を追加すると、再起動のたびに OS が修正を適用します。

Android 11 では待受画面の自動表示を許可しなくても、再起動後にアラームを予約し直し、Muse への再接続を始めます。録音と「Hey Muse」の待ち受けは画面を開いてから始まります。自動表示に必要な権限は[設定手順と実機の記録](docs/bluetooth-microphone.md)を参照してください。

## Webチャットを使う

2つのアカウントを登録すると、待機画面の [キャラトーク](docs/fork.md#キャラトーク) から2人の Muse の対談を聞いたり、途中で声で参加したりできます。

ペアリング後、「設定」→「通話設定」で「Webチャット」を選ぶと、タップでも「Hey Muse」でも選んだスレッドで話せます。発話は音声メモとして Muse の履歴に残ります。返信は字幕で読めます。

Webチャットや「キャラトーク」で声も聞きたいときは、[この文を Muse に送ってください](docs/irodori-setup.md)。Muse がすでに音声を作れる場合、追加のスクリプトは不要です。通常の「音声」「映像」通話ではこの準備は不要です。

会話画面はアプリに同梱しています。[Webチャットの使い方とビルド手順](docs/web-chat.md)

## 構成

このリポジトリーでは Android アプリを開発します。サイト（echo-muse.dev）と開発ノートの記事は別のリポジトリーで管理しています。

Muse Gadget プロトコル（BLE Community Pairing v5、`Noise_XX_25519_AESGCM_SHA256` 多重化トランスポート、Device API、リアルタイム音声／動画通話、公式アバター同期、`sound.play` MP3 再生、MediaCodec H.264 デコーダー）および「Hey Muse」ウェイクワードエンジン（`libmuse_opus.so` / `libmuse_wakeword.so`、`arm64-v8a`・`armeabi-v7a` 両 ABI 同梱）は、JitPack 経由で [`muse-gadget-android`](https://github.com/nuitsjp/muse-gadget-android) の `media-rtc` / `wakeword` モジュールを利用します。

| パス | 役割 |
| --- | --- |
| `app/src/main/java/dev/hndr/echomuse/audio/` | Echo Muse 固有の 24kHz モノラル `AudioRecord` マイク入力（`AndroidMic24kCapture`）、24kHz PCM 合成チャイム（`EarconPlayer`：検知・接続完了・終了） |
| `app/src/main/java/dev/hndr/echomuse/service/` | 常駐 ForegroundService（`EchoMuseService`）、音声・映像通話（`CallCoordinator`）、終了通知の再送（`PendingEndCalls`）、接続先の管理（`LinkCoordinator`）、会話先の管理（`ChatController`）、音量・明るさ・メディア再生・表示カード・端末状態（`echomuse.health`）・会話先（`chat.*`）・`sound.play` のコマンド連携、`CommandPermissions`、`MediaControls`、ADB 制御用 `AdminCommandReceiver`（`android.permission.DUMP` 保護） |
| `app/src/main/java/dev/hndr/echomuse/ui/` | Echo Show 5（960×480）と Echo Show 8（1280×800）の画面に合わせた UI（四辺外周シグナルフレーム＋左右2カラム構成、焼き付き防止モーション、夜間減光モード） |
| `scripts/set-sdk-token.ps1` | PC から ADB 経由で SDK トークン（`mgst_...`）の登録と BLE ペアリング受付開始を行う補助スクリプト |
| `scripts/gpio-privacy-button.kl` | 本体上部マイクミュートボタン（`gpio-privacy-button` / `key 116`）が `Generic.kl` で `POWER`（画面消灯・ロック）に割り当てられるのを防ぎ、`WAKEUP` に分離するためのキーレイアウト定義（`/system/usr/keylayout/gpio-privacy-button.kl`） |

## Echo Muse に通信部品を導入する

今のプロジェクトをバックアップし、別フォルダーでビルドした公式の最新版を Echo Show に上書きインストールします。**カスタマイズは自動では引き継がれません。** 独自機能は、公式版の動作を確認してから STEP 2 でバックアップから戻します。

| 手順 | 対象 | 内容 | 依頼先 |
| --- | --- | --- | --- |
| [STEP 1](https://echo-muse.dev/notes/muse-gadget-android#step-1) | 通信部品を初めて使う方 | バックアップして公式版に入れ替える | コーディング AI |
| [STEP 2](https://echo-muse.dev/notes/muse-gadget-android#step-2) | カスタマイズがある方 | 独自機能を戻す | STEP 1 と同じコーディング AI |
| [STEP 3](https://echo-muse.dev/notes/muse-gadget-android#step-3) | 通知を希望する方 | 更新通知を登録する | [Muse](https://muse.ai/) |

各ステップのリンク先で依頼文をコピーできます。通信部品を導入済みで、通知だけ登録したい方は STEP 3 へ進んでください。

**STEP 1 で署名が異なる場合はアンインストールせず、以前と同じ署名でビルドしてください。** アンインストールするとペアリング情報が消え、コードのバックアップからは復元できません。

公式版で接続・通話・「Hey Muse」・効果音を確認したら、カスタマイズがある方は STEP 2 に進みます。戻した機能を実機で確認するまで、バックアップを保管してください。カスタマイズがない方は STEP 1 で導入完了です。

## ビルドとテスト

初めて Echo Show 5 を用意する場合は、[Echo Muse のはじめ方](https://echo-muse.dev/notes/getting-started) で端末の準備と USB デバッグの手順を確認してください。PC には JDK 21 と Android SDK（Android 35、Build Tools 36.0.0、Platform Tools）を用意し、`ANDROID_HOME` または `local.properties` の `sdk.dir` に SDK の場所を指定します。

このフォークのアプリ ID は `dev.hndr.echomuse`、表示名は「Echo Muse (hndr)」です。フォーク元のアプリと併存でき、ペアリングやアラームはアプリごとに管理されます。

本人用の Echo Show 5 と Echo Show 8 には、初期設定後に `./scripts/deploy.sh --serial <対象端末>` で上書きできます。本人用の端末には次のデバッグ APK をインストールしないでください。署名が異なります。

`app/build.gradle.kts` で JitPack 上の `com.github.nuitsjp.muse-gadget-android:media-rtc` および `wakeword`（`arm64-v8a` / `armeabi-v7a` 両 ABI 同梱）を参照しているため、Android NDK によるローカルネイティブビルドなしで単体テストと APK ビルドを実行できます。

Webチャットの画面を Debug 版に同梱するため、Node.js 22.13 以上を用意し、リポジトリのルートで次の順に実行してください。

```powershell
npm --prefix web ci --ignore-scripts
npm --prefix web run build
npm --prefix web test
.\gradlew.bat :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleRelease
adb install -r app\build\outputs\apk\debug\app-debug.apk
adb shell am start -n dev.hndr.echomuse/.ui.MainActivity
```

配布版の実機テストには署名済みの Debug APK を使います。既存のアプリと署名が違うと上書きできません。アンインストールするとペアリング情報も消えるため、以前と同じ署名でビルドできるか確認してください。

プロトコル実装やネイティブライブラリ（`libmuse_wakeword.so` / `libmuse_opus.so`）の更新・相互運用テストは [`nuitsjp/muse-gadget-android`](https://github.com/nuitsjp/muse-gadget-android) リポジトリー側で行います。開発者が Echo Show 5 の実機で動作を確認してから正式に公開します。

初めて SDK を導入するときは、[最新正式版](https://github.com/nuitsjp/muse-gadget-android/releases/latest)のタグを `app/build.gradle.kts` の `museGadgetSdkVersion` に設定します。導入済みの SDK を更新するときは、[SDK のリリース一覧](https://github.com/nuitsjp/muse-gadget-android/releases)で現在の版より新しい各版の「更新手順」を古い順に確認してください。

## 初回セットアップ（Muse アプリとのペアリング）

Windows の補助スクリプトは `PATH`、`C:\echo-unlock\platform-tools`、Android SDK の順に adb を探します。別の場所にある場合は `-AdbPath` で adb.exe のパスを指定できます。

1. [gadgets.muse.ai/settings/sdk-tokens](https://gadgets.muse.ai/settings/sdk-tokens) で SDK トークン（`mgst_...`、48文字）を発行します。
2. 対象の Echo Show を USB（または同一 LAN のワイヤレス ADB）で接続し、以下を実行してトークン登録と BLE ペアリング受付（10分間）を開始します（本体画面から直接入力することも可能です）。

```powershell
pwsh scripts/set-sdk-token.ps1 mgst_xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx -OpenPairing
```

3. スマートフォンの **Muse** アプリを開き、**Settings > Devices > Developer mode** で **Allow community devices** を有効にします。
4. **Settings > Devices > ＋ (Add Device)** から、対象の Echo Show の画面に表示されている **`MuseGadgetXXXXXX`** を選択し、案内される現在の Wi-Fi 接続を選んで完了します。

更新後に「保存した登録情報を読み込めません」と表示された場合は、画面の「再ペアリングを開始」を押し、手順4で登録し直してください。新しい登録が完了するまで以前の登録情報は残ります。Wi-Fi 候補が出ないときは、Echo Show の接続と画面のエラーを確認し、少し待ってから現在の接続を再検索してください。

ペアリング完了後は待機時計画面に移行し、**「Hey Muse」** と話しかけるか画面の **「タップして話す」** を押すだけでリアルタイム音声対話が始まります。

## 「Hey Muse」の感度を試す

「設定」→「通話設定」→「感度の調整」を開きます。Webチャットを選択中は「操作と待受」タブにあります。「声で呼び出す」がオンのときに使えます。

「テスト開始（3秒）」を押し、「Hey Muse」と一度話しかけます。調整画面を開いている間は起動語で発信せず、テスト音声は端末内で処理します。判定には瞬間のピークではなく、連続5回の推論の平均値を使います。しきい値を下げるほど小さな声を拾いやすくなり、誤検知も増えます。調整したら再テストし、「保存」で確定します。戻ると変更は破棄されます。

「声で呼び出す」をオフにすると、起動語で始まった発信や通話が終了します。タップで始めた通話は続きます。

## 音声・映像の会話先を選ぶ

「設定」→「通話設定」で「音声」か「映像」を選ぶと、共通の「音声・映像の会話先」が表示されます。アカウントごとに保存され、Webチャットのスレッド設定とは独立しています。

初めはメインチャットで話せます。話題を分けたくなったら、通話中に「リビングというサイドチャットを作って、次からそこで話したい」と頼みます。ID の取得や入力は不要です。

1. Muse に呼び名と切り替えの希望を伝えます。初回の送信を許可すると、新しいチャットに「このチャットを Echo Muse での会話に使います。」と送ります。作成を確認できなかった場合は選択を変えず、自動で再送もしません。
2. 今の通話はそのまま続きます。一度通話を終え、「Hey Muse」か画面のタップで次の通話を始めると、選んだ会話先につながります。音声・映像で共通です。それまでの会話はコピーされません。
3. 「今と次の会話先を教えて」「会話先を一覧にして」「次からメインに戻して」と頼めます。通話設定の **音声・映像の会話先** からも切り替えられます。画面で作るときは **＋ 新規作成** → 呼び名を入力 → **作成して切り替え** を選びます。

呼び名はこの端末で使う名前です。Muse 上のタイトルとは別に、1〜32文字で重複しない名前を付けてください。一覧にはメインと、この端末で現在のペアリング中に作った会話先が並びます。アプリを再起動しても選択は残ります。別のペアリングには引き継ぎません。

作成中に接続が切れたり、送信後に端末への保存に失敗したりした場合は、再接続後に会話先の一覧を確認してください。同じペアリング先の同じ VM で作成を確認できたチャットが一覧に戻ります。再接続だけでは初回メッセージを再送せず、元の会話先を維持します。復旧したチャットを使うには一覧から選んでください。

一覧に戻らない場合は、**＋ 新規作成** から同じ呼び名でもう一度作成できます。端末は前回の ID でチャットを探し、見つかればそのまま使います。Muse がチャットの未作成を返した場合（404）だけ、同じ ID で初回メッセージを送ります。通信エラーなどで確認できない間は送信しません。

### 音声で会話先を変更できないとき

「Hey Muse」と画面のタップは同じ無音タイマーを使います。起動語で呼び出したときも小さな声を拾えるように、SDK の独立した5秒の誤起動判定は使いません。発話や応答がない場合は接続後約7秒で終了します。

USB 接続した PC から直近48件の診断記録を確認できます。記録はアプリのメモリ内にあり、プロセスが終了すると消えます。時刻は UTC です。

```powershell
adb shell dumpsys activity service dev.hndr.echomuse/.service.EchoMuseService
```

操作中に見る場合は `adb logcat -T 1 -s EchoMuseChat:I` を実行し、Ctrl+C で停止します。

- `call wake` は起動語、`call manual` はタップや管理用の発信です。`call idle_timeout` は無音タイマー、`call remote_stop` は Muse 側の停止指示を表します。
- `control registered` は制御接続の登録完了です。会話先と音量操作では `received` が要求の受信、`started` が引数検査後の実行開始、`ok` が端末側の処理成功です。`started` の前に `invalid_params` が出た場合は SDK が引数を拒否しています。`chat.create confirmation_required` は初回送信への承諾が指定されていないため、作成を見送ったことを示します。
- この診断には会話内容、呼び名、ID、認証情報、操作の引数を記録しません。設定画面からの会話先変更は音声操作の記録に含めません。

### 管理用に1回だけ指定する

既存のチャットの ID を直接指定して発信するには、下の `SIDE_CHAT_ID` を置き換えてください。音声と映像の切り替えはアプリの設定に従います。

```powershell
adb shell am broadcast -n dev.hndr.echomuse/.service.AdminCommandReceiver -a dev.hndr.echomuse.ACTION_START_CALL --es thread_id SIDE_CHAT_ID
```

- 指定は1回限りです。次の通話に引き継ぎません。空文字を指定した場合は発信しません。管理操作には既存の `android.permission.DUMP` が必要です。
- 開始要求を送った後は準備応答がなくても発信をやり直しません。終了を確認できない場合は起動語の待機を一時停止し、同じペアリングと VM で終了通知だけを再送します。一時的な失敗は10分以内の再接続時に再試行します。終了確認の応答、送信先からの拒否（4xx）、または10分の期限切れで再送待ちがなくなると、自動で待機に戻ります。先に Muse で通話の終了を確認できた場合は、待機画面の「通話終了を確認」→「待機を再開」からも戻れます。
- 動作確認では、対象チャットで質問してから発信し、通話後に同じチャットで追質問します。メインや別のチャットへ内容が混入していないことも確認してください。発信操作の成功は開始の受付を表します。接続と会話先の確認は実機で行います。

## 音量・明るさ・音楽アプリの操作

Echo Muse を画面に表示した状態で依頼します。最初の利用時に Android の設定が開いたら、必要な権限を確認して Echo Muse への許可を選び、「戻る」で **2分以内** にアプリへ戻ってください。保留した操作を一度だけ実行し、結果を画面に表示します。許可せずに戻ると操作は取り消されます。

| 依頼の例 | 必要な設定 |
| --- | --- |
| 「音量を30%にして」 | 追加の許可は不要です。 |
| 「画面の明るさを40%にして」 | 「システム設定の変更」を許可します。端末全体の明るさが手動設定になります。 |
| 「音楽を止めて」「次の曲にして」「今の曲は何？」 | 「通知へのアクセス」を許可します。再生セッションのある音楽アプリが必要です。Echo Muse は通知本文を読み取ったり送信したりしません。 |

設定から戻った後の結果は端末に表示されます。詳しくは [権限の確認と Gadget SDK の調査結果](docs/muse-protocol-scope.md#permissions-required-for-actions-and-responses-to-muse) を参照してください。

## Muse が休止したとき

「Muse は休止中です」と表示されたら、スマートフォンか PC で [muse.ai](https://muse.ai/) を開き、ペアリングに使ったアカウントでログインしてください。VM が復帰すると Echo Muse が自動で再接続します。

再接続すると案内が消え、そのまま待受画面に戻ります。ガジェット単独で復帰できない現象は [Muse Gadget SDK の Issue #701](https://github.com/meta/muse-gadget-sdk/issues/701) でも報告されています。

## 電波法・運用上の注意

- LineageOS 導入時に `/system/vendor/build.prop` へ `ro.boot.wificountrycode=JP` を設定し、`Wifi Country Code = JP` で動作させています。
- 5GHz 帯の屋外・親機制限を避けるため、端末の Wi-Fi テザリング（SoftAP）機能は使用しないでください。

## ライセンス

本リポジトリーのコードは [MIT License](LICENSE) の下で公開されています。[`muse-gadget-android`](https://github.com/nuitsjp/muse-gadget-android) 経由で組み込まれるネイティブライブラリおよび依存ライブラリの著作権表示・ライセンス条件については [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) を参照してください。
