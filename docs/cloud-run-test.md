# Cloud Run 東京での固定応答試験（準備のみ）

AURA の 0.6.0-host-test（versionCode 10）をそのまま使う想定です。この検証ではクラウドを変更していません。承認された専用環境での作業は、公開・停止担当者が[最小バンドルの手順](../deploy/fixed/README.md)に沿って段階実行してください。下の手動例と混ぜると停止用の記録が揃いません。

バンドルの作成はリポジトリのルートで `python3 deploy/fixed/package.py /新規出力先/jarvis-fixed.tar.gz` を実行します。許可した9ファイルと SHA256SUMS だけを格納し、展開内容との一致を検査します。設定ファイルや実トークンはバンドルに含めません。

## 承認前に確認する範囲

- 最初のデプロイは非公開です。AURA 0.6.0 は端末別 Bearer だけを送り、Google IAM 用の ID トークンは送りません。直接接続する案では、[Cloud Run の呼び出し元 IAM チェック](https://docs.cloud.google.com/run/docs/authenticating/public)を一時的に無効にします。**この間はインターネットから誰でも URL に到達できます。** 組織ポリシーや承認範囲に合わなければ公開せず、IAM 対応クライアント等を検討します。
- アプリ側では常に専用 Bearer と HTTPS が必要です。認証・モード・形式が正しい場合だけ WAV を処理します。Cloud Run の入口には不正な要求も届き得ます。拒否した要求や DB の読み取りでも費用が生じ得るため、4回の制限は請求額の上限にはなりません。予算と停止担当者を事前に決めます。
- [Cloud Run が TLS を終端](https://docs.cloud.google.com/run/docs/container-contract)し、コンテナは内部 HTTP/1 で `0.0.0.0:$PORT` を待ち受けます。コンテナの平文ポートを直接公開しません。転送ヘッダーを認証の代用にしません。端末は標準の証明書・ホスト名検証を使います。
- 実際の録音は中継に届きます。試験では短い架空文だけを話してください。音声・Bearer・応答本文はアプリログや Firestore に残しません。URL に秘密を入れません。[自動リクエストログ](https://docs.cloud.google.com/run/docs/logging)、監査ログ、保持・転送設定は別途確認し、ヘッダー・本文のデバッグ出力は無効にします。
- イメージのアプリ部分は `cloud/run.mjs`、`cloud/firestore.mjs`、`wav.mjs` だけです。実認識のコード、Gemini のキー、資格発行・失効 API は含みません。SQLite、USB、Wi-Fi モックは従来どおり独立して動きます。

## ローカル確認

リポジトリのルートで実行します。検証環境は Node 26.15.0 と OpenSSL です。追加の npm 依存はありません。

```sh
node --test gateway/cloud.test.mjs
node --test gateway/*.test.mjs
```

ローカル専用の `--local` はループバックの `FIRESTORE_EMULATOR_HOST` と `demo-` で始まるプロジェクト名を要求します。テストでは模擬 Firestore REST サーバーと使い捨てのダミー設定を使い、別プロセスで CLI を起動します。実際の TLS 終端・IAM・Firestore は検証できません。

専用の Firestore エミュレータがすでに 127.0.0.1:8081 で動作している場合だけ、次も実行できます。ポートは環境に合わせます。対象は `demo-jarvis-host` の一時文書です。

```sh
JARVIS_LOCAL_EMULATOR_PORT=8081 node --test gateway/cloud.test.mjs
```

### 展開権限と非 root 起動の回帰試験

Cloud Shell で `umask 077` のまま展開すると、ソースは 0600、ディレクトリは 0700 になり得ます。初回の非公開起動では `EACCES: permission denied, open '/app/cloud/run.mjs'` が発生しました。ビルダーによってはファイルのモードだけを直しても親ディレクトリを通過できません。Dockerfile でアプリ3ファイルに `COPY --chmod=0644` を指定し、最後の COPY 後、`USER node` の前に `RUN chmod 0755 /app /app/cloud` を実行します。ホストの umask や端末設定ファイルの権限は緩めません。

リポジトリのルートで `bash deploy/fixed/test-umask.sh` を実行します。Python 3、Bash、tar、BuildKit 対応のローカル Docker と linux/amd64 実行環境を使います。公式 Node ベースが未取得の場合は取得が必要です。使い捨てバンドルを厳しい umask で展開し、入力権限を確認して `bash trial.sh build` を実行します。2回目は一時コピーだけで COPY 直後の両ディレクトリを強制的に 0700 にします。どちらも外部ネットワークとポート公開を無効にしたコンテナで、既定の ENTRYPOINT の起動、非 root UID、ディレクトリの検索権限、ファイルの読取権限、未認証 POST の 401 を確認します。失敗した場合は登録・デプロイに進みません。

## 制限とエラー

- Firestore Native 既定 DB の `jarvisHostTrials/<JARVIS_TRIAL>` という1文書を全インスタンスで共有します。state には開始・終了時刻、正規サービス URL、残数、稼働フラグ、端末ラベルと SHA-256 ダイジェストを保存します。ラベルに個人情報は使いません。
- `init` は新規作成専用です。初期化から5分、全端末合計4回、同時に登録できる端末は4件。再起動や再発行では延長されません。試験ごとに新しい ID を使います。さらに、デプロイ時に設定した絶対時刻 `JARVIS_CLOSE_MS` が過ぎると DB アクセス前に拒否します。期限切れでも公開設定や課金対象リソースは残るので必ず削除します。
- WAV 受信前に認証し、検証後のトランザクションで資格・期限・送信先・残数を再照合します。残数を1減らした更新を [Firestore の commit](https://docs.cloud.google.com/firestore/docs/reference/rest/v1/projects.databases.documents/commit) で確定してから固定応答を返します。発行・失効・停止も同一文書をトランザクションで更新します。競合や障害時は拒否し、自動再試行は行いません。応答途絶時は枠だけ消費済みの場合があります。
- 端末は `POST /v1/transcribe`、`X-Jarvis-Mode: host-test`、小文字16進64桁の Bearer、`audio/wav` の固定長、最長8秒です。認証不一致401、HTTPS 不備403、モード違い409、停止・期限切れ410、枠切れ・処理中429、ストア異常・競合503。IAM など入口での拒否は異なる場合があります。

## 承認後だけのデプロイ手順

事前に専用プロジェクトの課金先、クレジットの適用範囲・残額・期限、予算と停止担当者を確認します。Cloud Run、Firestore、Artifact Registry の各 API と、東京の Docker 形式の専用リポジトリを用意します。イメージ名は `asia-northeast1-docker.pkg.dev/PROJECT/REPOSITORY/IMAGE_NAME:TRIAL_TAG` の形式です。この手順はローカル Docker でビルドするため Cloud Build は使いません。作業環境に gcloud、Node、Docker、承認済みのレジストリ認証が必要です。作業者のイメージ登録・削除、サービスのデプロイ・公開変更・削除、実行アカウントの利用（`iam.serviceAccounts.actAs`）権限を確認します。

1. 東京 `asia-northeast1` の専用試験環境、Firestore Native 既定 DB、IAM、イメージ保存先と削除権限を確認します。既存業務用 DB は使いません。[実行専用サービスアカウント](https://docs.cloud.google.com/run/docs/securing/service-identity)とメタデータ経由の短期トークンを使い、秘密鍵ファイルは置きません。[必要権限](https://docs.cloud.google.com/firestore/native/docs/security/iam)は実行側で datastore.databases.get、datastore.entities.get / update を起点に検証し、管理側だけに create / delete を追加します。
2. 承認済みの `PROJECT`、新規の `SERVICE`、`RUNTIME_SA`、専用タグ付き `IMAGE`、`NODE_IMAGE` を用意します。Node は node ユーザーのある公式 Linux イメージをダイジェストで固定します。ビルド対象は gateway 配下だけです。レジストリへの登録も承認対象です。

```sh
DOCKER_BUILDKIT=1 docker build --platform linux/amd64 --build-arg NODE_IMAGE="$NODE_IMAGE" -t "$IMAGE" gateway
docker push "$IMAGE"
export JARVIS_PROJECT="$PROJECT"
export JARVIS_TRIAL="trial-$(date +%s)"
CLOSE_MS="$(node -p 'Date.now()+15*60*1000')"
gcloud run deploy "$SERVICE" --project="$PROJECT" --region=asia-northeast1 \
  --image="$IMAGE" --service-account="$RUNTIME_SA" --port=8080 \
  --min-instances=0 --max-instances=1 --concurrency=1 --timeout=15s \
  --no-allow-unauthenticated --invoker-iam-check \
  --set-env-vars="JARVIS_PROJECT=$PROJECT,JARVIS_TRIAL=$JARVIS_TRIAL,JARVIS_CLOSE_MS=$CLOSE_MS"
URL="$(gcloud run services describe "$SERVICE" --project="$PROJECT" --region=asia-northeast1 --format='value(status.url)')"
```

3. 非公開、allUsers 等の広い権限なし、正しい HTTPS の run.app URL、残り時間を確認します。作業者は認証済みの承認された環境で、以下を同じシェルから実行します。トークンは引数・履歴に載せず、設定ファイルは Git 外の専用ディレクトリに保存します。

Cloud Shell の Node 26.14.0 では、パイプの書き込み前に同期で標準入力を読むと EAGAIN で終了する場合があります。`admin.mjs --cloud` は操作ごとに標準入力を非同期で EOF まで読み、同じ操作内の各リクエストで再利用します。入力待ちも8秒の操作期限に含みます。空白を含まない印字可能な ASCII 1行、末尾の LF または CRLF を含め最大 8192 バイトです。空入力・複数行・上限超過は通信前に拒否します。

```sh
set +x
umask 077
DIR="$(mktemp -d)"
trial_admin() {
  gcloud auth print-access-token --project="$PROJECT" | node gateway/cloud/admin.mjs --cloud "$@"
}
trial_admin init "$URL"
trial_admin issue probe "$DIR/probe.jarvis-host"
trial_admin issue aura "$DIR/aura.jarvis-host"
```

4. ファイル配布の準備ができたら、**外部公開の個別承認がある場合だけ**一時的に IAM チェックを外します。合成 WAV の成功1回で残りは最大3回です。

```sh
gcloud run services update "$SERVICE" --project="$PROJECT" --region=asia-northeast1 --no-invoker-iam-check
node gateway/cloud/probe.mjs --cloud "$URL" "$DIR/probe.jarvis-host"
trial_admin revoke probe
node gateway/cloud/probe.mjs --cloud "$URL" "$DIR/probe.jarvis-host"
```

初回は200と固定文の一致、失効後は401と非ゼロ終了を確認します。想定と違えば公開を止めます。発行結果が不明なら再発行前に該当ラベルを失効させます。AURA にだけ安全な経路で aura.jarvis-host を渡し、設定画面でファイルを選び、表示 URL と照合して保存します。配布元と端末の元ファイルを削除します。通常欄 A で「ホスト試験 → 同意して開始 → 短いダミー発話 → セッション停止」と進み、固定文が下書きだけに出て、明示確定で一度だけ入力欄に入ることを確認します。

## 停止と後片付け（異常時も実施）

公開解除を優先します。一つが失敗しても他の停止策を続けます。対象が今回作成した試験専用のサービス、プロジェクト、試験 ID と一致することを確認し、別の既存サービスや DB 全体を削除しないでください。

```sh
gcloud run services update "$SERVICE" --project="$PROJECT" --region=asia-northeast1 --invoker-iam-check
trial_admin stop
gcloud run services delete "$SERVICE" --project="$PROJECT" --region=asia-northeast1
trial_admin delete
```

`stop` は端末を一括失効し、停止済みの文書だけを `delete` で削除できます。個別失効は `trial_admin revoke aura`。続けて以下を確認します。

- IAM チェックの復帰、試験サービスと `jarvisHostTrials/<JARVIS_TRIAL>` の削除を確認し、AURA の設定と配布元・配布先の設定ファイルを削除します。
- Artifact Registry で今回のイメージをダイジェストとタグで照合し、他の利用者がいないことを確認してイメージ本体とタグを削除します。専用リポジトリ、試験専用の IAM 付与とサービスアカウントも承認範囲で撤去します。
- ログの保存・転送状況と請求反映後の利用額を確認します。専用 DB やプロジェクト全体の廃止には別途対象を確認し、明示承認を得ます。共有リソースは残します。

## ローカル検証結果

- Mac の Docker Engine 20.10.12 で旧 Dockerfile と 0600 の入力から `/app/cloud/run.mjs` の EACCES を再現。ローカルでは COPY だけでも宛先ディレクトリが 0755 になったため、実環境で報告されたディレクトリの問題は 0700 を強制した試験で補いました。修正後の `test-umask.sh` は通常展開と 0700 強制の両方で Node 24.24.0、x64、UID 1000、HTTP 401 を確認しました。実リビジョンでの再確認は別作業です。
- Mac の Node 26.15.0 で `node --test gateway/*.test.mjs` を実行。32件中31件合格、失敗なし、任意の Firestore エミュレータ試験1件は未実施です。USB、Wi-Fi モック、SQLite ホストの既存24件も合格しました。管理 CLI にダミー入力を遅延・分割して渡し、模擬 Firestore で初期化と設定ファイル発行を確認しました。
- ローカルの模擬 REST サーバーで、発行・失効・停止・削除、再起動後の状態、残り1回での2プロセス競合、時刻制限、DB 障害時の拒否を確認しました。コンテナ用の起動ファイルと疎通 CLI も別プロセスで実行し、200と失効後の401を確認しました。テスト内で待受をループバックに限定し、Google のメタデータ・Firestore・TLS 終端後の転送を模擬しました。
- Docker Desktop 4.5.0（Engine 20.10.12）を起動し、ローカルにある Linux ARM64 版 Node 20.12.2 と共有ライブラリから一時的な検証用ベースを作成。`gateway/Dockerfile` を `--platform linux/arm64 --network none --pull=false` でビルドしました。外部通信とポート公開を無効にして、既定の ENTRYPOINT で起動。設定不足で終了コード1、正常設定で UID 1000、アプリ3ファイル、0.0.0.0:8080 待受、HTTPS 転送情報なし403、未認証401、モード違い409、時刻超過410、SIGTERM 後の終了コード0を確認しました。
- 別の使い捨てコンテナにだけテストと管理用ファイルを追加して `node --test cloud.test.mjs` を実行。模擬上流で固定応答200、失効後401を含め6件合格、任意のエミュレータ試験1件は未実施です。
- 続いて、展開したバンドルの `bash trial.sh build` を実行。ダイジェスト固定の公式 Node 24.24.0、linux/amd64 を Mac の Docker でエミュレーションし、起動完了後に上記の待受・拒否・停止と同じ結果を確認しました。AMD64 コンテナ内でも6件合格、任意のエミュレータ試験1件は未実施です。段階スクリプトは gcloud 等をローカルの代役に置き換え、確認引数の拒否、非公開確認、発行、公開、疎通、短縮した時計での停止、削除の順序を確認しました。
- Firestore エミュレータ、gcloud、Firebase CLI はこの Mac では見つかりませんでした。Cloud Shell、実クラウドでのコマンドと権限、URL・ヘッダー転送、TLS、ログ、AURA との疎通は未確認です。Android のコードや APK は変更していません。
