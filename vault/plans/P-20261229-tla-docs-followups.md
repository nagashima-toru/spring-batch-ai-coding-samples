---
id: P-20261229-tla-docs-followups
status: approved
---
# ゴール
GitHub Issue #150 と #152（TLA+ の文書とルールの手直し）をまとめて直す（PR 1本）。

- #150：直した形のモデルで「違反が出ない」ことを受け入れ基準にする時は、直し方を誤らせた変種で違反が出ることも確かめ、結果を残す、という基準を planner のルールと設計の Skill に入れる
- #152：`docs/tla/README.md` §2・§7 の軽微な指摘6件を直す
- 完了条件：`bash scripts/tla-check.sh` が「38 件中 38 件が期待どおり」のまま。`bash scripts/smoke.sh` が通る

## 分割方針
- Issue ごとに1タスクにする。変えるファイルが重ならないので依存は無く、並行できる
- T-01 は `docs/tla/README.md` だけ、T-02 は planner のルールと設計の Skill だけを変える
- コードを変更するタスクは0件（成果物はすべて `.md`）なので、計画単位のレビュータスクは足さない
- 範囲外（別セッションが並行対応中）：`docs/tla/README.md` §5 の表の「Issue #141 の PR」の行、`docs/development-guide.md` §5.6、`CLAUDE.md`、Java のコード、Issue #143・#144・#147・#156 の内容

## タスク表（状態の正本）
| id | status | attempt | after | title | question |
|---|---|---|---|---|---|
| T-01 | review | 1 | - | docs/tla/README.md の §2・§7 を Issue #152 の指摘6件のとおりに直す | |
| T-02 | review | 1 | - | 直し方を誤らせた変種で違反が出ることを確かめる基準を planner ルールと設計の Skill に入れる（Issue #150） | |

## 計画の受け入れ基準
- 各タスクに成果物と受け入れ基準が1つずつある
- 依存に循環がない
- 1タスクが1コンテキストで終わる粒度である
