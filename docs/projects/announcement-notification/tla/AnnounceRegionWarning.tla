------------------------ MODULE AnnounceRegionWarning ------------------------
(***************************************************************************)
(* ANNOUNCE-001 の区域展開不能による警告（終了コード2）とリスタート。        *)
(*                                                                         *)
(* Step2（Tasklet）は お知らせを status='9' に UPDATE し、その件数を Job の  *)
(* ExecutionContext（regionErrorCount）に足す（StoreInStep = FALSE。Issue  *)
(* #136 の前の形）。Spring Batch 6.1 の保存順                              *)
(* （バイトコードで確認）:                                                   *)
(*   1. Tasklet のトランザクションをコミット（UPDATE と Step の EC）          *)
(*   2. AbstractStep が StepExecution を COMPLETED で保存                    *)
(*   3. SimpleStepHandler が Job の EC を保存（regionErrorCount が残る）      *)
(* 1〜3 の間でプロセスが落ちうる（ECS タスクの強制終了・OOM）。落ちた実行は   *)
(* 是正手順（停止を確かめて FAILED に直す）の後、同じパラメータでリスタート。 *)
(* Step1・Step3・Step4 は抽象化（Step1 は対象確定、残りは失敗しうる1手）。    *)
(*                                                                         *)
(* StoreInStep = TRUE は修正案（Issue #136・PR #137 の実装）: Step2 の実行  *)
(* （StepExecution）ごとに、その実行で区域エラーにした件数を Step2 の EC に  *)
(* 上書きで保存し（1 のトランザクション内）、警告の判定は同じ JobInstance の *)
(* 全実行の Step2 の件数の合計から読む。                                    *)
(* Step2 がコミット後・完了の記録前（2 の前）に落ちた時は、リスタートで      *)
(* Step2 が再実行される（モデルの Crash→Restart で pc' = "step2"）。新しい   *)
(* 実行の EC は前回の実行の EC を写して作られ（Spring Batch 6.1 の           *)
(* SimpleStepHandler。バイトコードで確認）、再実行の件数は0で上書きされる     *)
(* （status='1' の残りだけが対象のため）。合計で読むので警告は消えない。      *)
(***************************************************************************)
\* 実装: AnnouncementRegionCheckTasklet（putInt で上書き）・RegionErrorWarningJobExecutionListener
\* （JobRepository#getJobExecutions で全実行の Step2 の件数を合計）。詳細設計書 ANNOUNCE-001 §3・§5 を参照。
EXTENDS Naturals

CONSTANTS
    Unresolvable,   \* お知らせの通知区域が郵便番号に展開できない
    StoreInStep,    \* 修正案を使うか
    MaxRestarts

VARIABLES
    ann,        \* お知らせの status: "0" 未処理 / "1" 処理中 / "9" エラー / "2" 処理済み
    pc,         \* 次にすること
    s2done,     \* Step2 の StepExecution が COMPLETED で保存されたか
    memCount,   \* メモリ上の Job EC の regionErrorCount
    dbCount,    \* 保存された Job EC の regionErrorCount
    stepEC,     \* （修正案）いまの Step2 の実行の EC に保存された件数
    stepECPrev, \* （修正案）それより前の Step2 の実行の EC に保存された件数の合計
    status,     \* "running" | "failed" | "ok" | "warn"
    restarts

vars == <<ann, pc, s2done, memCount, dbCount, stepEC, stepECPrev, status, restarts>>

Init ==
    /\ ann = "0"
    /\ pc = "step1"
    /\ s2done = FALSE
    /\ memCount = 0
    /\ dbCount = 0
    /\ stepEC = 0
    /\ stepECPrev = 0
    /\ status = "running"
    /\ restarts = 0

Step1 ==
    /\ status = "running" /\ pc = "step1"
    /\ ann' = IF ann = "0" THEN "1" ELSE ann
    /\ pc' = "step2"
    /\ UNCHANGED <<s2done, memCount, dbCount, stepEC, stepECPrev, status, restarts>>

\* 1. トランザクションのコミット（UPDATE と、修正案なら Step の EC への上書き）
Step2Commit ==
    /\ status = "running" /\ pc = "step2"
    /\ LET n == IF ann = "1" /\ Unresolvable THEN 1 ELSE 0 IN
         /\ ann' = IF n = 1 THEN "9" ELSE ann
         /\ memCount' = memCount + n
         /\ stepEC' = n
    /\ pc' = "s2status"
    /\ UNCHANGED <<s2done, dbCount, stepECPrev, status, restarts>>

\* 2. StepExecution を COMPLETED で保存
Step2SaveStatus ==
    /\ status = "running" /\ pc = "s2status"
    /\ s2done' = TRUE
    /\ pc' = "s2jobec"
    /\ UNCHANGED <<ann, memCount, dbCount, stepEC, stepECPrev, status, restarts>>

\* 3. Job の EC を保存
Step2SaveJobEC ==
    /\ status = "running" /\ pc = "s2jobec"
    /\ dbCount' = memCount
    /\ pc' = "rest"
    /\ UNCHANGED <<ann, s2done, memCount, stepEC, stepECPrev, status, restarts>>

\* Step3・Step4。失敗しうる（失敗しても Job の EC は保存される）。成功なら完了
Rest ==
    /\ status = "running" /\ pc = "rest"
    /\ \/ /\ status' = "failed"
          /\ dbCount' = memCount
          /\ UNCHANGED <<ann, pc>>
       \/ /\ ann' = IF ann = "1" THEN "2" ELSE ann
          /\ pc' = "done"
          /\ LET c == IF StoreInStep THEN stepECPrev + stepEC ELSE memCount IN
               status' = IF c > 0 THEN "warn" ELSE "ok"
          /\ UNCHANGED dbCount
    /\ UNCHANGED <<s2done, memCount, stepEC, stepECPrev, restarts>>

\* プロセスが落ちる（メモリ上の Job EC は失われる）
Crash ==
    /\ status = "running"
    /\ pc \in {"s2status", "s2jobec", "rest"}
    /\ status' = "failed"
    /\ UNCHANGED <<ann, pc, s2done, memCount, dbCount, stepEC, stepECPrev, restarts>>

\* 是正のうえ同じパラメータでリスタート。Job の EC は保存した値から、
\* COMPLETED でない Step2 はやり直す。やり直す Step2 は新しい実行になり、その EC は前回の実行の
\* EC を写して作られる（前回の実行の件数は保存済みのまま合計に残る）
Restart ==
    /\ status = "failed"
    /\ restarts < MaxRestarts
    /\ status' = "running"
    /\ restarts' = restarts + 1
    /\ memCount' = dbCount
    /\ pc' = IF s2done THEN "rest" ELSE "step2"
    /\ stepECPrev' = IF s2done THEN stepECPrev ELSE stepECPrev + stepEC
    /\ UNCHANGED <<ann, s2done, dbCount, stepEC>>

Next == Step1 \/ Step2Commit \/ Step2SaveStatus \/ Step2SaveJobEC \/ Rest \/ Crash \/ Restart

Spec == Init /\ [][Next]_vars

\* 区域展開不能でエラーにしたお知らせがあるのに、終了コード 0 で終わらない
WarnIfRegionError == status = "ok" => ann # "9"

\* 警告（終了コード 2）で終わるのは、区域展開不能でエラーにしたお知らせがある時だけ
NoFalseWarn == status = "warn" => ann = "9"
=============================================================================
