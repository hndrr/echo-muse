# Webチャットで Muse の返信を音声で聞く

**字幕だけで会話する場合は設定不要です。** Echo Show から送った音声メモは、選んだチャットの履歴に残ります。

音声付きの返信を使う場合は、最初に一度だけ Muse に設定を頼みます。以下の手順には、合成前に字幕を出し、最初の WAV が完成したらチャットの返信を待たずに再生するための通知も含まれます。通常の音声通話と映像通話には影響しません。

## 1. Muse に準備を頼む

ペアリングしたアカウントで、次の枠の中をまとめて Muse に送ります。端末 ID は Muse が確認します。VM のシェルを自分で開く必要はありません。依頼は履歴に残り、初回は必要に応じて VM に irodori-cpu と日本語モデル（約 1.65 GB）が入ります。

```text
Echo Show の Webチャットで、合成前に字幕を出し、音声ができたらすぐ聞けるようにしたいです。メインとサイドの両方が対象です。

ペアリング済みの Echo Show の device_id を確認し、対象が曖昧なら私に聞いてください。
すでに同じ端末で字幕と WAV の先行通知が動いていれば変更は不要です。独自の音声合成や常駐処理があれば、置き換えずに違いを教えてください。

新規導入の場合は、次の DEVICE_ID の値に確認した端末 ID を入れ、VM で実行してください。
既存のモデルと声を使う場合は setup に --model モデル名 --voice 声ファイルの絶対パス を追加します。

set -eu
DEVICE_ID=''
: "${DEVICE_ID:?Echo Show の端末 ID が必要です}"
umask 077
mkdir -p "$HOME/.local/share/echo-muse"
cd "$HOME/.local/share/echo-muse"
tmp=$(mktemp ./voice.XXXXXXXX)
trap 'rm -f "$tmp"' EXIT
curl -fsSL 'https://raw.githubusercontent.com/hndrr/echo-muse/97055a0fbc276b32b27070c8269fe17b4fc6341d/scripts/echo_voice_ready.py' -o "$tmp"
echo "ab3c9cd152f1bd1e13ce8036866fa1add0af1a29042befd3248ee4703478fb7f  $tmp" | sha256sum -c -
if [ -e echo_voice_ready.py ]; then
  cmp "$tmp" echo_voice_ready.py
else
  mv "$tmp" echo_voice_ready.py
fi
python3 -I echo_voice_ready.py setup --device-id "$DEVICE_ID"
python3 -I echo_voice_ready.py rules

最後の rules の出力を、メインと新規サイドチャットの両方が参照する手順に一度だけ記録してください。
設定後は、モデルと ~/irodori/echo-voice-ready.json の version 2 を確認し、未完了の作業があれば教えてください。
```

[導入するスクリプト](../scripts/echo_voice_ready.py) は対象端末を1台だけ登録します。既存の端末、モデル、声と設定が異なる場合は上書きを止めます。声の指定がない場合はモデルに任せます。

以前の版を導入済みの場合、上の手順は既存のスクリプトとの違いを見つけて止まります。[導入済みのスクリプトを更新する](#導入済みのスクリプトを更新する)手順を使ってください。

**すでに独自の合成処理がある場合**は、上の新規導入と併用せず、以下を Muse に送ります。

```text
今の声、モデル、常駐処理を維持したまま、Echo Show の返信に字幕と最初の WAV の先行通知を追加したいです。
既存スクリプトのバックアップを取り、次の Python モジュールの関数を合成処理から直接呼ぶ形でお願いします。
https://raw.githubusercontent.com/hndrr/echo-muse/97055a0fbc276b32b27070c8269fe17b4fc6341d/scripts/echo_voice_ready.py
SHA-256 は ab3c9cd152f1bd1e13ce8036866fa1add0af1a29042befd3248ee4703478fb7f です。

- 初回の発話前に ~/irodori/echo-voice-ready.json がなければ {"version":2} で初期化。既存の別方式の通知があれば変更前に相談。directory は ~/irodori/ の絶対パス。
- メインとサイドの両方で、対象端末の今回の発話タグを parse_tag に渡す。device_id と utterance_time は戻り値を使い、推測や現在時刻での補完は禁止。
- 返信本文を .txt に保存した直後、合成前に publish_caption(directory, device_id, utterance_time, text) を呼ぶ。
- 最初の WAV を閉じた直後、後処理より前に publish_timed(directory, device_id, utterance_time, file) を呼ぶ。file はパスを含まないファイル名（reply_voice123.wav など）。毎回一意の半角英数字・ハイフン・アンダースコア1〜160文字に .wav を付け、1ファイルは60秒以内かつ6 MiB以内、1返信につき最大8ファイル。
- タグが不明なときや通知に失敗したときも、通常の合成と返信は継続。最後の返信には本文と [voice](sandbox://irodori/reply_voice123.wav) 形式の実際のリンクを再生順に残す。
- 新規サイドチャットでも同じ手順を参照できるよう記録し、変更点と確認結果を教えてください。
```

## 2. Echo Show で確かめる

1. 「設定」→「通話設定」で通話モードを「Webチャット」にします。初回は音声メモが履歴に残ることを確認して「使う」を押します。
2. 「チャット設定」で使いたいスレッドを選び、設定を閉じます。
3. タップか「Hey Muse」で会話を開き、聞き取り中に「こんにちは」と話します。実際のチャットに投稿されます。「録音テスト」は端末内で音声を破棄するため、VM の確認には使えません。
4. 返信が表示され、その内容が一度だけ再生されて、聞き取りに戻れば完了です。「毎回新規」のサイドチャットを使う場合は、閉じてもう一度開いたときも確認します。

## 声が出ないとき

| Echo Show の表示 | 確認すること |
| --- | --- |
| 「VM から音声リンクが届きませんでした。」 | 文字の返信は読めます。音声の到着を少し待って、自動で聞き取りに戻ります。Muse に今回の WAV が完成し、同じスレッドの返信にリンクを付けたか確認します。 |
| 「VM の音声を再生できませんでした。」 | リンク先の WAV が残っているか、パス、ファイル形式、サイズを確認します。再生できなくても聞き取りに戻ります。 |
| 「返信を取得できませんでした。送信済みの可能性があります。」 | 選んだチャットの履歴と接続状態を確認します。重複を避けるため、送信済みの発話は送り直さず「聞き取り再開」を押します。 |
| 「話しています」と出ても聞こえない | 「Bluetooth 音声」で出力先とメディア音量を確認します。 |

会話画面の「VM の irodori」は再生方法の表示です。インストールの有無は判定しません。途中の一言や先行音声が届いても、返信処理が続く間は最長120秒まで待ちます。処理が完了して音声がない場合は、追加の通知が途切れて約3秒で聞き取りに戻ります。完了通知がなく文字だけ届いた場合は、処理中の表示がなく更新が15秒途切れた時点で待機を終えます。

## Muse が VM 内で行う処理（参考）

音声が出ないときに、Muse に確認を頼むための補足です。

1. **音声合成の準備**　既存の環境と声を優先します。未導入の場合は、Muse が [irodori-cpu の導入手順](https://github.com/nyosegawa/irodori-cpu#muse-で使う) に沿って本体と日本語のモデルを用意します。
2. **返信ごとの音声生成**　Muse が返信本文を読み上げ用に取り出し、リンクや URL を除いて WAV を作ります。保存先は VM の `~/irodori/` 直下です。
3. **音声リンクの添付**　WAV の書き込みが完了したら、Muse が同じスレッドの返信にリンクを付けます。Echo Show はそのリンクから WAV を取得して再生します。

例えば、Muse が `reply_voice123.wav` を作った場合、返信は次の形になります。

```text
こんにちは。今日はどんな一日だった？
[voice](sandbox://irodori/reply_voice123.wav)
```

新規導入用のスクリプトは、日本語で約180文字までの返信を1つの WAV にします。それより長い返信は、残りが8個までに収まる範囲で、文の区切り、読点、空白の順に切れ目を探して分け、`reply_voice123.wav`、`reply_voice123_2.wav` のように順番に合成します。声の指定がない場合は、最初の WAV の声を残りにも使います。60秒を超えた WAV は話す速さを1.2倍にして作り直し、残りも同じ速さにします。本文の上限は UTF-8 で 4096 バイト（日本語で約1,300文字）です。上限を超えると文字だけの返信になります。数字や記号が多く8個の WAV に収まらない場合、残りは字幕だけになります。合成は90秒で打ち切り、それまでにできた WAV だけを返信に付けます。続きは字幕で読めます。

独自の合成処理で長い返信を分割する場合も、1回の返信につき最大8ファイル、1ファイルは60秒以内かつ6 MiB以内です。ファイル名は毎回変え、拡張子 .wav の前は半角英数字、ハイフン、アンダースコアだけで1〜160文字にします。サブフォルダや外部 URL の音声は再生できません。WAV と同名のテキストファイルには返信内容が残るため、保存期間や削除方法も Muse と決めておきます。

## 先行通知の確認

新規導入では、Muse が発話の日時と端末 ID のタグを `reply --tag` に、返信本文を標準入力に渡します。スクリプトが元の発話時刻を秒単位の ISO 8601 に変換し、同じ発話に対して次の順に処理します。

1. 返信本文を `reply_voice<数字>.txt` に保存し、合成前に `text` を含む通知を出します。
2. 最初の WAV の書き込みと検査が終わったら、同じ JSON を `file` を含む通知で置き換えます。どちらの通知も、一時ファイルを書き終えてから差し替えます。
3. 長い返信では、続けて残りの WAV を作ります。
4. 標準出力に本文と音声リンクを再生順に返します。通常の返信にもこのリンクを残すので、通知を取り逃しても再生できます。

`echo-voice-ready.json` は最新の通知だけを保持します。最後に `file` だけが残るのは正常です。合成が速いと、Echo Show が `text` を読む前に `file` に切り替わることもあります。

ADB を使える場合は、PC で次のコマンドを実行してから Echo Show に話しかけます。

```sh
adb logcat -T 1 -s EchoMuse:I | grep -E 'VM (caption|playbackRequest)'
```

`VM caption source=text` が合成前の字幕、`VM playbackRequest source=notice` が先行再生の要求です。`source=chat` は通常の返信経由です。音声リンクが表示されただけでは、先行通知の成功は判定できません。

**毎回のコマンド呼び出しと発話タグの受け渡しは Muse に依存します。** 不正なタグや別端末の ID を検出した場合、新規導入用のスクリプトは本文だけを返します。端末側でも発話を一意に特定できなければ先行再生を見送ります。[照合方法と通知形式](web-chat.md#端末-id-と発話時刻が分かる場合version-2)も参照してください。

## 導入済みのスクリプトを更新する

最初の版は、音声が約60秒を超える返信に音声を付けられません。上の手順で新規導入した場合は、Muse に次の文を送ると更新できます。端末、モデル、声の設定は変わりません。

```text
Echo Show の音声返信用スクリプトを更新し、長い返信にも音声が付くようにしてください。通話していない間に、VM で次を実行してください。

set -eu
umask 077
cd "$HOME/.local/share/echo-muse"
tmp=$(mktemp ./voice.XXXXXXXX)
trap 'rm -f "$tmp"' EXIT
curl -fsSL 'https://raw.githubusercontent.com/hndrr/echo-muse/97055a0fbc276b32b27070c8269fe17b4fc6341d/scripts/echo_voice_ready.py' -o "$tmp"
echo "ab3c9cd152f1bd1e13ce8036866fa1add0af1a29042befd3248ee4703478fb7f  $tmp" | sha256sum -c -
echo "0d6f02265ef0546fd36d4aec78c0fcd96e88b9a31e2dd8074aabe51b6eb74d4b  echo_voice_ready.py" | sha256sum -c -
cp -p echo_voice_ready.py echo_voice_ready.previous.py
mv "$tmp" echo_voice_ready.py
python3 -I echo_voice_ready.py rules

2つ目の確認が失敗した場合は、独自の変更があるか別の版なので、置き換えずに違いを教えてください。
最後の rules の出力で、メインと新規サイドチャットが参照している以前の手順を置き換え、終わったら教えてください。
```

## irodori-cpu の更新

新規導入時は 0.2.1 から始めます。既存の CLI があればそちらを使います。通話中に自動更新は行いません。更新したいときは Muse に次の文を送ります。

```text
Echo Show の音声合成用にインストールした irodori-cpu の更新をお願いします。
VM の ~/.local/share/echo-muse で python3 -I echo_voice_ready.py update --check を実行し、新しい版があれば通話していない間に python3 -I echo_voice_ready.py update を実行してください。
更新前後のバージョンと、設定済みのモデルと通知の確認結果を教えてください。
```

公式の更新機能が署名を検証します。更新後は設定済みのモデルの取得とオプションの読み込み、通知ファイルの確認まで行います。独自の導入方法や常駐処理を使っている場合は、その環境の更新手順に従ってください。

音声付き返信をやめるには、Muse に「Echo Show の Webチャット用に追加した音声返信のルールだけ解除してください。ほかの端末の設定や、今の声とモデルはそのままでお願いします」と伝えます。
