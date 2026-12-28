# JARVIS — XREAL AURA 向け音声キーボード

**話すだけでなく、声で直す。納得してから確定する。**

JARVIS は、XREAL AURA（Android XR）で文章の入力・修正・確定を音声中心に行うための Android IME（入力方式）です。

Voice-first Android IME for XREAL AURA. Dictate, edit and commit text using your voice.

## なぜ作ったのか

XR で音声入力をしていても、誤変換を直すために小さなキーボードを操作したり、手を止めたりする必要がありました。家事などで手がふさがる場面でも、文章を直すところまで音声で完結できないか。そこから JARVIS を作りました。

通常の音声入力との違いは、文字起こしした結果を直接入力欄に入れず、IME 内の**未確定の下書き**に保持することです。ユーザーが修正し、明示的に確定するまで入力先は変更しません。

## できること

1. 入力欄を開いて JARVIS を選び、音声入力セッションを開始する。
2. 話した内容が下書きに追加される。
3. 声で誤変換を修正・取り消しする。
4. 確定の指示で、下書きを現在の入力欄に挿入する。

例えば、次のように音声だけで修正まで行えます。

```text
発話：今日は病院に行きます。
下書き：今日は病院に行きます。

発話：ジャービス、病院を美容院に変更
下書き：今日は美容院に行きます。

発話：ジャービス、確定
→ 入力欄：今日は美容院に行きます。
```

### 音声コマンド

| 発話 | 動作 |
| --- | --- |
| ジャービス、病院を美容院に変更 | 下書き内で対象が1か所だけ一致した場合に置換 |
| ジャービス、元に戻して | 直前の下書き操作を取り消す |
| ジャービス、確定 | 安全な入力欄に下書きを挿入し、セッションを終了 |
| ジャービス、文字として入力：ジャービス、確定 | コマンドではなく、コロン以降の文を追加 |

「ジャービス」はセッション中の認識結果に対するコマンドの合図であり、常時待ち受けのウェイクワードではありません。最初の入力欄の選択とセッション開始は手動操作です。アプリの送信ボタンを押したり、外部アプリを自動操作したりする機能はありません。

## 現在の開発状況

**実機確認済みの基準版：0.9.5（versionCode 19）**

- XREAL AURA で音声入力、下書きの修正、音声確定を確認済み。
- 初回の端末登録後は Mac や USB 中継を必要としません。AURA を再起動しても登録が残り、入力から確定まで実機で動作しました。
- 通常画面の試験用ボタンと接続先情報を整理し、日常利用に必要な操作を優先しています。
- 文字起こしの結果は取得時の実機試験で体感約5〜7秒。自然な短い間には対応しますが、長い無音で発話が分割される場合があります。

現在は個人利用向けの MVP であり、一般向けのホストサービスや Google Play 配布は行っていません。接続先は自分で管理する必要があります。

次の改善は、XR で次に話せる状態がひと目で分かる表示、ピンチ操作回数の削減、下書きの見やすさ、任意の音による合図です。これらには開発中のブランチがあり、基準版とは別に実機での検証が必要です。

開発の背景と実機検証の経緯は [Zenn の開発記事](https://zenn.dev/tet0h/articles/xreal-aura-jarvis) にもまとめています。

## アーキテクチャ

```mermaid
flowchart LR
    subgraph AURA["XREAL AURA / Android IME"]
        Mic["マイク"] --> Capture["発話検出・WAV"]
        Draft["未確定の下書き・音声コマンド"] -->|明示確定| Editor["他アプリの入力欄"]
    end
    Capture -->|HTTPS / 音声のみ| Relay["Cloud Run 中継"]
    Relay <-->|端末認証・日次上限| Auth["Firestore"]
    Relay -->|認証・利用枠確認後| STT["Gemini 3.5 Transcribe"]
    STT --> Relay
    Relay -->|文字起こし結果| Draft
```

- **Android IME:** Kotlin / Android SDK / Android 標準 View。 `InputMethodService` で独自キーボードとして動き、明示的な確定で `InputConnection.commitText()` を使用します。
- **録音:** `AudioRecord`、16-bit mono PCM を WAV に変換。音量に基づく発話検出、最大約0.3秒の発話前バッファ、約1秒の無音終了、最大8秒の発話。
- **中継:** Node.js / Docker / Cloud Run（東京リージョン）。Firestore で登録端末と日次利用枠を管理します。
- **認識:** Google Cloud 版 Gemini 3.5 Transcribe（global、同期 GenerateContent）。日本語指定と `customVocabulary` の「ジャービス」という認識ヒントで固有のコマンド名を認識しやすくしています。コマンドの判定・下書き操作は端末側で実行します。

## 開発環境と動かし方

必要なもの：JDK 17、Android SDK Platform 35、Build Tools 35、Platform-Tools、Node.js 22 以上、OpenSSL（ローカルモック用）。

```sh
git clone https://github.com/tet0-h/jarvis-voice-ime.git
cd jarvis-voice-ime
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
node --test gateway/*.test.mjs
```

Android SDK の設定や、AURA の USB デバッグ・IME 有効化は [セットアップ手順](docs/setup.md) を参照してください。ビルドされた APK は `app/build/outputs/apk/debug/app-debug.apk` です。既存の登録済み版を上書きする場合は署名の一致が必要になります。

### まずはモックで試す（外部認識 API 不使用）

AURA を USB 接続し、APK を導入して JARVIS を入力方法として有効にします。PC 側で次を起動します。

```sh
bash scripts/start-usb.sh mock
```

IME の試験ツールにある手動録音から短いダミー発話を送信すると、中継は固定文を返します。確定するまでは入力欄が変わらないことを確認してください。終了するには中継を Ctrl+C で停止します。詳しくは [中継プロトコル](docs/gateway-protocol.md) と [開発・試験手順の記録](docs/development-history.md) を参照してください。

### 実際の文字起こしを使う場合

現行版は自分で管理する Google Cloud プロジェクト、Cloud Run 中継、Firestore、Vertex AI の利用権限と端末登録を必要とします。作者の実運用サービスを共用する仕組みではありません。

[Gemini への移行・認識構成](docs/personal-vertex.md)、[登録・失効・利用枠の設計](docs/personal.md)、[日常運用](docs/daily-operation.md) を参照してください。これらには開発時の既存環境を対象とした記録が含まれるため、新規利用者は古いプロバイダーや試験環境の設定をそのまま適用せず、現行コードと構成を照合してください。新規利用者向けの完全なクラウド構築ガイドは今後整備する予定です。

## プライバシー・安全性

- 音声キャプチャは利用者が開始したセッション中のみ行います。録音・送信中の停止、入力欄の変更、IME 非表示、秘密欄などの条件で安全側に終了します。
- 認識先には短い音声データを送信します。入力欄や下書き全体を認識 API に渡しません。JARVIS 自身は音声・認識文を永続保存しません。
- 実運用中継では登録端末の認証が必要です。端末資格は Android Keystore を使って保護し、サーバー側にはハッシュを保持します。API キーや作者の接続先はリポジトリに含めません。
- 既定の個人利用構成では1発話最大8秒、1セッション最大8発話・2分、全端末合計1日60発話。日次枠は請求総額の上限ではありません。Google Cloud の利用料がかかり、認識処理は日本国内に限定されません。事業者側のデータ処理については [Google Cloud のデータガバナンス](https://docs.cloud.google.com/gemini/platform/models/data-governance) を参照してください。
- JARVIS は個人制作のプロジェクトであり、XREAL の公式アプリではありません。XREAL AURA は防水ではないため、使用時は水・液体を避け、[公式の安全上の注意](https://tutorials.xreal.com/ja/docs/aura/safety-warranty/) と [お手入れガイド](https://tutorials.xreal.com/ja/docs/aura/care-maintenance/cleaning/) に従ってください。

## ドキュメント

- [AURATHON 開発マイルストーンと実機比較シート](docs/aurathon/)
- [仕様書](SPEC.md)
- [開発・試験手順の履歴](docs/development-history.md)
- [実機検証（フェーズ1）](docs/phase1-validation.md) ／ [音声コマンド（フェーズ2）](docs/phase2-validation.md)
- [録音境界の診断](docs/recording-diagnostics.md)
- [日常利用の UX 改善](docs/daily-ux.md)
- [設計上の判断](docs/decisions.md)

## ライセンス

JARVIS のオリジナルコードとドキュメントは [MIT License](LICENSE) で提供します。同梱の Gradle Wrapper などの第三者コンポーネントには、それぞれのライセンスが適用されます。[Third-party notices](THIRD_PARTY_NOTICES.md) を参照してください。
