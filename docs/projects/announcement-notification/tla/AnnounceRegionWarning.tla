------------------------ MODULE AnnounceRegionWarning ------------------------
(***************************************************************************)
(* ANNOUNCE-001 の区域展開不能による警告（終了コード2）とリスタート。        *)
(*                                                                         *)
(* Step2（Tasklet）は お知らせを status='9' に UPDATE し、その件数を Job の  *)
(* ExecutionContext（regionErrorCount）に足す。Spring Batch 6.1 の保存順    *)
(* （バイトコードで確認）:                                                   *)
(*   1. Tasklet のトランザクションをコミット（UPDATE と Step の EC）          *)
(*   2. AbstractStep が StepExecution を COMPLETED で保存                    *)
(*   3. SimpleStepHandler が Job の EC を保存（regionErrorCount が残る）      *)
(* 1〜3 の間でプロセスが落ちうる（ECS タスクの強制終了・OOM）。落ちた実行は   *)
(* 是正手順（停止を確かめて FAILED に直す）の後、同じパラメータでリスタート。 *)
(* Step1・Step3・Step4 は抽象化（Step1 は対象確定、残りは失敗しうる1手）。    *)
(*                                                                         *)
(* StoreInStep = TRUE は修正案: 件数を Step2 の EC（1のトランザクション内）に *)
(* 累計で持ち、警告の判定は最後の Step2 の StepExecution の EC から読む。      *)
(***************************************************************************)
\* 実装（Issue #136・PR #137）は、Step2 の全実行の EC の件数を合計して判定する（Step2 がコミット後・完了の
\* 記録前に落ちて再実行された場合にも件数を失わないため）。このモデルは最後の実行から読む形で、その再実行は
\* 表していない。詳細設計書 ANNOUNCE-001 §3・§5 を参照。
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
    stepCount,  \* （修正案）Step2 の EC に保存された累計
    status,     \* "running" | "failed" | "ok" | "warn"
    restarts

vars == <<ann, pc, s2done, memCount, dbCount, stepCount, status, restarts>>

Init ==
    /\ ann = "0"
    /\ pc = "step1"
    /\ s2done = FALSE
    /\ memCount = 0
    /\ dbCount = 0
    /\ stepCount = 0
    /\ status = "running"
    /\ restarts = 0

Step1 ==
    /\ status = "running" /\ pc = "step1"
    /\ ann' = IF ann = "0" THEN "1" ELSE ann
    /\ pc' = "step2"
    /\ UNCHANGED <<s2done, memCount, dbCount, stepCount, status, restarts>>

\* 1. トランザクションのコミット（UPDATE と、修正案なら Step の EC）
Step2Commit ==
    /\ status = "running" /\ pc = "step2"
    /\ LET n == IF ann = "1" /\ Unresolvable THEN 1 ELSE 0 IN
         /\ ann' = IF n = 1 THEN "9" ELSE ann
         /\ memCount' = memCount + n
         /\ stepCount' = stepCount + n
    /\ pc' = "s2status"
    /\ UNCHANGED <<s2done, dbCount, status, restarts>>

\* 2. StepExecution を COMPLETED で保存
Step2SaveStatus ==
    /\ status = "running" /\ pc = "s2status"
    /\ s2done' = TRUE
    /\ pc' = "s2jobec"
    /\ UNCHANGED <<ann, memCount, dbCount, stepCount, status, restarts>>

\* 3. Job の EC を保存
Step2SaveJobEC ==
    /\ status = "running" /\ pc = "s2jobec"
    /\ dbCount' = memCount
    /\ pc' = "rest"
    /\ UNCHANGED <<ann, s2done, memCount, stepCount, status, restarts>>

\* Step3・Step4。失敗しうる（失敗しても Job の EC は保存される）。成功なら完了
Rest ==
    /\ status = "running" /\ pc = "rest"
    /\ \/ /\ status' = "failed"
          /\ dbCount' = memCount
          /\ UNCHANGED <<ann, pc>>
       \/ /\ ann' = IF ann = "1" THEN "2" ELSE ann
          /\ pc' = "done"
          /\ LET c == IF StoreInStep THEN stepCount ELSE memCount IN
               status' = IF c > 0 THEN "warn" ELSE "ok"
          /\ UNCHANGED dbCount
    /\ UNCHANGED <<s2done, memCount, stepCount, restarts>>

\* プロセスが落ちる（メモリ上の Job EC は失われる）
Crash ==
    /\ status = "running"
    /\ pc \in {"s2status", "s2jobec", "rest"}
    /\ status' = "failed"
    /\ UNCHANGED <<ann, pc, s2done, memCount, dbCount, stepCount, restarts>>

\* 是正のうえ同じパラメータでリスタート。Job の EC は保存した値から、
\* COMPLETED でない Step2 はやり直す（修正案の Step EC は前回の値を引き継ぐ）
Restart ==
    /\ status = "failed"
    /\ restarts < MaxRestarts
    /\ status' = "running"
    /\ restarts' = restarts + 1
    /\ memCount' = dbCount
    /\ pc' = IF s2done THEN "rest" ELSE "step2"
    /\ UNCHANGED <<ann, s2done, dbCount, stepCount>>

Next == Step1 \/ Step2Commit \/ Step2SaveStatus \/ Step2SaveJobEC \/ Rest \/ Crash \/ Restart

Spec == Init /\ [][Next]_vars

\* 区域展開不能でエラーにしたお知らせがあるのに、終了コード 0 で終わらない
WarnIfRegionError == status = "ok" => ann # "9"
=============================================================================
