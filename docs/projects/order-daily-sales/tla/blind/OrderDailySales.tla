\* ブラインド試験の原文（英語のまま残す。docs/tla/README.md §4.3）: 改訂前（1.3 版）の詳細設計書から書いた受注日次集計 ORDER-001 の仕様で、共有ワークテーブルとリスタートでやり直す Step の範囲を表す。
---------------------------- MODULE OrderDailySales ----------------------------
(***************************************************************************)
(* Model of ORDER-001 orderDailySalesJob (design doc v1.3).                *)
(* Steps 1+2 (file/header check) are merged into "check".                  *)
(* Step 3 truncates the shared work table, Step 4 imports one row per      *)
(* chunk (chunk size 1), Step 5 replaces the target date in one Tx.        *)
(* A failure can happen at any point; since every step / chunk is one     *)
(* atomic action here, a failure = the Tx of that step/chunk rolls back.   *)
(***************************************************************************)
EXTENDS Integers, Sequences, FiniteSets

CONSTANTS
  Dates,        \* target dates
  Inst,         \* job instances: <<targetDate, scheduleOrder>>
  Content,      \* Content[d] = sequence of versions of the file at the default path for d
                \*   each version is a Seq of rows [k, dt, q, ok]
  SkipLimit,    \* BusinessSkipPolicy limit (per step execution)
  MaxFaults,    \* bound on injected failures (DB outage, crash, ...)
  Disciplined   \* TRUE: operator never launches a new instance while another one is FAILED

VARIABLES
  fileVer,     \* fileVer[d]: which version of the file currently lies at the input path
  work,        \* app.order_detail_work: set of [k, dt, q, seq]
  detail,      \* app.order_detail: set of [k, dt, q]
  sales,       \* app.daily_store_sales: sales[d] = aggregated row count, -1 = no row
  st,          \* job instance status: "new" | "running" | "failed" | "done"
  step,        \* next step of the instance: "check" | "clear" | "import" | "replace" | "end"
  pos,         \* reader position saved in the step ExecutionContext (rows consumed)
  map,         \* processor's in-memory key map: set of <<key, lineSeq>>
  init4,       \* beforeStep already executed in the current step execution
  skips,       \* skip count of the current step execution
  totalSkips,  \* committed skips over all executions of the instance (observer only)
  faults,      \* number of injected failures so far
  doneVer      \* doneVer[d]: file version at the path when a run for d last COMPLETED (0 = never)

vars == <<fileVer, work, detail, sales, st, step, pos, map, init4, skips,
          totalSkips, faults, doneVer>>

Dt(i) == i[1]
Sc(i) == i[2]
Cur(d) == Content[d][fileVer[d]]
IsRerun(i) == \E j \in Inst : Dt(j) = Dt(i) /\ Sc(j) < Sc(i)
Running == {i \in Inst : st[i] = "running"}

\* rows of version v that the design says end up in order_detail for date d
Accepted(d, c) ==
  { j \in 1..Len(c) : c[j].ok /\ c[j].dt = d
                      /\ ~\E h \in 1..(j-1) : c[h].ok /\ c[h].dt = d /\ c[h].k = c[j].k }
Expected(d, v) ==
  LET c == Content[d][v] IN { [k |-> c[j].k, dt |-> c[j].dt, q |-> c[j].q] : j \in Accepted(d, c) }

DetailOf(d) == { r \in detail : r.dt = d }

Init ==
  /\ fileVer = [d \in Dates |-> 1]
  /\ work = {}
  /\ detail = {}
  /\ sales = [d \in Dates |-> -1]
  /\ st = [i \in Inst |-> "new"]
  /\ step = [i \in Inst |-> "check"]
  /\ pos = [i \in Inst |-> 0]
  /\ map = [i \in Inst |-> {}]
  /\ init4 = [i \in Inst |-> FALSE]
  /\ skips = [i \in Inst |-> 0]
  /\ totalSkips = [i \in Inst |-> 0]
  /\ faults = 0
  /\ doneVer = [d \in Dates |-> 0]

\* ---------- environment / operator ----------
\* Scheduled daily runs start in schedule order; a re-run (same targetDate, new
\* scheduledTime) is only done after a successful run of that date (§5).
\* DuplicateRunPreventingJobExecutionListener: modelled in its strongest form,
\* no two executions of the job at the same time.
Launch(i) ==
  /\ st[i] = "new"
  /\ Running = {}
  /\ IsRerun(i) => doneVer[Dt(i)] /= 0
  /\ ~IsRerun(i) => \A j \in Inst : (~IsRerun(j) /\ Sc(j) < Sc(i)) => st[j] /= "new"
  /\ Disciplined => \A j \in Inst : st[j] /= "failed"
  /\ st' = [st EXCEPT ![i] = "running"]
  /\ UNCHANGED <<fileVer, work, detail, sales, step, pos, map, init4, skips, totalSkips, faults, doneVer>>

\* restart with the same parameters: new execution, resumes at the failed step
Restart(i) ==
  /\ st[i] = "failed"
  /\ Running = {}
  /\ st' = [st EXCEPT ![i] = "running"]
  /\ skips' = [skips EXCEPT ![i] = 0]
  /\ init4' = [init4 EXCEPT ![i] = FALSE]
  /\ UNCHANGED <<fileVer, work, detail, sales, step, pos, map, totalSkips, faults, doneVer>>

\* operator puts a corrected file at the input path after a successful run (§5)
CorrectFile(d) ==
  /\ doneVer[d] /= 0
  /\ fileVer[d] < Len(Content[d])
  /\ Running = {}
  \* the file is only replaced when no run for d is pending (failed) - otherwise the
  \* operator would restart a run against a different file, which §5 does not describe
  /\ \A j \in Inst : Dt(j) = d => st[j] \in {"new", "done"}
  /\ fileVer' = [fileVer EXCEPT ![d] = @ + 1]
  /\ UNCHANGED <<work, detail, sales, st, step, pos, map, init4, skips, totalSkips, faults, doneVer>>

\* any failure inside the current step / chunk: its Tx rolls back, nothing else changes
Fail(i) ==
  /\ st[i] = "running"
  /\ faults < MaxFaults
  /\ st' = [st EXCEPT ![i] = "failed"]
  /\ faults' = faults + 1
  /\ UNCHANGED <<fileVer, work, detail, sales, step, pos, map, init4, skips, totalSkips, doneVer>>

FailNow(i) == \* deterministic failure (skip limit exceeded, DuplicateKeyException)
  /\ st' = [st EXCEPT ![i] = "failed"]
  /\ UNCHANGED <<fileVer, work, detail, sales, step, pos, map, init4, skips, totalSkips, faults, doneVer>>

\* ---------- job steps ----------
Check(i) ==
  /\ st[i] = "running" /\ step[i] = "check"
  /\ step' = [step EXCEPT ![i] = "clear"]
  /\ UNCHANGED <<fileVer, work, detail, sales, st, pos, map, init4, skips, totalSkips, faults, doneVer>>

Clear(i) ==
  /\ st[i] = "running" /\ step[i] = "clear"
  /\ work' = {}
  /\ step' = [step EXCEPT ![i] = "import"]
  /\ UNCHANGED <<fileVer, detail, sales, st, pos, map, init4, skips, totalSkips, faults, doneVer>>

BeforeStep(i) ==
  /\ st[i] = "running" /\ step[i] = "import" /\ ~init4[i]
  /\ map' = [map EXCEPT ![i] = { <<w.k, w.seq>> : w \in work }]
  /\ init4' = [init4 EXCEPT ![i] = TRUE]
  /\ UNCHANGED <<fileVer, work, detail, sales, st, step, pos, skips, totalSkips, faults, doneVer>>

Chunk(i) ==
  LET d == Dt(i) IN
  /\ st[i] = "running" /\ step[i] = "import" /\ init4[i]
  /\ pos[i] < Len(Cur(d))
  /\ LET r   == Cur(d)[pos[i] + 1]
         seq == pos[i] + 2            \* header is line 1
         bad == \/ ~r.ok
                \/ r.dt /= d
                \/ \E m \in map[i] : m[1] = r.k /\ m[2] /= seq
     IN IF bad
        THEN IF skips[i] + 1 > SkipLimit
             THEN FailNow(i)          \* SkipLimitExceededException, chunk rolled back
             ELSE /\ pos' = [pos EXCEPT ![i] = @ + 1]
                  /\ skips' = [skips EXCEPT ![i] = @ + 1]
                  /\ totalSkips' = [totalSkips EXCEPT ![i] = @ + 1]
                  /\ UNCHANGED <<fileVer, work, detail, sales, st, step, map, init4, faults, doneVer>>
        ELSE IF \E w \in work : w.k = r.k
             THEN FailNow(i)          \* PK violation on the work table
             ELSE /\ work' = work \cup {[k |-> r.k, dt |-> r.dt, q |-> r.q, seq |-> seq]}
                  /\ map' = [map EXCEPT ![i] = @ \cup {<<r.k, seq>>}]
                  /\ pos' = [pos EXCEPT ![i] = @ + 1]
                  /\ UNCHANGED <<fileVer, detail, sales, st, step, init4, skips, totalSkips, faults, doneVer>>

EndImport(i) ==
  /\ st[i] = "running" /\ step[i] = "import" /\ init4[i]
  /\ pos[i] >= Len(Cur(Dt(i)))
  /\ step' = [step EXCEPT ![i] = "replace"]
  /\ UNCHANGED <<fileVer, work, detail, sales, st, pos, map, init4, skips, totalSkips, faults, doneVer>>

Replace(i) ==
  LET d    == Dt(i)
      rest == { r \in detail : r.dt /= d }                          \* after deleteByOrderDate
      ins  == { [k |-> w.k, dt |-> w.dt, q |-> w.q] : w \in work }   \* insertFromWork (all rows)
      nd   == rest \cup ins
  IN
  /\ st[i] = "running" /\ step[i] = "replace"
  /\ IF \E w \in work, r \in rest : w.k = r.k
     THEN FailNow(i)                  \* DuplicateKeyException -> whole Tx rolled back
     ELSE /\ detail' = nd
          /\ sales' = [sales EXCEPT ![d] = Cardinality({ r \in nd : r.dt = d })]
          /\ st' = [st EXCEPT ![i] = "done"]
          /\ step' = [step EXCEPT ![i] = "end"]
          /\ doneVer' = [doneVer EXCEPT ![d] = fileVer[d]]
          /\ UNCHANGED <<fileVer, work, pos, map, init4, skips, totalSkips, faults>>

StepActs(i) == Check(i) \/ Clear(i) \/ BeforeStep(i) \/ Chunk(i) \/ EndImport(i) \/ Replace(i)

Next ==
  \/ \E i \in Inst : Launch(i) \/ Restart(i) \/ Fail(i) \/ StepActs(i)
  \/ \E d \in Dates : CorrectFile(d)

Spec == Init /\ [][Next]_vars

\* fairness: scheduled runs are launched, steps progress, operators restart failed runs
FairSpec == Spec
  /\ \A i1 \in Inst : WF_vars(StepActs(i1)) /\ WF_vars(Restart(i1))
  /\ \A i2 \in Inst : ~IsRerun(i2) => WF_vars(Launch(i2))

\* ---------- properties ----------
TypeOK ==
  /\ st \in [Inst -> {"new", "running", "failed", "done"}]
  /\ step \in [Inst -> {"check", "clear", "import", "replace", "end"}]
  /\ Cardinality(Running) <= 1

\* After a run for d completed, order_detail for d is exactly the accepted rows of the
\* file that was at the input path (wash-replace / restart gives the one-shot result),
\* and no rows exist for a date never completed.
DetailCorrect ==
  \A d \in Dates :
    IF doneVer[d] = 0 THEN DetailOf(d) = {} ELSE DetailOf(d) = Expected(d, doneVer[d])

\* daily_store_sales agrees with order_detail
SalesConsistent ==
  \A d \in Dates : Cardinality(DetailOf(d)) = IF sales[d] = -1 THEN 0 ELSE sales[d]

\* a file with more than skipLimit bad rows never replaces the main tables
SkipLimitRespected ==
  \A i \in Inst : st[i] = "done" => totalSkips[i] <= SkipLimit

\* liveness: a failed run that is restarted (and faults stop) eventually completes
RestartRecovers == \A i \in Inst : (st[i] = "failed") ~> (st[i] = "done")
=============================================================================
