# Echo Show 8 の Bluetooth 音声検証

Echo Show 8 第2世代（`athena`、1280×800、Android 11、`18.1-20261226-UNOFFICIAL-athena`）と Bose QC Ultra Headphones で検証した。**OS の修正後、ヘッドフォンのマイクから Echo Muse に音声信号が届き、アプリの確認音も同時に通話用の出力経路を通った。** 実際の話し声の聞き取りや再生音質は別途確認する。

Echo Show 5 第2世代（`cronos`、960×480）も同じアプリを使う。小さい画面での表示は仮想端末で確認した。以下の実機結果は Show 8 のみに当てはまる。

## 起動時に自動適用する

対象は上記の実機と同じ音声 HAL・システム設定を持つ Show 8。アプリの更新だけでは OS の経路は変わらない。対象端末で root ADB を利用できること、Echo Muse が待機中であることを確認する。設定の追加と解除は次回の端末起動時に反映される。作業中のデータは先に保存する。

```sh
adb devices -l
# 一覧で athena と確認した端末のシリアルを指定する
serial="対象端末のシリアル"
adb -s "$serial" root
adb -s "$serial" wait-for-device
python3 scripts/athena_hfp.py --serial "$serial" status
python3 scripts/athena_hfp.py --serial "$serial" install
adb -s "$serial" reboot
```

起動したら Bose を接続し、「設定」→「Bluetooth 音声」で「自動切り替え」を選ぶ。初期値は「本体マイク」。音楽用の接続しか使えない場合は「機器の設定」の「電話」も確認する。

### 再起動後の自動起動

この Show 8 では Android の「設定」→「アプリと通知」→「特別なアプリアクセス」→「他のアプリの上に重ねて表示」で Echo Muse を許可すると、起動時に待受画面を自動で開ける。この権限はほかのアプリの上に表示することも許可する。手動で起動する場合はオフにできる。上記の `install` はアプリの権限を変更しない。

Android 11 では通常のマイク権限があっても、端末の起動通知から直接サービスを開始すると録音が拒否された。以前は録音初期化の失敗に伴って、約1.7秒おきに通話接続の要求と解除を繰り返していた。現在は待受画面からサービスを開始し、録音開始を確認してから SCO を要求する。

### 起動設定のしくみと解除

`install` は機種、Android のバージョン、vendor のビルド、ファイルの SHA-256 と録音・再生デバイスを確認する。検証したシステム構成で、元から verity が無効の場合に限って使える。検証設定やブートローダーは変更しない。インストール中だけシステム領域を書き込み可能にし、次の3ファイルを追加して読み取り専用に戻す。音声ライブラリは対象端末上のものから生成する。

| 追加ファイル | 役割 |
| --- | --- |
| `/system/etc/echo-muse-athena-hfp.so` | 検証済みの I2S 音声経路を使う HAL のコピー |
| `/system/etc/sysconfig/echo-muse-athena-hfp.xml` | Bluetooth の HeadsetService を有効化 |
| `/system/etc/init/echo-muse-athena-hfp.rc` | `post-fs` の段階で機種と vendor のビルドが一致する場合に HAL のコピーを元のパスへ bind mount |

ペアリング、Bluetooth の送受信設定、元の vendor ファイルには手を加えない。起動時に PC や ADB は不要。OS 更新で追加ファイルが消えることがある。更新後は機種・ビルドと音声経路を再確認する。

- 適用状況は通常の ADB で `python3 scripts/athena_hfp.py --serial "$serial" status` を実行して確認する。「起動設定 あり」と「起動時の音声経路 適用中」が表示される。マイク入力の有無はアプリで確認する。
- 「起動設定 旧版」と表示されたら、待受画面で上記の `install` を再実行し、端末を再起動する。旧版のハッシュと一致する場合だけ、以前追加した HAL のコピーを更新する。元の vendor ファイルと Bluetooth のペアリングはそのまま残る。
- 解除するときは root ADB で `python3 scripts/athena_hfp.py --serial "$serial" uninstall` を実行し、端末を再起動する。内容が一致する追加ファイルだけを削除する。自動起動も止める場合は Echo Muse の「他のアプリの上に重ねて表示」をオフにする。
- 起動設定を入れる前に一時的に試したい場合は `install` の代わりに `apply` を使う。Android のサービスが再起動する。RAM 上の修正は `restore` または端末再起動で解除できる。

## 再生と設定画面

この Show 8 には EchoParts のモード選択画面がない。受信モードでは Bose に「電話」で接続できても、アプリの通話音を送る A2DP の送信機能が無効だった。所有者の許可を得て ADB で `bluetooth_disabled_profiles` の値を `4` から `6144` に変更し、Bluetooth をオフ、オンの順に切り替えて Bose を再接続した。送信は有効、スマートフォンなどからの受信は無効になった。この変更は再起動後も残る。元に戻す場合はこの端末の変更前の値に復元し、Bluetooth を再起動する。ほかの端末では無効化されているプロファイルの組み合わせが異なる場合がある。

- 「機器の設定」で Bose の「電話」「メディアの音声」がある詳細画面、「接続先を選ぶ」で接続先一覧、「音の設定」で Android の音設定が開いた。戻るとテスト画面に復帰した。
- 「通話音テスト」は SDK と同じ `USAGE_ASSISTANT`、「Webチャット音」は `USAGE_MEDIA` を使用する。本体マイク利用時は、どちらも `CONTENT_TYPE_SPEECH` で再生中の `AudioTrack.routedDevice` が Bose の `TYPE_BLUETOOTH_A2DP` を示した。ヘッドフォンでの聞こえ方と実通話は別途確認が必要。

### ページ切り替え時の操作音

ヘッドフォンマイク使用中に待受画面から設定を開くと、Android のタップ音で通話用の再生デバイスが起動し、約3秒後に停止していた。そこで、SCO の接続中とヘッドフォンマイクの使用中は Echo Muse の画面内のタップ音を抑える。本体マイクに戻ったら元の状態に戻す。Android 全体のタップ音設定やメディア音量は変更しない。

修正後は Android のタップ音をオンにしたまま、待受画面、設定、Bluetooth 音声、通話設定でタブの切り替えと戻る操作を含む10回のタップを試した。`dumpsys audio` でシステムの操作音の再生開始は0回。各操作直後に録音用の `pcmC0D33c` は稼働し、再生用の `pcmC0D32p` は閉じたままだった。

## 修正前の調査

- 既定の `profile_supported_hs_hfp` は無効。`HeadsetService` のコンポーネントは存在した。音楽の送信と受信を切り替える A2DP 設定は通話用の HFP とは独立している。
- 最初の調査では、既存のシステム設定に通話用サービスの有効化を加えたファイルを RAM 上に用意し、元のファイルの上に一時マウントした。Android のサービスを再起動すると HFP が起動した。この一時設定は端末の再起動で消える。Echo Muse 自体は OS の設定を変更しない。
- SCO が接続し、録音中の `AudioRecord.routedDevice` は `TYPE_BLUETOOTH_SCO` になった。音声ドライバーでは `BTCVSD_Capture` が 16 kHz、モノラルで稼働した。送受信を同時に開いた試験でも23秒間、計575フレームの全サンプルがゼロだった。音声は保存していない。
- 別の録音テストで `MODE_IN_COMMUNICATION` にし、`VOICE_COMMUNICATION` を 8 / 16 kHz、`MIC` を 8 kHz、`VOICE_RECOGNITION` を 16 kHz で試した。全条件で入力先は SCO になり、合計146,876サンプルすべてがゼロだった。送信モードへの変更後もアプリの「マイクテスト」で同じ無音を検出し、本体マイクと A2DP 再生に戻った。
- `AudioALSACaptureDataProviderBTCVSD` が `mBTIrqReceived = 0` を繰り返し、`/proc/interrupts` の `BTCVSD_ISR_Handle` は増えなかった。実機の Bluetooth チップは SDIO 接続の MT7663。[MT7663 側の音声設定](https://github.com/jxlarrea/android_kernel_amazon_mt8183/blob/51ff70e90e7331e953bcb56fac3f495212a4c836/drivers/amazon/bt_mt76x3/btmtk_sdio.c#L3219-L3252)と [BTCVSD が割り込みで受け取る経路](https://github.com/jxlarrea/android_kernel_amazon_mt8183/blob/51ff70e90e7331e953bcb56fac3f495212a4c836/sound/soc/mediatek/common_int/mtk-soc-pcm-btcvsd.c#L355-L421)を調べた。SCO を HCI で受ける試験では接続に成功しても受信パケットはゼロ、カーネルの `VOIP_Call_BT_Capture` は読み取り時に I/O エラーになった。検証用の Bluetooth ドライバーは元に戻した。
- アプリで自動切り替えを選択後、約3.87秒で入力経路が変わった。初回の音声が約2秒間すべてデジタルゼロだったため要求を解除し、約0.17秒後に本体入力に復帰した。これは一回の測定結果で、発話が欠ける長さの測定値ではない。

## 修正内容と結果

1. 端末の `WCNChipController` は `libbluetooth_mtk_pure.so` を vendor と system から読み込もうとして両方とも失敗し、内蔵チップ用の BTCVSD を選んでいた。[athena のピン設定](https://github.com/jxlarrea/android_kernel_amazon_mt8183/blob/51ff70e90e7331e953bcb56fac3f495212a4c836/arch/arm64/boot/dts/mediatek/athena.dtsi#L683-L698)と [I2S 入力ドライバー](https://github.com/jxlarrea/android_kernel_amazon_mt8183/blob/51ff70e90e7331e953bcb56fac3f495212a4c836/sound/soc/mediatek/common_int/mtk-soc-pcm-i2s0-vul2-capture.c#L182-L237)から、入力は I2S0、出力は I2S3 を試した。
2. `pcmC0D33c` を 16 kHz で直接測定すると、Bose の SCO 接続中には振幅が変化した。SCO 切断後はほぼ ±1 の固定値になった。アプリはこの待機値やコーデック初期値だけで入力成功と判定しない。
3. 音声 HAL の一時コピーで、Bluetooth 設定が見つからないときに 16 kHz の BTSCO 経路を選び、録音先を `I2S0VUL2_Capture`、再生先を `I2S3DL3_PLayback` に指定した。端末から取り出したライブラリはリポジトリに含めない。
4. Android 11 では SCO 接続中に A2DP が停止するため、Echo Muse が SCO を要求する間だけ `MODE_IN_COMMUNICATION` にする。実機で通話音・Web チャット音の再生中に `pcmC0D33c` と `pcmC0D32p` が同時に稼働し、本体の `pcmC0D17c` は閉じていた。両方の再生先が `TYPE_BLUETOOTH_SCO` になった。
5. Bluetooth をオフにして本体マイクへの復帰を確認した。オンにすると Bose に再接続し、接続要求から約4秒後にヘッドフォンマイクへ戻った。再接続後のマイクテストも成功した。
6. 起動設定を追加して実機を再起動した。元の `lineage-sysconfig.xml` のハッシュは変更前と一致し、システム領域は読み取り専用、音声経路は適用中だった。アプリの起動順を修正した後、再度再起動し、待受画面が自動で開くことを確認した。SCO を要求してから約4.4秒で Bose の入力が有効になった。マイクテストに成功し、通話音テスト中も録音と再生が同時に動作した。

検証対象は Bose で交渉された mSBC（16 kHz）。8 kHz 専用ヘッドセットへの対応、物理ミュート、実通話の聞き取りは未確認。Muse が休止中でも端末内でマイクと出力先の確認はできる。音声での呼びかけや実通話には Muse の復帰が必要。

### Bose で Muse の返答が割れる場合

初期の I2S 設定ではマイクが16ビット、再生が32ビットで、再生側は512フレームずつ処理していた。Bose で Web チャットの返答を聞くと激しく音が割れた。検証した Show 8 では Bluetooth のクロック端子が I2S0 につながっている。そこで再生も16ビットにそろえ、16 kHz のステレオ出力を64フレーム（4ミリ秒）ずつ、8区間に分けて処理するようにした。変更したのは通話用の再生経路だけで、端末の音量は変更していない。

同じ無音データを約4秒間流したところ、Android の FastMixer が記録した `underruns` の増分は、変更前は62回、16ビット・256フレームでは61回、16ビット・64フレームでは0回だった。最後の条件でも `overruns` は残った。この計測に加えて、利用者が Bose で実際に Muse の返答を聞き、音割れがなくなったことを確認した。

## 再確認の手順

1. 「設定」→「Bluetooth 音声」を開く。初回セットアップの「Bluetooth 音声」からも開ける。音量メーターの確認に Muse アカウントは不要。
2. 「機器の設定」で「メディアの音声」と「電話」を確認する。「通話音テスト」「Webチャット音」を順に押し、画面下に表示される出力先と実際に音が聞こえる機器を照合する。
3. 「本体マイク」で入力があり、SCO を要求していないことを確認する。「マイクテスト」を押し、ヘッドフォンに話しかける。テスト後に元の設定に戻ることを確認する。「自動切り替え」でも本体から離れて話し、表示、入力メーター、実際の入力経路を照合する。試験中の状態は `adb -s <対象端末> logcat -s EchoMic:I` で確認できる。
4. 入力が一度も確認できないときは、本体へ戻ることと通知が一度だけ表示されることを確認する。確認後に静かになっただけでは、本体に切り替えない。
5. 入力できる端末では「Hey Muse」、音声・映像通話、Web チャット、キャラトーク、同居モード、伝言、録音テストを試す。発話の途中で切断して、切り替え前後の音声が同じ発話に一度ずつ含まれることを確認する。再接続後の入力と再生先、音質も確認する。
6. 本体のミュートボタンを押し、ランプ、Android のミュート状態、録音停止を照合する。再接続してもミュートが維持され、解除後に中断前の録音が送信されないことを確認する。
