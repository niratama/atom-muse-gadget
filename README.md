# atom-muse-gadget

初代 Unihertz Atom（Android 9）を、Muse の BLE ガジェットとして動かすための
Android アプリです。公式の Muse Gadget SDK（ESP32 / Linux 向け）のプロトコルを
調査し、Android アプリとして再実装しました。

側面の PTT ボタンを押して話しかけるガジェットです。Phase 1 は電話中継型
（Atom ⇄ スマートフォンの Muse アプリ、BLE）、Phase 2 で Atom 自身の
Wi-Fi から直接 Noise セッションを張る直結型になりました（BLE は
フォールバックとして併存）。

## 状態（2026-12-14、v0.16.3）

- Phase 2 Wi-Fi 直結: wifi 申告（W0）、X25519 + Noise XX セッションと
  link.register（W1）、ボイスメモ往復＋返信表示・日本語 TTS（W3）、
  ブート自動開始・BT/Wi-Fi 復旧などの実用化（W4）まで実機確認済み
- イヤホンボタン（ユーザー補助経由、クリックでトグル録音＋ビープ音）、
  アバター表示・モーション・状態別割り当て、UI リデザイン（返信バブル・
  履歴・コピー・スクリーンセーバー）、サイドチャット切替、全返信読み上げ、
  TTS キュー、ペアリング案内まで実装済み（v0.11〜v0.13 系）
- アバター状態アニメーションの MP4 動画再生・待機タッチ反応、サイド
  チャット一覧 JSON 取り込み＋メイン画面ピッカー（v0.14 系）
- カメラ撮影（写真は画像のみ送信、動画は最大10秒・無音 MP4、端末向き
  反映）、ターン中の送信キュー（v0.15 系）
- `device.guide`（端末説明 Markdown、動画回転フラグの注意書き）と
  `device.location`（最終既知位置を精度・鮮度つきで即返し＋単発測位）
  （v0.15.5〜v0.16 系）
- BLE 経路の実効上限は約 420 B/s（DLE 未交渉・接続間隔 48.75 ms、
  HCI スヌープで確定）。リアルタイム音声は Wi-Fi 経路が本命
- 以下は Phase 1 時点の記録（2026-12-12、v0.5.0-m2）

- ペアリング v5（ECDH + AES-256-GCM、PTT 押下による確認）: 実機で完走
- provision_v2 による資格情報の受け取り・保存: 完了
- 運用プロトコル（musegadgets）: token proof **VALID**、Muse アプリで
  「接続済み・設定完了」
- デバイスセッション（cmd 0x89）: hello → credentials → state open →
  link.register まで実機で確立
- PTT シグナリング（gesture / change_data_type / stop_mic）: 実機で確認済み
- 音声フレーム: LC3（16 kHz mono、10 ms / 40 B）で実装済み（v0.5.0）。
  Muse アプリが audio_codec=LC3 を設定することは実機で確認済み。
  PTT 発話が文字起こしまで届くかの実機確認が次の作業

## 実装メモ（プラットフォームの制約）

Atom（MediaTek スタック）で踏んだ、再現性のある制約です。

- 広告アドレスは RPA で約15分ごとに回転し、アプリからアドレス種別を選ぶ
  公開 API はない。セットアップは1つのアドレスの有効期間内に終える必要が
  あり、アプリ再起動や再インストールで CDM の紐付けは無効になる。
- GATT サービスは `onServiceAdded` を待って1つずつ追加すること。一括で
  `addService` を呼ぶと CCCD の handle 対応が壊れ、通知購読の書き込みが
  フレームワークで消失する場合がある。
- `request_status` の応答は change_data_type（コーデックラベル）のフレームを
  先頭に置くこと。対応コマンド一覧と取り違えられる並びにすると、アプリ側が
  誤ったコマンド集合を確定させる。
- セットアップ JSON は Link サービスだけでなく musegadgets サービスにも
  トンネルされる場合がある（Control 書き込み / Data 通知）。

## ビルド

Gradle は使わず、`app/build-manual.sh` が kotlinc → d8 → aapt2 → apksigner を
直接回します。必要なもの: JDK 17、Android SDK（platform 34 / build-tools）。
署名鍵 `app/debug.keystore` はリポジトリに含めていません（ローカル管理）。
上書きインストールでデータを保持するには、常に同じ鍵で署名してください。

ベクトル検証は `app/test-pairing.sh` / `app/test-mg.sh` で、公式 SDK の
テストベクトルを参照します（SDK のクローンが別途必要です）。
LC3 は `app/test-lc3.sh`、Noise 相互運用は `app/test-noise.sh`、
ボイスメモ／返信追跡は `app/test-voice.sh`、W4 判定ロジックは
`app/test-w4.sh`、イヤホンは `app/test-headset.sh`、アバターは
`app/test-avatar.sh`、UI 判定は `app/test-ui.sh` です。

## ライセンスと出典

このアプリは Apache License 2.0 で公開します。

プロトコル仕様と参照実装は Meta の公式リポジトリ
[facebookincubator/muse-gadget-sdk](https://github.com/facebookincubator/muse-gadget-sdk)
（Apache License 2.0）に基づきます。本リポジトリのコードは、その仕様・
参照実装を調査して Android（Kotlin）向けに再実装したもので、ペアリングと
デバイスセッションのロジックは ESP32 / Python 参照実装の移植を含みます。

LC3 コーデックは SDK 同梱の `android/lc3-kotlin`（Meta による
Google liblc3 v1.1.3 の Kotlin 翻訳、Apache License 2.0）を
`app/third_party/lc3-kotlin/` に無改変で取り込んでいます
（LICENSE / NOTICE 同梱、由来は同ディレクトリの `VENDORED.md`）。

作業記録（実機デバッグの経緯）は別リポジトリ（private）で管理しています。
