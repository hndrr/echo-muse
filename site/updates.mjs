const sdkRepo = 'nuitsjp/muse-gadget-android';
const sdkReleases = 'https://github.com/' + sdkRepo + '/releases';
const sdkReleasesApi = 'https://api.github.com/repos/' + sdkRepo + '/releases';

// 更新は updates に1件ずつ追加。date は main への取り込み日時（ISO 8601、日本時間 +09:00）。
// commits は関連する実装コミットの SHA を古い順に列挙。同じ変更を複数の記事から参照できる。
// id は記事URLの一部。半角英数字とハイフンで重複しない名前を付け、公開後は変更しない。
// picture は layout.html 内の SVG シンボル ID または画像パス。
// kind は絞り込み、summary は一覧、body は本文のHTML。依頼文は利用者の目的（goal）と具体的な要件（task）から作る。
export const updates = [
 {
 id:'muse-gadget-android',
 date:'2026-12-22T06:28:05+09:00',
 commits:[
  '7d87cbcf364b1510db5992eb80c63ab96cba0765',
  '447781e1d2dffd34833b582a90a97f4d11cd53b2'
 ],
 picture:'#blocks',
 kind:'改善',
 title:'Muse との通信部分を共通配布にし、手元の更新を手軽に',
 summary:'Muse の通信の仕組みが変わって接続できなくなったり、セキュリティホールが見つかったりした場合に備え、Echo Muse で検証した通信部品を配布します。重要な更新が出たときは、Muse から理由と更新手順を受け取れます。',
 body:`<p>Meta の AI「Muse」は日々アップデートされており、通信の仕組みが変わって接続できなくなったり、場合によってはセキュリティホールが発見される可能性があります。これまでは、こうした問題に対応するために、Echo Muse を使う皆さんがそれぞれ手元の通信プログラムを修正する必要がありました。</p>
 <p>今回から、Muse との接続・通話・「Hey Muse」の呼びかけ検知といった通信プログラムの開発と検証は Echo Muse 側でまとめて請け負い、完成した部品として配布する形に切り替えました。</p>
 <p><a class="repository" href="https://github.com/nuitsjp/muse-gadget-android" target="_blank" rel="noopener"><svg width="20" height="20" viewBox="0 0 24 24" aria-hidden="true"><use href="#github-mark"/></svg>muse-gadget-android（GitHub）</a></p>
 <h2>手間をかけずに最新の Muse へ対応</h2>
 <p>一度この変更を取り込めば、通常は通信部品のバージョン番号を変更してアプリを再ビルドするだけで更新できます。</p>
 <p>導入後の変更点と更新手順は、<a href="${sdkReleases}" target="_blank" rel="noopener">通信部品のリリース一覧（GitHub）</a>で確認できます。複数の版をまとめて更新するときは、今お使いの版より新しい各版の「更新手順」を古い順に確認してください。</p>
 <h2>大事な更新が出たときだけ Muse がお知らせ</h2>
 <p>通信の仕組みが変わって接続できなくなるのを防ぐ更新や、セキュリティホールを修正する更新が出たときに、Muse が理由と更新手順をお知らせします。普段の細かな改善のたびに通知が届くことはありません。</p>
 <p>通信部品は、開発者が Echo Show 5 の実機で動作を確認してから正式に公開します。初めて導入する方や移行途中の方は、<a href="#step-1">STEP 1</a> の依頼文をコーディング AI に渡すと、その時点の最新正式版を使った APK を作れます。できあがった APK を実機にインストールしてください。移行済みの方は STEP 1 を省略できます。</p>
 <p>通知を受け取るには、<a href="#step-2">STEP 2</a> の依頼文を <a href="https://muse.ai/" target="_blank" rel="noopener">muse.ai</a> のチャットに一度貼り付けてください。登録の成否と初回の確認結果が届きます。その後は1日1回、Echo Muse の接続中に確認します。つながらないときは、リリース一覧で更新情報を確認できます。</p>
 <p>以前の依頼文で通知を登録した方も、STEP 2 を一度貼り直してください。更新のお知らせが届くと、チャットから最新版のリリースページを開けます。途中の版で追加の作業が必要なときは、その版の手順へのリンクも届きます。</p>
 <h2>そのほかの改善とご注意</h2>
 <p>Muse が用意した短い効果音や通知音を Echo のスピーカーから鳴らせるようになりました。また、一般的な Android タブレットやスマートフォン向けの部品も同梱しています。</p>
 <blockquote><strong>更新するときの注意</strong>
 <p>以前と違う PC などでビルドすると、APK の署名が異なり上書きできない場合があります。アンインストールするとペアリング情報も消えるため、まず以前と同じ署名でビルドできるか確認してください。</p>
 <p>古いバージョンから更新したあと画面に「未ペアリング」と出た場合は、スマートフォンの Muse アプリからもう一度ペアリングし直してください。</p></blockquote>
 <h2>動作確認の範囲</h2>
 <p>Echo Show 5（第2世代 / LineageOS 18.1）実機で、ペアリング、「Hey Muse」の呼びかけとミュート切り替え、音声通話、効果音の再生、音量や音楽などの音声操作を確認済みです。重要な更新が出たときの通知（チャットと待機画面への表示）は従来の依頼文で確認しました。改訂した STEP 2 での登録・更新と、Echo Show 5 以外の端末での実機動作は未確認です。</p>`,
 goal:`Echo Show で Android アプリ「Echo Muse」を使っています。Muse の仕様変更やセキュリティ修正のたびに通信処理を書き直す手間を省きたいです。接続・通話・「Hey Muse」の呼びかけ検知を muse-gadget-android（以下 SDK）に移行し、通常の更新は SDK のバージョンを1か所変えて再ビルドするだけで済むようにしてください。`,
 preflight:`最初に、手元の Gradle 設定とアプリのコードだけで次の2点を確認してください。配布版と構成や名前が違う場合は依存関係と呼び出し元をたどってください。
・media-rtc と wakeword が同じ SDK バージョンを参照しているか。
・接続・通話・呼びかけ検知に SDK を使い、sound.play で効果音を再生し、echomuse.health の sdk_version にそのバージョンを返すようになっているか。

両方を満たしていれば移行済みです。現在の SDK の版、今回は版を変更していないこと、今後の更新手順の参照先（${sdkReleases}）を伝えて、ここで終了してください。外部への問い合わせ、ファイルの変更、テスト、ビルドは行わないでください。

未導入または移行途中なら、SDK の最新正式版を導入してください。私が手を加えた画面やキャラクターの動き、独自の音声操作などを保ち、足りない部分だけを実装して、私が実機に入れる APK を作ってください。

変更前に ${sdkReleasesApi}/latest で最新正式版を確認してください。必要な情報は、導入するタグ（tag_name）と報告用の URL（html_url）だけです。最新正式版を確認できない場合や、手元で移行中の版がそれより新しい場合は、変更せずに理由を報告して終了してください。`,
 task:`移行に必要な変更
編集前に git merge-base HEAD 7d87cbcf~1 で移行前の配布版との共通の祖先を求め、そこからの変更を対象ファイルに絞って確認してください。コミット済み、未コミット、未追跡の変更をいずれも考慮してください。
処理を分割・統合している場合も、同じ役割の実装を生かし、配布版のファイルやクラスを重ねて作らないでください。

1. 通信と呼びかけ検知を同じ版で更新できるようにする
・依存関係の取得先（配布版では settings.gradle.kts）に JitPack を追加する際は、対象を com.github.nuitsjp.muse-gadget-android グループに絞ります。他のライブラリに必要な設定は保ってください。
・確認した tag_name をそのまま1か所で定義し、JitPack から media-rtc と wakeword を同じ版で取得してください。アプリが返す sdk_version にも同じ値を使います。配布版では app/build.gradle.kts の museGadgetSdkVersion に設定し、buildConfig を有効にして BuildConfig.MUSE_GADGET_SDK_VERSION に渡します。
・kotlinx-coroutines-* は配布版の 1.11.0 を基準に、互換性のある新しい版をすでに使っていれば維持してください。
・arm64-v8a と armeabi-v7a の両方を同梱できるよう、必要に応じて ABI の制限（ndk.abiFilters）を見直します。

2. これまでの通話や音声操作を保ち、効果音を鳴らせるようにする
・接続・通話・呼びかけ検知、画面からの設定、権限確認と再試行、メディア操作を担う箇所（配布版では EchoMuseService.kt、MainActivity.kt、CommandPermissions.kt、MediaControls.kt など）を jp.nuits.muse.* の API に合わせてください。
・ペアリングの識別には SavedPairing.pairingId、状態管理には GadgetStateStore の refresh / wake / crashReports、通話音声の解放には AndroidPcm24kTrack.close() を使います。旧 pairing.json の不足項目は自動補完しないでください。
・sound.play は soundPlayCommand から AndroidSoundPlayer に再生を委譲します（配布版では runtimeSoundPlayer を経由）。通話開始、制御セッション終了、ペアリング解除、サービス終了の各時点で停止し、close() 後は次の再生時にプレーヤーを再生成してください。
・独自コマンドは引数と動作を保ち、jp.nuits.muse.protocol.Command と Parameter / JsonType で定義します。名前は予約済みの system. / file. / device. / link. で始まる場合だけ変更し、呼び出し元も更新してください。成功時の ok と payload は SDK が付けるので、結果の JSONObject だけを返します。失敗時は CommandFailure(code, message, payload) を送出します。
・端末の状態を返すコマンド（移行前の配布版では device.health）を echomuse.health として公開し、既存の応答項目に sdk_version を加えてください。Muse に渡す操作ガイド（配布版では DEVICE_GUIDE_MD）は、独自機能の説明も残して新しい使い方に合わせ、4,096 バイト以内に収めます。

3. 手元の変更を失わずに重複を解消する
・通話音声の再生処理（移行前の配布版では AndroidAudioEngine.kt）からは、SDK の AndroidPcm24kTrack と重複する部分だけを取り除きます。独自の音声処理は残してください。
・旧実装に私が加えた独自機能や修正があるか、手元の差分と呼び出し元、関連テストから確認してください。配布版にない独自の動作とそのテストだけを新しい構成に移してください。配布版の旧プロトコル用テスト（RequestGatesTest.kt など）の移植や再実装は不要です。
・SDK が代替する旧コード・旧テストと、不要になったネイティブライブラリ・テストデータだけを取り除きます（配布版では ble、protocol、rtc、video、wakeword、jniLibs、protocol のテスト、vectors など）。旧コードを整理してから、他の機能が使わない okhttp / bcprov の直接依存、interopClasspath タスク、SDK の AAR に移った縮小ルールを外します。
・旧ビルドや検証の補助ファイル（native/、scripts/build_{opus,wakeword}.py、tools/interop/、upstream/、.agents/skills/muse-upstream-sync/、mise.toml）は、本文を読まずファイル名と変更履歴だけで旧実装専用と確認できるものに限り整理します。
・どのファイルも、履歴の不足などで独自の用途や変更を判断できない場合は削除せず、パスと理由を報告してください。

4. 更新後の動作をテストで確かめる
・設定画面から戻ったときの再試行で、CommandFailure（permission_required、unpaired、no_active_media_session、その他）に応じて従来の案内が表示されることを確認します。配布版では CommandPermissions.Pending.retry が返す日本語メッセージを CommandPermissionsTest.kt で検証します。
・独自コマンドを含む登録一覧と各操作の動作、成功時の応答と CommandFailure、SoundPlayer の close 後の再生を検証します。echomuse.health の sdk_version が導入したタグと一致することも確認してください（配布版では DeviceControlsTest.kt）。`,
 verification:`ビルドと検証
・手元のモジュール名とビルド構成に合わせて、Gradle Wrapper で単体テスト、Lint、Debug と Release の APK ビルドをまとめて実行してください（配布版では :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleRelease）。
・media-rtc と wakeword が両方とも最初に確認した tag_name で解決されたこと、Release APK に arm64-v8a と armeabi-v7a の libmuse_opus.so と libmuse_wakeword.so が計4ファイル入っていることを確認してください。
・私が実機で試せる署名済み APK（Release の署名が未設定なら Debug）の保存先と、そのパスを使った adb install -r コマンドを提示してください。署名が異なると上書きできず、アンインストールするとペアリング情報が消えることも説明してください。
・完了報告には、導入した SDK のタグと最初に控えた公式リリースの URL（html_url）を載せてください。
・次回バージョンを変えるファイルと設定項目、独自機能への影響、再ペアリングが必要な条件を教えてください。実機で接続、通話、「Hey Muse」、効果音、sdk_version を確かめる手順も添えてください。`,
 musePrompt:`Echo Show で使っている「Echo Muse」が、Muse の通信仕様の変更で突然つながらなくなるのを防ぎたいです。セキュリティ上の重要な修正も見逃したくありません。通信部品（muse-gadget-android）の重要な更新が出たときだけ、私に理由と手順を知らせてください。アプリは私が更新します。

1日1回の定期確認を登録し、今すぐ初回の確認も行ってください。同じ目的のタスクがあれば通知履歴を保って更新し、重複して登録しないでください。
登録時は、このチャットで登録・更新の成否、実機の SDK バージョン、初回の確認結果を一度だけ教えてください。未接続などで確認できなければ、その理由を伝えてください。チャットに未通知の重要な更新があれば、この返答にまとめてください。

確認方法
・Echo Muse の接続中に echomuse.health の sdk_version で実機の版を確認します。未接続または版を取得できないときは更新判定を見送り、登録時の返答を除いて何も通知しないでください。
・${sdkReleasesApi}?per_page=100 を取得し、次のページ（Link の rel="next"）がある間だけたどります。draft・prerelease を除き、tag_name を SemVer で比較します。実機より新しい正式版はすべて未適用とし、最大の版を最新正式版とします。
・確認はこの一覧だけで完結させてください。各版の body にある <!-- muse-gadget-release-meta --> 直後の JSON を更新情報として扱い、通知のリンクには各版の html_url を使ってください。

知らせてほしいとき
・未適用の版のうち、notify: true で reasons に protocol_compatibility または security を含むものが重要な更新です。
・チャットと Echo Muse の画面（display.card）ごとに、未通知の重要な版があるときだけまとめて一度知らせ、通知できた重要な版の tag_name を記録してください。通常の更新で最新版の番号だけが変わった場合や、未適用の版が減っただけの場合は確認結果も含めて通知不要です。
・チャットには最新正式版の番号とリンク、以下の更新手順を載せてください。新たに知らせる重要な各版の summary_ja から、接続への影響や修正の理由を日本語で簡潔に説明してください。
・画面には最新版の番号、更新が重要な理由、手順はチャットで確認できることを200文字以内で表示してください。

チャットで案内する更新手順
・重要度や通知履歴にかかわらず、未適用の全リリースの upgrade を確認します。すべて "version_bump_only" なら、最後のバージョン変更と再ビルドだけで更新できます。
・それ以外は、"see_release_notes" など "version_bump_only" と確認できない各版の番号とリンクを古い順に並べ、各ページの「更新手順」を順に適用するよう案内してください。同じリンクは一度だけ載せてください。
・どちらの場合も、最後に media-rtc と wakeword に共通の SDK バージョン設定（配布版では app/build.gradle.kts の museGadgetSdkVersion）を最新正式版のタグに揃え、アプリを再ビルドするよう案内してください。設定するタグ名も明記してください。`
 },
 {
 id:'pairing-switch',
 date:'2026-12-20T06:57:50+09:00',
 commits:['c838e0e5b0713e920c6d81521ca56a35087da2af'],
 picture:'#pairing',
 kind:'改善',
 title:'再ペアリングと再接続をより安定に',
 summary:'別のアカウントにつなぎ直したとき前の人の表示が残る不具合を直し、混み合ったときの再接続も安定させました。',
 body:`<p>1台の Echo を別のアカウントでつなぎ直したとき、前の人のアバターや画面の通知が残ってしまう問題を直しました。</p>
 <h2>アカウントを切り替えたとき</h2><p>前の人のアバターや通知を消し、残っていた通話終了の連絡も整理します。古い接続のエラーが遅れて届いても、新しい接続に影響しません。</p>
 <h2>接続の更新が重なったとき</h2><p>ログイン情報の更新が同時に起きないよう順番に処理します。通信の返事が届かないまま同じ内容でやり直して失敗するのも防ぎます。</p>
 <h2>サーバーが混み合っているとき</h2><p>サーバーから待ち時間の指定があれば従い、指定がなくても少しずつ間隔を空けて再接続します。アカウントを切り替えたら待ち時間はリセットされます。</p>`,
 goal:'Echo Show で使っている Android アプリ「Echo Muse」を別の Muse アカウントにつなぎ直すとき、前の人の通知やアバターが次の人に見えないようにしたいです。また、通信が混み合っても自分で何度も接続をやり直さずに済むよう、再ペアリングと再接続の処理を改善してください。',
 task:`アカウントの切り替えと再接続で守ってほしいこと
・前の利用者の固定通知、アバターキャッシュ、通話終了の再送待ちを整理し、新しい利用者のデータを保護してください。
・古い接続の終了や認証エラーが切り替え後に届くケース、手動解除、同じ利用者のトークン更新をテストしてください。
・認証更新を直列化し、送信前の失敗と送信結果が不明な場合を区別してください。古い応答で新しい認証情報を上書きしないでください。
・VM 起動の共通の最小間隔と VM ごとの待ち時間を管理し、429・503 の Retry-After を考慮してください。
・並行実行、応答の欠落、長い待ち時間、再ペアリング後の待ち時間のリセットをテストしてください。`
 },
 {
 id:'vm-recovery',
 date:'2026-12-21T06:00:24+09:00',
 commits:['3ad98d7486c1fa4f5d2eb19801fd7fa355736d2a','55f73e6edbc4963ac9802f335999a9b10ebf0f6a'],
 picture:'#night',
 kind:'改善',
 title:'Muse が休止したら公式 Web から復帰',
 summary:'「Muse は休止中です」と出たら、スマホか PC で muse.ai を開いてください。つながり直すと自動で待機画面に戻ります。',
 body:`<p>Echo Muse に「Muse は休止中です」と表示されたら、スマホか PC で <a href="https://muse.ai/" target="_blank" rel="noopener">muse.ai</a> を開き、同じアカウントでログインしてください。Muse が動き出すと、Echo Muse が自動でつなぎ直します。</p>
 <h2>なぜ公式 Web を開くのか</h2><p>Echo をつないだままでも Muse 側が休止してしまい、Echo からだけでは起こせないことがあります。<a href="https://github.com/meta/muse-gadget-sdk/issues/701">Meta の公式開発キットでも同じ問題</a>が報告されています。</p>
 <p><a href="https://github.com/meta/muse-gadget-sdk/commit/781785734a5991f3ce74875c4de51aef50c6d888">2026年12月17日の公式記録</a>によると、サーバー側が Echo からの起動依頼を受け付けていないため、自動復帰ができない状態でした。</p>
 <p>公式 Web から開く手順は、Muse 側で問題が直るまでの一時的な対処です。解決が確認できたら、この開発ノートで改めてお知らせします。</p>
 <h2>つながり直せばそのまま待機画面へ</h2><p>Echo Show 5（第2世代）で、公式 Web を開いたあとに自動で再接続できることを確認済みです。つながると案内が消え、操作しなくても待機画面に戻ります。</p>`,
 goal:'Echo Show で使っている Android アプリ「Echo Muse」が、接続先の Muse の休止で使えないとき、どうすれば会話を再開できるか画面を見て分かるようにしてください。スマホや PC で Muse を復帰させたら、Echo Show は自動でいつもの待受画面に戻ってほしいです。',
 task:`休止の判定と画面の動作
・接続対象の VM の vm_state が SUSPENDED の場合だけ、スマートフォンかPCで https://muse.ai/ を開き、ペアリングに使ったアカウントでログインするよう大きく表示してください。タイムアウトや HTTP 502 だけで休止と判定しないでください。
・既存の VM 起動要求と自動再接続は維持し、制御接続の登録が成功したら案内を消して待受に戻してください。ペアリングや対象 VM が変わったときは前の案内を残さないでください。
・復帰専用のチャット送信、音声再生、定期タスクの提案・設定依頼と関連する画面や処理があれば削除してください。
・実装が適用済みの場合も、利用者に「VM の休止対策だけを目的に、Echo Muse の接続を5分ごとに確認する定期タスクを Muse に設定していた場合は、そのタスクを取りやめて構いません」と案内してください。ほかの目的で使っているタスクは対象外です。タスクの変更は行わないでください。
・休止、通常の再接続、接続先や利用者の切り替え、再登録後に案内が消えることをテストしてください。`
 },
 {
 id:'media-controls',
 date:'2026-12-21T06:00:24+09:00',
 commits:[
  '2446ed5d916573faf0908003a376aa0dc70813de',
  'ae9933108294248935cec52d802c89d85e2536ed',
  '4f4532e206d88ec54ee9d54bfe5d82b1cfbea99d'
 ],
 picture:'#music',
 kind:'機能追加',
 title:'音量・明るさ・音楽を声で操作',
 summary:'「音量を30%にして」「画面を40%の明るさにして」「次の曲にして」と Muse に声で頼めます。',
 body:`<p>Echo Muse を画面に表示したまま、音量や画面の明るさをパーセントで指定したり、再生中の音楽を操作したりできます。</p>
 <h2>音量と画面の明るさ</h2>
 <p>「音量を30%にして」で音量を調整できます。追加の許可はいりません。</p>
 <p>「画面の明るさを40%にして」と頼むと、Echo 全体の明るさが手動設定に切り替わります。</p>
 <h2>音楽の再生と曲送り</h2>
 <p>音楽アプリで曲を流した状態で、「次の曲にして」「音楽を止めて」「今の曲は何？」と話しかけてください。再生の再開や前の曲へ戻ることもできます。</p>
 <p>Android の再生操作に対応した音楽アプリが対象で、使える操作はアプリによって異なります。アプリの起動や曲の検索には対応していません。</p>
 <blockquote><strong>初めて使うときの許可について</strong>
 <p>明るさの変更には「システム設定の変更」、音楽の操作には「通知へのアクセス」の許可が必要です。「通知へのアクセス」は再生中のアプリを見つけるためだけに使い、通知の中身を読んだり外に送ったりしません。</p>
 <p>許可が必要なときは設定画面が自動で開き、Muse が手順を声で案内します。許可して2分以内に戻ると頼んだ操作が実行され、許可せずに戻れば取り消されます。</p></blockquote>`,
 goal:'Echo Show で Android アプリ「Echo Muse」を開いたまま、画面に触れずに音量や明るさを変えたり、音楽を止めたりしたいです。「音量を30%にして」「次の曲にして」と Muse に話しかけて操作できるようにしてください。',
 task:`使いたい操作と、許可が必要なときの動作
・音量と明るさは 0〜100 の整数で指定します。audio.set_volume は AudioManager でメディア音量を調整し、追加の許可は求めません。display.set_brightness は Settings.System.canWrite を確認し、端末全体の明るさを手動設定に切り替えます。
・MediaSessionManager で再生中のアプリを探し、MediaController で再生、一時停止、次・前の曲、曲情報の取得に対応してください。アプリの起動や通知本文の取得・送信は行いません。
・明るさには「システム設定の変更」、音楽操作には「通知へのアクセス」が必要です。未許可なら Echo Muse が前面にあるときに設定画面を開き、Muse に許可方法の音声案内を依頼します。
・同じペアリングで2分以内に許可して戻った場合だけ、保留した操作を一度実行し、結果を画面に表示してください。未許可や期限切れなら取り消します。
・範囲外の値、権限の有無、操作の重複、期限切れ、ペアリングの変更、再生セッションなし、未対応の操作をテストしてください。`
 },
];

// 下書きは公開用 HTML、RSS、JSON に含めない。
// main へのマージ時に date（日本時間 ISO 8601）と commits（実装コミット SHA）を記入して updates へ移す。
const unpublished = [];

// 各記事の指示に共通の前提と確認手順を添える。
export function commitUrl(sha){
 return 'https://github.com/nuitsjp/echo-muse/commit/'+sha;
}
export function promptFor(n){
 const references = n.commits?.length ? `配布版の実装例
変更が必要な場合は、次のコミットを古い順に参照してください。手元にないコミットがあれば、git fetch https://github.com/nuitsjp/echo-muse.git main で配布元の履歴を取得してください。手元のブランチには取り込まず、git show --format= <SHA> -- <対象ファイル> で必要な差分だけを確認してください。
${n.commits.join('\n')}

` : '';
 return `${n.goal}

調査は対象機能の実装・テストとビルド設定に絞り、site/、worker/、docs/、.agents/ は全文検索や本文の読み取りから外してください。
${n.preflight ?? '手元のカスタマイズを保ち、この目的に必要な部分だけを変更してください。すでに対応済みなら検証だけで構いません。'}実機へのインストールや権限の変更は行わないでください。

${references}${n.task}

${n.verification ?? '環境に合った Gradle Wrapper で testDebugUnitTest と assembleDebug を実行してください。'}

変更したこと、テストで確認できたこと、実機での動作など未確認のことを分けて教えてください。`;
}
