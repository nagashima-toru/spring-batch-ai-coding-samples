---
id: P-20261229-point-expiry-exit-code
status: approved
---
# ゴール
ポイント失効ジョブ（`pointExpiryJob`）の文書（`docs/projects/member-point-expiry/`）を、#147 の変更（Skip 累計を JobRepository から読めない時、完走したジョブを警告終了＝終了コード2にする）に合わせて改訂する。

## 分割方針
- 同じ事実を4つの文書にそろえて書く小さな改訂なので、1タスクにする（分けると文書間の食い違いを確かめにくい）
- コードを変更するタスクは0件（成果物は `.md` だけ）なので、計画単位のレビュータスクは足さない
- #147 のブランチ `origin/claude/issue-147-logging-listener` は未マージ。この計画のブランチの `docs/architecture.md` §5.3 と batch-core には、まだその変更が無い

## タスク表（状態の正本）
| id | status | attempt | after | title | question |
|---|---|---|---|---|---|
| T-01 | review | 1 | - | ポイント失効ジョブの文書を、JobRepository を読めない時の警告終了に合わせて改訂する | |

## 計画の受け入れ基準
- 各タスクに成果物と受け入れ基準が1つずつある
- 依存に循環がない
- 1タスクが1コンテキストで終わる粒度である

## マージ後に人が行う作業
- 無し。ただしマージの順序に注意する：#147 の PR を先にマージし、その後にこの計画の PR をマージする（逆にすると、文書が main のコードより先行する）
