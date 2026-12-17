# クラウド Gemini 音声試験（0.7.0-cloud-voice、versionCode 11）

0.7 の短時間試験は停止・非公開化済み。USB なしの AURA で実認識4回が HTTP 200。確定直前に5分の期限となり挿入は未確認。[0.8 の個人用](personal.md)は別環境で運用する。新しい環境での実 API、鍵の用意、課金、アップロード、公開、端末更新はそれぞれ承認を得てから進める。

## 試験の境界

| 項目 | 固定応答 | クラウド Gemini |
|---|---|---|
| 起動 | gateway/Dockerfile、cloud/run.mjs | gateway/voice.Dockerfile、cloud/voice.mjs |
| 管理 | cloud/admin.mjs | cloud/voice-admin.mjs |
| 認証ファイル | .jarvis-host、JARVIS-HOST-TEST-1 | .jarvis-voice、JARVIS-CLOUD-VOICE-1 |
| POST と X-Jarvis-Mode | /v1/transcribe、host-test | /v1/voice、cloud-voice |
| Firestore | jarvisHostTrials | jarvisVoiceTrials |
| 上流 | なし | 同意した発話ごとに最大1回 |

設定ファイルは UTF-8 で形式名、正規の HTTPS エンドポイント、端末別の小文字16進64桁トークン、失効時刻（Unix ミリ秒）の順に各1行。新経路は標準ポートの *.run.app だけを許可。Android は標準 TLS 検証を使い、個別の Android Keystore 鍵で設定を暗号化する。設定を保存しても録音は始まらない。選択した経路・接続先・資格・期限が同じ状態で20秒以内にもう一度押した場合だけ開始。設定変更、IME 非表示、取消、権限消失、期限切れの結果は破棄する。

- 中継は認証後に mono PCM16 WAV（16 / 44.1 / 48 kHz、最大8秒、768044バイト）を検証。デプロイ時に指定する絶対期限は起動時点から最大15分先、文書は初期化から5分、端末セッションは最大2分。最も早い期限が優先される。
- 全端末・全インスタンスが同じ試験 ID を使用。Firestore の1文書で資格・送信先・稼働・期限・残数を再照合し、トランザクションで残数を1減らす。確定応答を受け、失効や停止を再確認した場合だけ上流を呼ぶ。最終結果を返す前にも再照合。失敗、応答不明、切断でも枠は戻さない。総計4回、音声最大32秒相当。時間切れや取消でも上流へ届いた分は課金され得る。上流の自動再試行、固定応答への切替、別モデルへの変更は行わない。
- 401 認証不一致、403 HTTPS 不備、404 経路違い、409 モード違い、410 停止・期限切れ、413 サイズ不正、429 枠切れ・処理中、502 上流異常、503 ストア異常。応答待ちの上限は中継全体で12秒。切断・タイムアウト時は応答がない場合もある。
- 既存 USB 経路と同じ [Gemini 3.5 Transcribe](https://aistudio.google.com/docs/models/gemini-3.5-transcribe) を指定。Interactions API、Api-Revision 2026-05-20、ja-JP、逐語、認識ヒント「ジャービス」、[store: false](https://aistudio.google.com/docs/interactions-overview#data-storage-retention)。入力欄や下書きは送らない。上流の JSON は最大64 KiB、文字起こしは最大4000 UTF-16 コード単位。ログと DB に音声・原文・鍵・生トークンを記録しない。事業者の安全監視、保持条件、処理地域は別途確認。東京リージョンは Cloud Run と Firestore の配置範囲。

## ローカル確認

```sh
node --test --test-name-pattern='cloud voice' gateway/cloud.test.mjs
node --test gateway/*.test.mjs
./gradlew --offline :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

Node テストは実際の管理 CLI と中継を独立プロセスで起動し、起動前にメタデータ、Firestore、認識先だけをテスト用通信に差し替える。待受はループバックに限定。全リクエストの形式、予約後残数 3 → 2 → 1 → 0、2プロセス競合、再起動、失効・停止中の応答破棄、切断、上流失敗、DB 障害、確定応答の欠落を確認する。テスト用の URL 変更機能を実行イメージに含めない。

Android は JDK 17、SDK 35、既存の依存キャッシュが必要。出力は app/build/outputs/apk/debug/app-debug.apk。CloudVoiceTest は設定の取り違えと不正 URL、同意の対象、4回制限、置換と明示確定を検証する。

### ローカル検証記録

- Mac の Node 26.15.0 と OpenSSL 4.1.0 で中継35件中34件合格、失敗なし。Firestore エミュレータが必要な任意の1件は未実施。ローカルの使い捨て証明書で HTTPS 終端を模擬し、未信頼時の接続拒否、未認証401、認証済み200、認識中の試験期限切れ410を確認。テスト用証明書はそのリクエストだけで信頼し、実端末の信頼設定は変更していない。
- Linux AMD64 の音声専用コンテナをネットワークなしで起動。Node 24.24.0、UID 1000、設定不足で起動拒否、専用経路の未認証401、固定応答経路404、正常停止を確認。別の一時コンテナで管理 CLI と模擬上流の競合・取消試験2件も合格。従来の固定応答イメージは umask 077 とコピー先 0700 の両ケースで起動を確認。
- Mac に JDK と Android SDK 35 が見当たらず Gradle は Java 起動前に停止。今回の APK 生成、Android テスト、AURA、実環境の TLS 終端、Firestore、Secret Manager、Gemini の確認は未実施。

## 実試験前に決めること

1. 専用プロジェクト、請求先、クレジット対象、利用予算、停止担当、試験時間、音声送信の同意を確認。対象のモデル・API リビジョンが利用可能か、[Gemini の価格](https://ai.google.dev/gemini-api/docs/pricing)・最小課金単位・利用規約を確認する。上流4回は請求額の上限ではない。Cloud Run、認証拒否を含む Firestore 読み取り・書き込み、Secret Manager、ビルド、イメージ保存、転送、ログも費用要因。
2. 東京 asia-northeast1 に専用 Firestore Native 既定 DB、Artifact Registry、非公開の Cloud Run サービスを用意する。前回の固定応答用バンドルや trial.sh は使用しない。専用実行アカウントは datastore.databases.get、datastore.entities.get と update、[対象シークレットだけの読み取り](https://docs.cloud.google.com/run/docs/configuring/services/secrets)に限定。管理者だけに文書作成権限を追加。API 用途を制限した試験専用キーを Secret Manager で管理し、数値バージョンを固定して JARVIS_VOICE_API_KEY に注入する。値を端末、シェル履歴、ファイル、コマンド引数、ビルド、Git に入れない。
3. 承認済みの公式 Node Linux イメージのダイジェストを NODE_IMAGE に指定し、リポジトリのルートで `DOCKER_BUILDKIT=1 docker build --platform linux/amd64 --network none --build-arg NODE_IMAGE="$NODE_IMAGE" -f gateway/voice.Dockerfile -t "$IMAGE" gateway`。専用の ignore ファイルを使用。アプリ部分は voice.mjs、speech.mjs、firestore.mjs、wav.mjs、interaction.mjs の5ファイル。承認後にイメージを登録しダイジェスト固定で非公開デプロイ。ポート8080、同時実行1、最小0・最大1インスタンス、タイムアウト15秒を想定する。
4. サービスと管理端末で同一の JARVIS_PROJECT と新規の JARVIS_TRIAL（voice- に続けて小文字英数字・ハイフン8～40文字）を使用する。サービスには JARVIS_CLOSE_MS（現在から15分以内の絶対時刻）、JARVIS_ENABLE_TRANSCRIBE=gemini-3.5-transcribe と上記シークレット参照が必須。Cloud Run の K_SERVICE、K_REVISION、PORT を使用する。未設定・エミュレータ併用は起動拒否。試験中に試験 ID や期限を変更しない。
5. 新規のサービス URL、IAM と監査・ログ設定、端末更新の許可と既存署名を照合。作業者は承認された環境でのみ以下を実行。URL は確認済みのサービスの起点（パス・末尾スラッシュなし）。初期化時点で5分が始まる。

```bash
set +x
set -o pipefail
umask 077
DIR="$(mktemp -d)"
voice_admin() {
  gcloud auth print-access-token --project="$JARVIS_PROJECT" |
    node gateway/cloud/voice-admin.mjs --cloud "$@"
}
voice_admin init "$URL"
voice_admin issue aura "$DIR/aura.jarvis-voice"
```

6. 承認済みの安全な経路で対象端末にだけ渡す。JARVIS の「クラウド Gemini（有料試験）」で専用ファイルを選び、URL を照合して保存し、元ファイルとコピーを削除。AURA は IAM の ID トークンを送らない。公開の個別承認がある場合だけ [呼び出し元 IAM チェック](https://docs.cloud.google.com/run/docs/authenticating/public)を短時間無効にする。誰でも URL に到達可能になる。端末別 Bearer がない要求は中継で拒否。期限で外部到達性は消えないため、別ターミナルで停止できる状態を維持する。
7. Mac と USB を外し、通常欄 A で有料試験を選択。初回タップだけではマイクが開かないことを確認してから、送信先・料金を照合し「同意して開始」を押す。「明日は晴れ」が下書きだけに入ること、「ジャービス、晴れを雨に変更」で置換、「ジャービス、確定」で入力欄に一度だけ反映されることを確認。メッセージ送信なし。実 API の疎通確認も4回の枠に含める。

## 停止と後片付け

公開解除を優先。異常時は失敗した操作にかかわらず他の停止策を続ける。対象が専用サービスであることを照合してから実行する。

```bash
gcloud run services update "$SERVICE" --project="$JARVIS_PROJECT" --region=asia-northeast1 --invoker-iam-check
voice_admin stop
gcloud run services delete "$SERVICE" --project="$JARVIS_PROJECT" --region=asia-northeast1
```

個別失効は `voice_admin revoke aura`。管理 CLI は停止済み文書の再初期化・削除を拒否する。全リビジョンの削除確認後にだけ jarvisVoiceTrials の該当文書を撤去。専用 API キーも発行元で無効化し、シークレットと試験専用の権限、サービスアカウント、イメージ、配布ファイル、端末設定を削除。専用 DB・プロジェクトは承認範囲を照合して廃止し、遅れて反映される利用額とログを確認する。
