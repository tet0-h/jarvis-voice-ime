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
