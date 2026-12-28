# atom-muse-gadget

初代 Unihertz Atom（Android 9 / API 28）を Muse のガジェットとして
動かす Android アプリです。公式 Muse Gadget SDK（ESP32 / Linux 向け）の
プロトコルを調査し、Android アプリとして再実装しました。

側面の PTT ボタンやイヤホンのボタンを押して話しかけると、
Atom 自身の Wi-Fi から Noise セッションを張ってボイスメモを送り、
返信を画面表示＋音声読み上げします。BLE 経路
（スマートフォンの Muse アプリ中継）はフォールバックとして
併存しています。

現在の版は **v0.20.45**（2026-12-28）で、以下は初代 Atom 実機で
確認済みの範囲を中心に書いています。未確認・残件は末尾に分けました。
バージョンごとの実装履歴は [CHANGES.md](CHANGES.md)、
ビルドとインストールは [BUILD.md](BUILD.md)、
プラットフォームの制約やプロトコルの癖は
[docs/implementation-notes.md](docs/implementation-notes.md) を
参照してください。開発経緯の詳細な記録は別リポジトリ（private）で
管理しています。

## できること

### 声で話して、返信を聞く

- **ボイスメモ**: 側面 PTT ボタン（ホールド）で録音して送信。
  Wi-Fi 直結時は WAV を Noise セッションで送り、返信を画面の
  フキダシに表示して読み上げます。中間返信も表示と同時に
  読み上げます。ターン中の追加送信はキュー（最大5件、FIFO）で
  後送されます
- **有線イヤホン**: センターボタンのクリックでトグル録音
  （開始・終了ビープつき）。ユーザー補助サービス経由で受けます
- **Bluetooth イヤホン**: 1回押しでトグル録音、2回押しで
  録音キャンセル／読み上げ停止と写真撮影して送信
  （左右入れ替え設定あり）。マイクは SCO 経由で録音でき、
  録音中はダウンリンク無音キープアライブで供給停止を防ぎます。
  読み上げ・ビープの出力は A2DP に固定します
  （充電不足時は2回押しが1回押しに化けることがあります）
- **Bluetooth リモコンシャッター**: 2ボタンとも VOLUME_UP を送る
  個体を押下時間で判別し、Android ボタン長押しで PTT 録音
  （離して送信、短押しは破棄）、iOS ボタンは読み上げ停止／
  カメラ画面ではシャッターに割り当てます。画面OFFではキー自体が
  システムに捨てられるため、時計画面（スクリーンセーバー）から
  起こす運用です
- **読み上げ**: システム TTS（声・高さ・速度を設定で調整可能）と
  sanoTTS-jp（端末内合成、設定で切替。既定はシステム）。
  システム TTS 側は端末の優先エンジンを使うため、優先エンジンに
  別アプリの TTS エンジンを選べばその声で読み上げられます。
  開発者の実機では、優先エンジンに
  [chibi-tts-android](https://github.com/niratama/chibi-tts-android)
  （チビTTS、話者 yamato）を選んで実使用中です。
  Google TTS はフォールバックとして使われます。
  端末の優先 TTS エンジンの切替・更新には自動で追従し、
  優先エンジンが初期化に応答しないときは10秒で見切って
  別エンジンへフォールバックします。フォールバック中は設定に
  実際に使っている代替エンジンを表示し、優先エンジンのアプリが
  再び起動できる状態になれば、読み上げ中でないタイミングで
  自動的に戻ります。設定から手動再接続と音声リスト再取得も
  できます（別アプリの TTS エンジンに音声モデルを追加した
  直後の用途）
- **マナーモード**: サイレント／バイブ中は、設定
  「マナーモード時の音」の既定「イヤホン接続中は鳴らす」で、
  有線・BT イヤホン接続中は読み上げ・ビープ・バッジ音を鳴らし、
  未接続なら止めてバイブだけにします。アラームは鳴ります。
  「マナーに従う」「マナーでも鳴らす」も選択できます

### チャットを切り替えて、新着に気づく

- 画面は左右フリックの3ページ（左＝チャット一覧、中央＝メイン、
  右＝メニュー）。設定・エリアリマインダー・アラームは
  メニューから開きます（Note と音声モードは準備中のグレー表示）
- サイドチャット一覧は `display.chats` invoke で送られ、
  一覧ページで切り替えられます。一覧の更新依頼とバッジ判定の
  マーカーは専用サイドチャットが担い、一覧 JSON はチャットへ
  流れません。その ID は定数埋め込みではなく、初期設定で
  `display.chats` の `marker_chat_id` を受け取って端末が
  永続化します。未設定時は更新依頼が現在のチャットへ
  初期設定の依頼として届き、手順は `device.help` の setup 節に
  あります
- 一覧の並びは選択中＞新着バッジあり＞一覧の順。バッジは
  青い点だけ（Web の新着通知と同じ青丸）で、通知 LED も青く
  点滅し（画面 OFF のとき。色は端末の指示ライト設定が優先）、
  開くと消えます。バッジ通知は LED のみ／LED＋バイブ／
  LED＋音を選べ、音はシステムのデフォルト通知音です
- メイン画面は状態別アバター動画（待機タッチ反応、自動回転ON時の
  逆さ演出あり）、返信フキダシ（文字サイズ選択可、操作がなければ
  自動で消える）、履歴、カメラ、読み上げ ON/OFF。
  時計スクリーンセーバーへ落ちるまでの時間は
  30秒／1分／2分（既定）／5分／10分／なしを選べます

### 写真・動画・メディアを扱う

- **カメラ**: 写真は画像のみ送信、動画は最大10秒・無音 MP4 で
  端末向きを回転フラグで伝えます。BT イヤホンの2回押しや
  リモコンシャッターからも撮影できます
- **メディア表示**: チャット中の添付タグ（`[image:…]` /
  `[file:<mime> <path>]` 等）と返信中の `sandbox://workspace/…`
  リンクをフキダシ内の添付チップとして表示し、タップで
  Noise セッション上の `GET /fs/raw/<path>` から取得して
  表示・再生します（画像／音声／動画／テキスト／Markdown、
  音声・動画はタップで即再生）。取得はタップ時のみで、
  workspace 配下＋種別ごとの上限
  （画像4MiB／音声16MiB／動画32MiB／文書512KiB）で制限し、
  私有キャッシュに LRU 約64MiB まで保持します。
  ユーザー側ボイスメモの音声タグだけはチップを出しません

### 暮らしの合図を受け取る

- **アラーム／タイマー**: 「7時に起こして」「10分タイマー」のように
  頼むと `alarm.set` で端末側に設定され、AlarmManager
  （setAlarmClock）でオフライン・画面オフでも鳴ります。
  鳴動はアラーム音＋バイブ＋ラベル読み上げ、画面の停止／
  スヌーズ（5分）ボタンと PTT／イヤホンボタンで停止。
  設定＞アラームで一覧・取消
- **エリアリマインダー**: 設定、または `geofence.set`
  （名前・中心座標・リマインド文、半径200/300/500m・一回だけ・
  きっかけ入る/出る/出入りは任意）でエリアを登録すると、
  出入り時に定型文を送信先チャットへ送ってリマインド返信を
  受けます。送信先は登録ごとに固定でき（`chat_session_id` に
  `"main"` かサイドチャットのUUID、編集ダイアログでも選択可）、
  未指定なら発火時に開いているチャットへ送ります。
  中心座標は一覧・登録応答で読めますが、
  送信文とログには出しません。編集ダイアログの
  「地図で中心を調整」から OpenStreetMap の地図（自前タイル描画、
  中心ピン固定＋半径円、ドラッグ・ズーム）で中心を微調整できます。
  タイルは地図を開いている間だけ取得し（帰属表示あり、
  私有キャッシュ16MiB）、オフライン時はプレースホルダ表示で
  中心の確定自体は使えます
- **地図表示**: 目的地を探してもらって `display.map`
  （緯度経度、任意で名前・注記・半径・ズーム）で送ると、
  その場所を中心に地図画面が開きます。現在地の点と
  目的地までのおおよその距離も出ます。地図をタップすると
  ピンが立ち、「ここについて調べて」（ピンの座標を含む
  定型文を現在のチャットへ送信）や「ここにリマインダー追加」
  （その場所を中心にしたエリア登録）、「次の音声に位置を
  つける」（次のボイスメモの同じターンにピンの位置を添付。
  保持は10分・1回だけ、保持中はメイン画面右上のピン
  アイコンをタッチでキャンセル）ができます。メニューの
  「地図」から現在地中心でも開けます。中心調整の地図でも
  タップでピンを立てて、その位置を中心にできます。
  ピン座標は本人の明示操作でのみ送信し、ログには出しません
- **NFC タグ**: アプリ表示中に未登録タグをかざすと名前と動作
  （ローカル読み上げ／Muse へ定型文送信）を登録でき、
  登録済みタグはかざすとその動作をします。UID は端末内だけに
  保存し、ログと送信文には出しません
- **REON POCKET TAG 温湿度**: 設定で監視を ON にすると TAG の
  BLE 広告を間欠スキャンして温度・湿度・照度raw・加速度raw・
  電池をキャッシュし、`reon.tag.read` で直近値＋鮮度を返します。
  監視は既定 OFF で、TAG のアドレス／シリアルは端末外に
  出しません

### Muse 側から端末を使う（独自コマンド）

invoke の params は BLE・Wi-Fi 両経路でハンドラまで通ります。

| コマンド | 内容 |
|---|---|
| `device.guide` | 端末説明 Markdown の要約（重要制約＋コマンド一覧） |
| `device.help` | 話題別詳細（setup・sends・replies・chats・location・alarms・reminders・map・limits） |
| `display.chats` / `display.badge` | チャット一覧と新着バッジ |
| `display.map` | 目的地を地図画面に表示 |
| `device.led` | 通知LEDの点灯・消灯（新着LEDの動作確認用） |
| `device.location` | 最終既知位置を精度・鮮度つきで即返し＋単発測位 |
| `alarm.set` / `alarm.cancel` / `alarm.list` | アラーム／タイマー |
| `geofence.set` / `geofence.cancel` / `geofence.list` | エリアリマインダー |
| `reon.tag.read` | REON POCKET TAG の直近値 |
| `device.health` | 端末の状態 |
| `display.card` | 受理のみ（描画は未実装） |

### 接続のしくみ

- **Wi-Fi 直結（Phase 2）**: wifi 申告、X25519 + Noise XX
  セッション、link.register、ボイスメモ往復、返信表示、
  ブート自動開始、BT / Wi-Fi 復旧。常駐はフォアグラウンド
  サービス＋電池最適化除外（設定画面から除外を要求できます）。
  ベンダー省電力（DuraSpeed等）がバックグラウンドを止める
  機種では、白リスト登録か省電力機能自体のOFFが必要です
  （開発機は2026-12-27にDuraSpeed自体をOFF）。
  切断・再接続待ちの間はメイン画面と設定＞接続に
  理由（DNS失敗・タイムアウト・認証失敗など）と再試行までの
  目安を表示します
- **BLE フォールバック（Phase 1）**: ペアリング v5、
  provision_v2、token proof、デバイスセッション、LC3 音声
  （16 kHz）。実効上限は約 420 B/s（DLE 未交渉）のため、
  リアルタイム音声は Wi-Fi 経路が本命です

## 未実装・残件

- Note 機能（長時間録音＋転送して要約依頼）は計画のみで、
  メニューの項目は準備中です
- リアルタイム通話は未実装です（AEC の可用性は確認済み）
- バッジのバイブ（短2回振動）の実機確認、マーカー用チャットID
  初期設定の同期後確認、地図表示（中心微調整・`display.map`）の
  実機確認、`device.led` での新着LED動作確認など、
  細部の実機確認が残っています
- 未決・残件の詳細は private 記録側の TODO で管理しています

## ライセンスと出典

このアプリは Apache License 2.0 で公開します（[LICENSE](LICENSE)）。

### プロトコルと参照実装

- [facebookincubator/muse-gadget-sdk](https://github.com/facebookincubator/muse-gadget-sdk)
  （Apache License 2.0、ローカル参照コミット `6a1630e`）—
  プロトコル仕様と ESP32 / Linux 参照実装の
  出典。本リポジトリのコードは、その仕様・参照実装を調査して
  Android（Kotlin）向けに再実装したもので、ペアリングと
  デバイスセッションのロジックは ESP32 / Python 参照実装の
  移植を含みます
- [meta/muse-gadget-sdk](https://github.com/meta/muse-gadget-sdk)
  （Apache License 2.0）— 新しい公式リポジトリ。リアルタイム通話の
  実装形（Noise セッション上の `/voice/realtime`、半二重
  フォールバック）の確認に使いました。公式repoの更新は
  2026-12-26 に main `7765e00` まで確認済みです

### 同梱・組み込みの第三者コンポーネント

- **LC3 コーデック**: 公式 SDK 同梱の `android/lc3-kotlin`
  （Meta による Google liblc3 の Kotlin 翻訳、Apache License 2.0）を
  `app/third_party/lc3-kotlin/` に無改変で取り込み
  （LICENSE / NOTICE 同梱、由来は同ディレクトリの `VENDORED.md`）
- **Material Symbols アイコン**（outlined）: Google LLC、
  Apache License 2.0。公式
  [google/material-design-icons](https://github.com/google/material-design-icons)
  の SVG からベクタードロアブル
  （`app/app/src/main/res/drawable/ic_*.xml`）へ変換して同梱し、
  各ファイルにライセンス表記を入れています
- **OpenStreetMap タイル**: 地図画面のタイルは
  [OpenStreetMap](https://www.openstreetmap.org/copyright)
  （© OpenStreetMap contributors、ODbL）から、地図を開いている
  間だけ取得します。画面に帰属表示を出し、妥当な User-Agent を
  付け、私有キャッシュに保持します。コードの同梱はありません
- **sanoTTS-jp**: コードは MIT（取り込み Open JTalk 部は修正 BSD）、
  モデル重みは専用ライセンス `LicenseRef-sanoTTS-jp-Model-1.0`。
  重みと辞書はリポジトリに含めず、ビルド時に
  [ayutaz/sanoTTS-jp](https://github.com/ayutaz/sanoTTS-jp) から
  取得します（[BUILD.md](BUILD.md) 参照）。APK には
  `assets/sanotts/NOTICE.txt` を同梱し、設定画面にクレジットを
  表示します

### 参考にした実装・記事

コードの流用はなく、設計と実測知見の参考です。

- [haiatto/museStopWatch](https://github.com/haiatto/museStopWatch)
  （自作部分は MIT、フォークした SDK は Apache-2.0）—
  ボイスメモ方式、SSID プロビジョニング、端末内読み上げの
  運用形の参考
- [wtnbgo/muse-gadget-ios](https://github.com/wtnbgo/muse-gadget-ios)
  （MIT）— wifi_scan のダミー必須、Noise nonce の
  big-endian など実測の癖の参考
- [hypery11/muse-gadget-everywhere](https://github.com/hypery11/muse-gadget-everywhere)
  （Apache-2.0）— Android 端末をガジェット化する別路線の参考
- [obviyus/rpp-web](https://github.com/obviyus/rpp-web)（MIT）—
  REON POCKET TAG の BLE 広告形式の調査元
- [niratama/chibi-tts-android](https://github.com/niratama/chibi-tts-android)
  （コード・モデル・辞書すべて Apache-2.0）— Android 標準の
  TTS サービスとして動作する別アプリ。端末の優先 TTS エンジンに
  選ぶと、本アプリの読み上げがその声になります（開発者の実機で
  話者 yamato を実使用中）。本アプリには同梱していません
- gpsnmeajp さんの Muse Gadget SDK 調査レポート
  （[gist](https://gist.github.com/gpsnmeajp/55b116ce7731f58eb90121767b32061c)）—
  SDK の細部の調査参考。ライセンス表記は確認できていません
- [tomorrow56 さんの Qiita 記事](https://qiita.com/tomorrow56/items/97c90ce2b552d64f6a05)、
  [szkm555 さんの note 記事](https://note.com/szkm555/n/n07b6b19a9b58) —
  ボイスメモ方式と字幕のみの標準仕様、読み上げは端末側
  フックという整理の参考。ライセンス表記は確認できていません
