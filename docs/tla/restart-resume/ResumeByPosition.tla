---------------------------- MODULE ResumeByPosition ----------------------------
(***************************************************************************)
(* 続きから再開する Chunk Step（sample01・02・05、ANNOUNCE-001 の Step3）。    *)
(*                                                                         *)
(* Spring Batch の Reader は「何件目まで読んだか」を ExecutionContext に     *)
(* 保存し、リスタート時は入力を先頭から開き直してその件数だけ読み飛ばす     *)
(* （FlatFileItemReader の行位置、MyBatisCursorItemReader・                *)
(* RestApiPagingItemReader の item count）。キーではなく件数で位置を合わせる。*)
(*                                                                         *)
(* 抽象化: チャンクサイズ1（1件ごとにコミット）。不正な行は Skip。Skip 上限は *)
(* 実行ごと（PR #132 前の BusinessSkipPolicy）か累計（PR #132 後の            *)
(* CumulativeBusinessSkipPolicy）。失敗とリスタートの間に入力が変わりうる。  *)
(*   fix    : 不正な行をその場で直す（行数は変わらない）                     *)
(*   delete : 行が消える（ファイルの行を消す／API・抽出対象から外れる）       *)
(*   insert : 行が増える（ファイルに行を足す／API・抽出対象に入る）           *)
(* CountCheck は sample05 の件数突き合わせ（取得件数＝件数 API の件数）。      *)
(* 件数 API は初回だけ呼ばれ、リスタートでは呼ばれない（Step が COMPLETED）。 *)
(* CheckKey は Issue #135 の修正案: コミットごとに最後に読んだ行のキーも保存し、 *)
(* リスタートで読み飛ばした末尾の行のキーが一致しなければ異常終了する。         *)
(***************************************************************************)
\* 実装（Issue #135・PR #137）は batch-core の ResumeKeyCheckingItemReader。再開位置の要素のキーに加え、
\* 業務キーを持たない要素で止まった場合のためにアンカー（それより前で最後に業務キーを持っていた要素）も
\* 照合する。このモデルは再開位置のキーだけを照合し、キーは一意として扱う。方式設計書 §6.1 を参照。
EXTENDS Naturals, Sequences, FiniteSets

CONSTANTS
    Input0,        \* 初回実行時の入力（行 ID の列。順序は ORDER BY・ファイルの並び）
    NewItems,      \* 失敗後に入力へ入りうる行 ID
    Invalid0,      \* 不正な行（読むと Skip される）
    Limit,         \* Skip 上限
    Cumulative,    \* TRUE: リスタートをまたいだ累計で判定
    Mutations,     \* 失敗とリスタートの間に起こりうる変化 \subseteq {"fix","delete","insert"}
    CountCheck,    \* TRUE: 完了時に件数を突き合わせる（sample05）
    CheckKey,      \* TRUE: リスタート時に再開位置のキーを照合する（#135 の修正案）
    MaxRestarts,
    MaxMutations

VARIABLES
    src,            \* 今の入力
    invalid,        \* 今、不正な行
    pos,            \* コミット済みの読取件数（リスタートで読み飛ばす件数）
    readCount,      \* CountingItemStreamReader のコミット済み件数（sample05）
    written,        \* 取り込んだ（DB に書いた）行
    skipped,        \* Skip してエラーレコードファイルへ退避した行
    committedSkips, \* コミット済みの Skip 件数の累計（CumulativeBusinessSkipPolicy の保存値）
    execSkips,      \* 今回の実行の Skip 件数（StepExecution の skipCount）
    lastKey,        \* コミット済みの最後の行のキー（0 は無し）
    status,         \* "running" | "failed" | "completed" | "countNG" | "resumeNG"
    restarts,
    mutations

vars == <<src, invalid, pos, readCount, written, skipped, committedSkips, execSkips,
          lastKey, status, restarts, mutations>>

Range(s) == {s[i] : i \in 1..Len(s)}
Remove(s, i) == SubSeq(s, 1, i - 1) \o SubSeq(s, i + 1, Len(s))
InsertAfter(s, i, y) == SubSeq(s, 1, i) \o <<y>> \o SubSeq(s, i + 1, Len(s))

Init ==
    /\ src = Input0
    /\ invalid = Invalid0
    /\ pos = 0
    /\ readCount = 0
    /\ written = {}
    /\ skipped = {}
    /\ committedSkips = 0
    /\ execSkips = 0
    /\ lastKey = 0
    /\ status = "running"
    /\ restarts = 0
    /\ mutations = 0

\* 次の1件を読んで1チャンクとしてコミットする（Skip 上限を超えたらロールバックして失敗）
ReadNext ==
    /\ status = "running"
    /\ pos < Len(src)
    /\ LET x == src[pos + 1] IN
         IF x \in invalid THEN
             LET n == IF Cumulative THEN committedSkips + 1 ELSE execSkips + 1 IN
             IF n > Limit
             THEN /\ status' = "failed"
                  /\ UNCHANGED <<src, invalid, pos, readCount, written, skipped,
                                 committedSkips, execSkips, lastKey, restarts, mutations>>
             ELSE /\ pos' = pos + 1
                  /\ readCount' = readCount + 1
                  /\ skipped' = skipped \cup {x}
                  /\ committedSkips' = committedSkips + 1
                  /\ execSkips' = execSkips + 1
                  /\ lastKey' = x
                  /\ UNCHANGED <<src, invalid, written, status, restarts, mutations>>
         ELSE /\ pos' = pos + 1
              /\ readCount' = readCount + 1
              /\ written' = written \cup {x}
              /\ lastKey' = x
              /\ UNCHANGED <<src, invalid, skipped, committedSkips, execSkips,
                             status, restarts, mutations>>

\* 終端まで読んだ。sample05 は件数を突き合わせる（不一致は異常終了で、リスタートでは直らない）
Finish ==
    /\ status = "running"
    /\ pos = Len(src)
    /\ status' = IF CountCheck /\ readCount # Len(Input0) THEN "countNG" ELSE "completed"
    /\ UNCHANGED <<src, invalid, pos, readCount, written, skipped, committedSkips,
                   execSkips, lastKey, restarts, mutations>>

\* チャンクの間でプロセスが落ちる・DB 障害などで失敗する（コミット済みの状態は残る）
Crash ==
    /\ status = "running"
    /\ status' = "failed"
    /\ UNCHANGED <<src, invalid, pos, readCount, written, skipped, committedSkips,
                   execSkips, lastKey, restarts, mutations>>

\* 同じパラメータでリスタート。保存した件数 pos だけ読み飛ばして続きから読む。
\* CheckKey のときは、読み飛ばした末尾（pos 件目）の行のキーを照合し、違えば異常終了する
KeyMismatch == CheckKey /\ pos > 0 /\ (pos > Len(src) \/ src[pos] # lastKey)
Restart ==
    /\ status = "failed"
    /\ restarts < MaxRestarts
    /\ status' = IF KeyMismatch THEN "resumeNG" ELSE "running"
    /\ execSkips' = 0
    /\ restarts' = restarts + 1
    /\ UNCHANGED <<src, invalid, pos, readCount, written, skipped, committedSkips, lastKey, mutations>>

\* 失敗とリスタートの間に入力が変わる
Mutate ==
    /\ status = "failed"
    /\ mutations < MaxMutations
    /\ mutations' = mutations + 1
    /\ \/ /\ "fix" \in Mutations
          /\ \E x \in invalid \cap Range(src) : invalid' = invalid \ {x}
          /\ UNCHANGED src
       \/ /\ "delete" \in Mutations
          /\ \E i \in 1..Len(src) : src' = Remove(src, i)
          /\ UNCHANGED invalid
       \/ /\ "insert" \in Mutations
          /\ \E i \in 0..Len(src), y \in NewItems \ Range(src) :
                src' = InsertAfter(src, i, y)
          /\ UNCHANGED invalid
    /\ UNCHANGED <<pos, readCount, written, skipped, committedSkips, execSkips,
                   lastKey, status, restarts>>

Next == ReadNext \/ Finish \/ Crash \/ Restart \/ Mutate

Spec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
\* 正常終了（終了コード 0 または 2）した時、Skip した件数は上限以内
SkipLimitHolds == status = "completed" => Cardinality(skipped) <= Limit

\* 正常終了した時、最初から最後まで入力にあった行は、取り込んだかエラーファイルに退避した
NoLostSurvivor ==
    status = "completed" =>
        \A x \in Range(src) \cap Range(Input0) : x \in written \cup skipped
\* 行をその場で直すだけ（行数・キーは変わらない）なら、キーの照合で止めない
NoFalseReject == status # "resumeNG"
=============================================================================
