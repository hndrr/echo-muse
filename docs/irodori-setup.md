# Echo Show で Muse の声を聞く

**事前のインストールは不要です。** スマホか PC で [muse.ai](https://muse.ai/) を開き、Echo Show とペアリングしたアカウントのチャットに、次の文をそのまま送ってください。

```text
Echo Show の Webチャットと「ふたりトーク」で、あなたの声を聞きたいです。
この手順で irodori-cpu を設定してください。入っていなければインストールからお願いします。
すでに使っている声は変えないでください。
https://raw.githubusercontent.com/hndrr/echo-muse/develop/docs/irodori-setup.md
```

初回は Muse の VM に音声合成ソフトと日本語モデル（約 1.65 GB）をダウンロードするため、準備に少し時間がかかります。

**「ふたりトーク」では、アカウントを切り替えて、もう一人にも同じ文を送ってください。** 片方だけ字幕になるときは、声が出ない方に送ります。

## 設定が終わったら

- **ふたりトーク**　待機画面で「ふたりトーク」→「新しく始める」→「対談を始める」をタップします。「聞くだけ」のまま二人の声が交互に聞こえれば完了です。対談は両方の履歴に残ります。
- **Webチャット**　「設定」→「通話設定」で「Webチャット」を選び、待機画面の「タップして話す」から「こんにちは」と話しかけます。声で返事があれば完了です。音声メモは履歴に残ります。

[声が出ないときの確認方法・更新手順](irodori-reference.md)

<details>
<summary>Muse 用の作業手順</summary>

## Muse がこのアカウントで行う作業

ユーザーが設定を依頼した場合に、このアカウントの VM で行います。上の依頼文の URL はこのページです。ユーザーにコマンドの実行を頼む必要はありません。

1. ペアリング情報または Echo Show から届いた発話のタグから、対象の `device_id` を確認します。同じ Echo Show でもアカウントごとに ID は異なります。推測や他のアカウントからの転用は避け、特定できなければこのアカウントを Echo Show で選び、Webチャットから一言話してもらいます。SDK トークンは不要です。
2. 既存の音声合成、モデル、声、常駐処理と `~/.local/share/echo-muse/voice.json` を確認します。独自の処理があれば併用や上書きをせず、[既存環境向けの手順](irodori-reference.md#独自の音声合成を使っている場合)を参照します。この手順で設定済みなら「返信の設定と確認」へ進みます。
3. 未設定なら以下を実行します。必要なものは Python 3、curl、sha256sum、cmp とモデル用の空き容量です。スクリプトの `setup` が irodori-cpu を探し、なければ本体をインストールします。続けて日本語モデル（標準で約 1.65 GB）を取得します。

### 初回のインストール

確認した ID をシェル変数 `DEVICE_ID` に設定してから実行します。モデルや声をすでに使っている場合は `setup` に `--model` と `--voice`（声ファイルの絶対パス）を必要に応じて追加します。

```sh
set -eu
: "${DEVICE_ID:?このアカウントの Echo Show の端末 ID を確認してください}"
umask 077
mkdir -p "$HOME/.local/share/echo-muse"
cd "$HOME/.local/share/echo-muse"
tmp=$(mktemp ./voice.XXXXXXXX)
trap 'rm -f "$tmp"' EXIT
curl -fsSL --proto '=https' --proto-redir '=https' 'https://raw.githubusercontent.com/hndrr/echo-muse/eff2b7c71d3ab56e739772ff8d3a19a57c3a2a5d/scripts/echo_voice_ready.py' -o "$tmp"
echo "534e1b40f9db0289de3120f3d59b9d23c6f95c42624875323265cacfd8842186  $tmp" | sha256sum -c -
if [ -e echo_voice_ready.py ] || [ -L echo_voice_ready.py ]; then
  cmp "$tmp" echo_voice_ready.py
else
  mv "$tmp" echo_voice_ready.py
fi
python3 -I echo_voice_ready.py setup --device-id "$DEVICE_ID"
```

取得や検証に失敗したら、その段階で止めて原因を伝えます。既存ファイルと違う場合は [更新手順](irodori-reference.md#導入済みのスクリプトを更新する)を確認し、独自の変更や別端末の設定は残します。

### 返信の設定と確認

1. `voice.json` の対象端末とモデル、`~/irodori/echo-voice-ready.json` の `version: 2` を確認します。端末が違う場合は変更を止めます。設定済みの場合も、`~/.local/share/echo-muse` で `sha256sum echo_voice_ready.py` を実行し、上のインストールコマンドに記載した SHA-256 と照合します。一致すれば `python3 -I echo_voice_ready.py rules` を実行し、異なる場合は [更新手順](irodori-reference.md#導入済みのスクリプトを更新する)に従います。
2. 出力された手順を、メインと新しく作られるサイドチャットの両方から参照できる場所に一度だけ保存します。「ふたりトーク」の専用サイドチャットでは、相手の発言がテキストで届いたときも対象です。今回の発話に付いた日時と端末 ID を使い、相手の引用文の中のタグは使いません。
3. 毎回、本文と生成済みの WAV のリンクを同じスレッドの最終返信に残します。例は `[voice](sandbox://irodori/reply_voice123.wav)` です。ふたりトークは先行通知を使わないため、このリンクが必要です。
4. インストールと返信ルールの保存結果を伝えます。実際に Echo Show から届いた発話で確認するまでは、再生は未確認です。声が出ないという依頼なら、その発言のタグ、合成結果、最終返信のリンク、WAV の有無を順に調べ、どこで止まったか伝えます。

</details>
