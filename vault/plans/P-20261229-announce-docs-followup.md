---
id: P-20261229-announce-docs-followup
status: approved
---
# ゴール
GitHub Issue #159（お知らせ通知の設計書などの記載漏れ3件。もとの対応は PR #160 でマージ済み）を直す。

1. `docs/projects/announcement-notification/detail-design/ANNOUNCE-001.md` §5「Step2 のコミット結果が不明な場合」に、UNKNOWN で残った実行の是正手順を書く
2. 同 §6（テスト観点メモ）に、その場合のテスト観点の行を足す
3. `docs/projects/announcement-notification/tla/AnnounceRegionWarning.tla` の「実装:」の注記に、ID のキーが無い改修前の実行は件数をそのまま数える分岐を書き足す

あわせて `docs/tla/README.md` §5 の #138・#139 の行の「Issue #138・#139 の PR」を「PR #149」にする。

## 分割方針
- 本体は T-01 の1件にまとめる。どれも数行の文書の追記で、同じ設計書・仕様の記述をそろえる変更なので分けない
- 計画単位のレビュータスク（T-02）を足す。T-01 の成果物の `.tla` は、`vault/` 配下でなく拡張子が `.md`・`.txt` でもないので、「コードを変更するタスク」に当たる（変えるのはコメントだけだが、判定は拡張子で行う）
- Java のコードと `docs/architecture.md` は変えない

## タスク表（状態の正本）
| id | status | attempt | after | title | question |
|---|---|---|---|---|---|
| T-01 | done | 1 | - | ANNOUNCE-001 の設計書・TLA+ の注記・TLA+ README の記載漏れを直す | |
| T-02 | review | 1 | T-01 | 計画の差分が `/code-review` を通過する | |

## 計画の受け入れ基準
- 各タスクに成果物と受け入れ基準が1つずつある
- 依存に循環がない
- 1タスクが1コンテキストで終わる粒度である
