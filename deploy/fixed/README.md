# JARVIS 固定応答試験（AURA 0.6.0）

東京 asia-northeast1 に限定する試験。録音は実際に送信されるので、秘密を含まない短い架空文を使う。外部認識 API は呼ばない。設定発行の初期化から5分、合計4回。疎通成功1回の後は最大3回。デプロイ開始から15分の絶対期限も適用される。公開中は誰でも URL に到達できる。アプリは HTTPS と端末別 Bearer を常に要求する。拒否要求、DB 読み書き、実行時間、転送、ログ、イメージ保存にも料金が生じ得る。4回は料金上限ではない。予算・クレジット・停止担当を事前確認する。

## 前提

- 対象は請求先紐付け済みの空の専用プロジェクトだけ。作成や請求先変更は行わない。別の利用者・既存 DB・広い IAM 呼び出し許可がないことを確認。組織ポリシーで公開不可なら中止する。
- Cloud Shell の Bash、Node 22 以上、最新 gcloud、Docker。作業者は API 有効化、専用の Firestore Native 既定 DB と Artifact Registry の管理、サービスアカウントとカスタムロールの作成・付与・撤去、実行アカウント利用（iam.serviceAccounts.actAs）、Cloud Run 作成・公開変更・削除、Firestore 取引と文書の作成・参照・更新・削除に必要な権限を持つこと。実行者のキーは作成しない。実行サービスアカウントは取引と参照・更新の3権限だけ。DB は専用とする。
- HTTP 詳細ログ、シェルのトレースや画面共有を切る。ログ保持と転送先を確認。状態は同じ Cloud Shell のホーム下に非公開で保持する。設定ファイルは表示・共有・バンドルへの追加をしない。ダウンロード経路と停止用の第2ターミナルを先に用意する。

## 段階実行

空の作業ディレクトリで、受け取ったアーカイブの SHA-256 を別途通知された値と照合してから展開。各コマンドの成功を確認してから次へ進む。失敗・結果不明なら再実行せず状態確認と停止を優先。

展開時の umask は 077 のままでよい。BuildKit の COPY でアプリ3ファイルを 0644 にし、USER node の前に /app と /app/cloud を 0755 にして検索権限を確保する。build では外部通信を遮断し、既定の起動コマンドで非 root 動作と未認証の HTTP 401 を確認する。EACCES が出た場合は両ディレクトリと3ファイルの権限、使用した Dockerfile を照合し、登録やデプロイを止める。設定ファイルの権限は緩めない。

```bash
umask 077
sha256sum jarvis-fixed.tar.gz
tar -tzf jarvis-fixed.tar.gz
tar -xzf jarvis-fixed.tar.gz
cd jarvis-fixed
sha256sum -c SHA256SUMS
export PROJECT='承認済みの専用プロジェクトID'
export TRIAL="trial-$(date +%s)"
echo "$PROJECT $TRIAL"
gcloud projects describe "$PROJECT" --format='value(projectId,projectNumber)'
docker info --format '{{.ServerVersion}}'
bash trial.sh build
bash trial.sh setup "$PROJECT"
bash trial.sh push "$PROJECT"
bash trial.sh deploy
```

build は固定した公式 Node 24 の linux/amd64 を使用。イメージのアプリは3ファイルのみ。Cloud Shell で Docker が使えない場合は、別の承認済み Docker 環境で同じアーカイブ、PROJECT、TRIAL を使い build と push だけを行う。push は setup 後、対象の専用リポジトリへの書き込み権限で実施。他の操作は元の Cloud Shell で行う。Cloud Build を使う場合は別途ビルド費・一時保存・転送の承認を取り、東京のビルド、専用のステージングバケットとビルド用権限を用意する。送るソースは Dockerfile、.dockerignore、wav.mjs、cloud/run.mjs、cloud/firestore.mjs だけ。trial.sh の build と同じ NODE_IMAGE を指定し、同じ宛先へ登録。自動切替はない。

deploy は非公開。出力された正規 URL、対象サービスとリビジョン、IAM に公開許可がないことをコンソールでも確認。第2ターミナルでも同じディレクトリに移動し、上で表示した同一の PROJECT と TRIAL を export する。時刻を再生成しない。

```bash
bash trial.sh issue
```

ここで5分が始まる。表示されたパスの aura.jarvis-host だけを承認済み経路で対象端末へ渡す。端末の設定で読み込み URL を確認。配布コピーを削除。準備後に公開担当者のみが次を実行。コマンドは前面で待機し、期限か Ctrl+C で IAM 復帰と全失効を試みる。シェル切断・更新遅延時の公開解除は保証されない。第2ターミナルからも必ず確認する。

```bash
bash trial.sh publish "PUBLIC-$TRIAL"
```

到達可能になってから第2ターミナルで一度だけ実施。

```bash
bash trial.sh probe
```

合成 WAV で200と固定文一致、失効後401が期待値。異常時は直ちに停止。AURA で通常欄 → ホスト試験 → 同意 → 短い発話 → セッション停止。固定文が下書きにだけ表示され、明示確定の1回だけ入力されることを確認。完了したら期限を待たず公開担当が Ctrl+C で停止。

## 停止と撤去

```bash
bash trial.sh stop
bash trial.sh delete "DELETE-$TRIAL"
```

stop は IAM チェック復帰、全端末失効、設定ファイル削除。delete は停止を再度試み、専用サービス、試験文書、専用リポジトリとイメージ、IAM 付与・ロール・実行アカウントを撤去。作成成功を記録した対象に限る。結果不明の場合は手動照合が必要。専用の既定 DB が今回作成された空の DB であり、削除対象として確認済みの場合だけ次を実行。

```bash
bash trial.sh delete-db "EMPTY-DB-$PROJECT"
```

緊急時や状態ファイル消失時は次の2操作を個別に試みる。対象を再照合しコンソールでも削除を確認する。

```bash
gcloud run services update "jarvis-$TRIAL" --project="$PROJECT" --region=asia-northeast1 --invoker-iam-check
gcloud run services delete "jarvis-$TRIAL" --project="$PROJECT" --region=asia-northeast1
```

Firestore の jarvisHostTrials 配下の該当 ID、同名の専用リポジトリ・サービスアカウントと JarvisFixed に試験番号を付けたロールも確認。AURA の設定、配布コピー、$HOME/.jarvis-fixed/$PROJECT/$TRIAL 以下、展開物とアーカイブ、作業用イメージを照合して片付ける。別途ビルドを使った場合は一時オブジェクト・専用バケットとビルド権限も確認。ログと遅れて反映される利用額を確認する。API 無効化・プロジェクト全体の廃止は自動実行しない。

[Cloud Run 公開設定](https://docs.cloud.google.com/run/docs/authenticating/public) / [Firestore 権限](https://docs.cloud.google.com/firestore/native/docs/security/iam) / [デプロイ](https://docs.cloud.google.com/sdk/gcloud/reference/run/deploy) / [DB 削除](https://docs.cloud.google.com/sdk/gcloud/reference/firestore/databases/delete)
