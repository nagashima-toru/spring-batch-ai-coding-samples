--------------------------- MODULE DuplicateRunPrevention ---------------------------
(***************************************************************************)
(* batch-core の DuplicateRunPreventingJobExecutionListener を表す。          *)
(* 起動 = JobExecution を「実行中」（end_time が空）で登録してコミット →          *)
(*        beforeJob で自分以外の実行中を探す → あれば中止（FAILED）、無ければ本体へ。 *)
(* プロセスはどこででも強制終了しうる（ECS タスク停止・OOM）。強制終了すると        *)
(* 実行は「実行中」のまま残る。運用者は残った実行を FAILED に是正できる。          *)
(*                                                                         *)
(* 起動し直し（Relaunch）の条件:                                             *)
(*   ほかのプロセスがすべて終わっている（exited か crashed）時だけ起こす。        *)
(*   スケジューラ（EventBridge）は前の起動が終わってから次を起こすため            *)
(*   （方式設計 §6.3 の多層防御）。最初の起動同士（Init から）の重なりは残し、    *)
(*   手動起動などでスケジューラを通さず重なる場合を表す。                        *)
(*   強制終了した実行は、是正して「実行中」でなくなるまで起動し直さない。          *)
(* 起動の上限:                                                               *)
(*   実行 ID を比べるのは Rule = "older" の時だけなので、ID を採番するのも       *)
(*   Rule = "older" の時だけにする。Rule = "any" では ID を採番せず（nextId は   *)
(*   1 のまま）、起動し直しは何回でも起こせる（状態数は有限）。                   *)
(*   Rule = "older" では採番した ID の数（nextId <= MaxIds）で起動し直しを止め、 *)
(*   状態空間を有限にする。この上限は安全性（MutualExclusion）の検査のための     *)
(*   もので、Rule = "older" の構成では CanRunAgain を検査しない。                *)
(* 公平性（Spec の WF）:                                                      *)
(*   各プロセスの Insert・Register・Check・Finish・Remediate・Relaunch に       *)
(*   弱い公平性（WF）を付ける。起動・登録・判定・本体の完了は、できる状態が       *)
(*   続けばいつか起き、手順のある運用者はいつか是正し、スケジューラはいつか       *)
(*   次を起こす。Crash には付けない（強制終了は起きなくてもよい）。               *)
(*   Remediate は Remediation = FALSE の時は起こせないので、是正手順が無い時は    *)
(*   公平性があっても是正は起きない。                                           *)
(* CanRunAgain: 強制終了した実行がある状態になったら、いつかまた本体を実行する。  *)
(*   是正手順あり（MC_dup_remed）で成り立ち、是正手順なし（MC_dup_noremed）では、 *)
(*   残骸のせいで起動し直すたびに中止され、本体を実行しないまま続くため違反する。   *)
(***************************************************************************)
EXTENDS Naturals, FiniteSets

CONSTANTS
    Procs,          \* 起動されるプロセス（ECS タスク）
    MaxCrashes,     \* 強制終了を何回まで起こすか
    Remediation,    \* TRUE: 運用者が残骸を是正する手順がある
    CheckAlive,     \* TRUE: 運用者はプロセスが止まっていることを確かめてから是正する
    MaxIds,         \* 採番する実行IDの上限（Rule = "older" の時だけ使う。状態空間を有限にする）
    Rule            \* "any": 自分以外の実行中があれば中止（現行）／"older": 自分より古い実行中があれば中止（改善案）

VARIABLES
    pc,        \* プロセスの位置: idle / registered / body / exited / crashed
    running,   \* JobRepository 上で「実行中」かつコミット済み（他から見える）の実行（プロセス名で代用）
    id,        \* 実行ID（採番済みなら 1 以上）。シーケンスで採番し、コミット前でも番号は決まる
    nextId,    \* 次に採番する実行ID（Rule = "older" の時だけ増える）
    crashes

vars == <<pc, running, id, nextId, crashes>>

Init ==
    /\ pc = [p \in Procs |-> "idle"]
    /\ running = {}
    /\ id = [p \in Procs |-> 0]
    /\ nextId = 1
    /\ crashes = 0

\* JobExecution を INSERT する（ID はシーケンスで採番。まだコミットしていないので他からは見えない）
\* ID の比較は Rule = "older" でしか使わないため、Rule = "any" では採番しない（状態空間を有限に保つ）
Insert(p) ==
    /\ pc[p] = "idle"
    /\ IF Rule = "older"
       THEN /\ id' = [id EXCEPT ![p] = nextId]
            /\ nextId' = nextId + 1
       ELSE UNCHANGED <<id, nextId>>
    /\ pc' = [pc EXCEPT ![p] = "inserted"]
    /\ UNCHANGED <<running, crashes>>

\* コミットする（end_time は空なので「実行中」として他から見える）
Register(p) ==
    /\ pc[p] = "inserted"
    /\ running' = running \cup {p}
    /\ pc' = [pc EXCEPT ![p] = "registered"]
    /\ UNCHANGED <<id, nextId, crashes>>

Blocking(p) ==
    IF Rule = "any" THEN \E q \in running : q # p
    ELSE \E q \in running : q # p /\ id[q] < id[p]

\* beforeJob: 自分以外の実行中があれば中止。中止した実行は end_time が入り実行中でなくなる
Check(p) ==
    /\ pc[p] = "registered"
    /\ IF Blocking(p)
       THEN /\ pc' = [pc EXCEPT ![p] = "exited"]
            /\ running' = running \ {p}
       ELSE /\ pc' = [pc EXCEPT ![p] = "body"]
            /\ UNCHANGED running
    /\ UNCHANGED <<id, nextId, crashes>>

\* 本体を終えて正常・異常終了する（end_time が入る）
Finish(p) ==
    /\ pc[p] = "body"
    /\ pc' = [pc EXCEPT ![p] = "exited"]
    /\ running' = running \ {p}
    /\ UNCHANGED <<id, nextId, crashes>>

\* 強制終了。JobRepository は更新されない
Crash(p) ==
    /\ pc[p] \in {"registered", "body"}
    /\ crashes < MaxCrashes
    /\ pc' = [pc EXCEPT ![p] = "crashed"]
    /\ crashes' = crashes + 1
    /\ UNCHANGED <<running, id, nextId>>

\* 運用者が「実行中」の実行を FAILED に是正する
Remediate(p) ==
    /\ Remediation
    /\ p \in running
    /\ CheckAlive => pc[p] = "crashed"
    /\ running' = running \ {p}
    /\ UNCHANGED <<pc, id, nextId, crashes>>

\* 終わったプロセスは、あとで新しいタスクとして起動し直される。
\* スケジューラは前の起動が終わってから次を起こすので、ほかのプロセスがすべて終わっている時だけ起こす。
\* 強制終了した実行は、是正して「実行中」でなくなるまで起動し直さない
Relaunch(p) ==
    /\ pc[p] \in {"exited", "crashed"}
    /\ p \notin running
    /\ \A q \in Procs \ {p} : pc[q] \in {"exited", "crashed"}
    /\ Rule = "older" => nextId <= MaxIds
    /\ pc' = [pc EXCEPT ![p] = "idle"]
    /\ UNCHANGED <<running, id, nextId, crashes>>

Next == \E p \in Procs :
    Insert(p) \/ Register(p) \/ Check(p) \/ Finish(p) \/ Crash(p) \/ Remediate(p) \/ Relaunch(p)

\* Crash 以外の動作に弱い公平性を付ける（冒頭のコメント）
Spec == Init /\ [][Next]_vars
        /\ \A p \in Procs : WF_vars(Insert(p) \/ Register(p) \/ Check(p) \/ Finish(p) \/ Remediate(p) \/ Relaunch(p))

-----------------------------------------------------------------------------
\* 本体を同時に実行するプロセスは1つまで
MutualExclusion == Cardinality({p \in Procs : pc[p] = "body"}) <= 1

\* 強制終了した実行がある状態になったら、いつかまた本体を実行する
CanRunAgain == (\E p \in Procs : pc[p] = "crashed") ~> (\E p \in Procs : pc[p] = "body")
=============================================================================
