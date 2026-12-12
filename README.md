# atom-muse-gadget

初代 Unihertz Atom（Android 9）を、Muse の BLE ガジェットとして動かすための
Android アプリです。公式の Muse Gadget SDK（ESP32 / Linux 向け）のプロトコルを
調査し、Android アプリとして再実装しました。

側面の PTT ボタンを押して話しかける、電話中継型（Atom ⇄ スマートフォンの
Muse アプリ）のガジェットです。

## 状態（2026-12-12、v0.5.0-m2）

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
LC3 エンコーダのスモーク検証は `app/test-lc3.sh` です。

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
