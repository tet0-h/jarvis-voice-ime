# 個人用 Cloud Speech-to-Text 0.9.0-cloud-speech（versionCode 14）

本人の AURA を初回だけ登録し、以後は端末を再起動しても Mac・USB・設定ファイルを使わずに接続する。0.8 系からの更新は同一署名・同一 URL のまま行い、登録済みの端末資格を引き継ぐ。**今回はローカル検証まで**。0.7 の試験環境、期限付きファイル、管理コマンド、予算を流用しない。

## ローカルで検証する

リポジトリ直下で Node 22 以上と OpenSSL を使用。実キー、gcloud、ADB は不要。管理 CLI と本物の中継を子プロセスで起動し、メタデータ、Firestore、Speech-to-Text と旧経路の Gemini をループバック上のテスト実装へ差し替える。合成 WAV と架空の資格だけを使う。実行用コンテナに差し替え機能は入れない。

```sh
node --test --test-name-pattern='personal' gateway/cloud.test.mjs
node --test gateway/*.test.mjs
# JDK 17、Android SDK 35 と既存の依存キャッシュがある環境で実施
./gradlew --offline :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

Android の追加試験は PersonalVoiceTest。APK の出力先は app/build/outputs/apk/debug/app-debug.apk。上書き更新用には既存の署名環境を使い、更新前後の APK をそれぞれ `apksigner verify --print-certs` で検証して署名証明書の SHA-256 が一致することを確認する。`aapt dump badging` でアプリ ID が dev.jarvis.ime、更新版が versionCode 14、versionName 0.9.0-cloud-speech であることも確認する。登録状態の維持、標準 TLS、IME の表示と入力は実機で別途確認する。

既にローカルにある承認済みの Linux AMD64 版 Node イメージのダイジェストを NODE_IMAGE に設定した場合のビルド例。ベースがない場合は取得せず停止する。外部接続を遮断した起動で設定不足による終了コード 1 を確認する。

```sh
docker image inspect "${NODE_IMAGE:?}" >/dev/null &&
DOCKER_BUILDKIT=1 docker build --platform linux/amd64 --network none --pull=false \
  --build-arg NODE_IMAGE="$NODE_IMAGE" -f gateway/personal.Dockerfile -t jarvis-personal:local gateway &&
docker run --rm --platform linux/amd64 --network none --read-only jarvis-personal:local
```

## 個人用中継の利用上限と安全条件

- 登録は本人の管理下で端末枠 aura に一度。最大4枠は同じ所有者の端末用。端末が独立な256ビット乱数を2つ生成する。管理者が承認するのは URL・期限・一度限りの証明・端末認証用ハッシュから計算した照合コードだけ。コード単体では登録も音声送信もできない。証明はメモリ上だけに置き、作成から5分以内に1回だけ交換する。再承認、同時交換、期限延長を拒否する。
- 端末認証用の長期 Bearer は表示・ファイル配布せず、専用の Android Keystore 鍵 jarvis-personal-v1 と AES-256-GCM で暗号化して保存。サーバーにはハッシュだけを保持する。端末を物理的に証明する方式ではなく、実行中に資格が抜き取られれば失効まで利用され得る。紛失時には即時失効。アプリ削除、鍵消失、URL 変更時には再登録が必要。
- **1日1端末枠60発話、全端末合計60発話、日本時間0時切替**。1発話8秒まで、全体で1日最大480秒（8分）。認識を要する置換・音声確定も各1回。端末は毎セッション同意後に最長2分・最大8発話・無発話待機30秒で終了する。登録期限は通常のセッションには適用しない。
- 0.9.0 の「個人用 Cloud Speech-to-Text」を一度押すと、送信先・料金とともに上記の利用上限を表示する。この時点で録音・送信が始まらないことを確認する。日次上限は中継が判定し、APK の更新だけでは中継の設定は変わらない。
- サーバー時刻に基づき全リビジョンが同じ Firestore Native 既定 DB の `jarvisPersonal/owner-v1` を使う。状態・登録・世代・両カウンターを同一トランザクションで検査・更新。枠の消費が確認できてから送信し、送信直前と結果返却前にも稼働・失効・日付・世代を確認。文書なし、不整合、日付の逆行、競合、確定応答不明は拒否する。起動・再登録・停止解除で当日の枠は復活しない。文書を削除・再初期化・古い状態に復元しない。
- 失敗や切断でも消費した枠は戻さない。自動再試行・別経路への切替なし。停止や失効前に開始した通信・課金は取り消せない。音声・認識文・資格はログや Firestore に保存しない。入力欄や下書きは送らない。実行 ID のメタデータから短命の OAuth アクセストークンを取得し、以下の [v2 同期認識](https://docs.cloud.google.com/speech-to-text/docs/reference/rest/v2/projects.locations.recognizers/recognize) を1回だけ呼ぶ。

```text
POST https://asia-southeast1-speech.googleapis.com/v2/projects/PROJECT_ID/locations/asia-southeast1/recognizers/_:recognize
```

[地域ホスト](https://docs.cloud.google.com/docs/security/compliance/restrict-endpoint-usage)と認識リソースをシンガポールに固定。[chirp_2、ja-JP、モデル適応](https://docs.cloud.google.com/speech-to-text/docs/speech-to-text-supported-languages)を使い、モノラル WAV を base64 の content として送り、autoDecodingConfig と [inlinePhraseSet](https://docs.cloud.google.com/speech-to-text/docs/reference/rest/v2/projects.locations.recognizers) で「ジャービス」を指定する。バッチ・GCS・Gemini への切替はない。各結果の第1候補を順に連結し、空・不正・過大な結果は全体を破棄する。認識精度・句読点・表記は実機で評価する。

## 既存環境を移行する手順（別途承認後）

今回はコードとローカル検証のみ。既存の東京 Cloud Run、実行サービスアカウント、プロジェクト、公開範囲、サービス URL、Firestore の既定 DB と文書を維持する。認識処理だけがシンガポールに移る。日本国内で処理が完結する構成ではない。

1. 本人とシンガポールでの処理、[Google Cloud の通常料金](https://cloud.google.com/speech-to-text/pricing)、実施日時、対象のリビジョンと端末更新を確認する。認識回数の制限だけで請求総額は制限できない。中継・DB・ビルド・保存・ログ・地域間転送も費用要因。ログ・トレースに本文やヘッダーを取り込まず、[データロギング](https://docs.cloud.google.com/speech-to-text/docs/v1/data-logging)に参加しない。対象プロジェクトで無効であることを管理者が確認する。v2 recognize にログ無効化用の独自フィールドは送らない。
2. 同じプロジェクトで `speech.googleapis.com` のみ追加で有効化する。既存の Cloud Run 実行 ID に、プロジェクト単位で `speech.recognizers.recognize` を含む最小カスタムロールを付与する案。カスタムロールが使えない場合のみ、権限の広がりを確認して [roles/speech.client](https://docs.cloud.google.com/iam/docs/roles-permissions/speech) を検討する。Firestore 権限は維持。API キー、サービスアカウント鍵、追加の Recognizer、PhraseSet、GCS バケットは作成しない。
3. 下記の個人用中継8ファイルだけからビルドし、承認後に対象の非公開レジストリに転送。既存サービスの新リビジョンをイメージのダイジェスト固定・トラフィックなしで用意する。環境変数 `JARVIS_PROJECT` と `JARVIS_PERSONAL_URL` は従来どおり。`JARVIS_ENABLE_PERSONAL=chirp_2-asia-southeast1` に置換し、新リビジョンから `JARVIS_PERSONAL_API_KEY` のシークレット参照を外す。旧試験設定・Gemini の鍵・エミュレーターを混在させない。既存の鍵・旧リビジョン・他のサービスは変更しない。Cloud Run の PORT、K_SERVICE、K_REVISION と標準 HTTPS 終端を使い、公開範囲は拡大しない。
4. 全登録端末のセッションを停止し、切替中は利用しない。既存の個人用端末に同一署名の APK を上書きし、登録が残ることを確認。新しい同意表示と実際の処理先が常に一致するよう、旧版端末を残したまま利用を再開しない。同じ HTTPS URL のトラフィックを新リビジョンに一括で切り替える。新旧リビジョンに分配すると案内と認識先が食い違う。登録・認証方式が同じため、中継は APK の世代を判別できない。DB の初期化・編集・再登録、停止／再開による epoch 変更は移行に不要。
5. 承認後に未認証の POST が401で拒否されることを確認する。登録済み AURA では下記の実機確認の手順4だけを実施。発話による認識の試行は課金と日次枠の対象。異常時は利用を止める。旧版に戻すには認識先・費用の再確認と対応する APK が必要。中継だけを旧版に戻さず、自動再送・自動切替も行わない。

### デプロイ用アーカイブ（ルートからの相対パス）

```text
gateway/personal.Dockerfile
gateway/personal.Dockerfile.dockerignore
gateway/wav.mjs
gateway/cloud/personal.mjs
gateway/cloud/personal-policy.mjs
gateway/cloud/speech.mjs
gateway/cloud/chirp.mjs
gateway/cloud/firestore.mjs
```

上記のビルドコマンドを展開先で実行する。Node 標準モジュールのみ。管理 CLI、端末設定、テスト、Gemini 通信用 interaction.mjs は同梱しない。共通モジュール speech.mjs の旧試験専用関数は 0.7 の入口だけが呼び出す。管理作業が別途必要な場合のファイルは `gateway/cloud/` の personal-admin.mjs、admin.mjs、firestore.mjs、personal-policy.mjs。実行イメージに含めない。

## 初回登録と実機確認（登録済みなら手順4のみ）

管理者は専用プロジェクトと確認済み URL を上記2つの環境変数に指定し、リポジトリ直下の Bash で次の関数を定義する。管理者の一時資格はパイプ内だけで扱う。実行終了コードが 0 以外、または結果不明なら次に進まず状態を確認する。

```bash
set +x
set -o pipefail
personal_admin() {
  gcloud auth print-access-token --project="${JARVIS_PROJECT:?}" |
    node gateway/cloud/personal-admin.mjs --cloud "$@"
}
# 既存環境では init を実行しない
```

1. AURA の時計と送信先を確認。標準キーボードで JARVIS 設定に専用 URL を入力し「登録用の照合コードを作成」。画面を閉じずにコードを長押しして選択する。本人の画面と管理者側で全文を照合し、第三者が差し替えられる経路からの依頼は承認しない。
2. 管理者は次の操作で照合コードだけを承認する。実トークンや鍵は入力しない。

```bash
read -r PUBLIC_CODE
personal_admin approve aura "$PUBLIC_CODE"
unset PUBLIC_CODE
```

3. 作成から5分以内に「管理者の承認後に登録」→ URL 確認 →「登録する」。録音が始まらず「登録済み」になること。承認後の画面破棄や交換失敗など結果不明時は下記の失効を行ってから新しいコードで再登録する。
4. USB・Mac を使わず AURA を再起動し、登録から5分経過後にも自動録音がなく登録が残ること。通常欄 A で「個人用 Cloud Speech-to-Text」を選択し、登録済み URL、シンガポールでの認識と Google Cloud の料金を確認後20秒以内に「同意して開始」。短い架空の文が下書きにだけ入り、「ジャービス、確定」で一度だけ反映され、送信アクションが起きず録音も止まることを確認。通信失敗時は同一欄の下書きが残り、遅延応答が反映されないこと。入力欄の変更や IME 非表示では既存の保護を優先する。

## 停止手順の初版案

- 端末だけ止める場合は「セッション停止」。通常の IME に戻すには JARVIS 設定の「入力方法を選択・元に戻す」を使う。
- 紛失、交換、登録結果不明時は管理者が `personal_admin revoke aura`。承認待ちのコードも無効にする。手元にあれば端末でも「個人用の登録をこの端末から削除」。端末の削除操作だけではサーバーの資格は残る。
- 全体停止は `personal_admin stop`。承認待ちの登録を取り消し、世代を更新して処理中の古い結果も拒否。緊急時・DB 障害時は Cloud Run の公開設定を解除し IAM の呼び出し制限を復元、外部から拒否されることを確認。実行 ID の侵害が疑われる場合は IAM 権限の停止を検討する。
- 再開は原因を除去し再承認後のみ `personal_admin resume`。登録済み資格は失効しない限り再び有効になる。廃止時は非公開化し、専用サービス・イメージ・DB・専用権限と残課金を個別に確認する。

## ローカル検証記録

- Mac の Node 26.15.0 と OpenSSL 4.1.0 で中継42件中41件合格、失敗0件。任意の Firestore エミュレーター1件は未実施。個人用7件では HTTPS の未信頼証明書拒否、一度限りの登録、6分後の新プロセスでの認識、失効、停止、複数端末・競合、日付変更、応答不明時の枠消費、上流形式と非記録を模擬検証。
- 日次上限の回帰試験は模擬 Firestore・模擬 Speech v2 と実際の中継を使用。単一端末の HTTPS 送信は60回目まで HTTP 200、61回目は HTTP 429 で上流呼び出しは60回のまま。別の試験で2端末が59枠消費後に別々の中継プロセスから最終枠を同時に要求し、片方だけが成功、もう片方は競合で HTTP 503。以後は両端末とも HTTP 429 で合計60回を超えなかった。
- 上記8ファイルから Linux AMD64 の個人用イメージを手元の Node 24.24.0 でビルド。ネットワークを遮断した既定エントリーポイントで UID 1000、設定不足時の起動拒否、未認証401、旧経路404、interaction.mjs の不在を確認。コンテナの実装を使った個人用5件も合格（ホスト側の試験の一部）。IAM 認証、地域ホスト、REST パス、ヘッダー、本文を模擬上流で検査し、異常応答の再試行・代替送信なしを確認した。
- この Mac では Java ランタイムがなく Gradle 起動前に停止。Android テスト、lint、APK、AURA の初回登録と再起動後の挿入、実際の Cloud Run・Firestore・Speech v2 は未検証。
