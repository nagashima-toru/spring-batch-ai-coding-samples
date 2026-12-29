---
id: P-20261229-issue165-listener-followup
status: approved
---
# ゴール
お知らせ通知の `RegionErrorWarningJobExecutionListener` が `JobRepository` の読み込み失敗で警告を取りこぼさないようにし（Issue #165）、関連する文書・コメントの残り（#164 のうち `PointExpiryJobIT` のコメント・#169 項目2と3・#162 項目1）を直す。PR は1本にする。

範囲外（変更しない）：
- `BatchExitCodes` の Javadoc（#164 の残り。PR #174 で入る）
- `ResumeKeyCheckingItemReader` とそのテスト、`docs/tla/`（PR #173 で変更中。#169 項目1、#162 項目2、#171、#172 は別途）
- ハーネス（`.claude/`・`scripts/`）の #167（別セッション）

## 分割方針
- 設計書を先に直し（T-01）、それに合わせて実装する（T-02）。#169 の2件は T-01 と同じ詳細設計書への追記なので、T-01 にまとめる
- 動作を変えないコメントと手順書の2か所（#164 の `PointExpiryJobIT`・#162 項目1）は T-03 にまとめる。T-01・T-02 とファイルが重ならないので並行できる
- T-02・T-03 がコードを変更するタスクに当たるため、計画単位のレビュータスク（T-04）を足す
- 既存ジョブの部分改修であり、ジョブ1本を新しく作る計画ではないので、`vault/rules/planner/job-task-split.md` の工程5タスクには分けない。batch-core は変えないので、batch-core だけのビルドは基準に入れない

## タスク表（状態の正本）
| id | status | attempt | after | title | question |
|---|---|---|---|---|---|
| T-01 | review | 1 | - | お知らせ通知の設計書に、読み込み失敗時の警告終了と是正手順の残りを書く | |
| T-02 | todo | 0 | T-01 | RegionErrorWarningJobExecutionListener が読み込み失敗時に警告終了にする | |
| T-03 | review | 1 | - | PointExpiryJobIT のコメントと、手順書の targetTests の書き漏れを直す | |
| T-04 | todo | 0 | T-01, T-02, T-03 | 計画の差分が `/code-review` を通過する | |

## 計画の受け入れ基準
- 各タスクに成果物と受け入れ基準が1つずつある
- 依存に循環がない
- 1タスクが1コンテキストで終わる粒度である

## PR に書くこと
- 対応した Issue の項目：#165（全部）、#169 項目2・3、#162 項目1、#164 のうち `PointExpiryJobIT` のコメント
- `Closes #164` は書かない。#164 に触れる時は `PointExpiryJobIT` のコメントの分だけとし、`BatchExitCodes` の Javadoc は PR #174 で入ることを書く
- #169 項目1 と #162 項目2 は範囲外で残るので、この2つの Issue も `Closes` にしない
- 軽微な指摘は新しい Issue にしない。この PR で直すか、直さない理由を PR に書く（Issue にするのは動作の不具合だけ）
