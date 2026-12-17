---
id: P-20261217-arch-ec-copy-note
status: approved
---
# ゴール

方式設計書 `docs/architecture.md` §6.1 の「後続の Step や Job の終了処理で使う値は、その値を作った Step の ExecutionContext に書く」の項（読む側は全実行の値を合わせる、という記述）に、Issue #141 で分かった注意を足す。

- Spring Batch 6 は、完了していない Step を再実行する時、新しい StepExecution の ExecutionContext を前回の実行の ExecutionContext の写しで作り、Step の実行前に保存する。そのため、再実行の Step がコミット前に失敗すると、前回の値の写しがその実行の ExecutionContext に残る
- 全実行の値を合わせる場合は、値と同じトランザクションで「値を書いた StepExecution の ID」を記録し、記録された ID が自分の ID と一致する実行の値だけを合わせる（写しを二重に数えない）。ID の記録が無い（改修前に書かれた）実行の扱いは、各ジョブの詳細設計で決める
- 実例はお知らせ通知（`docs/projects/announcement-notification/detail-design/ANNOUNCE-001.md`、Issue #141）

条件：`docs/architecture.md` 以外は変えない。文書だけの変更でコードは変えない。日本語で書く。ANNOUNCE-001.md への参照はパスだけにし、PR 番号には触れず「Issue #141」で示す。

## 分割方針

- 変更は `docs/architecture.md` §6.1 の1か所への子項目の追加だけで、1コンテキストで終わるため1タスクにする
- 計画単位のレビュータスクの判定：T-01 の成果物は `docs/architecture.md`（拡張子 `.md`）だけで、コードを変更するタスクが0件のため、計画単位のレビュータスクは足さない
- smoke の `(ref-1)` は `docs/architecture.md` を検査対象にしていない（`scripts/smoke.sh` の `refcheck`）が、ゴールの条件どおり smoke 全体の成功を受け入れ基準に入れる

## タスク表（状態の正本）
| id | status | attempt | after | title | question |
|---|---|---|---|---|---|
| T-01 | review | 1 | - | 方式設計書 §6.1 に、再実行の Step が前回の ExecutionContext の写しを持つことによる二重計上の注意を足す | |

## 計画の受け入れ基準
- 各タスクに成果物と受け入れ基準が1つずつある
- 依存に循環がない
- 1タスクが1コンテキストで終わる粒度である
- 変更は `docs/architecture.md` だけで、コード・ほかの文書は変わらない
