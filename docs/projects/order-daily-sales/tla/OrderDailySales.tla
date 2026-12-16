------------------------------ MODULE OrderDailySales ------------------------------
(***************************************************************************)
(* ORDER-001 orderDailySalesJob のリスタートと作業テーブル（ワーク）の共有を表す。   *)
(* 詳細設計書 1.3 版（完了済み Step を飛ばす）と 1.4 版（Step 1〜4 をやり直す）を  *)
(* 定数 Design で切り替える。                                                *)
(*                                                                         *)
(* 抽象化:                                                                  *)
(*  - 入力ファイルの1行 = 受注番号＋明細番号のキー1つ。キーは日付ごとに異なる。       *)
(*  - Step 1・2 は本テーブル・ワークに触れないため省く。                          *)
(*  - Step 4 はチャンク単位でコミットする。チャンクの途中で失敗しうる。              *)
(*  - Step 5 は1Tx。ワークの行を本テーブルへ入れる時の主キー違反でロールバックする。  *)
(***************************************************************************)
EXTENDS Naturals, FiniteSets, Sequences, TLC

CONSTANTS
    Dates,        \* 実行回（JobInstance）ごとの対象日。1日1インスタンスとする
    Rows,         \* 日付ごとの入力行（キーの集合）。Rows[d] は Seq でチャンク分けしたもの
    Design,       \* "v13" または "v14"
    Exclusive,    \* TRUE: 二重起動防止で同時に1つしか動かない
    MaxFailures   \* 失敗を何回まで起こすか（状態空間を有限にする）

ASSUME Design \in {"v13", "v14"}

\* Rows[d] は チャンクの列。各チャンクはキーの集合
AllKeys(d) == UNION {Rows[d][i] : i \in 1..Len(Rows[d])}
NChunks(d) == Len(Rows[d])

Steps == {"idle", "s3", "s4", "s5", "done", "failed"}

VARIABLES
    work,       \* ワーク: [key, date] の集合（全インスタンスで共有）
    detail,     \* 受注明細: [key, date] の集合
    pc,         \* インスタンスごとの現在位置
    chunk,      \* インスタンスごとの、Step 4 で次に読むチャンク番号（保存された読取位置）
    doneSteps,  \* インスタンスごとの、COMPLETED になった Step の集合
    failures,   \* これまでの失敗回数
    pkError     \* Step 5 で主キー違反が起きたインスタンスの集合（観測用）

vars == <<work, detail, pc, chunk, doneSteps, failures, pkError>>

Row(k, d) == [key |-> k, date |-> d]

Init ==
    /\ work = {}
    /\ detail = {}
    /\ pc = [d \in Dates |-> "idle"]
    /\ chunk = [d \in Dates |-> 1]
    /\ doneSteps = [d \in Dates |-> {}]
    /\ failures = 0
    /\ pkError = {}

Running(d) == pc[d] \in {"s3", "s4", "s5"}

\* 二重起動防止: 他に実行中のインスタンスがあれば起動できない
CanLaunch(d) == ~Exclusive \/ \A e \in Dates \ {d} : ~Running(e)

\* 次に実行する Step。1.3 版はリスタートで完了済み Step を飛ばす。1.4 版は Step 3 から全部やり直す
FirstStep(d) ==
    IF Design = "v14" THEN "s3"
    ELSE IF "s4" \in doneSteps[d] THEN "s5"
    ELSE IF "s3" \in doneSteps[d] THEN "s4"
    ELSE "s3"

\* 起動（初回）またはリスタート
Launch(d) ==
    /\ pc[d] \in {"idle", "failed"}
    /\ CanLaunch(d)
    /\ pc' = [pc EXCEPT ![d] = FirstStep(d)]
    /\ chunk' = [chunk EXCEPT ![d] = IF Design = "v14" THEN 1 ELSE @]
    /\ UNCHANGED <<work, detail, doneSteps, failures, pkError>>

\* Step 3: ワークを TRUNCATE
ClearWork(d) ==
    /\ pc[d] = "s3"
    /\ work' = {}
    /\ pc' = [pc EXCEPT ![d] = "s4"]
    /\ doneSteps' = [doneSteps EXCEPT ![d] = @ \cup {"s3"}]
    /\ UNCHANGED <<detail, chunk, failures, pkError>>

\* Step 4: 1チャンク分をワークへ INSERT してコミットする
ImportChunk(d) ==
    /\ pc[d] = "s4"
    /\ chunk[d] <= NChunks(d)
    /\ work' = work \cup {Row(k, d) : k \in Rows[d][chunk[d]]}
    /\ chunk' = [chunk EXCEPT ![d] = @ + 1]
    /\ UNCHANGED <<detail, pc, doneSteps, failures, pkError>>

ImportDone(d) ==
    /\ pc[d] = "s4"
    /\ chunk[d] > NChunks(d)
    /\ pc' = [pc EXCEPT ![d] = "s5"]
    /\ doneSteps' = [doneSteps EXCEPT ![d] = @ \cup {"s4"}]
    /\ UNCHANGED <<work, detail, chunk, failures, pkError>>

\* Step 5（1Tx）: 対象日の明細を消し、ワークの全行を入れる（insertFromWork に日付条件は無い）
\* 主キーは key のみ。既に同じ key の行があれば一意制約違反でロールバックして失敗
Replace(d) ==
    /\ pc[d] = "s5"
    /\ LET kept == {r \in detail : r.date # d}
           conflict == \E r \in work : \E s \in kept : s.key = r.key
       IN IF conflict
          THEN /\ pc' = [pc EXCEPT ![d] = "failed"]
               /\ pkError' = pkError \cup {d}
               /\ UNCHANGED <<detail, doneSteps>>
          ELSE /\ detail' = kept \cup work
               /\ pc' = [pc EXCEPT ![d] = "done"]
               /\ doneSteps' = [doneSteps EXCEPT ![d] = @ \cup {"s5"}]
               /\ UNCHANGED pkError
    /\ UNCHANGED <<work, chunk, failures>>

\* 実行中のどこかで失敗する（コミット済みのチャンクは残る）
Fail(d) ==
    /\ Running(d)
    /\ failures < MaxFailures
    /\ pc' = [pc EXCEPT ![d] = "failed"]
    /\ failures' = failures + 1
    /\ UNCHANGED <<work, detail, chunk, doneSteps, pkError>>

Next ==
    \E d \in Dates :
        \/ Launch(d) \/ ClearWork(d) \/ ImportChunk(d) \/ ImportDone(d)
        \/ Replace(d) \/ Fail(d)

Spec == Init /\ [][Next]_vars /\ WF_vars(Next)

-----------------------------------------------------------------------------
(* 性質 *)

\* 型
TypeOK ==
    /\ pc \in [Dates -> Steps]
    /\ failures \in 0..MaxFailures

\* 完了したインスタンスの対象日の明細は、その日の入力ファイルの行とちょうど一致する
\* （別の日付の行が混ざらない・消えない）
DetailMatchesInput ==
    \A d \in Dates :
        pc[d] = "done" =>
            {r.key : r \in {s \in detail : s.date = d}} = AllKeys(d)

\* Step 5 で主キー違反が起きない（起きるとリスタートしても回復できない）
NoPkViolation == pkError = {}

\* 失敗が尽きた後は、すべての実行回がリスタートで完了にたどり着く
EventuallyAllDone == <>(\A d \in Dates : pc[d] = "done")

\* 本テーブルの明細の日付は、その行の入力ファイルの日付と一致する
NoForeignRows ==
    \A r \in detail : r.key \in AllKeys(r.date)
=============================================================================
