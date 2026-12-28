# AURATHON｜同じ語の訂正箇所を声で選ぶ

「午前は病院、午後は病院。」の後半だけを「美容院」に直す。手で入力を開始した後、「ジャービス、病院を美容院に変更」で①②を表示し、「ジャービス、2番」で後半だけを訂正する。「ジャービス、確定」で番号を含まない本文を一度だけ入力欄に挿入する。自動送信は行わない。

[GitHubで進捗を見る](https://github.com/tet0-h/jarvis-voice-ime/milestones) · [応募時点からの変更](https://github.com/tet0-h/jarvis-voice-ime/compare/e5d0ffc0861bc240cc83266840c9725aa38f5738...feat/aurathon-numbered-correction) · [10文の比較用CSV](assessment.csv)

## 実装と検証の順番

| 目安 | マイルストーン | 作業順 | 完了の判断 |
| --- | --- | --- | --- |
| 1週目 | [M1 音声で位置を指定](https://github.com/tet0-h/jarvis-voice-ime/milestone/1) | [#8 テスト](https://github.com/tet0-h/jarvis-voice-ime/issues/8) → [#9 置換処理](https://github.com/tet0-h/jarvis-voice-ime/issues/9) → [#10 音声連携](https://github.com/tet0-h/jarvis-voice-ime/issues/10) | 固定の10文でローカルテストが通り、AURAで代表例の訂正・Undo・確定を確認 |
| 2週目 | [M2 番号と変更箇所の表示](https://github.com/tet0-h/jarvis-voice-ime/milestone/2) | [#11 下書きの表示](https://github.com/tet0-h/jarvis-voice-ime/issues/11) と [#12 マイク状態](https://github.com/tet0-h/jarvis-voice-ime/issues/12) | AURAで手元から目を戻したとき、訂正する位置と話せるタイミングが分かる |
| 3週目 | [M3 実機比較と発表](https://github.com/tet0-h/jarvis-voice-ime/milestone/3) | [#13 10文の比較](https://github.com/tet0-h/jarvis-voice-ime/issues/13) → [#14 実機デモ](https://github.com/tet0-h/jarvis-voice-ime/issues/14) | 標準IMEと比較し、実測結果と実機デモを用意 |

## 進捗の更新方法

- 開発ブランチは `feat/aurathon-numbered-correction`。コミットやPRに該当するIssue番号を記載する。
- 途中経過は各Issueのチェックリストで管理する。完了条件を満たしたらテスト結果と検証したコミットを記録してIssueを閉じる。GitHubの進捗率は完了したIssueの割合で、チェック項目の割合とは異なる。
- 実機確認が残るIssueは開いたままにする。各段階の結果を [検証記録](../validation.md) に残し、全Issueの完了を確認してからマイルストーンを閉じる。

## 比較の進め方

[記録シート](assessment.csv) をコピーして使用する。10文のうち、前半を直すものが5文、後半を直すものが5文。文ごとに先に試す入力方式を入れ替え、計20試行を行う。

1. AURA上で同じ開始文と訂正目標を用意する。標準IMEでは通常の入力欄、JARVISでは未確定の下書きを使う。
2. 訂正目標を確認してから期待文が表示されるまでを測る。認識待ちと言い直しを含め、初期入力と確定は除く。入力のための手操作と、シャツを畳む手が止まった回数を別々に記録する。
3. JARVISの目標は、10文中8文以上で手操作0回・訂正2発話以内・誤変更0回で期待文に一致すること。失敗や未完了も残し、実測結果と目標を分ける。

公開する記録には試験用の文と集計結果を使い、私的な文章・音声・認証情報を含めない。
