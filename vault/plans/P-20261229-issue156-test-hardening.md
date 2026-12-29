---
id: P-20261229-issue156-test-hardening
status: approved
---
# ゴール
GitHub Issue #156 の残りの指摘を、項目4を除いて直す（前回は Issue #148・PR #157）。

- 項目1〜3：既存のテストが、確かめたいことを本当に確かめている形にする
- 項目5・6：PIT の説明（`docs/development-guide.md` §5.6）と、文書に書いた Spring Boot・Spring Batch の版を実際に合わせる
- 項目7：`ResumeKeyCheckingItemReader` の壊れると困る動きのテストを足し、PIT の対象に加える

範囲外：項目4、`LoggingJobExecutionListener` とそのテスト、`docs/tla/`、`docs/architecture.md` §5.3・§6.1、本体コード（`src/main`）。

## 分割方針
- T-01（項目1〜3）、T-02（項目5・6）、T-03（項目7）は変えるファイルが重ならないので、並行に進める
- T-01・T-03 がコードを変更するので、最後に計画単位のレビュータスク T-04 を置く

## タスク表（状態の正本）
| id | status | attempt | after | title | question |
|---|---|---|---|---|---|
| T-01 | done | 1 | - | sample05 の結合テストと CumulativeBusinessSkipPolicyTest が確かめたいことを確かめる | |
| T-02 | done | 1 | - | PIT の説明と文書の技術スタックの版を実際に合わせる | |
| T-03 | done | 1 | - | ResumeKeyCheckingItemReader のテストを足し PIT の対象に加える | |
| T-04 | blocked | 1 | T-01,T-02,T-03 | 計画の差分が `/code-review` を通過する | blocked: T-04 の `/code-review` で、本体 `ResumeKeyCheckingItemReader` の既存の不具合（リスタート2回で行を読み飛ばしたまま正常に読み終える）が見つかりました。この計画では本体を直さず別 Issue で扱うことにして T-04 を通してよいですか（A: 通す。推奨）。それとも本計画で直しますか（B: 直す。「決定済み」の「本体は変えない」の改訂と、成果物への `ResumeKeyCheckingItemReader.java` の追加が必要）。 |

## 計画の受け入れ基準
- 各タスクに成果物と受け入れ基準が1つずつある
- 依存に循環がない
- 1タスクが1コンテキストで終わる粒度である
