# JARVIS

AURAで録った最大8秒の音声をUSBでMacへ渡します。Geminiモードでは、画面で **Geminiへ送信** を押したときだけMacからGoogleへ送り、結果をJARVISの下書きに表示します。**入力欄に確定** を押すまで挿入せず、メッセージの自動送信もしません。

## 手順

1. 以前のJARVIS中継が動いていれば、そのターミナルで Ctrl+C。AURAをUSBでMacに接続し、USBデバッグを許可します。
2. APKが導入済みなら、そのまま使えます。新規ビルド・インストールは下の開発環境を参照してください。AURAの「IMEを選択」からJARVISを選びます。
3. Macで `bash scripts/start-gemini.sh` を実行。キーを求められたら、このターミナルにだけ貼ってEnter（入力は表示されません）。Gemini APIの有料プロジェクトに紐づいたキーを使ってください。
4. 中継がReadyになったら、AURAのJARVIS設定画面にある「通常欄 A」で **録音する → 短いダミー文を話す → 録音を終了 → Geminiへ送信**。文字起こしが下書きだけに出ることと、**入力欄に確定** で初めて入力欄に入ることを確認します。
5. テストが済んだらMacで Ctrl+C で終了。次の実API試行には再起動が必要です。通常キーボードへの切替はAURAのIME選択から行います。

## オフライン模擬テスト

本番モードを止めて `bash scripts/start-usb.sh mock`。同じ手順で **Macへ送信** を使うと固定文が返り、外部通信やAPI課金はありません。

## 通信・プライバシー

- [Gemini 3.5 Transcribe](https://aistudio.google.com/docs/transcribe) に、日本語の文字起こし用の短いWAVだけを送ります。起動につきAPI試行1回、自動再試行・別プロバイダーへの切替なし。APIキーはMacの中継プロセスのみで使い、AURAに渡しません。
- AURAとMacはUSBのループバックのみ。セッション専用TLS証明書とトークンを使用し、終了時に後片付けします。先にUSBを抜くと端末側の後片付けができない場合があります。音声、文章、キーはアプリのファイル・ログに残しません。Interactionsの状態保存は `store: false`。事業者側の取り扱いは[Gemini API利用規約](https://ai.google.dev/gemini-api/terms)を参照してください。
- 外部へ向けて開始済みの送信は取り消せません。最初は個人情報のない短いダミー文だけで試してください。

## 開発環境

Androidの開発にはJDK 17、Android SDK 35、Platform-Toolsを使います。Macの中継にはNode.js 22以上とOpenSSLが必要です。GradleがAndroid SDKを見つけられない場合は、ローカルの `local.properties` に `sdk.dir` を設定します。

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
node --test gateway/*.test.mjs
```

APKの出力先は `app/build/outputs/apk/debug/app-debug.apk`。既存のJARVISを更新するには署名が一致する必要があります。別のデバッグ鍵でビルドしたAPKはそのまま上書きできません。署名鍵やAPIキーはリポジトリに入れないでください。

AURA実機で確認した範囲は [フェーズ1の検証記録](docs/phase1-validation.md) を参照してください。
