# AGENTS.md — JARVIS implementation guide

## Mission

`SPEC.md` を正とし、XREAL AURA / Android XR向けのvoice-first IMEを段階的に実装する。目的は音声認識率の最大化ではなく、家事中の誤変換修正と入力確定の操作負荷を減らすこと。

依頼者はWebエンジニアで、ネイティブAndroid固有のセットアップや実機操作については具体的な手順を日本語で示すこと。コード識別子は英語、ユーザー向けUIと実装報告は日本語を基本とする。

## 0. 最優先ルール

1. 作業前に `SPEC.md` と既存リポジトリ・Git状態・環境を確認する。既存コードや未コミット変更を上書きしない。空リポジトリなら必要な最小構成を作る。
2. **最初のタスクはPhase 0のみ。** AURAで第三者IMEが動くことを確認するまで、本番クラウド連携や本格UIを実装しない。一般Android端末/エミュレータで成功してもAURAの合格扱いにしない。
3. AURAの実機が手元にない場合はビルド可能なAPKと手順、確認表を用意し、そこで作業を区切る。ユーザーに実機の結果を依頼する。実行していないテストを成功と報告しない。
4. 各Phaseはテストと実機ゲートを満たしてから進む。未決の仕様は `docs/decisions.md` に根拠、選択肢、選定結果、検証方法を記録。小さく可逆な判断は進めてよい。製品スコープ・費用・プライバシー・公開インフラを変える判断はユーザーに確認する。
5. APIキーや認証情報を取得・表示・コミットしない。実API呼び出しや有料インフラ利用はユーザーの明示承認、設定、上限がそろってから。クラウド利用可という合意は無制限な支出・デプロイの承認ではない。
6. セキュリティ・プライバシー要件を削って実装を簡単にしない。IMEの制限回避、無断送信、OS設定の強制変更はしない。
7. 既存ユーザー文章の編集やアプリへの送信を勝手に追加しない。入力確定は `commitText` のみ。音声・手操作は同じActionにマップする。

## 1. 技術スタックと構成

- Kotlin / Gradle Kotlin DSL / Android SDK / Android標準View。Coroutines、Flow、JVM unit test。
- Android Gradle Plugin / Kotlin / JDK / SDK の互換性を公式資料とローカル環境で確認。安定版を選び、バージョン固定。AURA実機のAPIレベルを `adb shell getprop ro.build.version.sdk` 等で確認しminSdkを決める。未接続時は仮値と明記する。不要なXR SDK、Compose、DIフレームワークは初期段階で追加しない。
- applicationIdは暫定 `dev.jarvis.ime`。ユーザーの既存名前空間があればそちらを尊重。アプリ名はJARVIS。
- 推奨構成（既存構成に応じて変更可、理由を記録）:

```text
jarvis-ime/
  AGENTS.md
  SPEC.md
  README.md
  settings.gradle.kts
  build.gradle.kts
  gradle/...
  gradlew, gradlew.bat
  app/                  # Android app / IME / settings / debug test screen
    src/main/.../ime/
    src/main/.../audio/
    src/main/.../ui/
    src/main/.../settings/
    src/main/.../gateway/
    src/test/...
    src/androidTest/...
  core/                 # Pure Kotlin/JVM; state, command, buffer, patch validation
    src/main/...
    src/test/...
  gateway/              # Phase 3以降、必要時に追加
  docs/
    decisions.md
    validation.md
    setup.md
    gateway-protocol.md # gateway追加時
  .gitignore
```

- CoreはAndroid Context、ネットワーク、LLM SDKを参照しない。音声・編集・入力先・時間をinterface化しFakeで置換可能にする。
- UIイベント、音声final、AI応答を単一の状態管理に集約。非同期I/Oは適切なDispatcher。状態変更とInputConnection操作は順序を保証し、必要なAndroid APIをmain threadで実行。
- ローカルテストではFakeSpeechEngine、FakeTextEditEngine、FakeEditorBridge、FakeClockを利用。外部APIキーなしでビルド・主要テストが通ること。

## 2. Phase 0 — AURA実現可能性の検証（初回タスク）

### 2.1 調査・初期化

- `git status`、ファイル一覧、`java -version`、SDK配置、`adb version`、`adb devices -l` を確認する。未接続/未導入なら不足事項と導入手順を `docs/setup.md` に記載。無断でOS設定やPCのグローバル環境を変更しない。
- Android公式のIME開発、`InputMethodService`、`InputConnection`、`EditorInfo`、`SpeechRecognizer`、Android XR資料を確認。根拠URLを `docs/decisions.md` に残す。
- 最小Androidアプリ、Gradle wrapper、README、テスト用ActivityとIMEサービスを作る。IMEサービスは `android.permission.BIND_INPUT_METHOD` で保護し、適切なintent-filter、IME XMLメタデータ、日本語サブタイプを設定する。エクスポート設定を明示する。

### 2.2 試作機能

- 設定Activity: IME有効化設定を開く、IME選択UIを開く、マイク権限をリクエスト、テスト用入力欄。許可を強制しない。
- IME View: 状態表示、`テスト入力`（固定文字列 `JARVIS テスト`）、`マイクテスト`（明示押下で短時間のみ）、`停止`、`IME切替` の大型ボタン。
- マイクテストはまずAudioRecord等で録音可否・レベルをメモリ上で確認する。短い認識テストは利用可能なAndroid音声認識サービスを使ってもよいが、外部送信の可能性を説明して同意を得てから実行。録音データは保存しない。連続音声認識はまだ実装しない。
- 安全欄判定、非表示・フォーカス変更・破棄時の録音停止、失敗表示を最低限実装。
- デバッグログはライフサイクルや成功・失敗のイベントのみ。文章・録音・認証情報・個人情報を出さない。

### 2.3 検証方法

環境が整っている場合の例（実際のvariant・パッケージに合わせる）:

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
adb devices -l
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell ime list -a
```

デバイスが複数なら対象を `adb -s <serial>` で指定する。AURAのADB有効化と接続方法は実機の公式手順・画面に従う。端末接続や権限の確認が必要なら明示する。IMEの有効化・選択はユーザーが設定画面で実施し、戻し方も説明する。実機接続のない環境でadbコマンドを成功扱いしない。

`docs/validation.md` に下表の結果を記録する。初期状態は未実施。端末、OS、ビルド、アプリ名、再現手順、結果、制約を記載する。

| ID | 確認 | 結果 |
|---|---|---|
| P0-01 | APK導入、IME有効化、選択、元のIMEへの復帰 | 未実施 |
| P0-02a | AURAの標準入力欄・ChatGPT・ChromeでViewが表示される | 未実施 |
| P0-02b | ピンチでボタンを操作でき、固定文字列を一度だけ挿入できる | 未実施 |
| P0-03 | マイク権限、録音・短時間音声認識の利用可否 | 未実施 |
| P0-04 | 秘密欄、IME非表示、アプリ/欄切替で録音停止 | 未実施 |
| P0-05 | 標準IMEに戻せる、クラッシュ後も通常入力に復帰できる | 未実施 |

**Phase 0出口:** ビルド・ローカルテスト結果＋実機の必須項目が合格。AURAでIMEが選べない/表示できない/音声が取得できない場合は停止。失敗の原因を切り分け、専用アプリ＋明示的共有、OSの許可された入力経路などの代替案を提示する。勝手にアクセシビリティサービス等へ切り替えない。

## 3. Phase 1 — 入力基盤

Phase 0の合格後に開始する。

- `core` に SessionState / Action / Reducer / DraftBuffer / UndoStack / SpeechEvent を実装。sessionId、revision、utteranceIdの整合性と上限を管理。
- UI: draft・partial・状態、開始/停止/再開/確定/破棄/IME切替。初期はFakeで開発。実機で使う音声エンジンの候補は公式APIとPhase 0結果から比較する。
- 確定時だけ `InputConnection.commitText(text, 1)`。入力欄変更のチェック、明示的な選択範囲置換、二重確定防止、false/例外処理、録音停止。
- ライフサイクル終了時に音声、ネットワーク、Coroutineを停止し古いイベントを無効化する。
- 文章を永続化しない。沈黙では確定しない。真の一時停止後はボタン再開。

出口: Fakeまたは利用可能な短時間認識により、入力・修正用バッファ・確定・キャンセル・停止が動く。AURAで文字入力成功、旧セッション混入なし。

## 4. Phase 2 — コマンド処理

- `CommandParser` はpure Kotlin。トリガーの先頭判定・許容表記・10秒待ち・エスケープ・未知コマンドの扱いを `SPEC.md` に従い実装。
- 基本操作はLLMを呼ばない。Undo、確定、一時停止、キャンセル確認、単純置換、候補選択、文節指定。すべてUIアクションと共通化する。
- 発話途中のpartialでは操作しない。候補revisionの不一致や古い音声イベントを拒否する。
- Fakeで複雑な編集案も確認できるようにし、代表的な日本語と英語混在のテストデータを用意する。

出口: 主要コマンドのユニットテストが通る。誤発動・通常発話と編集命令の混同がない。ネットワーク不要でコマンド処理を検証可能。

## 5. Phase 3 — クラウド音声・AI編集・候補

### 5.1 プロバイダー比較と確定

OpenAIを第一候補とするが、モデル名・料金・イベント仕様を推測しない。実装時の公式ドキュメントを確認し、以下を `docs/decisions.md` に記録する。

- ストリーミング認識の方式、partial/final、VAD、再接続、順序・重複排除、日本語＋英語、ヒント、無音時課金、費用、データ保持条件。
- OpenAIのRealtime transcriptionを本命として検証。Android標準SpeechRecognizerは連続認識の制約があるため、短い発話の比較・fallback候補。必要に応じてローカルVAD＋区切り送信も比較する。
- AI編集は構造化出力をサポートする低遅延・低コストのモデルを選ぶ。自然文の全権エージェントにしない。
- 15分の利用と想定月間利用時間から料金を試算。予算をユーザーに確認してから有料実測を行う。ChatGPTの契約とAPI料金は別。

### 5.2 ゲートウェイ

- 個人用の最小サーバー。TypeScript/Node.jsを第一案。ローカル開発ではFake/テスト用サーバーを用意し、本番運用先や外部公開は勝手に決めない。
- `OPENAI_API_KEY` 等はサーバーのみの環境変数。`.env.example` は値のないテンプレート。AndroidのAPKや `BuildConfig` には秘密鍵を埋め込まない。
- 認証付きHTTPS/WSS、リクエスト制限、タイムアウト、セッション制限、明示的切断、異常時の処理。認証なしのLAN/外部公開、証明書検証無効化は禁止。本番では有効なTLSを使用。
- Androidからはゲートウェイへの認証情報だけを保持し、必要に応じてKeystoreを用いた暗号化。通信データ・認証情報・音声をログに残さない。
- `docs/gateway-protocol.md` に入出力、エラー、イベント順序、認証、サンプル（架空の値）を記載。

### 5.3 音声・編集

- ストリーミング音声を入力欄とIMEが有効な間だけ処理。停止・非表示に連動して音声取得、キュー、通信を止める。無音でも論理セッションを維持しつつ、料金/タイムアウト上限を守る。
- 非同期編集時は入力をゲートして競合を防止。コマンドとdraftだけをAPIに渡し、既存入力欄の周辺テキストを送らない。
- 厳密な構造化出力、revision照合、patch範囲・original一致・非重複・UTF-16境界・長さ検証。LLMの出力から任意操作を実行しない。
- 曖昧な指示は確認、候補を提示。無条件の意味改変は禁止。自動候補を毎partialごとに呼び出さずdebounce、同時数制限。LLMの失敗時も通常入力とローカル操作を継続可能にする。
- ユーザー辞書は手動登録、読み/表記/自動適用可否を持ち、文脈で危険な置換は候補に留める。

出口: AURAで声だけの入力・修正・候補選択・確定ができる。通信障害・古いAI応答・秘密欄に関するテストが通る。モデル・料金・データ保持・認証の決定が文書化されている。

## 6. Phase 4 — XR UX

- UIは標準Viewを使い、72dp程度から主要ボタンを拡大、誤操作率を見ながら配置調整。画面サイズを固定で仮定しない。長い文章や大きなフォントでも利用可能にする。
- 近未来的な暗色＋シアンのUI、状態ラベル・変更差分、短いオリジナル効果音、必要時のみTTS。公式作品の素材や特定人物の声を使用しない。
- TTS中の自己音声の誤認識、YouTube等の音声、家事の雑音、長い沈黙、片手入力を実測する。
- 実機の標準IMEと比較する。SPECのM-01〜08、性能目標を `docs/validation.md` に記録。目標未達は数値と対策を報告し、隠さない。

出口: ユーザーが皿洗いを想定した両手なし、掃除を想定した片手の操作を検証し、次に改善するペインを判断できる。

## 7. テスト設計（必須ケース）

| 分類 | ケース |
|---|---|
| トリガー | ジャービス/JARVIS、句読点・空白、文中にある名前、prefixなしの命令形、トリガーだけ→次の発話、待ち時間切れ、エスケープ、未知コマンド |
| バッファ | partial→final、同じfinalの重複、順序逆転、長文、日本語句読点、改行、絵文字、空文字、Undo上限 |
| 編集 | 一意な置換、同音異義語、複数一致、番号選択、範囲外番号、候補revision不一致、AI構造化出力失敗、原文不一致、重複patch、サロゲート境界 |
| セッション | pause/resume、無音、タイムアウト、IME非表示、入力欄切替、権限剥奪、古い応答、遅延final、TTSの自己認識抑制 |
| 確定 | 成功、空バッファ、二重押下、選択範囲、外部カーソル移動、InputConnectionがnull/false/例外、送信アクションを発火しない |
| セキュリティ | text/web/visible/number password、no personalized learning、未同意、判定不能欄、gateway未認証/タイムアウト、ログに本文/秘密なし |
| 障害 | ネットワーク断、認識サービスなし、レート制限、LLM応答遅延、キャンセル、プロセス再起動、標準IMEへの復帰 |

最初はFakeで再現性の高いJVMテストを作る。Android frameworkの挙動はinstrumentation/実機で確認。テスト用データは架空の文章のみ。テストを実行した環境とコマンド、件数、未実施の理由を報告する。

## 8. 開発品質・完了報告

- 依存追加は目的を説明。過剰な抽象化や巨大なサービスクラスを避ける。小さい差分と分離された副作用を優先する。
- READMEに開発環境、ビルド、テスト、APK出力位置、設定、標準IMEへの戻し方を記載。gateway追加後はその起動方法も追記する。
- 変更後は該当するGradleのunit test / lint / assembleを実行する。gateway追加時はlockfileを含め、型チェック、テスト、ビルドも追加。利用できないタスクを実行済みとしない。
- CI追加はローカルでの動作検証後に必要に応じて。クラウドAPIをCIで自動呼び出さない。
- 秘密鍵、local.properties、keystore、`.env`、ビルド成果物をGitに含めない。Gradle wrapperはコミット対象。秘密の例は架空値のみ。
- 一つのPhase完了時に日本語で報告: 実装内容 / 変更ファイル / 実行コマンドと結果 / 未検証事項 / 実機での確認手順 / 次のゲート。ユーザーに実機テストを依頼するなら期待結果も明記する。

## 9. Codexへの初回依頼（そのまま使用可）

> AGENTS.md と SPEC.md を読んで、Phase 0 のみを実装してください。まず環境と既存リポジトリを確認し、XREAL AURAで独自IMEが動作するかを検証する最小Androidアプリを作ってください。IME設定・選択、巨大ボタン、固定文字列の挿入、マイク権限と短時間のマイクテスト、非表示時の停止を実装します。可能なビルド・テスト・lintを実行し、APKのパス、AURAでの操作手順、標準IMEに戻す方法、確認チェックリストをREADME/docsと最終報告にまとめてください。実機が接続されていない場合はその旨を明記し、実機検証に進める状態で止めてください。クラウドAPI連携・課金・デプロイ・本格UIにはまだ着手しないでください。

