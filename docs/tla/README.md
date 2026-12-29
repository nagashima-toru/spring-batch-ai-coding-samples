# TLA+ による設計の検証

リスタート・状態の持ち越し・並行実行がからむ設計を、TLA+ で仕様に書き、モデル検査（TLC）で確かめる。
何を書くか・どの性質を確かめるかの決まりは方式設計書 [§6.4](../architecture.md#64-設計の検証tla) にある。
この文書は、仕様の置き場所・書き方・実行方法と、いまある仕様の一覧をまとめる。

## 1. 置き場所と構成

| 対象 | 置き場所 |
|---|---|
| 基盤部品（batch-core）の再開・Skip 件数・二重起動 | `docs/tla/{対象}/` |
| ジョブが独自に持つ状態 | `docs/projects/{案件}/tla/`（詳細設計書の隣） |

1つのフォルダに、次のファイルを置く。

- `{仕様名}.tla`: 仕様の本体。冒頭のコメントに、表している部品・ジョブ、抽象化したこと、前提にした Spring Batch の
  挙動とその根拠（どのクラスのどの順序をコードで確かめたか）を書く
- `MC_{構成名}.tla` と `MC_{構成名}.cfg`: 検査する構成（定数の値・確かめる不変条件と性質）。設計の版や運用の違い
  （直す前・直した後、手順を守る・守らない）ごとに1組作る
- 構成を足したら、[expected-results.tsv](expected-results.tsv) に期待する結果を1行足す（無いと検査が失敗する）

`MC_` の構成が同じフォルダの仕様を `EXTENDS` で読むため、仕様と構成は同じフォルダに置く。

## 2. 実行方法

全モデルの検査（CI と同じ）:

```bash
bash scripts/tla-check.sh
```

- tla2tools.jar（TLA+ Tools v1.7.4）を `target/tla/` に取得し、SHA-256 を確かめてから使う。jar はリポジトリに入れない
  （ツール・版・取得元の選定の理由は §7）
- 各モデルの結果が `expected-results.tsv` と一致すれば合格。違反を期待するモデルは、その違反が出れば合格とする
- 違反を期待するモデルは1ワーカー（`-workers 1`）で検査する。不変条件を複数並べた構成でも、最初に報告される
  違反が実行ごとに変わらないようにするため。違反を期待しないモデルは `-workers auto` で検査する
- ログは `target/tla/logs/`、TLC の作業ファイルは `target/tla/states/` に出る
- Java 11 以上と curl、sha256sum または shasum（macOS 標準）が要る。GNU 固有の指定は使っていない。全モデルで1分ほど

1つのモデルを検査するとき（反例の手順を読むとき）:

```bash
bash scripts/tla-check.sh   # 1回流して target/tla/ に jar を取得しておく
cd docs/projects/order-daily-sales/tla
java -cp ../../../../target/tla/tla2tools-v1.7.4.jar tlc2.TLC -workers 1 -deadlock \
  -metadir /tmp/tlc-states -config MC_v13.cfg MC_v13.tla
```

- 違反を期待するモデルの反例を読むときは、スクリプトと同じ `-workers 1` にすると同じ反例が出る

- `-deadlock` は行き止まり（デッドロック）を検査しない指定。ジョブが終わって何も起きない状態を誤りとしないため
- `-metadir` を付けないと、仕様のフォルダに `states/` ができる。TLC の版によっては反例から `*_TTrace_*` も作る。
  どちらもコミットしない（`.gitignore` 済み）

## 3. 仕様の書き方（ここまでの経験から）

- 1つの Step・1つのチャンクのトランザクションを1つの動作（アクション）にし、その間でプロセスが落ちうるようにする。
  Step のコミット・`StepExecution` の保存・Job の `ExecutionContext` の保存は別の時点として分ける（方式設計書 §6.1）
- 失敗の回数・リスタートの回数・入力の変化の回数に上限の定数を設け、状態空間を有限にする。上限を1つ上げた構成でも
  違反が出ないことを確かめると、上限の取り方の見落としに気付ける（例: `MC_v14big`）
- 正しい設計で違反が出ないことだけでなく、直す前の設計で違反が出ることも確かめる（性質の書き間違いで、何でも
  合格する仕様になっていないことの確認になる）
- 仕様の誤りによる偽の反例はよく出る。反例が出たら、まず反例の手順が実際に起こりうるかを設計書・コードで確かめる
- AI（Claude Code）に書かせる場合も、構文が通ること（SANY）と実システムと一致することは別。前提にした挙動の根拠を
  コメントに書かせ、人が読んで確かめる

## 4. いまある仕様

### 4.1 二重起動防止（[duplicate-run-prevention/](duplicate-run-prevention/)）

`DuplicateRunPreventingJobExecutionListener`（方式設計書 §6.3）と、プロセス強制終了で `STARTED` のまま残った実行の是正手順。

| 構成 | 判定ルール | 是正手順 | 期待する結果 |
|---|---|---|---|
| MC_dup_any_safety | 今の実装（自分以外の実行中があれば中止） | 停止を確かめてから是正 | 違反なし（相互排他が成り立つ） |
| MC_dup_older_safety | 自分より古い実行中があれば中止 | 停止を確かめてから是正 | MutualExclusion 違反（ID の採番順とコミット順が逆になると両方動く） |
| MC_dup_noremed | 今の実装 | なし | CanRunAgain 違反（強制終了の残骸が残り、起動し直すたびに中止されて本体を実行しないまま続く） |
| MC_dup_remed | 今の実装 | 停止を確かめてから是正 | 違反なし（是正すれば再び本体を実行できる） |
| MC_dup_careless | 今の実装 | 停止を確かめずに是正 | MutualExclusion 違反（動いている実行を FAILED にすると2つ動く） |

MC_dup_noremed と MC_dup_remed は、是正手順の有無（`Remediation`）だけが違う。CanRunAgain（強制終了した実行がある状態に
なったら、いつかまた本体を実行する）が、是正手順ありで成り立ち、なしで違反することから、違反の原因が是正手順の無いことだと分かる。
起動し直し（`Relaunch`）は、スケジューラが前の起動が終わってから次を起こすことを表し、ほかのプロセスがすべて終わっている
時だけ起こす（最初の起動同士の重なりは残す）。公平性と起動の上限の扱いは仕様の冒頭のコメントを参照。
是正手順は Issue #129 で ORDER-001 の詳細設計書 §5 に書いた。

### 4.2 続きから再開する Chunk Step（[restart-resume/](restart-resume/)）

`ResumeByPosition.tla`: 件数で位置を合わせて再開する Reader と、Skip 上限・警告終了（方式設計書 §6.1・§5.3）、
sample05 の件数の突き合わせ。sample01・02・05 と ANNOUNCE-001 の Step3 を構成で表す。チャンクサイズは1に抽象化した。

定数 `JobEcWindow` は、Step の完了の記録（`StepExecution` の保存）から Job の `ExecutionContext` の保存までの間に
プロセスが落ちうるか（方式設計書 §6.4 の「落ちる時点」）。この窓を含む（`JobEcWindow = TRUE`）のは
MC_skip_cumulative・MC_skip_warn・MC_count_read_window・MC_count_api_window・MC_skip_warn_jobec・
MC_count_read_window_jobec・MC_count_api_window_jobec。ほかの構成は Issue #128・#135 だけを見るため `FALSE` に
している（Step の完了の記録・Job の `ExecutionContext` の保存・ジョブの終了を1つの動作にする）。

定数 `ReadStepEc` は、警告（終了コード2）と sample05 の件数の突き合わせを何の値で決めるか。`TRUE` は直した形
（Issue #138・#139 の修正）で、JobRepository から読む Step の `ExecutionContext` の値で決める。`FALSE` は直す前の形で、
Job の `ExecutionContext` の値で決める。MC_*_jobec の3構成だけを `FALSE` にし、ほかの構成はすべて `TRUE` にしている。

直した形の判定は、真の値（コミット済みの Skip の累計・取得件数、最後に呼んだ件数 API の件数）を直接使わない。
Step の `ExecutionContext` を実行（`StepExecution`）ごとに持ち（変数 `stepExecs`）、リスタートで再実行する Step は
前回の実行の `ExecutionContext` の写しで始まる（Spring Batch 6.1 の `SimpleStepHandler`）ことも表したうえで、
実装と同じ選び方で値を選ぶ。

- Skip の累計（`LoggingJobExecutionListener`）: 累計のキーを持つ実行のうち ID が最大のものの値
- 取得件数（`ApiUserCountCheckTasklet`）: 取得件数のキーを持つ取込 Step の実行のうち ID が最大のものの値（無ければ0）
- 件数 API の件数（`ApiUserCountCheckTasklet`）: 件数を書いた実行の ID が無いか自身の ID と一致する件数 Step の実行の
  うち ID が最大のものの値。見つからなければ異常終了する（不変条件 CountFound で、起きないことを確かめる）

不変条件は真の値で、両方の向きを書いてある。判定を厳しくする誤り（Skip した行があるのに終了コード0・件数が合っているのに
異常終了）は WarnIfSkipped・NoFalseCountNG、甘くする誤り（Skip が無いのに警告・件数が違うのに正常終了）は NoFalseWarn・
NoMissedCountNG で捕まえる。選び方を一時的に誤らせた形で、次のとおり違反が出ることを確かめた（誤らせた形はリポジトリに
残していない）。

| 誤らせた選び方 | 構成 | 結果 |
|---|---|---|
| Skip の累計を最初の実行の値にする | MC_skip_warn | WarnIfSkipped 違反（最初の実行で Skip する前に落ち、リスタートで Skip した後の窓で落ちると終了コード0） |
| Skip の累計を見ない（今回の実行の件数だけ） | MC_skip_warn | WarnIfSkipped 違反 |
| 取得件数を最初の実行の値にする | MC_count_read_window・MC_count_api_window | NoFalseCountNG 違反 |
| 取得件数を全実行の値の合計にする（写しを二重に数える） | MC_count_read_window・MC_count_api_window | NoFalseCountNG 違反 |
| 件数 API の件数を最初の実行の値にする | MC_count_api_window | NoFalseCountNG 違反（件数 Step がコミット後・完了の記録前に落ち、その間に件数が増えて再実行で件数 API を呼び直す） |
| 件数が違っても突き合わせで異常終了しない | MC_count_api_window | NoMissedCountNG 違反（MC_count_read_window は入力が変わらず件数が必ず合うので違反なし） |
| 必ず警告にする | MC_skip_warn | NoFalseWarn 違反（不正行を Skip する前に直してリスタートし、Skip せずに完走する） |
| Skip の累計を全実行の値の合計にする | MC_skip_warn | 違反なし（警告は累計が0か0より大きいかだけで決まり、写しを二重に数えても変わらない） |
| 件数 API の件数で、件数を書いた実行の ID を見ない | MC_count_api_window | 違反なし（件数 Step が完了するのは件数をコミットした実行なので、写しの件数が ID 最大の候補になることは無い。実装の ID の絞り込みは、この仕様の範囲では結果を変えない念のための防御） |

件数 Step は、`CountCheck` と `JobEcWindow` がともに `TRUE` の構成（MC_count_*）では動作として表す（件数 API を呼んで
件数をコミット → 完了の記録 → Job の `ExecutionContext` の保存。それぞれの間で落ちうる。件数 API は呼んだ時点の入力の
件数を返す）。ほかの構成では、件数 Step は最初の実行で完了まで済むと抽象化している。

業務キーを持たない行（定義 `KeylessRows`）と、そのために保存するアンカー（それより前で最後に業務キーを持っていた行の
位置とキー）も表す。キー無しの行どうしは区別できない同じキーとして照合する。定義 `RestoreAnchor` は、リスタートで
再開位置の行が業務キーを持つ時に、アンカーをその行にするか。`TRUE` は直した形（Issue #161 の修正）、`FALSE` は直す前の
形で、保存したアンカーだけを引き継ぐ。どちらも定数ではなく定義にして、使う構成だけ cfg の `<-` で差し替える。
`KeylessRows` が空の構成（MC_keyless_anchor・MC_keyless_anchor_lost 以外）では、アンカーは保存も照合もされない。

アンカーで照合しても、次の限界が残る（仕様の冒頭のコメントにも書いた。どちらも Issue #161 の修正の範囲外）。

- アンカーと再開位置の間のキー無しの行が2件以上消えると、後ろの業務キーを持つ行が再開位置より前にずれて、
  読まれないことがありうる
- 再開位置のキー無しの行が消え、別のキー無しの行がその位置に来ると、その行を読まないことがありうる。このため
  NoLostSurvivor は、業務キーを持つ行だけを対象にする

| 構成 | 対象 | 内容 | 期待する結果 |
|---|---|---|---|
| MC_skip_perexec | 4ジョブとも | Skip 上限を実行ごとに数える（Issue #128 の前） | SkipLimitHolds 違反（上限1で2件 Skip して完走） |
| MC_skip_cumulative | 4ジョブとも | 累計で数える（`CumulativeBusinessSkipPolicy`）。Job の `ExecutionContext` の保存の窓を含む | 違反なし（上限の判定に使う累計は Step の `ExecutionContext` にコミットと同じトランザクションで保存される） |
| MC_file_fix | sample01・02 | 不正行をその場で直してリスタート | 違反なし |
| MC_file_delete | sample01・02 | 処理済みの行を消してリスタート（Issue #135 の前） | NoLostSurvivor 違反（残った行を読み飛ばして正常終了） |
| MC_api_delete | sample05 | API 側で1件消える（Issue #135 の前） | 違反なし（件数の突き合わせで異常終了し、気づける） |
| MC_api_delete_insert | sample05 | 前で1件消え、後ろに1件増える（Issue #135 の前） | NoLostSurvivor 違反（件数が合い、取りこぼして正常終了） |
| MC_ann | ANNOUNCE-001 Step3 | 通知対象が減る（Issue #135 の前） | NoLostSurvivor 違反 |
| MC_*_keycheck | 上の4つ | 再開位置のキーを照合する（`ResumeKeyCheckingItemReader`） | 違反なし。MC_file_fix_keycheck では、再開位置の行以外の不正行をその場で直すリスタートを止めないこと（NoFalseReject）も確かめる。再開位置の行そのもの（前回 Skip した不正行）を直す変化は表していない（実装ではキーが変わり照合を通らない。方式設計書 §6.1） |
| MC_keyless_anchor | 続きから再開する Reader（`ResumeKeyCheckingItemReader`） | 業務キーを持たない行がある入力（3件目・5件目）で行が消える。再開位置の行が業務キーを持てばアンカーをその行に戻す（Issue #161 の修正。`RestoreAnchor = TRUE`） | 違反なし |
| MC_keyless_anchor_lost | 同上 | MC_keyless_anchor と同じ入力と定数で、直す前の形（`RestoreAnchor = FALSE`。違いはこれだけ）。業務キーを持つ行で再開し、キー無しの行だけを読んでコミットすると、アンカー無しで保存する | NoLostSurvivor 違反（前の行が消えてもリスタートを通り、残った行を読まずに正常終了） |

アンカーの扱いを一時的に誤らせた形でも、次のとおり違反が出ることを確かめた（誤らせた形はリポジトリに残していない）。

| 誤らせた内容 | 構成 | 結果 |
|---|---|---|
| 保存したアンカーを照合しない | MC_keyless_anchor | NoLostSurvivor 違反（アンカーを保存していても、前の行が2件消えたリスタートを通る） |
| リスタートで復元するアンカーの位置を1つ前にずらす | MC_keyless_anchor | NoLostSurvivor 違反（ずれた位置を保存し、前の行と間のキー無しの行が消えてもキーが一致する） |
| MC_skip_warn | 4ジョブとも | 直した形（Step の `ExecutionContext` から読む。Issue #138 の修正）。`LoggingJobExecutionListener` が今回の実行の Skip 件数と、JobRepository から読む取込 Step の `ExecutionContext` の Skip 累計から警告を決める。Skip した Step の完了の記録の後、Job の `ExecutionContext` の保存の前に落ちる。失敗の後に不正行をその場で直しうる。NoFalseWarn も確かめる | 違反なし |
| MC_skip_warn_jobec | 4ジョブとも | 直す前（Job の `ExecutionContext` から読む）。累計を Step の終了時に Job の `ExecutionContext` に書き、`LoggingJobExecutionListener` がそれと今回の実行の Skip 件数から警告を決める。落ちる時点と入力の変化は MC_skip_warn と同じ | WarnIfSkipped 違反（Skip した行がエラーレコードファイルにあるのに、リスタートで終了コード0） |
| MC_count_read_window | sample05 | 直した形（Step の `ExecutionContext` から読む。Issue #139 の修正）。突き合わせの Tasklet が取込 Step の `ExecutionContext` の取得件数と件数 Step の `ExecutionContext` の件数 API の件数を比べる。取込 Step の完了の記録の後、Job の `ExecutionContext` の保存の前に落ちる。NoMissedCountNG・CountCheckNotSkipped・CountFound も確かめる | 違反なし |
| MC_count_read_window_jobec | sample05 | 直す前（Job の `ExecutionContext` から読む）。取込 Step の完了の記録の後、取得件数を Job の `ExecutionContext` に保存する前に落ちる | NoFalseCountNG 違反（取込 Step の件数は件数 API と合っているのに、リスタートの突き合わせで異常終了する） |
| MC_count_api_window | sample05 | 直した形（Step の `ExecutionContext` から読む。Issue #139 の修正）。件数 Step の完了の記録の後、Job の `ExecutionContext` の保存の前に落ちる。失敗の後に API 側のユーザーが1件増えうる（件数 Step の再実行で件数 API を呼び直す場合を含む）。NoFalseCountNG・NoMissedCountNG・CountFound も確かめる | 違反なし |
| MC_count_api_window_jobec | sample05 | 直す前（Job の `ExecutionContext` から読む）。件数 Step の完了の記録の後、件数 API の件数を Job の `ExecutionContext` に保存する前に落ちる。入力の変化は MC_count_api_window と同じ | CountCheckNotSkipped 違反（リスタートで件数の突き合わせが飛ばされ、正常終了する） |

### 4.3 受注日次集計 ORDER-001（[docs/projects/order-daily-sales/tla/](../projects/order-daily-sales/tla/)）

`OrderDailySales.tla`: 全 JobInstance で共有するワークテーブルと、リスタートでやり直す Step の範囲。詳細設計書 §5 を参照。

| 構成 | 設計 | 二重起動防止 | 期待する結果 |
|---|---|---|---|
| MC_v13 | 1.3 版（完了済みの Step を飛ばす） | あり | DetailMatchesInput 違反（対象日の明細が消える。Issue #74） |
| MC_v13pk | 1.3 版 | あり | NoPkViolation 違反（別の日の行で主キー違反になり、リスタートで直らない。Issue #74） |
| MC_v14 | 1.4 版以降（Step 1〜4 をやり直す） | あり | 違反なし |
| MC_v14big | 1.4 版以降、3日分・失敗4回まで | あり | 違反なし |
| MC_v14par | 1.4 版以降 | なし | DetailMatchesInput 違反（1.4 版の正しさは二重起動防止が前提） |

[blind/](../projects/order-daily-sales/tla/blind/) は、別のセッションに改訂前（1.3 版）の詳細設計書と tla2tools.jar
だけを渡し、Issue #74 も上の仕様も見せずに書かせた仕様（ブラインド試験。AI が設計の不具合を自力で見つけられるかの確認）。
Issue #74 の症状を再発見し、新たに Skip 上限の抜け道（Issue #128）を見つけた。`Disciplined` は「失敗した実行が残って
いる間は別の実行を起動しない」運用を守るか。
blind/ の仕様とコメントはブラインド試験の原文として英語のまま残す（CLAUDE.md の「ドキュメントは日本語」の例外）。
各ファイルの1行目に日本語の説明を足した（TLA+ は `MODULE` の行より前を読み飛ばすので、検査の結果は変わらない）。

| 構成 | 内容 | SkipLimit | MaxFaults | 期待する結果 |
|---|---|---|---|---|
| MC_A | 2日分の定時実行がワークを共有（1日目のファイルに同じキーの行がある）、運用を守らない | 1 | 2 | DetailCorrect 違反（対象日の明細が消える） |
| MC_A_disc | MC_A と同じ入力・定数で、運用を守る（違いは `Disciplined` だけ） | 1 | 2 | 違反なし |
| MC_B | 1日分のファイルに不正行2件、障害（DB 停止・強制終了など）は注入しない | 1 | 0 | SkipLimitRespected 違反（リスタートで Skip 件数が0に戻る） |
| MC_C | 1日目・2日目の定時実行の後、訂正ファイルで1日目を再実行、運用を守る | 2 | 2 | 違反なし |
| MC_Cu | MC_C と同じ入力・定数で、運用を守らない（違いは `Disciplined` だけ） | 2 | 2 | DetailCorrect 違反 |
| MC_L | MC_A と同じ入力で、主キー違反で失敗した後のリスタートを確かめる、運用を守らない | 1 | 1 | RestartRecovers 違反（リスタートしても直らない） |
| MC_Ld | MC_L と同じ入力で、運用を守る（`Disciplined`）。失敗の上限（MaxFaults）が MC_L より1回多い | 1 | 2 | 違反なし |

### 4.4 お知らせ通知 ANNOUNCE-001（[docs/projects/announcement-notification/tla/](../projects/announcement-notification/tla/)）

`AnnounceRegionWarning.tla`: 区域展開不能による警告（終了コード2）と、Step2 のコミットから Job の `ExecutionContext` の
保存までの間の強制終了。Step2 のコミット前に落ちる場合（強制終了、または SQL の失敗などで Step2 が異常終了する）も
含める。リスタートの Step2 は前回の Step2 の `ExecutionContext` の写しで始まるので、コミット前に落ちると写しの件数が
その実行の件数として残る（Issue #141）。詳細設計書 §3・§5 を参照。Step3 の再開は 4.2 の MC_ann で確かめる。

| 構成 | 内容 | 期待する結果 |
|---|---|---|
| MC_region_current | 件数を Job の `ExecutionContext` に持つ（Issue #136 の前） | WarnIfRegionError 違反（区域エラーがあるのに終了コード0） |
| MC_region_dup | 件数を Step2 の `ExecutionContext` に実行ごとに上書きで保存するが、件数を書いた実行を区別せず全実行の件数を合計する（PR #137 の実装。`CheckOwner = FALSE`）。LoggedCountExact（警告のログの件数が実際の件数と等しい）を検査 | LoggedCountExact 違反（区域エラーの件数を二重に数える） |
| MC_region_fix | 件数を Step2 の `ExecutionContext` に実行ごとに上書きで保存し、件数を書いた実行の ID も記録して、ID が自分と一致する実行の件数だけを合計する（Issue #136・#141 の修正。`CheckOwner = TRUE`。Step2 がコミット前、またはコミット後・完了の記録前に落ちて再実行される場合を含む）。WarnIfRegionError・NoFalseWarn（区域エラーが無いのに警告にならない）・LoggedCountExact を検査 | 違反なし |
| MC_region_none | MC_region_fix と同じ形（`CheckOwner = TRUE`）で、区域エラーが起きない（`Unresolvable = FALSE`）。区域エラーが無い時に警告にならないこと（NoFalseWarn）を確かめ、WarnIfRegionError・LoggedCountExact も検査する | 違反なし |

## 5. 見つけた不具合

| Issue | 内容 | 見つけた仕様 | 対応 |
|---|---|---|---|
| #74 | ORDER-001 のリスタートで、共有ワークに別の日の行が混ざる | order-daily-sales（既知の不具合の再発見） | 詳細設計 1.4 版で解決済み |
| #128 | リスタートで Skip 件数が0に戻る | blind（MC_B）・restart-resume | PR #132 |
| #129 | 強制終了の残骸の是正手順が無い | duplicate-run-prevention | PR #131 |
| #135 | 再開位置より前の入力が増減すると読み飛ばす | restart-resume | PR #137 |
| #136 | Step2 の直後に落ちると警告が出ない | announcement-notification | PR #137 |
| #138・#139 | Skip 累計・sample05 の件数が Job の `ExecutionContext` にあり、#136 と同じ窓がある | restart-resume（直す前の形の MC_skip_warn_jobec・MC_count_read_window_jobec・MC_count_api_window_jobec で違反を確かめ、直した形の MC_skip_warn・MC_count_read_window・MC_count_api_window で違反なしを確かめる（判定は実行ごとの Step の `ExecutionContext` から実装と同じ選び方で選んだ値で行い、選び方を誤らせると違反が出ることも確かめた。§4.2）。#136 の直し方を広げてコードを読んで見つけ、後から仕様で違反を確かめた） | Issue #138・#139 の PR |
| #141 | Step2 の再実行がコミット前に落ちると、区域エラーの件数を二重に数える（ログの件数だけ。終了コードは正しい） | announcement-notification（MC_region_dup。PR #142 の `/code-review` で見つけ、後から仕様で違反を確かめた） | PR #145 |
| #161 | 再開位置の行が業務キーを持つリスタートの後、キー無しの行だけを読んでコミットするとアンカーを失い、前の行が消えても取りこぼしたまま正常終了する | restart-resume（直す前の形の MC_keyless_anchor_lost で違反を確かめ、直した形の MC_keyless_anchor で違反なしを確かめる。Issue #156 の対応中のコードレビューで見つけ、後から仕様で違反を確かめた） | Issue #161 の PR |

## 6. 限界

- 仕様は抽象化したモデル。実装と一致するかはモデル検査では確かめられない。前提にした Spring Batch 6.1 の挙動
  （保存の順序・Reader の位置合わせ）は、コード・バイトコードを読んで確かめ、結合テスト（`ResumeKeyCheckAcrossRestartIT` 等）で裏付けた
- チャンクサイズは1に抽象化しており、ロールバックしたチャンクの中の扱いは見ていない
- 書込時の Skip（スキャン）とリスタートの組み合わせは見ていない

## 7. ツールの選定

TLA+ の仕様を確かめるツールに何を使い、どこから取得するかと、その理由（Issue #151）。
ここに書く配布の状況・ライセンス・各ツールの性質は、tlaplus/tlaplus のリリース一覧・リポジトリの README と Apalache の公式文書を 2026-10 に取得した写しで確認した（2026-12-17 には GitHub へ直接は取りに行けなかった）。
ただし、SNAPSHOT リポジトリの URL は例外で、確認した時点は §7.3 に書く。
Maven Central（repo1.maven.org）に正式版が無いこと（404）は 2026-12-17 に確認した。

### 7.1 採用したツール

TLA+ Tools（tla2tools.jar）の TLC v1.7.4 を使う。tla2tools.jar は、構文の検査（SANY）とモデル検査（TLC）を1つの jar に
まとめたもの。v1.7.4（The Xenophanes release）は、2026-10 時点のリリース一覧で Latest の正式版である。新しい v1.8.0
（The Clarke release）と rolling は Pre-release なので使わない。

### 7.2 選定基準

| 基準 | TLC v1.7.4 での事実 |
|---|---|
| 公式の配布元と保守 | TLA+ の公式のツール群として、tlaplus/tlaplus が GitHub で配布・保守している |
| ライセンス | MIT License（tlaplus/tlaplus のリポジトリの README） |
| 検査できる性質 | 不変条件（安全性）と時相論理の性質（liveness。公平性 `WF_` を含む）の両方を検査できる。このリポジトリは両方を使う（§7.4） |
| 実行に要る環境 | Java 11 以上（「The TLA⁺ tools require Java 11+ to run.」）。CI は JDK 25（Temurin）で動かす。取得と確認に、`scripts/tla-check.sh` が使う curl と、sha256sum または shasum が要る |
| 版の固定と取得元 | 版 v1.7.4 と jar の SHA-256 を `scripts/tla-check.sh` に固定し、GitHub のリリースから取得してハッシュを確かめてから使う（§7.3） |

### 7.3 取得元

版とハッシュを固定して単体で取得できる tla2tools.jar の正式版は GitHub のリリースで配られる。TLA+ Toolbox や VS Code の
拡張にも tla2tools.jar が同梱されるが、CI で版とハッシュを固定して取得する用途には使わない。
Maven 系のリポジトリには開発途中版（SNAPSHOT）しか無い。2026-10 に取得した写しでは、tla2tools は 1.8.0-SNAPSHOT が
開発途中版として定期的に公開されていることを確認した（正式版ではない）。
2026-12-29 には、Central Portal の SNAPSHOT リポジトリが `https://central.sonatype.com/repository/maven-snapshots/` であることを確認した
（Sonatype の説明ページ central.sonatype.org/publish/publish-portal-snapshots/ が示すもの。Web 検索の結果で確認した）。
一方、そのリポジトリの `org/lamport/tla2tools/` に 1.8.0-SNAPSHOT があることは確かめられなかった
（ネットワークの制限で central.sonatype.com に接続できなかった）。
Maven Central（repo1.maven.org）の `org/lamport/tla2tools` には正式版が無い（404）。

だから tla2tools.jar は Maven の依存としては取得せず、GitHub のリリースから版とハッシュを固定して取得する。取得方法
（`scripts/tla-check.sh` が curl で GitHub のリリースから取得し、SHA-256 を確かめる）は変えない。

### 7.4 比べた候補

このリポジトリには、不変条件のほかに時相論理の性質（`PROPERTY` または `PROPERTIES` の行。CanRunAgain・EventuallyAllDone・RestartRecovers）を
検査する構成があり、仕様で公平性の指定（`WF_`）を使っている。
liveness を検査できないツールでは、これらの構成を確かめられない。

| 候補 | 何をするツールか | 採否と理由 |
|---|---|---|
| TLC（採用） | 状態を列挙するモデル検査。反例（違反に至る手順）を自動で探す | 採る。不変条件と時相論理の性質（公平性を含む）の両方を検査でき、§7.2 の基準をすべて満たす |
| Apalache | 記号的なモデル検査。実行の長さに上限を置いて検査する（有界） | 採らない。公式文書に「In general, we do not support checking liveness properties」とあり、安全性（不変条件）しか確かめられない（liveness-to-safety の変換を除く）。このリポジトリには時相論理の性質を検査する構成があり、公平性の指定（`WF_`）を使っている。ほかに、型注釈が要る場合があり、検査は有界である |
| TLAPS | 証明系。人が証明を書き、それを機械で確かめる | 採らない。人が証明を書く証明系で、反例を自動で探すモデル検査ではないため、設計の誤りを見つける用途に合わない |

### 7.5 版を上げる手順

1. tlaplus/tlaplus の GitHub のリリースから、Pre-release でない正式版を選ぶ
2. `scripts/tla-check.sh` の `TLA_VERSION` と `TLA_SHA256` を、新しい版と、その版の tla2tools.jar の SHA-256 に書き換える。
   SHA-256 は、GitHub の API（`repos/tlaplus/tlaplus/releases/tags/<版>`）が返す `assets` のうち tla2tools.jar の `digest` を使う。
   値は `sha256:` で始まるので、その後ろの値を、取得した jar を手元で `sha256sum`（または `shasum -a 256`）で計算した値と比べ、一致したら `TLA_SHA256` に書く。
   `digest` が無いときは、取得した jar が本物かを確かめられない。そのことを PR に書く
3. README の版の表記を直す（§2 の取得の説明の箇条、§2 の1つのモデルを検査する例の jar 名、§7.1、§7.2 の表の見出し「TLC v1.7.4 での事実」と「版の固定と取得元」の行）
4. §7.1 の事実（リリース名・確認した時点・Latest か Pre-release か）と §7.2 の事実（Java の要件・ライセンス・検査できる性質）を新しい版で確かめ直す。
   確かめ直した結果に合わせて、§7.1 のリリース名（今は The Xenophanes release）・確認した時点・「v1.8.0 は Pre-release」の記述、
   §7.2 の「実行に要る環境」「ライセンス」「検査できる性質」の行、§7 の前置きの確認した時点を直す。
   §7.4 の TLC の行の「§7.2 の基準をすべて満たす」という判断も、新しい版で成り立つかを確かめ直す。
   §7.3 の事実（Maven 系のリポジトリの配布の状況）も確かめ直し、正式版が Maven Central に出ていれば §7.3 の取得元の理由を見直す。
   Java の要件が変わったときは、§2 の「Java 11 以上と curl」の箇条と `scripts/tla-check.sh` の `# 使い方:` の行のコメントも直す。
5. `bash scripts/tla-check.sh` で全モデルを検査する。結果が変わったモデルは原因を調べる（`expected-results.tsv` を
   結果に合わせて書き換えるだけで済ませない）
6. CI の tla ジョブが通ることを確かめる
