---
id: P-20261229-stale-verdict
status: approved
---
# ゴール
再着手したタスクが前回の PASS の verdict で done にできないようにする（GitHub Issue #167）

verifier が「人の判断が必要」を付けた PASS で blocked にした後、`/plan unblock` で再着手すると、attempt が 0 に戻ってから 1 になり、残っている前回の verdict（attempt=1）と一致してしまう。その結果、stop_gate が done にするよう誤って促し、`scripts/transition.py` の done も古い PASS を受け付けうる。todo→doing の遷移で前回の verdict を削除して、これを防ぐ。

## 分割方針
- 修正・再現テスト・文書は同じ動きを表すので、T-01 の1件にまとめる
- T-01 はコードを変更するタスクなので、計画単位のレビュータスク T-02 を足す

## タスク表（状態の正本）
| id | status | attempt | after | title | question |
|---|---|---|---|---|---|
| T-01 | done | 1 | - | transition.py の todo→doing で前回の verdict を削除する | |
| T-02 | review | 1 | T-01 | 計画の差分が `/code-review` を通過する | |

## 計画の受け入れ基準
- 各タスクに成果物と受け入れ基準が1つずつある
- 依存に循環がない
- 1タスクが1コンテキストで終わる粒度である
