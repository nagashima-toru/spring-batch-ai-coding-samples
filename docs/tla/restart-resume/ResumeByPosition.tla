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
(* 件数 API は件数 Step が完了すればリスタートでは呼ばれない（Step が          *)
(* COMPLETED）。完了の記録の前に落ちた場合は件数 Step を再実行して呼び直す   *)
(* （CountStep の構成だけ。下のコメントを参照）。                           *)
(* CheckKey は Issue #135 の修正案: コミットごとに最後に読んだ行のキーも保存し、 *)
(* リスタートで読み飛ばした末尾の行のキーが一致しなければ異常終了する。         *)
(***************************************************************************)
\* 実装（Issue #135・PR #137、アンカーの復元は Issue #161）は batch-core の ResumeKeyCheckingItemReader。再開位置の
\* 要素のキーに加え、業務キーを持たない要素で止まった場合のためにアンカー（それより前で最後に業務キーを持っていた要素）の
\* 位置とキーも保存して照合する（方式設計書 §6.1）。このモデルは次のように表す。
\*   - 業務キーを持たない行は KeylessRows。キー無しの行どうしは区別できない同じキー（KeyOf）として照合する。
\*     業務キーは行 ID で表し、一意として扱う
\*   - memAnchor はメモリ上のアンカー、savedAnchor はコミットで Step の EC に保存したアンカー（位置0は無し）
\*   - 読んだ行が業務キーを持つ時（read）: メモリ上のアンカーをその行にし、保存するアンカーは無しにする（update。
\*     再開位置の行そのものがアンカーのため）。キー無しの時: メモリ上のアンカーは変えず、それを保存する
\*   - 取込 Step をやり直すリスタート（open）: RestoreAnchor が TRUE なら、再開位置の行が業務キーを持てばメモリ上の
\*     アンカーをその位置とキーにし、それ以外は保存したアンカーにする（Issue #161 の修正）。FALSE は直す前の形で、
\*     常に保存したアンカーにする（業務キーを持つ行で再開した後、キー無しの行だけを読んでコミットするとアンカーを失う）
\*   - KeylessRows が空の構成ではアンカーは保存も照合もされないため、メモリ上のアンカーも無しに固定する（Mem）
\* KeylessRows と RestoreAnchor は定数ではなく定義にして、使う構成だけ cfg の <- で差し替える。
\*
\* アンカーで照合しても残る限界（どちらも Issue #161 の修正の範囲外）:
\*   1. アンカーと再開位置の間のキー無しの行が2件以上消えると、後ろの業務キーを持つ行が再開位置より前にずれて、
\*      読まれないことがありうる（MC_keyless_anchor の入力はキー無しの行が隣り合わないので、この限界に当たらない）
\*   2. 再開位置のキー無しの行が消え、別のキー無しの行がその位置に来ると、その行を読まないことがありうる
\*      （NoLostSurvivor の対象から KeylessRows を除いた理由）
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
\* Step の EC は実行（StepExecution）ごとに stepExecs に持つ（列の添字が StepExecution の ID の順）。Spring Batch 6.1.0 の
\* SimpleStepHandler は、COMPLETED でない Step をリスタートで再実行するとき、その Step 名の最後の StepExecution の EC を
\* 写した EC で新しい StepExecution を作って保存してから Step を動かす（NewExec）。そのため、再実行がコミットする前に
\* 落ちた実行の EC には、前回の実行の値がそのまま残る。
\* ReadStepEc が TRUE なら直した後の実装（コードは Issue #138・#139 の PR）。警告と件数の突き合わせは、真の値
\* （committedSkips・readCount・apiCount）を使わず、stepExecs から実装と同じ選び方で選んだ値で決める:
\*   - CumulativeBusinessSkipPolicy: 累計を取込 Step の EC（skip）にコミットと同じトランザクションで保存する（Skip 上限の
\*     判定も同じ累計を使う。このモデルでは committedSkips で判定する）。LoggingJobExecutionListener（isWarning・
\*     cumulativeSkipCount）は、今回の JobExecution の StepExecution の Skip 件数（execSkips）に加え、全実行の
\*     StepExecution のうち累計のキーを持つものから、Step 名ごとに ID が最大のものの値を使う（SkipSel）。
\*     BusinessSkipPolicy（Cumulative = FALSE）は累計のキーを書かないので、今回の実行の件数だけで決まる
\*   - sample05（Sample05JobConfig。Step の順は 件数 Step → 取込 Step → 件数突き合わせ Step）: 突き合わせの Tasklet
\*     （ApiUserCountCheckTasklet）は、取得件数を、取込 Step の実行のうち件数のキー（read。CountingItemStreamReader の
\*     累計）を持つもので ID が最大のものの値（ReadSel。無ければ 0）とする。件数 API の件数は、件数 Step の実行のうち
\*     件数のキー（api）を持ち、件数を書いた実行の ID（wid）が無いか自身の ID と一致するもので、ID が最大のものの値
\*     （ApiSel）とする。候補が無ければ SystemException で異常終了する（status "countMissing"）
\* ReadStepEc が FALSE なら直す前の実装（Job EC から読む。Issue #138・#139 の前）:
\*   - CumulativeBusinessSkipPolicy は累計を Step の EC に保存し、afterStep で Job EC にも書く。
\*     LoggingJobExecutionListener.isWarning は、今回の JobExecution の StepExecution の Skip 件数と、Job EC の累計だけ
\*     から警告を決める
\*   - sample05: 件数 API の件数は ApiUserCountTasklet が件数 Step の EC に保存し、ExecutionContextPromotionListener が
\*     件数 Step の終了時に Job EC へ写す。取得件数は ApiUserReadCountListener が取込 Step の終了時に Job EC へ書く。
\*     突き合わせの Tasklet は Job EC から読み、件数 API の件数が無ければ突き合わせを飛ばし、取得件数が無ければ
\*     0 件として比べる
\* どちらの形でも afterStep の Job EC への書き込み（memJobEc・dbJobEc）と Step の EC への保存（stepExecs）は表しておき、
\* 判定にどちらを使うかだけを変える。
\* 件数 Step: CountCheck /\ JobEcWindow の構成（CountStep）では、件数 Step も動作として表す（件数 API を呼んで件数と
\* 自身の StepExecution の ID を Step の EC にコミット → afterStep と完了の記録 → Job EC の保存。それぞれの間で落ちうる）。
\* 件数 API は呼んだ時点の入力の件数（Len(src)）を返し、最後にコミットした件数を apiCount に持つ。ほかの構成では、
\* 件数 Step は最初の実行の初めにコミットと完了の記録まで済んでいるものとする（件数 API の件数は Input0 の長さ）。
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
    readCount,      \* コミット済みの取得件数の累計（真の値。sample05）
    written,        \* 取り込んだ（DB に書いた）行
    skipped,        \* Skip してエラーレコードファイルへ退避した行
    committedSkips, \* コミット済みの Skip 件数の累計（真の値。Skip 上限の判定に使う）
    execSkips,      \* 今回の実行の Skip 件数（今回の JobExecution の取込 Step の skipCount。飛ばされたら 0）
    lastKey,        \* コミット済みの最後の行のキー（行 ID。0 は無し。照合では KeyOf を通して比べる）
    memAnchor,      \* メモリ上のアンカー: [pos |-> 位置, key |-> 業務キー]（位置0は無し）
    savedAnchor,    \* コミットで Step の EC に保存したアンカー（形は memAnchor と同じ）
    status,         \* "running" | "failed" | "completed" | "countNG" | "countMissing" | "resumeNG"
    pc,             \* 次にすること: "count" 件数 API を呼んでコミット / "countDone" 件数 Step の afterStep と完了の記録 /
                    \*   "countJobEc" 件数 Step の Job EC の保存 / "import" 取込 Step /
                    \*   "importJobEc" 取込 Step の Job EC の保存 / "end" 後続の Step とジョブの終了 / "done"
    countDone,      \* 件数 Step の StepExecution が COMPLETED で保存されたか
    importDone,     \* 取込 Step の StepExecution が COMPLETED で保存されたか
    apiCount,       \* 最後にコミットした件数 API の件数（真の値。sample05）
    stepExecs,      \* 保存された StepExecution の列（添字が ID の順）: [name |-> "count" | "import", ec |-> Step の EC]
                    \*   Step の EC: [skip 累計, read 取得件数, api 件数 API の件数, wid 件数を書いた実行の ID]（{} が無し）
    memJobEc,       \* メモリ上の Job EC: [skip 累計, read 取得件数, api 件数 API の件数]（read・api は {} が無し）
    dbJobEc,        \* 保存された Job EC（リスタートはここから始まる）
    warned,         \* 警告終了（終了コード2）にしたか
    checked,        \* 件数の突き合わせを行ったか
    restarts,
    mutations

vars == <<src, invalid, pos, readCount, written, skipped, committedSkips, execSkips,
          lastKey, status, pc, countDone, importDone, apiCount, stepExecs, memJobEc, dbJobEc,
          warned, checked, restarts, mutations, memAnchor, savedAnchor>>

anchors == <<memAnchor, savedAnchor>>

\* 業務キーを持たない行。使う構成だけ cfg の <- で差し替える
KeylessRows == {}
\* TRUE: リスタートで、再開位置の行が業務キーを持てばアンカーをその行にする（Issue #161 の修正）。直す前は FALSE
RestoreAnchor == TRUE

\* 照合に使うキー。キー無しの行はすべて同じ値（0）にする
KeyOf(x) == IF x \in KeylessRows THEN 0 ELSE x
NoAnchor == [pos |-> 0, key |-> 0]
\* メモリ上のアンカーにする値。キー無しの行が無ければ使われないので、無しにする
Mem(a) == IF KeylessRows = {} THEN NoAnchor ELSE a

Range(s) == {s[i] : i \in 1..Len(s)}
Remove(s, i) == SubSeq(s, 1, i - 1) \o SubSeq(s, i + 1, Len(s))
InsertAfter(s, i, y) == SubSeq(s, 1, i) \o <<y>> \o SubSeq(s, i + 1, Len(s))

\* {} か {n} の値を読む（無ければ 0。突き合わせの Tasklet が取得件数の null を 0 とするのと同じ）
ValueOf(s) == IF s = {} THEN 0 ELSE CHOOSE n \in s : TRUE

\* 件数 Step を動作として表す構成
CountStep == CountCheck /\ JobEcWindow

\* 件数 Step が完了した直後の Job EC（件数 API の件数を写してある）
EcAfterCount == [skip |-> 0, read |-> {}, api |-> IF CountCheck THEN {Len(Input0)} ELSE {}]
EcEmpty == [skip |-> 0, read |-> {}, api |-> {}]

\* --- Step の EC（StepExecution ごと） ---
NoEc == [skip |-> {}, read |-> {}, api |-> {}, wid |-> {}]
\* 今動いている Step の StepExecution（Step を始める時に列の末尾に足す）
Cur == Len(stepExecs)
LastIndex(S) == CHOOSE i \in S : \A j \in S : j <= i
ExecsOf(name) == {i \in 1..Len(stepExecs) : stepExecs[i].name = name}
\* Step を始める時の StepExecution。前の実行があれば、最後の実行の EC の写しで始まる（SimpleStepHandler）
NewExec(name) ==
    [name |-> name, ec |-> IF ExecsOf(name) = {} THEN NoEc ELSE stepExecs[LastIndex(ExecsOf(name))].ec]
\* その Step 名の実行のうち、Step の EC にキー k を持つもの
WithKey(name, k) == {i \in ExecsOf(name) : stepExecs[i].ec[k] # {}}

\* 直した後の実装の選び方（ReadStepEc = TRUE で使う）
\* LoggingJobExecutionListener.cumulativeSkipCount: 累計のキーを持つ実行のうち ID が最大のものの値（無ければ 0）
SkipSel == IF WithKey("import", "skip") = {} THEN 0
           ELSE ValueOf(stepExecs[LastIndex(WithKey("import", "skip"))].ec.skip)
\* ApiUserCountCheckTasklet.readCount: 取得件数のキーを持つ取込 Step の実行のうち ID が最大のものの値（無ければ 0）
ReadSel == IF WithKey("import", "read") = {} THEN 0
           ELSE ValueOf(stepExecs[LastIndex(WithKey("import", "read"))].ec.read)
\* ApiUserCountCheckTasklet.apiUserCount: 件数のキーを持ち、件数を書いた実行の ID が無いか自身の ID と一致する
\* 件数 Step の実行のうち、ID が最大のものの値（writtenBySelf）
ApiCands == {i \in WithKey("count", "api") : stepExecs[i].ec.wid = {} \/ stepExecs[i].ec.wid = {i}}
ApiSel == ValueOf(stepExecs[LastIndex(ApiCands)].ec.api)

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
    /\ memAnchor = NoAnchor
    /\ savedAnchor = NoAnchor
    /\ status = "running"
    /\ pc = IF CountStep THEN "count" ELSE "import"
    /\ countDone = ~CountStep
    /\ importDone = FALSE
    /\ apiCount = IF CountStep THEN 0 ELSE Len(Input0)
    /\ stepExecs = IF CountStep THEN <<[name |-> "count", ec |-> NoEc]>>
                   ELSE IF CountCheck
                        THEN <<[name |-> "count", ec |-> [NoEc EXCEPT !.api = {Len(Input0)}, !.wid = {1}]],
                               [name |-> "import", ec |-> NoEc]>>
                        ELSE <<[name |-> "import", ec |-> NoEc]>>
    /\ memJobEc = IF CountStep THEN EcEmpty ELSE EcAfterCount
    /\ dbJobEc = IF CountStep THEN EcEmpty ELSE EcAfterCount
    /\ warned = FALSE
    /\ checked = FALSE
    /\ restarts = 0
    /\ mutations = 0

\* 件数 Step の Tasklet が件数 API を呼び、件数と自身の StepExecution の ID を Step の EC にコミットする
CallCountApi ==
    /\ status = "running"
    /\ pc = "count"
    /\ apiCount' = Len(src)
    /\ stepExecs' = [stepExecs EXCEPT ![Cur].ec.api = {Len(src)}, ![Cur].ec.wid = {Cur}]
    /\ pc' = "countDone"
    /\ UNCHANGED <<src, invalid, pos, readCount, written, skipped, committedSkips, execSkips, lastKey,
                   status, countDone, importDone, memJobEc, dbJobEc, warned, checked, restarts, mutations>>
    /\ UNCHANGED anchors

\* 件数 Step の afterStep（直す前は ExecutionContextPromotionListener が件数をメモリ上の Job EC へ写す）と、
\* StepExecution を COMPLETED で保存する
FinishCount ==
    /\ status = "running"
    /\ pc = "countDone"
    /\ countDone' = TRUE
    /\ memJobEc' = [memJobEc EXCEPT !.api = stepExecs[Cur].ec.api]
    /\ pc' = "countJobEc"
    /\ UNCHANGED <<src, invalid, pos, readCount, written, skipped, committedSkips, execSkips, lastKey,
                   status, importDone, apiCount, stepExecs, dbJobEc, warned, checked, restarts, mutations>>
    /\ UNCHANGED anchors

\* 次の位置の行 x を読んでコミットする時のアンカー。x が業務キーを持てばメモリ上のアンカーを x にして保存はしない。
\* キー無しならメモリ上のアンカーを変えず、それを保存する（read・update）
CommitAnchor(x) ==
    IF x \in KeylessRows
    THEN /\ savedAnchor' = memAnchor
         /\ UNCHANGED memAnchor
    ELSE /\ memAnchor' = Mem([pos |-> pos + 1, key |-> x])
         /\ savedAnchor' = NoAnchor

\* 次の1件を読んで1チャンクとしてコミットする（Skip 上限を超えたらロールバックして失敗）。
\* コミットで、取込 Step の EC に Skip の累計（CumulativeBusinessSkipPolicy.update）と取得件数
\* （CountingItemStreamReader）を保存する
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
                                 committedSkips, execSkips, lastKey, stepExecs, restarts, mutations>>
                  /\ UNCHANGED anchors
             ELSE /\ pos' = pos + 1
                  /\ readCount' = readCount + 1
                  /\ skipped' = skipped \cup {x}
                  /\ committedSkips' = committedSkips + 1
                  /\ execSkips' = execSkips + 1
                  /\ lastKey' = x
                  /\ CommitAnchor(x)
                  /\ stepExecs' = [stepExecs EXCEPT
                                      ![Cur].ec.skip = IF Cumulative THEN {committedSkips + 1} ELSE {},
                                      ![Cur].ec.read = IF CountCheck THEN {readCount + 1} ELSE {}]
                  /\ UNCHANGED <<src, invalid, written, status, restarts, mutations>>
         ELSE /\ pos' = pos + 1
              /\ readCount' = readCount + 1
              /\ written' = written \cup {x}
              /\ lastKey' = x
              /\ CommitAnchor(x)
              /\ stepExecs' = [stepExecs EXCEPT
                                  ![Cur].ec.skip = IF Cumulative THEN {committedSkips} ELSE {},
                                  ![Cur].ec.read = IF CountCheck THEN {readCount + 1} ELSE {}]
              /\ UNCHANGED <<src, invalid, skipped, committedSkips, execSkips,
                             status, restarts, mutations>>
    /\ UNCHANGED <<pc, countDone, importDone, apiCount, memJobEc, dbJobEc, warned, checked>>

\* 後続の Step（sample05 の件数突き合わせ）とジョブの終了処理。不一致は異常終了で、リスタートでは直らない。
\* ReadStepEc のとき（直した後）: 取得件数 ReadSel と件数 API の件数 ApiSel を比べ、件数 API の件数が無ければ異常終了
\* する。警告は今回の実行の Skip 件数と SkipSel から決める（どれも stepExecs から選ぶ。真の値は使わない）。
\* ~ReadStepEc のとき（直す前）: Job EC の値から判定する。件数 API の件数が無ければ突き合わせを飛ばし、取得件数が
\* 無ければ 0 件として比べる。警告は今回の実行の Skip 件数と Job EC の累計から決める
Outcome(ec) ==
    IF ReadStepEc
    THEN IF ~CountCheck THEN "completed"
         ELSE IF ApiCands = {} THEN "countMissing"
         ELSE IF ReadSel # ApiSel THEN "countNG" ELSE "completed"
    ELSE IF CountCheck /\ ec.api # {} /\ ValueOf(ec.read) # ValueOf(ec.api) THEN "countNG" ELSE "completed"
Warn(ec) == execSkips > 0 \/ (IF ReadStepEc THEN SkipSel > 0 ELSE ec.skip > 0)
Checked(ec) == CountCheck /\ (IF ReadStepEc THEN ApiCands # {} ELSE ec.api # {})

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
                   execSkips, lastKey, countDone, apiCount, stepExecs, restarts, mutations>>
    /\ UNCHANGED anchors

\* Step.execute が戻った後に、SimpleStepHandler が Job EC を保存する（件数 Step・取込 Step の後）。
\* 件数 Step の後は続けて取込 Step を始める（StepExecution を作って保存する）
SaveJobEC ==
    /\ status = "running"
    /\ pc \in {"countJobEc", "importJobEc"}
    /\ dbJobEc' = memJobEc
    /\ IF pc = "countJobEc"
       THEN /\ pc' = "import"
            /\ stepExecs' = Append(stepExecs, NewExec("import"))
       ELSE /\ pc' = "end"
            /\ UNCHANGED stepExecs
    /\ UNCHANGED <<src, invalid, pos, readCount, written, skipped, committedSkips, execSkips,
                   lastKey, status, countDone, importDone, apiCount, memJobEc, warned, checked,
                   restarts, mutations>>
    /\ UNCHANGED anchors

EndJob ==
    /\ status = "running"
    /\ pc = "end"
    /\ pc' = "done"
    /\ status' = Outcome(memJobEc)
    /\ warned' = Warn(memJobEc)
    /\ checked' = Checked(memJobEc)
    /\ UNCHANGED <<src, invalid, pos, readCount, written, skipped, committedSkips, execSkips,
                   lastKey, countDone, importDone, apiCount, stepExecs, memJobEc, dbJobEc,
                   restarts, mutations>>
    /\ UNCHANGED anchors

\* プロセスが落ちる・DB 障害などで失敗する（コミット済みの状態と保存済みの Job EC・StepExecution は残る。
\* メモリ上の Job EC は Restart で保存した値に戻す）
Crash ==
    /\ status = "running"
    /\ status' = "failed"
    /\ UNCHANGED <<src, invalid, pos, readCount, written, skipped, committedSkips,
                   execSkips, lastKey, pc, countDone, importDone, apiCount, stepExecs, memJobEc, dbJobEc,
                   warned, checked, restarts, mutations>>
    /\ UNCHANGED anchors

\* 同じパラメータでリスタート。Job EC は保存した値から始め、COMPLETED でない最初の Step から実行する。
\* 再実行する Step の StepExecution は、前回の実行の EC の写しで始まる（NewExec）。
\* 取込 Step をやり直すときは、保存した件数 pos だけ読み飛ばして続きから読む。
\* CheckKey のときは、読み飛ばした末尾（pos 件目）の行のキーと、保存したアンカーがあればその位置の行のキーを照合し、
\* 違えば異常終了する
KeyMismatch ==
    /\ CheckKey
    /\ pos > 0
    /\ \/ pos > Len(src)
       \/ KeyOf(src[pos]) # KeyOf(lastKey)
       \/ savedAnchor.pos > 0 /\ KeyOf(src[savedAnchor.pos]) # savedAnchor.key
\* 取込 Step をやり直す時のメモリ上のアンカー（open）
AnchorAtOpen ==
    IF RestoreAnchor /\ pos \in 1..Len(src) /\ src[pos] \notin KeylessRows
    THEN [pos |-> pos, key |-> src[pos]]
    ELSE savedAnchor
Restart ==
    /\ status = "failed"
    /\ restarts < MaxRestarts
    /\ IF ~countDone
       THEN /\ status' = "running"
            /\ pc' = "count"
            /\ stepExecs' = Append(stepExecs, NewExec("count"))
            /\ UNCHANGED memAnchor
       ELSE IF ~importDone
       THEN /\ status' = IF KeyMismatch THEN "resumeNG" ELSE "running"
            /\ pc' = "import"
            /\ stepExecs' = Append(stepExecs, NewExec("import"))
            /\ memAnchor' = Mem(AnchorAtOpen)
       ELSE /\ status' = "running"
            /\ pc' = "end"
            /\ UNCHANGED <<stepExecs, memAnchor>>
    /\ memJobEc' = dbJobEc
    /\ execSkips' = 0
    /\ restarts' = restarts + 1
    /\ UNCHANGED <<src, invalid, pos, readCount, written, skipped, committedSkips, lastKey,
                   countDone, importDone, apiCount, dbJobEc, warned, checked, mutations, savedAnchor>>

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
                   lastKey, status, pc, countDone, importDone, apiCount, stepExecs, memJobEc, dbJobEc,
                   warned, checked, restarts>>
    /\ UNCHANGED anchors

Next == CallCountApi \/ FinishCount \/ ReadNext \/ FinishImport \/ SaveJobEC \/ EndJob \/ Crash \/ Restart \/ Mutate

Spec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
\* 正常終了（終了コード 0 または 2）した時、Skip した件数は上限以内
SkipLimitHolds == status = "completed" => Cardinality(skipped) <= Limit

\* 正常終了した時、最初から最後まで入力にあった行は、取り込んだかエラーファイルに退避した。
\* キー無しの行（KeylessRows）は対象から除く。キー無しの行どうしは入れ替わっても照合で見分けられないため、
\* 業務キーを持つ行だけを対象にする（例: <<1,2,3,4,5>> の3と5がキー無しで、3件読んで止まり3と4が消えると、
\* 位置3に来た5が3と同じキーなので照合を通り、5を読まずに終わる）。KeylessRows が空の構成では全行が対象
NoLostSurvivor ==
    status = "completed" =>
        \A x \in (Range(src) \cap Range(Input0)) \ KeylessRows : x \in written \cup skipped
\* 照合キーを保存した行（再開位置の行）以外の不正な行をその場で直すだけ（行数・キーは変わらない）なら、キーの照合で止めない
\* （照合キーを保存した行そのものを直す変化は CheckKey の構成では表していない。FixableRows を参照）
NoFalseReject == status # "resumeNG"

\* 終了コード 0（警告でない正常終了）で終わった時、Skip してエラーレコードファイルへ退避した行が無い（Issue #138）
WarnIfSkipped == (status = "completed" /\ ~warned) => skipped = {}

\* 件数の突き合わせで異常終了するのは、取込 Step がコミットした取得件数の累計（真の値）と、最後にコミットした
\* 件数 API の件数（真の値）が本当に違う時だけ（Issue #139）
NoFalseCountNG == status = "countNG" => readCount # apiCount

\* 件数の突き合わせを使う構成で正常終了した時、件数の突き合わせを行っている（Issue #139）
CountCheckNotSkipped == (CountCheck /\ status = "completed") => checked

\* 件数 Step が完了した後、突き合わせで件数 API の件数が見つからずに異常終了することが無い（Issue #139）
CountFound == status # "countMissing"

\* 上の不変条件の逆向き。判定を甘くする誤り（件数が違うのに正常終了する・Skip が無いのに警告にする）を捕まえる
\* 件数の突き合わせを使う構成で正常終了した時、取得件数の累計と最後にコミットした件数 API の件数（どちらも真の値）が等しい
NoMissedCountNG == (CountCheck /\ status = "completed") => readCount = apiCount
\* 警告終了（終了コード2）にしたのは、Skip してエラーレコードファイルへ退避した行がある時だけ（Issue #138）
NoFalseWarn == warned => skipped # {}
=============================================================================
