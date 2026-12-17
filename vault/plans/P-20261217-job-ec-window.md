---
id: P-20261217-job-ec-window
status: approved
---
# ゴール

GitHub Issue #138 と #139 を1つの計画で直す。どちらも「後続の Step や Job の終了処理で使う値を Job の `ExecutionContext` に置いているため、値を書いた Step が COMPLETED を記録した後・Job の `ExecutionContext` の保存の前にプロセスが落ちると、リスタートで値を取り戻せない」窓（#136 と同じ形）。

- #138：`CumulativeBusinessSkipPolicy` が Skip の累計を Job の `ExecutionContext` に書き、`LoggingJobExecutionListener` がそれで警告（終了コード2）を判定しているため、Skip した Step の直後に落ちるとリスタートで警告が出ない
- #139：サンプル05の件数の突き合わせ Step が、取得件数 `apiUserReadCount` と件数 API の件数 `apiUserCount` を Job の `ExecutionContext` から読んでいるため、取込 Step・件数 Step の直後に落ちると突き合わせを誤る（失敗し続ける／飛ばされる）

直し方：読む側が `JobRepository` から同じ JobInstance の全 JobExecution の該当 Step の `ExecutionContext` を読む。Job の `ExecutionContext` への書き込み・昇格はやめる。値の意味をコードで確かめた結果、次のように扱う。

- Skip の累計（`CumulativeBusinessSkipPolicy.SKIP_COUNT_KEY`）と取得件数（`CountingItemStreamReader` の件数）は、リスタートで前回の値を引き継いで足していく「累計」で、最後にコミットした値がそのまま全実行分の値になる。Spring Batch 6.1 は再実行の Step の `ExecutionContext` を前回の写しで作るが、写しも同じ累計を持つので、Step ごとに「キーを持つ実行のうち StepExecution の ID が最大のもの」の値を使う（全実行の値を足すと二重に数える。値を書いた実行の ID は記録しない）
- 件数 API の件数（`apiUserCount`）は、件数 Step の実行ごとに API を呼んで上書きする「その実行の値」。#141 と同じく、値と同じトランザクションで値を書いた StepExecution の ID（キー `apiUserCountStepExecutionId`）を記録し、ID が自分と一致する実行のうち最新のものの値を使う（ID のキーが無い改修前の記録は自分の書いたものとして扱う）

## 分割方針

- Issue の受け入れ条件との対応
  - #138 (1) 窓で落ちてもリスタートで警告 → T-04（修正）・T-03（単体テストと結合テスト）。(2) 全実行の Step の EC の累計から判定し二重計上しない → T-04。(3) 再現テストを足し直す前に失敗することを確かめる → T-03。(4) MC_skip_warn を違反なしにし expected-results を直す → T-01。(5) 方式設計書 §5.3・§6.1 を先に改訂 → T-02（T-04 は T-02 の後）
  - #139 (1)(2) 取込 Step・件数 Step の直後に落ちてもリスタートの突き合わせが正しい → T-06（修正）・T-05（結合テスト）。(3) Step の EC から読み、Job の EC への書き込み・昇格に頼らず二重計上しない → T-06。(4) 再現テスト → T-05。(5) MC_count_read_window・MC_count_api_window を違反なしに → T-01。(6) サンプル05の解説・方式設計書 §6.1 を先に改訂 → T-02（T-06 は T-02 の後）
- 設計が先（SSoT）：TLA+ の仕様（T-01）→ 設計書（T-02）→ コード（T-04・T-06）。T-02 の設計書の「検証（TLA+）」の記述を T-01 で実際に確かめた結果と合わせるため、T-02 は T-01 の後にする
- 「直す前は失敗する」を verifier が自分で確かめられるよう、#138 は修正（T-04）より前に、直す前のコードで失敗する単体テストを T-03 で足す。単体テストは `BatchCoreAutoConfiguration` から `LoggingJobExecutionListener` を得てモックの `JobRepository` を渡すので、直す前と直した後のどちらのコードでもコンパイルできる。T-03 がマージされてから T-04 がマージされるまで、計画ブランチの batch-core の単体テストは1件だけ失敗する（意図したもの）。この間のタスク（T-05）は単体テストを実行しない確認コマンド（`-DskipTests -DskipITs`）でコンパイルと静的解析だけを確かめるので影響されない
- #139 は、直す前のコードの突き合わせ Step が `@StepScope` の Bean メソッドの引数で Job の EC を受け取る形で、直す前と直した後の両方でコンパイルできる単体テストを書けないため、直す前に失敗するテストは結合テスト（T-05）にする。結合テスト（`*IT.java`）は Docker が要り、この環境では `docker info` が失敗するのでローカルでは実行しない。T-03・T-05 の verifier はコンパイル・静的解析の成功と、シナリオが決定済みどおりであることをコードを読んで確かめ、直す前のコードで失敗する理由は creator が「進捗」に書く。結合テストが直した後に通ることは PR の CI（`./mvnw clean verify`）で確かめる
- T-01（仕様）と T-03（#138 のテスト）は変えるファイルが重ならないので並行する。T-05 は T-03 と同じ `Sample05ApiImportJobIT.java` を変えるので T-03 の後。T-04 と T-05 は変えるファイルが重ならないので並行する。T-06 は T-02・T-04（全単体テストが通る状態が要る）・T-05 の後
- `docs/architecture.md` §6.1 は未マージの PR #146 が同じ辺りに子項目を足すので、§6.1 の変更は「既存の §5.3 の Skip 累計…未対応。Issue #138・#139」の子項目の書き換えと TLA+ の箇条の書き換えにとどめる（T-02 の決定済み）
- 成果物に `.java`・`.tla`・`.cfg`・`.tsv` とディレクトリの宣言があり、コードを変更するタスクに当たるため、計画単位のレビュータスク T-07 を足す

## タスク表（状態の正本）
| id | status | attempt | after | title | question |
|---|---|---|---|---|---|
| T-01 | done | 1 | - | TLA+ の仕様に Step の ExecutionContext から読む直し方を足し、窓の3モデルを違反なしにして直す前の形を別のモデルで残す | |
| T-02 | done | 1 | T-01 | 方式設計書 §5.3・§6.1 とサンプル05の解説を、Step の ExecutionContext から読む設計に改訂する | |
| T-03 | done | 1 | - | Skip した Step の直後に落ちると警告が出ない不具合を再現するテストを足す（直す前は失敗する） | |
| T-04 | done | 1 | T-02,T-03 | 警告の判定を JobRepository から読む全実行の Step の Skip 累計で行うよう batch-core を直す | |
| T-05 | done | 1 | T-03 | サンプル05の取込 Step・件数 Step の直後に落ちると突き合わせを誤る不具合を再現する結合テストを足す | |
| T-06 | done | 1 | T-02,T-04,T-05 | サンプル05の件数の突き合わせを JobRepository から読む Step の ExecutionContext の値で行うよう直す | |
| T-07 | blocked | 1 | T-01,T-02,T-03,T-04,T-05,T-06 | 計画の差分が `/code-review` を通過する | 人の判断が必要: docs/tla/restart-resume/ResumeByPosition.tla の ReadStepEc = TRUE（直した形）では Outcome・Checked が真の値から直接決まり、MC_count_read_window・MC_count_api_window の不変条件が自明に成り立つため、docs/architecture.md・docs/tla/README.md・expected-results.tsv の『直した形で違反が出ないことを確かめた』の根拠にならない。モデルを強める（突き合わせが読む Step EC の保存値・写し・実行ごとの値を真の値と分ける）か、設計書の記述を『直した形はモデル上自明（検証ではない）』に改めるかを決める必要がある |

## 計画の受け入れ基準
- 各タスクに成果物と受け入れ基準が1つずつある
- 依存に循環がない
- 1タスクが1コンテキストで終わる粒度である
- Issue #138 の受け入れ条件5つと #139 の受け入れ条件6つが、いずれかのタスクの受け入れ基準・決定済みで扱われている（分割方針の対応のとおり）
- `bash scripts/tla-check.sh` が終了コード0で終わり、全モデル（38件）が期待どおりになる
- 単体テストを含むビルド（`./mvnw clean verify -DskipITs -Djacoco.haltOnFailure=false`、Java 25）と batch-core のカバレッジ80%（`./mvnw clean verify -DskipITs -pl batch-core`）が成功する。結合テストは PR の CI（`./mvnw clean verify`）で確かめる
- 方式設計書の変更を含むため、PR のマージは人が行う
