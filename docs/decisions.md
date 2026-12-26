# フェーズ0の技術判断

- 2D標準Viewと InputMethodService を使用。XR SDKへの依存は追加せず、AURAがピンチ操作をクリックとして渡すかを実機で確認します。
- compile/target SDKは35。minSdk 28は通常Androidでの予備検証を含む仮値で、AURAの実機APIレベルではありません。
- 録音はローカルの AudioRecord を明示操作で最大3秒だけ使用。パスワード系・数値・入力種別なし・IME_FLAG_NO_PERSONALIZED_LEARNINGを除外。入力セッション終了または非表示で録音を破棄します。
- 文字入力は固定文字列と commitText のみ。選択中の文章を置き換えず、送信は実行しません。入力接続がカーソル位置を報告しないアプリでは安全側に倒してテスト入力しません。
- 音声認識・クラウド連携・課金・デプロイは追加していません。

一次資料: [IME開発](https://developer.android.com/develop/ui/views/touch-and-input/creating-input-method)、[InputMethodService](https://developer.android.com/reference/android/inputmethodservice/InputMethodService)、[InputConnection](https://developer.android.com/reference/android/view/inputmethod/InputConnection)、[EditorInfo](https://developer.android.com/reference/android/view/inputmethod/EditorInfo)、[AudioRecord](https://developer.android.com/reference/android/media/AudioRecord)、[SpeechRecognizer](https://developer.android.com/reference/android/speech/SpeechRecognizer)、[Android XR](https://developer.android.com/develop/xr)、[AGP 8.9](https://developer.android.com/build/releases/past-releases/agp-8-9-0-release-notes)。

## フェーズ1の判断

- 音声は [Android SpeechRecognizer](https://developer.android.com/reference/android/speech/SpeechRecognizer) の端末内API（API 31以上）のみ。非対応時はデモで入力フローを確認できます。一般の認識APIは音声をネットワーク送信し得るため、フォールバックしません。
- 認識は発話ごとに開始、途中候補は表示専用、確定候補は下書きのみ。明示確定まで既存アプリへ書き込みません。音声認識は最長15秒、IMEを非表示または入力欄切替で破棄します。
- 一般の認識APIやクラウド実装、音声コマンド、文字単位の下書き編集は次段階の対象です。
- 音声や下書きを保存・ログ出力せず、アプリのインターネット権限も持たせません。

## フェーズ1: Geminiへの切替
AURAの短い録音に対し、Gemini 3.5 TranscribeのInteractions APIを採用。WAVをインラインで送り、ファイルアップロード、状態保存、自動再試行を使わない。日本語（ja-JP）の逐語モードとし、出力は下書きのみ。USBには専用の `gemini` モードを追加し、旧OpenAI版やモック表示でGeminiの実呼び出しが発生しないようにした。
根拠: [公式文字起こしガイド](https://aistudio.google.com/docs/transcribe)、[Interactionsの保存と保持](https://aistudio.google.com/docs/interactions-overview#data-storage-retention)。

## フェーズ3: 1回のUSB中継で複数の発話

APKの送信操作とUSBプロトコルは変更しない。既定は1回、`--session` を指定した場合のみ10分間・最大8回とし、失敗したAPI試行も数える。処理は1リクエストずつ。起動中は事業者の自動呼び出しや再試行を行わず、音声や文章もログに出さない。終了時は自分が起動した中継だけを停止し、アプリの一時ファイルとUSB転送を片付ける。既存のADB転送は上書きしない。

AURAで複数発話モードの成功報告あり。ただし、呼びかけが「ジャビス」「ジャミス」になり、指示が下書きに入ることがあった。

### 呼びかけの認識ヒント

[Geminiのカスタム語彙](https://aistudio.google.com/docs/transcribe#custom-vocabulary)で「ジャービス」だけをヒントに渡す。逐語モード、日本語指定、既存のコマンド判定は維持。似た音まで受け入れると通常の文章で意図しない編集・確定が起き得るため採用しない。

実機では「ジャービス、元に戻して」を複数回試し、呼びかけの成功を数える。「ジャービスについて話します」のような通常文が下書きに残ることも確認する。ヒント適用後の実機評価は未実施。連続録音、AI編集、Macなしの接続は別ステップ。

### 明示開始する音声セッション

既存の短い録音＋Gemini中継を再利用する。明示同意後にだけマイクを開き、音量と無音による暫定判定で発話を区切る。応答待ちの録音・キュー・再試行は行わない。最大2分・8発話・無発話30秒。欄切替・IME非表示・停止で録音と送信を止め、開始済みのリクエストは切断し、遅れて届く結果は破棄する。クラウドに到達した音声や料金は取り消せない。認識後のコマンド判定と確定ガードは維持。手動録音・送信モードも残す。

判定に音量を使うので水音や周囲の会話を拾う場合がある。無音や短いノイズの判定は合成PCMの自動テスト、AURAのマイク・実発話・雑音は実機のテストで評価する。真のストリーミングやMacなしの利用は別工程。

## フェーズ3Bの実機結果と次工程（2026-12-12 JST）

- AURAの `0.4.0-guided-session` で、ハルさんが発話から音声確定までと、同一セッション内での確定前の音声置換を確認。雑音下での動作や取消は今回の合格範囲に含めない。
- 次工程の第一候補は、既存の Gemini 3.5 Transcribe 中継を認証付き HTTPS に移し、AURA が Wi-Fi 経由で接続する構成。文字起こしの挙動・認識ヒント・ローカルのコマンド判定は変えず、USB 版も維持する。Google の API キーはサーバーだけに置く。
- 実装の最初の区切りは、外部ホストや実 API を使わないモック検証。未接続の `HttpsTranscriber` をそのまま切り替えに使わず、USB 経路のモード識別・キャンセル・応答上限と同等の挙動を確認する。無認証、上限超過、通信断・タイムアウト、欄切替後の遅延応答をテストする。公開前に、有効期限のある個別認証と、再起動や複数インスタンスで回避されない利用上限を設計する。音声・下書き・トークンをログに残さない。
- デプロイ先、費用・上限、実 API 呼び出しは別途確認。最終実機ゲートは、Mac の中継を停止し USB を外した状態で、AURA の Wi-Fi だけでテスト文の発話・置換・確定が通ること。

## フェーズ3Cのローカル Wi-Fi モック（2026-12-12 JST）

- 音声セッションの開始ボタンを USB と Wi-Fi モックに分ける。接続設定の有無による自動切替では、意図しない宛先への録音送信や課金を招く。手動送信は従来どおり USB 専用。同意した設定と送信・応答時の設定を照合し、変更時は停止する。模擬応答を音声コマンドとして実行しない。
- USB の TLS・認証・モード・取消処理を共通化。検証用の Wi-Fi 中継はローカル IPv4、専用の短命トークン、起動ごとのサーバー証明書に限定。USB 転送は触らず、設定だけをデバッグ用 ADB で渡す。中継側の上限はモックにも適用。公開用の認証や課金管理は未実装。
- [通信仕様と確認手順](gateway-protocol.md)に従って USB なしのモックを先に評価する。実認識の移行前に、接続先、認証の発行・失効、費用、再起動をまたぐ上限の承認が必要。実 API や公開環境には変更を加えない。

## フェーズ3Cの実機結果と3Dのホスト試験

- 0.5.0-wifi-mock で初期設定後に USB を抜き、AURA からの発話に Wi-Fi 経由の固定応答が戻ることを本人が確認。初回は AURA のネットワーク接続が切れていた。再接続でブラウザと LAN 疎通が復旧した。
- 0.6.0-host-test は専用の設定ファイルと Android 標準の TLS 検証を採用。端末別の短命資格を Android Keystore の鍵で保護する。USB・Wi-Fi モックの証明書は流用しない。偽上流は既存の Interactions 形式を検証し、固定文だけを返す。実 API モードへの切替は実装しない。
- テスト用の共通上限は同一 SQLite ファイルで永続化。分散運用と費用の制御には別途、共有ストア・予算・停止条件の決定と承認が必要。[起動・配布・実機手順](host-test.md)を参照。

## フェーズ3Dの実機結果と Cloud Run 試験準備

- 0.6.0-host-test（versionCode 10）は既存 SDK CLI で生成し、Android テスト31件が合格。AURA で未設定の案内まで確認済み。今回は Android の変更なし。
- 東京の Cloud Run と Firestore Native を候補とし、初期化後5分・全端末合計4回の固定応答だけを試す。コンテナには実認識のコードを含めない。SQLite はローカル試験用として維持する。
- AURA から直接接続する案では、一時的に外部から到達可能な URL とアプリ側での端末認証を組み合わせる。公開・課金・作成は未承認。[試験手順と停止条件](cloud-run-test.md)を参照。

## フェーズ3E　東京の固定応答試験完了とクラウド実文字起こし準備

- 0.6.0 でハルさんが Mac・USB なしの東京 Cloud Run 固定応答を AURA で確認。試験専用プロジェクトは撤去済み。次の実 API 利用・公開・課金・端末更新は未承認。
- 0.7.0-cloud-voice は個別の設定形式・暗号鍵・同意・URL・Firestore コレクション・コンテナを使用。固定応答から有料経路に切り替わることを防ぐ。USB と共通の Gemini 3.5 Transcribe リクエストを使い、コマンド判定と確定のガードは端末内に維持する。
- 試験の既定案は5分・合計4回・1発話最大8秒。上流送信前に枠を消費し、失敗や取消時も自動再試行・返却なし。実環境の承認範囲、費用、鍵管理、停止方法は [クラウド音声試験](cloud-voice.md) を参照。

## フェーズ3F　短時間試験の結果と個人用初版

- 0.7 の東京 Cloud Run 経由で、USB を外した AURA の実 Gemini 認識は4回とも HTTP 200。設定発行から5分で確定直前に期限を迎え、今回の入力欄への挿入は未確認。試験は停止・非公開化済み。
- 0.8.0-personal では初回登録の期限と日常の利用を分離する。管理者は5分限定の端末生成の照合コードだけを承認。端末は登録資格を専用 Keystore 鍵で保護し、セッションごとに同意を求める。端末紛失時にはサーバー上で個別に失効させる。
- 個人用中継の日次上限を端末枠ごとに60発話、全端末合計60発話に変更。日本時間0時の切替、1セッション8発話、1発話8秒は維持する。Firestore の専用文書で送信前に消費し、停止・再登録でも当日分は戻さない。旧試験とは起動・認証・経路・状態を分離し、音声処理と上流形式を共用する。今回はローカルのみ。[運用案と要承認事項](personal.md)を参照。
- 0.8.1-personal（versionCode 13）で「個人用 Gemini」の同意画面を日本時間1日60発話（端末ごと・全端末合計とも）に合わせた。アプリ ID は dev.jarvis.ime を維持。登録・録音・送信の処理と旧試験の案内は変更しない。

## フェーズ3G　個人用の認識先を Cloud Speech-to-Text v2 に移行

- 料金確認後の方針に沿い、0.9.0-cloud-speech（versionCode 14）から個人用に限り Chirp 2 の同期認識を使用する。シンガポールで日本語と「ジャービス」の認識ヒントを併用できることを [言語・モデル対応表](https://docs.cloud.google.com/speech-to-text/docs/speech-to-text-supported-languages) で確認。東京の中継と音声認識リージョンを区別して案内する。
- [地域別エンドポイント](https://docs.cloud.google.com/docs/security/compliance/restrict-endpoint-usage) と [認識 API](https://docs.cloud.google.com/speech-to-text/docs/reference/rest/v2/projects.locations.recognizers/recognize) に従い、実行 ID で認証する。個人用イメージに Gemini の通信モジュールや鍵は含めない。失敗時に送信先を切り替えない。旧0.7と USB は従来の Gemini を維持する。
- 既存 URL、端末登録、Keystore、Firestore 文書、世代、日次上限と確定ガードを維持する。旧 APK からも同じ形式の送信が可能なため、切替中は利用を停止し、中継と APK の両方を揃えてから再開する。[移行・検証手順](personal.md)を参照。今回の作業範囲はローカル実装と模擬検証のみ。

## フェーズ3H　個人用 Cloud Run 中継の軽量 LLM 構造化編集パッチ（オプトイン）

- ローカルコマンド（置換・削除・Undo・候補選択）で表現しづらい意図ベースの修正（「技術用語を英語表記にして」「もう少し簡潔にして」「編集して：…」）のため、個人用 Cloud Run 中継にオプトインの `POST /v1/personal/edit` を追加する。
- モデルは Google Cloud の GA モデル `gemini-3.5-flash-lite`（global、デフォルト thinking `MINIMAL`、`responseMimeType: "application/json"` + 厳格な `responseSchema`）を採用する。`gemini-2.5-flash-lite` は 2026 年 10 月 20 日に廃止済みのため使用しない。
  - 一次資料: [Gemini 3.5 Flash-Lite モデル情報](https://docs.cloud.google.com/gemini/platform/models/gemini/3-5-flash-lite)、[Gemini 3.5 Flash-Lite ガイド](https://docs.cloud.google.com/gemini/platform/models/guides/gemini-3-5-flash-lite)、[Structured Output（生成出力の制御）](https://docs.cloud.google.com/gemini/platform/models/capabilities/control-generated-output)。
- 安全策:
  - 中継側で環境変数 `JARVIS_ENABLE_PERSONAL_EDIT=vertex-gemini-3.5-flash-lite-global` を明示設定するまで既定で無効（`404`）とし、想定外の値が設定された場合は起動を拒否する。
  - 既存の端末認証（Bearer + Keystore）・ホットリボーク・緊急停止・日次上限（1日60回・音声認識と合算）をそのまま共有する。下書きと編集指示と任意の語彙リストのみを送り、他アプリ入力欄の周辺テキストは送らない。
  - 応答は `{status: "proposal" | "clarify" | "no_change", message, patches}` の構造化パッチのみを許可し、サーバーと Android の両側で範囲・重複・`original` 完全一致・UTF-16 サロゲート境界・4000文字上限を二重検証する。
  - 端末側では自動適用せず、必ず適用前プレビューを表示し、ユーザーの明示操作（「ジャービス、適用して」または `適用して` ボタン）で下書きへ反映（Undo 可能、未確定）する。
- 実環境での有効化・デプロイ・課金はユーザー承認後に実施する。今回の範囲はローカル実装と自動テストのみ。

