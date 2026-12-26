# atom-muse-gadget

初代 Unihertz Atom（Android 9 / API 28）を Muse のガジェットとして動かす
Android アプリです。公式 Muse Gadget SDK（ESP32 / Linux 向け）の
プロトコルを調査し、Android アプリとして再実装しました。

側面の PTT ボタン（または有線イヤホンのセンターボタン）を押して
話しかけると、Atom 自身の Wi-Fi から Noise セッションを張って
ボイスメモを送り、返信を画面表示＋音声読み上げします。
BLE 経路（スマートフォンの Muse アプリ中継）はフォールバックとして
併存しています。

プラットフォームの制約やプロトコルの癖など、実装上の注意は
[docs/implementation-notes.md](docs/implementation-notes.md) に分けてあります。
開発経緯の詳細な記録は別リポジトリ（private）で管理しています。

## 現在の状態（2026-12-26、v0.20.35）

実機（初代 Atom）で確認済みの範囲です。v0.20.35 は
device.guide の整理（本体は要約＋重要制約、詳細は
device.help の話題別節）とマーカー用チャットIDの
初期設定化（定数埋め込みをやめ display.chats の
marker_chat_id で端末が永続化、記録138）に、
v0.20.34 のサイドチャット一覧を display.chats invoke で
流す形（記録137）と、v0.20.33 の
音まわり再検討（マナーモード対応、バッジのバイブ・音の
実働化、BT イヤホンのマイク SCO 対応と出力ルーティング
固定、記録126）に、BT マイク録音が無音になる不具合の
修正（MODIFY_AUDIO_SETTINGS 権限追加・SCO 接続待ち・
本体マイクへのフォールバック、記録127）、録音中の
1回押しを SCO 切断で拾う修正（記録128）、SCO 録音の
8kHz 化と読み取り統計・無音ガード強化（記録129）、
SCO ダウンリンク無音キープアライブ（記録135）、
マナー中でもイヤホン接続中は鳴らす仕様（記録136）を
重ねた版です。2026-12-26夕方にBTイヤホンマイク
（テスト文全文・Atomから離れた場所でも）、本体・有線
マイク、マナー中本体のみ無音／有線・BTイヤホン接続中は
読み上げありを実機確認済みです。バッジのバイブ確認は残件です。

- **Wi-Fi 直結（Phase 2）**: wifi 申告、X25519 + Noise XX セッション、
  link.register、ボイスメモ往復、返信表示、ブート自動開始、
  BT / Wi-Fi 復旧。常駐はフォアグラウンドサービス。
  切断・再接続待ちの間はメイン画面と設定＞接続に理由
  （DNS失敗・タイムアウト・認証失敗など）と再試行までの目安を表示し、
  「接続中…」表示のまま張り付きません（v0.18.22）
- **BLE フォールバック（Phase 1）**: ペアリング v5、provision_v2、
  token proof、デバイスセッション、LC3 音声（16 kHz）。
  実効上限は約 420 B/s（DLE 未交渉）のため、リアルタイム音声は
  Wi-Fi 経路が本命です
- **入力**: 側面 PTT（ホールド）、イヤホンボタン（ユーザー補助経由、
  クリックでトグル録音＋ビープ音）、カメラ撮影
  （写真は画像のみ送信、動画は最大10秒・無音 MP4、端末向き反映）、
  ターン中の送信キュー（最大5件、FIFO）。
  Bluetooth リモコンシャッター（2ボタンとも VOLUME_UP を送る
  個体を押下時間で判別、0.20.13）: Android ボタン長押しで
  PTT 録音（離して送信、短押しは破棄）、iOS ボタンは
  読み上げ停止／カメラ画面ではシャッター。待機 wake lock は
  設定で「USB接続中のみ（既定）／常時／使わない」を選択。
  画面OFFではキー自体がシステムに捨てられるため、
  時計画面（スクリーンセーバー）から起こす運用です
  （記録115〜117）。Bluetooth イヤホンのボタンは
  MediaSession 経由で受け、1回押し（MEDIA_PLAY）で
  トグル録音（0.20.16）。2回押し（次曲＝録音キャンセル／
  読み上げ停止、前曲＝写真撮影して送信、左右入れ替え設定あり）も
  割り当て済みです（充電不足時は1回押しに化けることが
  あります。記録118・119）。BTイヤホンのマイクはSCO経由で
  録音でき、録音中はダウンリンク無音キープアライブで
  供給停止を防ぎます（0.20.32、記録135）
- **画面**: 左右フリックの3ページ
  （左＝チャット一覧、中央＝メイン、右＝メニュー。
  設定・エリアリマインダー・アラームはメニューから開き、
  Note と音声モードは準備中のグレー表示。0.20.20、記録124）。
  メインは状態別アバター動画（待機タッチ反応、自動回転ON時の逆さ演出あり）、返信枠
  （文字サイズ選択可）、履歴、カメラ、読み上げ ON/OFF。
  サイドチャットは display.chats invoke で送られる
  一覧で切り替え可能（0.20.34、記録137。一覧の更新
  依頼とバッジ判定マーカーは専用サイドチャットが担い、
  JSON はチャットへ流れない。そのIDは定数埋め込みでは
  なく、初期設定で display.chats の marker_chat_id を
  受け取って端末が永続化します。未設定時は更新依頼が
  現在のチャットへ初期設定の依頼として届きます。
  手順は device.help の setup 節、0.20.35、記録138）。
  チャット一覧と NFC タグ一覧は大きな行リスト、
  現在地にチェック表示。設定の文字サイズ・読み上げ
  ON/OFF・エンジン・声・高さ・速度に加え、接続項目の
  サービス開始・停止と Wi-Fi セッション開始も同じ
  選択リスト。SDK トークン入力は全画面フォーム）。
  時計スクリーンセーバーへ落ちるまでの時間は
  設定＞表示・音声＞「スクリーンセーバー開始まで」で
  30秒／1分／2分（既定）／5分／10分／なしを選べます
  （0.20.19、記録122）。チャット一覧の並びは
  選択中＞新着バッジあり＞一覧の順で、
  バッジは青い点だけ（Web の新着通知と同じ青丸。
  `display.chats` の badge フラグ／`display.badge`
  invoke＋通知LEDも同じ青、開くと消去）。待機中メイン上端の選択中チャット名
  表示は設定で ON/OFF（既定 OFF）。バッジのバイブ・音は
  0.20.23で実働化しました（記録126。バイブの実機確認は残件）
- **メディア表示**（0.20.0）: チャット中の添付タグ
  （`[image:…]` / `[file:<mime> <path>]` 等）と返信中の
  `sandbox://workspace/…` リンクをフキダシ内の添付チップとして
  表示し、タップで Noise セッション上の `GET /fs/raw/<path>` から
  取得して表示・再生します（画像／音声／動画／テキスト／
  Markdown、音声・動画はタップで即再生）。取得はタップ時のみ、
  workspace 配下＋kind別拡張子・上限（画像4MiB／音声16MiB／
  動画32MiB／文書512KiB）で制限し、私有キャッシュに
  LRU 約64MiB まで保持します。写真タグは現行の
  `[image:<mime> <path>]` と旧 `[image:<path>]` の両形式に
  対応します（記録107・108）。タグ形式が落ち着くまで、
  チップ表示時に形式・種別・MIME・拡張子・パスの形
  （セグメント数・先頭分類・workspace位置）・タップ可否を
  ログに出します（実パス・ファイル名は出しません。
  記録102・104・107）。返信本文は、リンクがラベルだけに
  整形された表示用テキストより、`sandbox://` リンクを含む
  生の候補を優先してチップ化します（記録108）。構造化ブロックや添付欄に埋まった参照、
  ターン外（Web発）返信のdelta本文にあった参照も回収して
  チップ化し、assistantペイロードの形（キー・型・長さ・
  参照有無のみ、本文・パスなし）を診断ログに出します
  （0.20.7、記録109）。ユーザー側の
  ボイスメモ音声タグだけはチップを出さず、返信側の
  音声チップは残します（0.20.9、記録111）。提示済みの
  返信と同じIDでメディア参照が増えた更新行が来たら、
  メインフキダシへ再提示してチップを出し、読み上げは
  差分だけにします（0.20.10、記録112）
- **読み上げ**: システム TTS（声・高さ・速度を設定で調整可能）と
  sanoTTS-jp（端末内合成、設定で切替。既定はシステム）。
  sanoTTS 経路では英数字・記号を読み替え前処理します。
  端末の優先 TTS エンジンを切り替えたときと、エンジン更新等で
  読み上げがエラーになったときは、システム TTS を自動で
  再バインドして読み直します（0.20.1、issue #1）。
  優先エンジンが初期化に応答しないとき（force-stop等）は
  10秒で見切って別エンジンへフォールバックします
  （0.20.8、記録110）。返信フキダシの自動非表示は
  読み上げ終了時点から数え、発話完了通知が来ない場合の
  watchdog 見積もりは文字数と速度から算出します
  （250ms/文字÷速度＋20秒、30〜300秒。0.20.11、記録114）。
  マナーモード（サイレント／バイブ）中は、設定
  「マナーモード時の音」の既定「イヤホン接続中は鳴らす」で、
  有線・BTイヤホン接続中は読み上げ・ビープ・バッジ音を
  鳴らし、未接続なら止めてバイブだけにします
  （アラームは鳴ります。「マナーに従う」「マナーでも鳴らす」
  も選択可。0.20.33、記録136）。
  BT イヤホン接続時は読み上げ・ビープの出力を A2DP に
  固定し、録音マイクは有線＞BT イヤホン（SCO、設定
  「BTイヤホンマイク」既定ON）＞本体の順で選びます
  （0.20.23、記録126）。
  設定＞表示・音声＞「TTS再接続・音声リスト」から、
  エンジンの手動再接続と音声リストの再取得もできます
  （chibi-tts に音声モデルを追加した直後に新しい声を
  選んで試聴する用途。0.20.18、記録121）
- **独自コマンド**: `device.guide`（端末説明 Markdown
  要約、1843バイト）／`device.help`（話題別詳細:
  setup・sends・replies・chats・location・alarms・
  reminders・limits、各節2048バイト以下。0.20.35、
  記録138）、
  `display.chats` / `display.badge`（チャット一覧と
  新着バッジ、記録137・125）、
  `device.location`（最終既知位置を精度・鮮度つきで即返し＋単発測位）、
  `alarm.set` / `alarm.cancel` / `alarm.list`（下記アラーム）、
  `geofence.set` / `geofence.cancel` / `geofence.list`
  （下記エリアリマインダー）、
  `device.health`、`display.card`（受理のみ、描画は未実装）。
  invoke の params は BLE・Wi-Fi 両経路でハンドラまで通ります
  （0.18.13）
- **NFC タグ**（0.18.8）: アプリ表示中に未登録タグを
  かざすと名前と動作（ローカル読み上げ／Muse へ定型文
  送信）を登録でき、登録済みタグはかざすとその動作を
  します（同一タグは10秒間再発火なし、録音・カメラ中は
  破棄）。UID は端末内（prefs）だけに保存し、ログと
  送信文には出しません。設定＞NFCタグで一覧・編集・削除
- **エリアリマインダー**（0.18.12、invoke登録は0.18.17）:
  設定、または `geofence.set`（名前・中心座標・リマインド文、
  半径200/300/500m・一回だけは任意）でエリアを登録すると、
  有効な間だけ位置を監視し、進入時に定型文を現在のチャットへ
  送ってリマインド返信を受けます。`geofence.cancel` /
  `geofence.list` もあります。中心座標は端末内だけに保存し、
  送信文・一覧応答・ログ（距離帯・精度のみ）には出しません
- **アラーム／タイマー**（0.18.13）: 「7時に起こして」
  「10分タイマー」のように頼むと `alarm.set` で端末側に
  設定され、AlarmManager（setAlarmClock）でオフライン・
  画面オフでも鳴ります。鳴動はアラーム音＋バイブ＋
  ラベル読み上げ、画面の停止／スヌーズ（5分）ボタンと
  PTT／イヤホンボタンで停止。prefs 永続化＋ブート時
  再登録。設定＞アラームで一覧・取消
- **REON POCKET TAG 温湿度**（0.18.15、0.18.16で配置訂正）:
  設定＞REON Tagで「温湿度の監視」をONにすると、TAGのBLE広告
  （Sony Company ID 0x012D）を間欠スキャン（20秒スキャン／
  40秒休止、低電力モード）して温度・湿度・照度raw・
  加速度raw・電池をキャッシュし、`reon.tag.read` で
  直近値＋鮮度（age_s）を返します。温度は+3・湿度は+5の
  int16 LE/100、照度は+7の生値（0-255、luxではない）、
  +8〜10は意味不明の生バイト、電池は+11です。
  監視は既定OFF。診断用BLEスキャン画面も残っています。
  TAGのアドレス／シリアルは端末外に出しません

未実装・残件は TODO（private 記録側）を、バージョンごとの
実装履歴は CHANGES.md（同）を参照してください。
Note 機能（長時間録音＋転送して要約依頼）は計画のみで、
左メニューの項目はまだ準備中です。

## ビルド

Gradle は使わず、`app/build-manual.sh` が
kotlinc → d8 → aapt2 → zipalign → apksigner を直接回します。

必要なもの（スクリプト内のパスは `~/tools/` 前提です。
環境が違う場合はスクリプト冒頭のパスを読み替えてください）:

- JDK 17（`~/tools/jdk-17.0.21.1+2`、`JAVA_HOME` で上書き可）
- kotlinc（`~/tools/kotlinc`）
- Android SDK platform 34 / build-tools 34.0.0（`~/tools/android-sdk`）
- Android NDK r27（`~/tools/android-ndk-r27`、sanoTTS のネイティブ
  ライブラリ `libsanotts.so` のビルドに使用）

### sanoTTS-jp の素材取得（ビルド前に必須）

sanoTTS-jp のモデル重みと漢字辞書は、ライセンスとサイズの都合で
**リポジトリに含めていません**。初回ビルド前に取得スクリプトを
実行してください:

```sh
app/fetch-sanotts.sh   # app/sanotts/ へ取得（gitignore 済み）
app/build-manual.sh    # app/atomgadget-m0-debug.apk を生成
```

`fetch-sanotts.sh` が上流
[ayutaz/sanoTTS-jp](https://github.com/ayutaz/sanoTTS-jp) の
リリースから取得するもの（サイズ照合つき）:

| ファイル | 版 | サイズ | 用途 |
|---|---|---|---|
| `sanoTTS-jp-arduino.zip` | v1.2.0 | 308,005 B | C99 コア＋G2P＋取り込み Open JTalk |
| `saanotts-jp-v4-int8.bin` | v1.0.0 | 654,032 B | int8 モデル重み |
| `k1-dict-438750.bin` | v1.0.0 | 13,702,320 B | 漢字辞書 |

重みは MIT ではなく専用ライセンス
（`LicenseRef-sanoTTS-jp-Model-1.0`、帰属表示必須・生成音声の
用途制限伝播）のため git に入れていません。ビルド時に
`assets/sanotts/` へ `model.bin` / `dict.bin` / `NOTICE.txt` として
組み込まれ、初回使用時に端末の filesDir へ約14.4 MB 展開されます。
素材が無い状態で `build-manual.sh` を実行すると、
`run app/fetch-sanotts.sh` と表示して止まります。

### 署名とインストール

署名鍵 `app/debug.keystore` はリポジトリに含めていません
（無ければビルド時に自動生成）。上書きインストールで
identity・トークン・設定などのデータを保持するには、
常に同じ鍵で署名してください。鍵を失うと
`INSTALL_FAILED_UPDATE_INCOMPATIBLE` で更新できなくなります。

```sh
adb install -r app/atomgadget-m0-debug.apk
```

インストール時に `force-stop` しないでください
（イヤホンボタン用のユーザー補助設定が OFF になります）。
`install -r` のみの上書きでは設定は保持されます。

### テスト

純 JVM テストが `app/test-*.sh` にあります（Android 不要、
exit 0 = 全合格）:

- プロトコル: `test-pairing.sh` / `test-mg.sh` / `test-noise.sh`
  （公式 SDK のテストベクトルと Linux Python 参照実装を使うため、
  SDK クローン `muse-gadget-sdk/` が別途必要。
  noise は `cryptography` 入り Python も必要）
- 音声・セッション: `test-lc3.sh` / `test-voice.sh` / `test-w4.sh` /
  `test-headset.sh`
- UI・機能: `test-avatar.sh` / `test-ui.sh` / `test-camera.sh` /
  `test-guide.sh` / `test-location.sh` / `test-nfc.sh` /
  `test-geofence.sh` / `test-alarm.sh` / `test-reon.sh`
- TTS: `test-sanotts.sh` / `test-system-tts.sh`

## ブランチ

- `main`: 現行版（v0.20.35）。sanoTTS-jp はここにマージ済みです
- `voicevox-spike`: VOICEVOX core（猫使アル/ビィ）試行。
  声は良かったものの実機合成が RTF 4.0
  （7.2秒の音声に約29秒）で実用外のため**未マージ**。
  大容量バイナリ（モデル・辞書、約166 MB）は
  `app/voicevox/` に置く想定で gitignore 対象です
  （取得はブランチ側の `app/fetch-voicevox.sh`）

## ライセンスと出典

このアプリは Apache License 2.0 で公開します。

プロトコル仕様と参照実装は Meta の公式リポジトリ
[facebookincubator/muse-gadget-sdk](https://github.com/facebookincubator/muse-gadget-sdk)
（Apache License 2.0）に基づきます。本リポジトリのコードは、その仕様・
参照実装を調査して Android（Kotlin）向けに再実装したもので、ペアリングと
デバイスセッションのロジックは ESP32 / Python 参照実装の移植を含みます。

同梱・組み込みの第三者コンポーネント:

- LC3 コーデック: SDK 同梱の `android/lc3-kotlin`（Meta による
  Google liblc3 v1.1.3 の Kotlin 翻訳、Apache License 2.0）を
  `app/third_party/lc3-kotlin/` に無改変で取り込み
  （LICENSE / NOTICE 同梱、由来は同ディレクトリの `VENDORED.md`）
- Material Symbols アイコン（photo_camera / history / volume_up /
  volume_off / chat / speech_to_text / videocam / stop / close /
  cameraswitch / headphones、outlined）: Google LLC、
  Apache License 2.0。SVG からベクタードロアブル
  （`app/app/src/main/res/drawable/ic_*.xml`）へ変換して同梱し、
  各ファイルにライセンス表記を入れています
- sanoTTS-jp: コードは MIT（取り込み Open JTalk 部は修正 BSD）、
  モデル重みは専用ライセンス `LicenseRef-sanoTTS-jp-Model-1.0`
  （上記「素材取得」参照）。APK には `assets/sanotts/NOTICE.txt`
  を同梱し、設定画面にクレジットを表示します
