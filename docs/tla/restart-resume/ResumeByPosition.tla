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
(*   fix    : 不正な行をその場で直す（行数は変わらない。CheckKey の構成では *)
(*            照合キーを保存した行を除く。FixableRows を参照）              *)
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
\*
\* JobEcWindow は、Step の完了の記録から Job の ExecutionContext（以下 Job EC）の保存までの間に
\* プロセスが落ちうるか（方式設計書 §6.1・§6.4 の「落ちる時点」）。前提にした Spring Batch 6.1.0 の保存順
\* （Issue #136 でバイトコードを読んで確認。AnnounceRegionWarning.tla と同じ）:
\*   1. チャンク・Tasklet のトランザクションをコミット（業務データと Step の EC）
\*   2. AbstractStep が StepExecutionListener.afterStep を呼び（ここで Job EC に書くのはメモリ上だけ）、
\*      StepExecution を COMPLETED で保存する
\*   3. Step.execute が戻った後、SimpleStepHandler が Job EC を保存する
\* 2 と 3 の間で落ちると、afterStep が Job EC に書いた値は DB に残らない。リスタートでは COMPLETED の Step は
\* 飛ばされ（今回の JobExecution の StepExecution にも入らない）、Job EC は保存した値から始まる。
\* 1 と 2 の間で落ちた場合は Step が COMPLETED でないので、その Step をやり直す（Crash で表す）。
\* この窓にかかわる値の読み方は定数 ReadStepEc で選ぶ（Issue #138・#139）。
\* ReadStepEc が TRUE なら直した後の実装（コードは Issue #138・#139 の PR）:
\*   - CumulativeBusinessSkipPolicy: 累計を Step の EC にコミットと同じトランザクションで保存する（Skip 上限の判定も
\*     これを使う）。LoggingJobExecutionListener は、今回の JobExecution の StepExecution の Skip 件数に加え、
\*     JobRepository から全実行の Step の EC の Skip 累計を読み、Step ごとに最後の実行の値を使って警告（終了コード2）を
\*     決める。累計なので最後の実行の値がそのまま全実行分になる（このモデルの committedSkips）。BusinessSkipPolicy
\*     （Cumulative = FALSE）は Step の EC に累計を書かないので、今回の実行の件数だけで決まる
\*   - sample05（Sample05JobConfig。Step の順は 件数 Step → 取込 Step → 件数突き合わせ Step）: 突き合わせの Tasklet が
\*     JobRepository から件数 Step の EC（件数 API の件数）と取込 Step の EC（CountingItemStreamReader の取得件数）を
\*     読んで比べる。件数 API の件数は書いた実行の ID で区別する。どちらの Step の EC もコミットと同じ
\*     トランザクションで保存されるので、Job EC の保存の前に落ちても値は残る
\* ReadStepEc が FALSE なら直す前の実装（Job EC から読む。Issue #138・#139 の前）:
\*   - CumulativeBusinessSkipPolicy は累計を Step の EC に保存し、afterStep で Job EC にも書く。
\*     LoggingJobExecutionListener.isWarning は、今回の JobExecution の StepExecution の Skip 件数と、Job EC の累計だけ
\*     から警告を決める
\*   - sample05: 件数 API の件数は ApiUserCountTasklet が件数 Step の EC に保存し、ExecutionContextPromotionListener が
\*     件数 Step の終了時に Job EC へ写す。取得件数は ApiUserReadCountListener が取込 Step の終了時に Job EC へ書く。
\*     突き合わせの Tasklet は Job EC から読み、件数 API の件数が無ければ突き合わせを飛ばし、取得件数が無ければ
\*     0 件として比べる
\* どちらの形でも afterStep の Job EC への書き込み（memJobEc・dbJobEc）は表しておき、判定に使うかだけを変える。
\* 抽象化: 件数 Step は最初の実行の初めにコミットと完了の記録まで済んでいるものとし（件数 API の件数は Input0 の
\* 長さ）、その後の Job EC の保存だけを別の動作にする。件数 Step がコミット・完了の記録の前に落ちる場合は、
\* リスタートで件数 API を呼び直すだけなので表していない。そのため、件数 Step の再実行で件数 API の件数を写し直す
\* こと（直した後の実装で、書いた実行の ID で区別する理由）もこの仕様では表していない。
\* 取込 Step の後の Step（sample05 の件数突き合わせ、ほかのジョブの後続 Step）とジョブの終了処理は1つの動作 EndJob に
\* まとめる。
\* JobEcWindow = FALSE のときは、取込 Step の完了の記録・Job EC の保存・ジョブの終了を1つの動作にする
\* （Issue #128・#135 だけを見る構成。この窓を入れる前の仕様と同じ振る舞い）。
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
    JobEcWindow,   \* TRUE: Step の完了の記録から Job EC の保存までの間にプロセスが落ちうる
    ReadStepEc,    \* TRUE: 警告と件数の突き合わせを JobRepository から読む Step の EC の値で決める（#138・#139 の修正）
                   \* FALSE: Job EC の値で決める（直す前）
    MaxRestarts,
    MaxMutations

VARIABLES
    src,            \* 今の入力
    invalid,        \* 今、不正な行
    pos,            \* コミット済みの読取件数（リスタートで読み飛ばす件数）
    readCount,      \* CountingItemStreamReader のコミット済み件数（取込 Step の EC。sample05）
    written,        \* 取り込んだ（DB に書いた）行
    skipped,        \* Skip してエラーレコードファイルへ退避した行
    committedSkips, \* コミット済みの Skip 件数の累計（CumulativeBusinessSkipPolicy が取込 Step の EC に保存する値）
    execSkips,      \* 今回の実行の Skip 件数（今回の JobExecution の取込 Step の skipCount。飛ばされたら 0）
    lastKey,        \* コミット済みの最後の行のキー（0 は無し）
    status,         \* "running" | "failed" | "completed" | "countNG" | "resumeNG"
    pc,             \* 次にすること: "countJobEc" 件数 Step の Job EC の保存 / "import" 取込 Step /
                    \*   "importJobEc" 取込 Step の Job EC の保存 / "end" 後続の Step とジョブの終了 / "done"
    importDone,     \* 取込 Step の StepExecution が COMPLETED で保存されたか
    memJobEc,       \* メモリ上の Job EC: [skip 累計, read 取得件数, api 件数 API の件数]（read・api は {} が無し）
    dbJobEc,        \* 保存された Job EC（リスタートはここから始まる）
    warned,         \* 警告終了（終了コード2）にしたか
    checked,        \* 件数の突き合わせを行ったか
    restarts,
    mutations

vars == <<src, invalid, pos, readCount, written, skipped, committedSkips, execSkips,
          lastKey, status, pc, importDone, memJobEc, dbJobEc, warned, checked, restarts, mutations>>

Range(s) == {s[i] : i \in 1..Len(s)}
Remove(s, i) == SubSeq(s, 1, i - 1) \o SubSeq(s, i + 1, Len(s))
InsertAfter(s, i, y) == SubSeq(s, 1, i) \o <<y>> \o SubSeq(s, i + 1, Len(s))

\* 件数 API の件数（件数 Step の EC に保存された値）
ApiCount == Len(Input0)
\* Job EC の値を読む（無ければ 0。突き合わせの Tasklet が取得件数の null を 0 とするのと同じ）
ValueOf(s) == IF s = {} THEN 0 ELSE CHOOSE n \in s : TRUE

\* 件数 Step が完了した直後の Job EC（件数 API の件数を写してある）
EcAfterCount == [skip |-> 0, read |-> {}, api |-> IF CountCheck THEN {ApiCount} ELSE {}]
EcEmpty == [skip |-> 0, read |-> {}, api |-> {}]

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
    /\ pc = IF CountCheck /\ JobEcWindow THEN "countJobEc" ELSE "import"
    /\ importDone = FALSE
    /\ memJobEc = EcAfterCount
    /\ dbJobEc = IF CountCheck /\ JobEcWindow THEN EcEmpty ELSE EcAfterCount
    /\ warned = FALSE
    /\ checked = FALSE
    /\ restarts = 0
    /\ mutations = 0

\* 次の1件を読んで1チャンクとしてコミットする（Skip 上限を超えたらロールバックして失敗）
ReadNext ==
    /\ status = "running"
    /\ pc = "import"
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
    /\ UNCHANGED <<pc, importDone, memJobEc, dbJobEc, warned, checked>>

\* 後続の Step（sample05 の件数突き合わせ）とジョブの終了処理。不一致は異常終了で、リスタートでは直らない。
\* ReadStepEc のとき（直した後）: 取得件数は取込 Step の EC の readCount、件数 API の件数は件数 Step の EC の値
\* ApiCount（件数 Step は最初の実行の初めにコミットと完了の記録まで済んでいるので必ずある）で比べる。警告は
\* 今回の実行の Skip 件数と、取込 Step の EC に保存された累計 committedSkips から決める（Cumulative = FALSE は
\* Step の EC に累計を書かないので今回の実行の件数だけ）。
\* ~ReadStepEc のとき（直す前）: Job EC の値から判定する。件数 API の件数が無ければ突き合わせを飛ばし、取得件数が
\* 無ければ 0 件として比べる。警告は今回の実行の Skip 件数と Job EC の累計から決める
Outcome(ec) ==
    IF ReadStepEc
    THEN IF CountCheck /\ readCount # ApiCount THEN "countNG" ELSE "completed"
    ELSE IF CountCheck /\ ec.api # {} /\ ValueOf(ec.read) # ValueOf(ec.api) THEN "countNG" ELSE "completed"
Warn(ec) == execSkips > 0 \/ (IF ReadStepEc THEN (Cumulative /\ committedSkips > 0) ELSE ec.skip > 0)
Checked(ec) == CountCheck /\ (ReadStepEc \/ ec.api # {})

\* 取込 Step が終端まで読んだ。afterStep が Job EC（メモリ上）に累計と取得件数を書き、StepExecution を COMPLETED で
\* 保存する。窓が無ければ Job EC の保存とジョブの終了まで続けて行う
FinishImport ==
    /\ status = "running"
    /\ pc = "import"
    /\ pos = Len(src)
    /\ LET ec == [skip |-> IF Cumulative THEN committedSkips ELSE memJobEc.skip,
                  read |-> IF CountCheck THEN {readCount} ELSE memJobEc.read,
                  api  |-> memJobEc.api] IN
         /\ memJobEc' = ec
         /\ importDone' = TRUE
         /\ IF JobEcWindow
            THEN /\ pc' = "importJobEc"
                 /\ UNCHANGED <<dbJobEc, status, warned, checked>>
            ELSE /\ dbJobEc' = ec
                 /\ pc' = "done"
                 /\ status' = Outcome(ec)
                 /\ warned' = Warn(ec)
                 /\ checked' = Checked(ec)
    /\ UNCHANGED <<src, invalid, pos, readCount, written, skipped, committedSkips,
                   execSkips, lastKey, restarts, mutations>>

\* Step.execute が戻った後に、SimpleStepHandler が Job EC を保存する（件数 Step・取込 Step の後）
SaveJobEC ==
    /\ status = "running"
    /\ pc \in {"countJobEc", "importJobEc"}
    /\ dbJobEc' = memJobEc
    /\ pc' = IF pc = "countJobEc" THEN "import" ELSE "end"
    /\ UNCHANGED <<src, invalid, pos, readCount, written, skipped, committedSkips, execSkips,
                   lastKey, status, importDone, memJobEc, warned, checked, restarts, mutations>>

EndJob ==
    /\ status = "running"
    /\ pc = "end"
    /\ pc' = "done"
    /\ status' = Outcome(memJobEc)
    /\ warned' = Warn(memJobEc)
    /\ checked' = Checked(memJobEc)
    /\ UNCHANGED <<src, invalid, pos, readCount, written, skipped, committedSkips, execSkips,
                   lastKey, importDone, memJobEc, dbJobEc, restarts, mutations>>

\* プロセスが落ちる・DB 障害などで失敗する（コミット済みの状態と保存済みの Job EC は残る。メモリ上の Job EC は
\* Restart で保存した値に戻す）
Crash ==
    /\ status = "running"
    /\ status' = "failed"
    /\ UNCHANGED <<src, invalid, pos, readCount, written, skipped, committedSkips,
                   execSkips, lastKey, pc, importDone, memJobEc, dbJobEc, warned, checked,
                   restarts, mutations>>

\* 同じパラメータでリスタート。Job EC は保存した値から始め、COMPLETED でない最初の Step から実行する。
\* 取込 Step をやり直すときは、保存した件数 pos だけ読み飛ばして続きから読む。
\* CheckKey のときは、読み飛ばした末尾（pos 件目）の行のキーを照合し、違えば異常終了する
KeyMismatch == CheckKey /\ pos > 0 /\ (pos > Len(src) \/ src[pos] # lastKey)
Restart ==
    /\ status = "failed"
    /\ restarts < MaxRestarts
    /\ status' = IF ~importDone /\ KeyMismatch THEN "resumeNG" ELSE "running"
    /\ pc' = IF importDone THEN "end" ELSE "import"
    /\ memJobEc' = dbJobEc
    /\ execSkips' = 0
    /\ restarts' = restarts + 1
    /\ UNCHANGED <<src, invalid, pos, readCount, written, skipped, committedSkips, lastKey,
                   importDone, dbJobEc, warned, checked, mutations>>

\* 直しうる不正な行。CheckKey の構成では、照合キーを保存した行（lastKey。前回 Skip した不正行が再開位置にある場合）を
\* 除く。実装（ResumeKeyCheckingItemReader）では、パースできない行のキーは行の内容のハッシュ、業務キーが空の行のキーは
\* 決まった値なので、その行を直すとキーが変わり照合を通らない（方式設計書 §6.1）。このモデルはキーを行 ID で表し、
\* 直してもキーが変わらないため、この変化を入れると実装では止まるリスタートが通ってしまう。そのため表していない
\* （業務キーを持つ不正行ならキーは変わらないが、ここでは区別しない）
FixableRows == IF CheckKey THEN (invalid \cap Range(src)) \ {lastKey} ELSE invalid \cap Range(src)

\* 失敗とリスタートの間に入力が変わる
Mutate ==
    /\ status = "failed"
    /\ mutations < MaxMutations
    /\ mutations' = mutations + 1
    /\ \/ /\ "fix" \in Mutations
          /\ \E x \in FixableRows : invalid' = invalid \ {x}
          /\ UNCHANGED src
       \/ /\ "delete" \in Mutations
          /\ \E i \in 1..Len(src) : src' = Remove(src, i)
          /\ UNCHANGED invalid
       \/ /\ "insert" \in Mutations
          /\ \E i \in 0..Len(src), y \in NewItems \ Range(src) :
                src' = InsertAfter(src, i, y)
          /\ UNCHANGED invalid
    /\ UNCHANGED <<pos, readCount, written, skipped, committedSkips, execSkips,
                   lastKey, status, pc, importDone, memJobEc, dbJobEc, warned, checked, restarts>>

Next == ReadNext \/ FinishImport \/ SaveJobEC \/ EndJob \/ Crash \/ Restart \/ Mutate

Spec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
\* 正常終了（終了コード 0 または 2）した時、Skip した件数は上限以内
SkipLimitHolds == status = "completed" => Cardinality(skipped) <= Limit

\* 正常終了した時、最初から最後まで入力にあった行は、取り込んだかエラーファイルに退避した
NoLostSurvivor ==
    status = "completed" =>
        \A x \in Range(src) \cap Range(Input0) : x \in written \cup skipped
\* 照合キーを保存した行（再開位置の行）以外の不正な行をその場で直すだけ（行数・キーは変わらない）なら、キーの照合で止めない
\* （照合キーを保存した行そのものを直す変化は CheckKey の構成では表していない。FixableRows を参照）
NoFalseReject == status # "resumeNG"

\* 終了コード 0（警告でない正常終了）で終わった時、Skip してエラーレコードファイルへ退避した行が無い（Issue #138）
WarnIfSkipped == (status = "completed" /\ ~warned) => skipped = {}

\* 件数の突き合わせで異常終了するのは、取込 Step が読んだ件数（取込 Step の EC に保存された件数）と
\* 件数 API の件数が本当に違う時だけ（Issue #139）
NoFalseCountNG == status = "countNG" => readCount # ApiCount

\* 件数の突き合わせを使う構成で正常終了した時、件数の突き合わせを行っている（Issue #139）
CountCheckNotSkipped == (CountCheck /\ status = "completed") => checked
=============================================================================
