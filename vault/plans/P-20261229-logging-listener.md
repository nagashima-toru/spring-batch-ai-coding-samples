---
id: P-20261229-logging-listener
status: approved
---
# ゴール
Issue #147（`LoggingJobExecutionListener` の afterJob の例外・二重読み込み・コンストラクタ変更の移行）と、Issue #156 の項目4（失敗原因を ERROR ログに出す分岐の単体テスト追加）に対応する。

完了条件：`./mvnw clean verify` が通る。

範囲外（変えない）：#156 の他の項目、Issue #143・#144・#150・#152、お知らせ通知（job_announcement_notify）、`docs/tla/README.md`、`docs/development-guide.md`、`CLAUDE.md`、TLA+ 仕様。

## 分割方針
- 4項目とも `LoggingJobExecutionListener` とその単体テストに閉じ、分けると同じファイルを順に触るだけになるため、方式設計書の改訂・実装・単体テストを T-01 の1件にまとめる（設計書を先に直してから実装する順は T-01 の決定済みに書く）
- T-01 はコードを変更するので、計画単位のレビュータスク T-02 を足す

## タスク表（状態の正本）
| id | status | attempt | after | title | question |
|---|---|---|---|---|---|
| T-01 | done | 1 | - | LoggingJobExecutionListener が累計の読み込み失敗を警告終了にし、JobRepository を1回だけ読む | |
| T-02 | blocked | 1 | T-01 | 計画の差分が `/code-review` を通過する | 人の判断が必要: 累計の読み込み失敗で警告終了（終了コード2）にする動きは docs/architecture.md:163（計画で追加した行）に書かれたが、pointExpiryJob の確定済み文書は「終了コードは0と1のみ・2は発生しない」のまま（docs/projects/member-point-expiry の requirements.md:88、basic-design.md:139・230、detail-design/POINT-001.md:131-133・265、system-test/scenarios.md の No.7。いずれも共通リスナーを使うジョブ）。これらの要件・設計文書を改訂するか（本タスクの直してよいファイルの外なので別タスク/Issue にするか）を決める必要がある。/code-review の重要度は nit で、動き自体は T-01 の決定済みのとおり |

## 計画の受け入れ基準
- 各タスクに成果物と受け入れ基準が1つずつある
- 依存に循環がない
- 1タスクが1コンテキストで終わる粒度である
