# echo-muse

Echo Show 5（第2世代）専用の Android アプリ。実機は LineageOS 18.1（Android 11、API 30）、画面は 960×480 の横長だけ。

- 既定ブランチは `develop`。PR も `develop` に向ける。
- 画面や動作に関わる変更は、テストに加えて、仮想端末で実際の画面を見て確かめる。手順は `android-device` スキルにある。
- マイク、「Hey Muse」の検知、音声出力、Bluetooth、Muse への接続と通話は、仮想端末では確認できない。確認済みと書かず、実機での確認が必要だと伝える。
- 仮想端末に本物の SDK トークンを登録しない。待機画面は、スキルにある `demo` で開ける。
