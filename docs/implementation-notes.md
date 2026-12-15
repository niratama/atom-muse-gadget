# 実装メモ

Atom（初代 Unihertz Atom、Android 9 / MediaTek スタック）で踏んだ、
再現性のある制約とプロトコルの癖のまとめです。
経緯の詳細は private 記録リポジトリの番号付き記録を参照してください。

## BLE / ペアリング

- 広告アドレスは RPA で約15分ごとに回転し、アプリからアドレス種別を
  選ぶ公開 API はない。セットアップは1つのアドレスの有効期間内に
  終える必要があり、アプリ再起動や再インストールで CDM の紐付けは
  無効になる（古いデバイスエントリは削除推奨）。
- 広告構成は起動時に確定してそのランでは変更しない（広告凍結）。
  セットアップ済み後に musegadgets 広告一本にするとアプリが
  接続に来ない。Link ターン（mfg 0x03）を残す形が正しい。
- GATT サービスは `onServiceAdded` を待って1つずつ追加すること。
  一括で `addService` を呼ぶと CCCD の handle 対応が壊れ、
  通知購読の書き込みがフレームワークで消失する場合がある。
- `request_status` の応答は change_data_type（コーデックラベル）の
  フレームを先頭に置くこと。対応コマンド一覧と取り違えられる
  並びにすると、アプリ側が誤ったコマンド集合を確定させる。
- セットアップ JSON は Link サービスだけでなく musegadgets
  サービスにもトンネルされる場合がある
  （Control 書き込み / Data 通知）。両経路処理できるようにする。
- `device_info` の MAC は全小文字でないと pairing_ready の後に
  停滞する。`pairing_protocol: 5`（`pairing_version` ではない）、
  `firmware_version` 必須。
- BLE 経路の実効上限は約 420 B/s（DLE 未交渉で LL ペイロード 27 B、
  接続間隔 48.75 ms、HCI スヌープで確定）。
  音声は LC3 16 kbps ＋厳密 ack ペーシング（飛行中通知は最大1本）で
  「送ったものは全部届く」形にしているが、速度は出ない。
  BLE はフォールバック専用。

## Wi-Fi 直結（Noise セッション）

- `wifi:"optional"` + `wifi_auth:["open","psk","sae"]` +
  `mgcommands:1` 併存で、アプリが SSID 入力を出す。
- `wifi_scan` 応答にはダミー1件
  （"Use current connection"）が必須。実 SSID はキャッシュ済み
  スキャン結果から追加できる（位置情報なしではダミーのみに劣化）。
- Noise は `Noise_XX_25519_AESGCM_SHA256`。**nonce IV は
  big-endian**（公式実装の癖）。X25519 は純 Kotlin 実装
  （定数時間ではない。静的鍵は接続ごと新規で、本人性は
  bearer トークンが担保するため許容）。
- WebSocket URL の `vm_id` はハイフンを `%2D` エンコードしない。
- 返信捕捉の待ち条件は settled（タスク終了＋猶予）または
  「テキストあり＋complete」または期限。complete 単独だと
  空ターンが閉じて返信を取り逃がす。親判定は空文字列を
  不在として扱う（Python `or` 意味論）。
- トークン refresh は Wi-Fi 別キーにのみ保存し、BLE 資格情報を
  上書きしない。401/403 のみ認証死として扱い、一時失敗は
  バックオフ再試行。

## 送信形式

- 写真は画像のみ（`message:""`、`items` に image のみ）で届く。
  画素は端末側で回転して正立済み（インカメラは鏡像）。
- 動画は無音 MP4（最大10秒、長辺約640 px）。画素は回転せず、
  向きは MP4 回転メタデータフラグが持つ。表示側はフラグを
  尊重すれば正立するが、フラグを無視する認識系では横向きに
  見えるため、`device.guide` にその注意書きを入れている。
- ボイスメモ・写真・動画・テキストはターン中でも送信キュー
  （最大5件）に入り、ターン終了ごとに1件ずつ送られる。
  キュー内アイテムは投入時のチャット宛てに固定される。

## TTS

- リアルタイムでまともに喋らせるなら純正 Google TTS が本命
  （声・高さ・速度は設定で調整可能）。
  VOICEVOX core は実機 RTF 4.0、Marmalade TTS（Kokoro）は
  処理が追いつかず音がぶつ切れで、どちらも不採用。
- sanoTTS-jp は端末内合成の代替エンジンとして同梱。
  半角英字・単独数字・記号は無音脱落するため、sanoTTS 経路のみ
  前処理で読み替える（英字含み英数字→全角、数字→漢数字読み、
  小数→「点」、記号→カナ読み、通貨後置）。
  システム TTS には元のテキストをそのまま渡す。
- モデル・辞書はリポジトリ外（`app/fetch-sanotts.sh` で取得）。
  詳細は README のビルド節。

## UI / 操作

- イヤホンボタンは MediaSession では取得できず、
  AccessibilityService の `onKeyEvent` で取る。
  押下中はマイク信号がショートして無音になるため、
  長押し PTT ではなくクリックのトグル録音が正解。
  ユーザー補助は `force-stop` で OFF になるので、
  インストールは `install -r` のみにする。
- アバター動画（TextureView）は `INVISIBLE` で生成すると
  SurfaceTexture が作られず再生されない。常時 `VISIBLE` +
  alpha で隠す。
- 左右フリックは水平優位（48 dp 以上かつ垂直の2倍以上）の
  ときだけ判定し、縦スクロール・タップ・長押し・なで反応と
  競合させない。録音開始時はどのページからでもメインに戻る。

## 位置情報

- SDK に位置情報の仕組みはないため、`device.location`
  独自コマンドで実装。invoke は同期実行なのでブロックせず、
  最終既知位置を精度・鮮度（`age_s` / `accuracy_m`）つきで
  即返し、単発測位を蹴ってキャッシュを更新する
  （次回呼び出しで新しい fix が返る）。常時測位はしない。

## ビルド環境

- Gradle プロジェクトファイルは残してあるが、現行ビルドは
  `app/build-manual.sh`（kotlinc 直接実行）。
  Gradle デーモンは `JAVA_TOOL_OPTIONS=-Djava.net.preferIPv4Stack=true`
  で動くことを確認済みだが、依存取得には proxy 設定と
  CA 登録が要るため未移行。
- 署名鍵 `app/debug.keystore` はローカル管理。
  失うと上書き更新ができなくなる（README 参照）。
