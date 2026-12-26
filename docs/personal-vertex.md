# 個人用 Gemini 3.5 Transcribe（0.9.1-cloud-gemini / 15）

比較対象は [0.9.0 の Chirp 2](personal.md)。この更新は個人用の文字起こしだけを変更し、端末登録、URL、登録状態の保存形式、日次60発話、1セッション8発話、1発話8秒、音声コマンドを維持する。旧版アプリが新しい処理先へ誤送信しないように送信用モードを `personal-voice-vertex-v1` に分けた。登録用モードは不変。

- Google Cloud の [Gemini 3.5 Transcribe](https://docs.cloud.google.com/gemini/platform/models/gemini/3-5-transcribe) の同期 GenerateContent を `global` で1回呼ぶ。認識処理は日本国内に限定されない。WAV のみを送信し、入力欄や下書きは送らない。既定の逐語モードを使い、日本語と「ジャービス」のヒントを指定する。自動再試行、旧プロバイダーへの切替、Developer API、API キーは使わない。
- 認証は Cloud Run の実行 ID。新しい推論権限は [`aiplatform.endpoints.predict`](https://docs.cloud.google.com/gemini/platform/models/access-control) を含む最小カスタムロールを専用実行 ID に付ける案。権限・クラウド修正・トラフィック・公開範囲の変更は別途承認する。既存の Firestore を再初期化しない。
- Google Cloud の利用料がかかる。JARVIS は音声・認識文を保存しないが、Google 側の取り扱いは [データ ガバナンス](https://docs.cloud.google.com/gemini/platform/models/data-governance) を参照。ゼロ保持や日本国内処理を保証しない。

## 非公開で準備してから実機で比較する

1. ローカルで `node --test gateway/*.test.mjs` と、Android 環境で `./gradlew --offline :app:testDebugUnitTest :app:lintDebug :app:assembleDebug` を実施する。
2. 既存プロジェクト・東京リージョン・サービス URL を維持し、`personal.Dockerfile` で作ったイメージのダイジェストを固定する。実行 ID と Firestore はそのまま。環境変数 `JARVIS_ENABLE_PERSONAL=vertex-gemini-3.5-transcribe-global` に置き換え、Cloud Run は非公開・トラフィックなしで準備する。旧リビジョンはそのまま残す。
3. 前版と同一署名を確認した APK を AURA に上書き。登録が残ること、新しい同意表示になることを確認。クラウド側に到達しない限り実機試験は開始しない。AURA からのアクセス範囲・利用費用・試験時間を確認し、承認後に有効化する。
4. Mac と USB を外し、普通の入力欄で同意して「Vue と TypeScript の話をします」「ジャービス、確定」を試す。最初は静かな場所、次に水音がある場所で発話の抜けと確定成功を確認。待ち時間は発話終了から下書き表示までを比較し、Cloud Shell の往復時間と混同しない。
5. 一時アクセスを開けた場合は、試験後に非公開へ復帰し未認証 POST が拒否されることを確認。巻き戻し時もアプリの同意画面と中継の認識先をそろえる。

実APIの事前試験：Cloud Shell から日本語合成音声「ジャービス、明日は晴れです。」を認識（HTTP 200、約1.1秒）。これは AURA や Cloud Run 経由の結果ではない。

## レイテンシ最適化（ローカル検証済み・デプロイ前）

- Cloud Run の実行 ID トークン（`serviceToken`）を `expires_in` の 60 秒手前（最大 50 分）までプロセス内でキャッシュし、1 発話あたり複数回発生していたメタデータサーバー呼び出しを削減した。失敗応答や空トークンはキャッシュしない。
- 上流準備（`prepare`）を枠確保トランザクション（`db.transaction`）の直前に移動し、認識直前の冗長な Firestore 読み取りを 1 往復削減した。認識後の失効・停止・期限チェック（fail-closed）と枠消費の原子性はそのまま維持する。
- Cloud Run 側の `200/204` 応答と Android 側（`platformTls` のホスト経路のみ）で HTTPS Keep-Alive を許可し、同一セッション内の再ハンドシェイクを減らした（エラー応答とローカル自己署名経路は `Connection: close` を維持）。

## ユーザー辞書の `customVocabulary` 中継（ローカル検証済み・デプロイ前）

- Android 端末に手動登録したユーザー辞書の変換後表記（最大 49 語）を、個人用音声送信（`POST /v1/personal/voice`）時のみ任意の `X-Jarvis-Vocabulary` ヘッダ（base64url エンコードの UTF-8 JSON 配列・4096 バイト以内）で中継へ渡す。
- 中継は枠消費トランザクションの前にヘッダを厳格検証し、不正・重複・超過ヘッダは枠を消費せず `400` で拒否する。妥当な語彙は先頭に固定の `'ジャービス'` を残したまま重複除去・最大 50 語にまとめて Gemini 3.5 Transcribe の `customVocabulary` へ渡す。
- ヘッダ省略時（旧 APK 等）は従来どおり `['ジャービス']` のみで動作する。語彙は中継のログや Firestore には一切保存・記録しない。

## 軽量 LLM 構造化編集パッチ（オプトイン・ローカル検証済み・デプロイ前）

- 環境変数 `JARVIS_ENABLE_PERSONAL_EDIT=vertex-gemini-3.5-flash-lite-global` を設定した場合のみ、`POST /v1/personal/edit`（`X-Jarvis-Mode: personal-edit-vertex-v1`）が有効になる。未設定時は `404` を返し、音声認識機能には影響しない。
- [Gemini 3.5 Flash-Lite](https://docs.cloud.google.com/gemini/platform/models/gemini/3-5-flash-lite) の global エンドポイントへ下書き本文・編集指示・任意の辞書表記リストのみを送り、構造化 JSON パッチ（`proposal` / `clarify` / `no_change`）を受け取る。既存の端末認証・失効・停止・日次 60 回上限（文字起こしと合算）をそのまま共有する。
- サーバー側と Android 側の両方でパッチの範囲・原文一致・非重複・UTF-16 サロゲート境界・4000 文字上限を検証し、端末では適用前プレビューを表示してから「ジャービス、適用して」または `適用して` ボタンで下書きへ反映する（Undo 可・`commitText` は自動実行しない）。
- 別途 Google Cloud の利用料が発生するため、Cloud Run での環境変数設定は費用と試験範囲を承認してから行う。



