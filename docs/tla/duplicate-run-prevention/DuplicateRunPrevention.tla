--------------------------- MODULE DuplicateRunPrevention ---------------------------
(***************************************************************************)
(* batch-core の DuplicateRunPreventingJobExecutionListener を表す。          *)
(* 起動 = JobExecution を「実行中」（end_time が空）で登録してコミット →          *)
(*        beforeJob で自分以外の実行中を探す → あれば中止（FAILED）、無ければ本体へ。 *)
(* プロセスはどこででも強制終了しうる（ECS タスク停止・OOM）。強制終了すると        *)
(* 実行は「実行中」のまま残る。運用者は残った実行を FAILED に是正できる。          *)
(***************************************************************************)
EXTENDS Naturals, FiniteSets

CONSTANTS
    Procs,          \* 起動されるプロセス（ECS タスク）
    MaxCrashes,     \* 強制終了を何回まで起こすか
    Remediation,    \* TRUE: 運用者が残骸を是正する手順がある
    CheckAlive,     \* TRUE: 運用者はプロセスが止まっていることを確かめてから是正する
    MaxIds,         \* 採番する実行IDの上限（状態空間を有限にする）
    Rule            \* "any": 自分以外の実行中があれば中止（現行）／"older": 自分より古い実行中があれば中止（改善案）

VARIABLES
    pc,        \* プロセスの位置: idle / registered / body / exited / crashed
    running,   \* JobRepository 上で「実行中」かつコミット済み（他から見える）の実行（プロセス名で代用）
    id,        \* 実行ID（採番済みなら 1 以上）。シーケンスで採番し、コミット前でも番号は決まる
    nextId,
    crashes

vars == <<pc, running, id, nextId, crashes>>

Init ==
    /\ pc = [p \in Procs |-> "idle"]
    /\ running = {}
    /\ id = [p \in Procs |-> 0]
    /\ nextId = 1
    /\ crashes = 0

\* JobExecution を INSERT する（ID はシーケンスで採番。まだコミットしていないので他からは見えない）
Insert(p) ==
    /\ pc[p] = "idle"
    /\ id' = [id EXCEPT ![p] = nextId]
    /\ nextId' = nextId + 1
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

\* 中止・強制終了したプロセスは、あとで新しいタスクとして起動し直される
Relaunch(p) ==
    /\ pc[p] \in {"exited", "crashed"}
    /\ p \notin running
    /\ nextId <= MaxIds
    /\ pc' = [pc EXCEPT ![p] = "idle"]
    /\ UNCHANGED <<running, id, nextId, crashes>>

Next == \E p \in Procs :
    Insert(p) \/ Register(p) \/ Check(p) \/ Finish(p) \/ Crash(p) \/ Remediate(p) \/ Relaunch(p)

Spec == Init /\ [][Next]_vars /\ \A p \in Procs : WF_vars(Insert(p) \/ Register(p) \/ Check(p) \/ Finish(p) \/ Remediate(p))

-----------------------------------------------------------------------------
\* 本体を同時に実行するプロセスは1つまで
MutualExclusion == Cardinality({p \in Procs : pc[p] = "body"}) <= 1

\* 強制終了が起きても、いつかはまた本体を実行できる
CanRunAgain == []<>(\E p \in Procs : pc[p] = "body")
=============================================================================
