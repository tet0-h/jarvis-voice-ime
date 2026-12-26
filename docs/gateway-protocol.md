# Wi-Fi モックの通信仕様と AURA 確認手順

0.5.0-wifi-mock は開発用です。中継は同じ LAN 上の手元のマシンで動きます。初期設定後は USB を抜けます。個人用の初回登録・音声経路は下記と [個人用の運用手順](personal.md) を参照してください。

## 個人用 Cloud Speech-to-Text 0.9 の通信仕様

0.8 の登録・端末認証と音声プロトコルを維持する。端末から認識先を指定することはできない。個人用中継の上流はシンガポールの Speech-to-Text v2 同期認識に固定。旧 APK は送信先の表示が異なるため、新旧混在中は使用しない。

Android 標準 TLS、承認済みの固定 HTTPS オリジン限定。POST のリダイレクト・再試行なし。Content-Length 必須。以下の H は UTF-8 の SHA-256 を小文字16進で表す。区切りは LF。秘密 P と T はそれぞれ端末が生成した独立の256ビット乱数を小文字16進64桁で表す。

1. D = H(`jarvis-device-v1\nT`)、期限 E は作成から5分後の Unix ミリ秒。管理者が承認する照合コードは E、ピリオド、H(`jarvis-pair-v1\nURL\nE\nP\nD`) の連結。URL は例として `https://voice-test.run.app`。架空データでのハッシュ例は PersonalVoiceTest にある。
2. `POST /v1/personal/register` は X-Jarvis-Mode が personal-enroll、X-Jarvis-Expires が E、Authorization が Bearer P、本文は text/plain の D。成功時は 204 空応答。証明はその場で消費する。
3. `POST /v1/personal/voice` は X-Jarvis-Mode が personal-voice-vertex-v1（0.9.0 は personal-voice）、Authorization が Bearer T、本文は audio/wav（PCM16 モノラル、16/44.1/48 kHz、8秒・768044バイト以内）。任意ヘッダ `X-Jarvis-Vocabulary` は base64url エンコードの UTF-8 JSON 文字列配列（4096バイト以内・最大50語・各60文字以内・制御文字禁止）で、個人用 Gemini 3.5 Transcribe の `customVocabulary`（先頭 `'ジャービス'` 固定）へ一時的に渡される。ログ・Firestore には保存しない。成功は 200 text/plain UTF-8、最大4000 UTF-16 コード単位。端末で対象欄・処理・セッションが有効な場合だけ下書きまたはローカル音声コマンドとして適用する。
4. （オプトイン）`POST /v1/personal/edit` は環境変数 `JARVIS_ENABLE_PERSONAL_EDIT=vertex-gemini-3.5-flash-lite-global` 設定時のみ有効（未設定時は 404）。X-Jarvis-Mode は `personal-edit-vertex-v1`、Content-Type は `application/json`（2〜16384バイト）、Authorization は `Bearer T`。本文は `{"draft":"...","instruction":"...","vocabulary":["..."]}`（draft 最大4000文字、instruction 最大200文字、vocabulary 任意・最大50語）。成功は 200 `application/json; charset=utf-8` で `{"status":"proposal"|"clarify"|"no_change","message":"...","patches":[{"start":0,"end":3,"original":"...","replacement":"..."}]}` を返す。日次60回上限は音声認識と合算され、下書き・指示・パッチ内容はログ・Firestore に保存しない。
5. 400 不正本文・不正語彙ヘッダ、401 未承認・失効・再利用、403 HTTPS 不備、404 経路違い・未有効、409 モード違い、410 停止・期限、413 サイズ、415 形式、429 処理中・上限、502 認識/編集失敗、503 ストア障害・競合。中継の処理期限は12秒で、切断時は応答なしの場合もある。失敗時はセッションを停止する。

## Wi-Fi モックを AURA で確認

1. Android SDK 35、JDK 17、Node.js 22 以上、OpenSSL と ADB を用意します。リポジトリのルートで次を実行します。JVM の通信テストも Node と OpenSSL を使います。

   ```sh
   ./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
   node --test gateway/*.test.mjs
   ```

2. 実機を更新してよい場合に限り、署名が従来版と同じデバッグ APK を導入します。複数台なら `-d` の代わりに `-s SERIAL` を指定し、モック起動時も `JARVIS_ADB_SERIAL=SERIAL` を指定します。署名が違う場合は上書きせず中止します。

   ```sh
   adb -d install -r app/build/outputs/apk/debug/app-debug.apk
   ```

3. JARVIS 設定画面でマイク権限と IME 選択を確認。通常欄 A で初回設定前に **Wi-Fi モック** を押すと、未設定の案内が出てマイクは開きません。USB の中継が動いていても自動では選びません。
4. AURA と中継機を信頼できる同一 LAN に接続し、両機の時計を確認します。中継機の LAN 側 IPv4 を指定して、AURA を USB 接続したまま次を実行します。例の IP は実際の値に置き換えます。外部公開、ポート転送、トンネル、共有ネットワークでの利用は禁止です。

   ```sh
   node gateway/wifi-mock.mjs 192.168.1.20
   ```

5. `Wi-Fi mock ready` が出たら USB を外します。既存 USB セッションを使用中なら、その検証が終わってから行います。通常欄 A で **Wi-Fi モック** を押し、送信の説明を確認して20秒以内に **同意して開始（Wi-Fiモックへ送信）**。個人情報のない短い文を話して静かに待ちます。固定文「これは中継サーバーのテスト応答です。」が下書きだけに出れば通信成功です。何を話しても模擬応答です。実認識・音声による置換や確定の精度は評価できません。
6. **セッション停止** で下書きを保持し、**入力欄に確定** で一度だけ挿入されることを確認。録音中・送信中の停止、通常欄 B への移動、IME 非表示、パスワード欄で古い結果が入らないことも確認します。無発話30秒、2分、8発話のいずれかで停止します。
7. 今回のモックだけを Ctrl+C で終了します。稼働中のセッションで通信断を試す場合、次の送信で停止し、下書き保持・自動再試行なし・USB 切替なしを確認します。再接続後に残った専用設定を消すには、以下を実行します。失効済みの設定は次回起動で上書きされます。IME は **IME切替** から戻せます。

   ```sh
   adb -d shell run-as dev.jarvis.ime rm -f files/jarvis-wifi-mock files/jarvis-wifi-mock.tmp
   ```

## 中継と Android の契約

- Wi-Fi は明示指定した RFC1918 IPv4 にのみバインドし、自動テスト用に 127.0.0.1 も許容します。ポートは OS が割り当てます。証明書の IP SAN は指定 IP と一致させ、秘密鍵はメモリ内のみ。TLS 1.2 以上。端末は起動ごとの証明書だけを信頼し、標準の接続先検証を使います。
- デバッグ版のアプリ専用 `files/jarvis-wifi-mock` に、HTTPS URL、ランダムな256ビットのトークン（小文字16進64桁）、期限（Unix ミリ秒）、証明書 PEM の順で改行区切りで渡します。信頼済みの ADB の標準入力を使います。アプリのバックアップは無効です。USB 版は従来の3ファイルと 127.0.0.1:8787 を使用します。
- `POST /v1/transcribe` に `Authorization: Bearer <起動時のトークン>`、`X-Jarvis-Mode: mock`、`Content-Type: audio/wav`、固定 Content-Length を指定します。本文は PCM16、モノラル、16/44.1/48 kHz、最長8秒、最大768044バイトの WAV のみ。Wi-Fi 起動コマンドは実 API モードを受け付けません。USB の `gemini` は従来の日本語逐語認識と「ジャービス」の語彙ヒントを保持します。
- 200 は UTF-8 のテキストで、Android 側は最大4000 UTF-16コード単位まで受理します。400 は WAV 不正、401 は認証失敗、409 はモード違い、410 は期限切れ、413 はサイズ不正、415 は形式違い、429 は上限または処理中です。終了済みなら接続自体が失敗します。エラー本文や資格情報を表示・記録しません。
- 中継の処理は同時1件で、モックは起動から10分・最大8回。Wi-Fi の待受は同時4接続、累計32接続まで。Android は接続3秒・読み取り15秒・処理全体22秒。送信中は録音せず、接続を切断して取り消します。停止・欄変更・期限切れ・設定変更後の応答は破棄します。自動再試行、リダイレクト、別経路への切替はしません。

## デプロイ前の判断

このプロセス内の制限は再起動でリセットされます。公開や実 API の前に、運用先と予算、正式な TLS、端末ごとの期限付き認証と失効・更新、端末側の保護、全インスタンス共通の永続的な回数・金額上限、ログと保持方針を決めます。実 API と費用を承認後、Mac 中継なし・USB なしの AURA で、発話、置換、確定、入力欄への一度だけの反映を確認します。

## 検証記録（2026-12-12 JST）

- Mac、Node.js 26.15.0、OpenSSL 4.1.0。上記 Node テスト20件が合格。USB・Wi-Fi の両起動コマンドをテスト用 ADB とループバックで実行し、模擬 WAV の往復、未信頼 TLS、認証なし・不一致、モード違い、期限・回数上限、送信途中のタイムアウトと切断、終了を確認しました。USB テストでは既存ポートを避けて一時ポートを使用しました。
- 別途 JDK 17.0.8 の HttpsURLConnection で Wi-Fi モックへのループバック接続を確認しました。未信頼 TLS を拒否し、認証不一致で401、モード違いで409、正しい WAV で200と固定文を確認しました。
- Mac に Android SDK 35、Kotlin コンパイラ、Gradle 8.11.1 のキャッシュがなく、Gradle タスク、追加した Kotlin のテスト、APK 生成、実機の IME・LAN 疎通は未確認です。実 API 呼び出しは行っていません。

## クラウド実文字起こし専用経路（0.7.0）

認証付き HTTPS の `POST /v1/voice`、`X-Jarvis-Mode: cloud-voice` と専用の短命 Bearer を使用する。音声は固定長 audio/wav、成功時は text/plain の UTF-8 文字起こし。端末に API キーは配布しない。固定文のホスト試験とは設定・送信先・資格を分離し、失敗時に経路を変更しない。[入出力、エラー、制限と試験手順](cloud-voice.md)を参照。
