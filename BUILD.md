# ビルドとインストール

Atom Gadget のビルド手順です。できることの説明は
[README.md](README.md) を参照してください。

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

## sanoTTS-jp の素材取得（ビルド前に必須）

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

## 署名とインストール

署名鍵 `app/debug.keystore` はリポジトリに含めていません
（無ければビルド時に自動生成）。上書きインストールで
identity・トークン・設定などのデータを保持するには、
常に同じ鍵で署名してください。鍵を失うと
`INSTALL_FAILED_UPDATE_INCOMPATIBLE` で更新できなくなります。
鍵ファイル自体は公開・共有しないでください。

```sh
adb install -r app/atomgadget-m0-debug.apk
```

インストール時に `force-stop` しないでください
（イヤホンボタン用のユーザー補助設定が OFF になります）。
`install -r` のみの上書きでは設定は保持されます。
インストール後はユーザー補助「Atom Gadget イヤホンボタン」が
ON のままか確認してください。

常駐の前提はフォアグラウンドサービス＋電池最適化除外です。
ベンダー省電力（DuraSpeed等）がバックグラウンドを止める
機種では、白リスト登録か省電力機能自体のOFFも必要です
（開発機は2026-12-27にDuraSpeed自体をOFFし、白リスト前提は
外れました）。

## テスト

純 JVM テストが `app/test-*.sh` にあります（Android 不要、
exit 0 = 全合格）:

- プロトコル: `test-pairing.sh` / `test-mg.sh` / `test-noise.sh`
  （公式 SDK のテストベクトルと Linux Python 参照実装を使うため、
  SDK クローン `muse-gadget-sdk/` が別途必要。
  noise は `cryptography` 入り Python も必要）
- 音声・セッション: `test-lc3.sh` / `test-voice.sh` / `test-w4.sh` /
  `test-headset.sh` / `test-aec.sh`
- UI・機能: `test-avatar.sh` / `test-ui.sh` / `test-camera.sh` /
  `test-guide.sh` / `test-location.sh` / `test-nfc.sh` /
  `test-geofence.sh` / `test-alarm.sh` / `test-reon.sh`
- TTS: `test-sanotts.sh` / `test-system-tts.sh`

## ブランチ

- `main`: 現行版（v0.20.35）。sanoTTS-jp はここにマージ済みです
- `voicevox-spike`: VOICEVOX core 試行。声は良かったものの
  実機合成が RTF 4.0（7.2秒の音声に約29秒）で実用外のため
  **未マージ**。大容量バイナリ（モデル・辞書、約166 MB）は
  `app/voicevox/` に置く想定で gitignore 対象です
  （取得はブランチ側の `app/fetch-voicevox.sh`）
