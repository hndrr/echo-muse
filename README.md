# echo-muse

[Echo Muse](https://echo-muse.dev/) · [開発ノート・AI 用プロンプト](https://echo-muse.dev/notes) · [RSS](https://echo-muse.dev/rss.xml) · [更新情報（JSON・プロンプトなし）](https://echo-muse.dev/updates.json)

Amazon Echo Show 5（第2世代 / `C76N8S` / コードネーム `cronos`、LineageOS 18.1）上で Meta の [muse-gadget-sdk](https://github.com/meta/muse-gadget-sdk) プロトコルおよび「Hey Muse」ウェイクワードエンジンをネイティブ動作させ、Alexa のようにハンズフリー音声対話とリアルタイム字幕・公式アバター表示を行う Android スマートディスプレイ実装です。

## 構成

このリポジトリーでは Android アプリを開発します。サイト（echo-muse.dev）と開発ノートの記事は別のリポジトリーで管理しています。

Muse Gadget プロトコル（BLE Community Pairing v5、`Noise_XX_25519_AESGCM_SHA256` 多重化トランスポート、Device API、リアルタイム音声／動画通話、公式アバター同期、`sound.play` MP3 再生、MediaCodec H.264 デコーダー）および「Hey Muse」ウェイクワードエンジン（`libmuse_opus.so` / `libmuse_wakeword.so`、`arm64-v8a`・`armeabi-v7a` 両 ABI 同梱）は、JitPack 経由で [`muse-gadget-android`](https://github.com/nuitsjp/muse-gadget-android) の `media-rtc` / `wakeword` モジュールを利用します。

| パス | 役割 |
| --- | --- |
| `app/src/main/java/jp/nuits/echomuse/audio/` | Echo Muse 固有の 24kHz モノラル `AudioRecord` マイク入力（`AndroidMic24kCapture`）、24kHz PCM 合成チャイム（`EarconPlayer`：検知・接続完了・終了） |
| `app/src/main/java/jp/nuits/echomuse/service/` | 常駐 ForegroundService（`EchoMuseService`）、音量・明るさ・メディア再生・表示カード・端末状態（`echomuse.health`）・`sound.play` のコマンド連携、`CommandPermissions`、`MediaControls`、ADB 制御用 `AdminCommandReceiver`（`android.permission.DUMP` 保護） |
| `app/src/main/java/jp/nuits/echomuse/ui/` | Echo Show 5 の 960×480 横長タッチ画面向け UI（四辺外周シグナルフレーム＋左右2カラム構成、焼き付き防止モーション、夜間減光モード） |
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

Codex Cloud ではリポジトリのルートで `scripts/cloud-android/echo-uml smoke` を実行すると、Android 11 仮想端末の準備からアプリの起動確認・画面保存・停止までをまとめて行えます。[必要な環境と手動操作の手順](scripts/cloud-android/README.md)を参照してください。

`app/build.gradle.kts` で JitPack 上の `com.github.nuitsjp.muse-gadget-android:media-rtc` および `wakeword`（`arm64-v8a` / `armeabi-v7a` 両 ABI 同梱）を参照しているため、Android NDK によるローカルネイティブビルドなしで単体テストと APK ビルドを実行できます。

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleRelease
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

配布版の実機テストには署名済みの Debug APK を使います。既存のアプリと署名が違うと上書きできません。アンインストールするとペアリング情報も消えるため、以前と同じ署名でビルドできるか確認してください。

プロトコル実装やネイティブライブラリ（`libmuse_wakeword.so` / `libmuse_opus.so`）の更新・相互運用テストは [`nuitsjp/muse-gadget-android`](https://github.com/nuitsjp/muse-gadget-android) リポジトリー側で行います。開発者が Echo Show 5 の実機で動作を確認してから正式に公開します。

初めて SDK を導入するときは、[最新正式版](https://github.com/nuitsjp/muse-gadget-android/releases/latest)のタグを `app/build.gradle.kts` の `museGadgetSdkVersion` に設定します。導入済みの SDK を更新するときは、[SDK のリリース一覧](https://github.com/nuitsjp/muse-gadget-android/releases)で現在の版より新しい各版の「更新手順」を古い順に確認してください。

## 初回セットアップ（Muse アプリとのペアリング）

1. [gadgets.muse.ai/settings/sdk-tokens](https://gadgets.muse.ai/settings/sdk-tokens) で SDK トークン（`mgst_...`、48文字）を発行します。
2. Echo Show 5 を USB（または同一 LAN のワイヤレス ADB）で接続し、以下を実行してトークン登録と BLE ペアリング受付（10分間）を開始します（本体画面から直接入力することも可能です）。

```powershell
pwsh scripts/set-sdk-token.ps1 mgst_xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx -OpenPairing
```

3. スマートフォンの **Muse** アプリを開き、**Settings > Devices > Developer mode** で **Allow community devices** を有効にします。
4. **Settings > Devices > ＋ (Add Device)** から、Echo Show 5 の画面に表示されている **`MuseGadgetXXXXXX`** を選択し、案内される現在の Wi-Fi 接続を選んで完了します。

ペアリング完了後は待機時計画面に移行し、**「Hey Muse」** と話しかけるか画面の **「タップして話す」** を押すだけでリアルタイム音声対話が始まります。

## 1台で複数の Muse アカウントを使う

待機画面のキャラ名、または **設定 → アカウント** から **＋ アカウントを追加** を押します。スマートフォンの Muse アプリで追加先のアカウントに切り替え、初回と同じ手順で新しく表示されたデバイスを登録します。Bluetooth の受付開始時に空きがないと表示された場合は、Echo Show の Quick Share の公開を一時的にオフにし、登録後に元の設定へ戻してください。

**切り替える** を押すと、そのアカウントだけに接続します。再起動後も最後に接続できたアカウントを使います。アカウントごとに異なるデバイス ID が割り当てられます。端末を操作できる人は登録済みのアカウントを選べるため、共有する前に利用者間で確認してください。

## 本体のアラーム

待機画面の目覚ましアイコン、または **設定 → アラーム** で追加・編集・削除できます。音声で「Hey Muse、平日の朝7時にアラームをセットして」と頼んだ予定も同じ一覧に並びます。アラームは全アカウントで共有します。

- **編集** で時刻と繰り返し（1回だけ、毎日、曜日指定）を変更できます。**アラーム音** で試聴・選択し、**保存** を押します。
- アラーム一覧・音の選択画面・鳴動中は、音量スライダーや「−」「＋」、本体の音量ボタンで音量を調整できます。初期値は50%です。試聴と実際のアラームで音量を共有します。Android のアラーム音量も再生音の大きさに影響します。
- **一時停止** を押すか「Hey Muse、あと5分」と話すと5分後に再度鳴ります。
- 停止するには、白い矢印を右端までスライドするか「Hey Muse、アラームを止めて」と話します。繰り返しの予定は残ります。
- アラームは鳴り始めてから10分で自動停止します。Muse と通話している間はアラーム音を小さく保ち、通話終了後に通常の鳴らし方に戻ります。
- 停電などで予約時刻を過ぎた場合、遅れが10分未満なら復帰時に鳴ります。10分以上過ぎた分は見送り、繰り返しの予定は次回に進みます。一時停止後の再開にも同じ条件が適用されます。
- 登録済みの予定は本体の時計で動きます。ネット接続がないときやマイクがオフのときも画面から操作できます。音声操作には Muse との接続が必要です。

## 待機画面の天気

時計の下に現在の気温（°C）、最高気温（↑）、最低気温（↓）を表示します。気温をタップすると、今日から5日分の予報と降水確率を確認できます。**地域を変更** から日本国内の都市を選択するか、市区町村名・ローマ字で検索できます。**現在地を使う** で自動取得に戻ります。地域は端末で共有します。

待機画面では約15分ごとに更新します。初回の取得中は「--°C」、再起動時は当日かつ3時間以内の予報があれば前回値を表示します。位置情報が使えない場合は気温欄をタップして地域を選んでください。

現在地は緯度・経度を0.05度単位に丸めて予報の取得に使います。本体には予報と手動で選んだ地域を保存します。検索時は入力した地名を送信します。天気は [Open-Meteo](https://open-meteo.com/) の[予報データ](https://open-meteo.com/en/docs)を日本時間で表示し、地名検索には [Open-Meteo / GeoNames](https://open-meteo.com/en/docs/geocoding-api) を使用します。[利用条件](https://open-meteo.com/en/terms)もご確認ください。

## 待機画面のカレンダー

時計の下の **日付** をタップすると、左に月間カレンダー、右に今日の予定を表示します。左右の矢印で月を移動し、日付を選ぶとその日の予定に切り替わります。**今日** で当日に戻り、予定を読み直します。

月間カレンダーは権限なしで使えます。**予定を表示** を押して読み取りを許可すると、Android 本体に同期済みで表示対象のカレンダーから予定を読み込みます。予定のある日には点がつきます。端末上でのアカウント設定と同期は別途必要です。

端末のロックを解除すると、どの Muse アカウントからも予定を見られます。ロック中は予定を読み込まず、予定のある日を示す点も非表示にします。待機画面には予定名を表示しません。Echo Muse は予定を編集せず、予定の内容をアプリ内に保存したり Muse に送信したりしません。読み取りは Android のアプリ権限からオフにできます。

## 音量・明るさ・音楽アプリの操作

Echo Muse を画面に表示した状態で依頼します。最初の利用時に Android の設定が開いたら、必要な権限を確認して Echo Muse への許可を選び、「戻る」で **2分以内** にアプリへ戻ってください。保留した操作を一度だけ実行し、結果を画面に表示します。許可せずに戻ると操作は取り消されます。

| 依頼の例 | 必要な設定 |
| --- | --- |
| 「音量を30%にして」 | 追加の許可は不要です。 |
| 「画面の明るさを40%にして」 | 「システム設定の変更」を許可します。端末全体の明るさが手動設定になります。 |
| 「音楽を止めて」「次の曲にして」「今の曲は何？」 | 「通知へのアクセス」を許可します。再生セッションのある音楽アプリが必要です。Echo Muse は通知本文を読み取ったり送信したりしません。 |

設定から戻った後の結果は端末に表示されます。詳しくは [権限の確認と Gadget SDK の調査結果](docs/muse-protocol-scope.md#操作に必要な権限と-muse-への応答) を参照してください。

## Muse が休止したとき

「Muse は休止中です」と表示されたら、スマートフォンか PC で [muse.ai](https://muse.ai/) を開き、ペアリングに使ったアカウントでログインしてください。VM が復帰すると Echo Muse が自動で再接続します。

再接続すると案内が消え、そのまま待受画面に戻ります。ガジェット単独で復帰できない現象は [Muse Gadget SDK の Issue #701](https://github.com/meta/muse-gadget-sdk/issues/701) でも報告されています。

## 電波法・運用上の注意

- LineageOS 導入時に `/system/vendor/build.prop` へ `ro.boot.wificountrycode=JP` を設定し、`Wifi Country Code = JP` で動作させています。
- 5GHz 帯の屋外・親機制限を避けるため、端末の Wi-Fi テザリング（SoftAP）機能は使用しないでください。

## ライセンス

本リポジトリーのコードは [MIT License](LICENSE) の下で公開されています。[`muse-gadget-android`](https://github.com/nuitsjp/muse-gadget-android) 経由で組み込まれるネイティブライブラリおよび依存ライブラリの著作権表示・ライセンス条件については [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) を参照してください。
