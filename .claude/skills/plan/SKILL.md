---
name: plan
description: ゴールをタスクに分割して計画を作り、そのまま実行する。「計画を立てて」「タスクに分割して」「これをやりたい」「plan」と言われたら必ずこのスキルを使う。計画 ID とブランチを決め、planner サブエージェントで draft を作り、粒度の確認を通ったら計画票の status を approved にしてコミットし、続けて /run の手順を実行する（人の承認を待たない）。blocked になったタスクの解除（unblock）にも使う。「blocked を解除」「T-02 の blocked を戻して」と言われたらこのスキルを使い、人が `/plan unblock <計画ID> <id> [--fresh] [回答]` のコマンドを打つよう案内する。
argument-hint: [ゴール | unblock <計画ID> <id> [--fresh] [回答]]
---

ゴールを計画（`vault/plans/<計画ID>.md`）とタスク票（`vault/tasks/<計画ID>/T-01.md`）に分割し、粒度の確認を通ったら計画票の `status` を `approved` にし、続けて `/run` を実行する。blocked になったタスクは、人の `/plan unblock` の指示で `todo` に戻す。仕様は `docs/vault-spec.md`。

注意：このスキルは考える工程なので、強いモデル（opus）のセッションで実行する。

引数：`$ARGUMENTS`

## A. 計画を作る（引数がゴールの時）
1. 計画 ID を決める：`P-<TZ=Asia/Tokyo date '+%Y%m%d'>-<slug>`（採番は不要）。`slug` はゴールの内容から英小文字・ハイフン区切りで人が読める形を選ぶ（迷ったら人に確認してよい）
2. 現在のブランチがベースブランチ（環境変数 `HARNESS_BASE_BRANCH` の値。前後の空白を除いて空なら `main`）であることを確認する。確認は `git branch --show-current` の出力と、`echo "${HARNESS_BASE_BRANCH:-}"` の出力（前後の空白を除き、空なら `main`）を比べる。一致すればベースブランチ上とみなす。一致しない時は、下の確認の前に `git fetch origin <ベースブランチ>:<ベースブランチ>` を1回行う（fast-forward できる時だけローカルのベースブランチの ref を進める非破壊の操作。現在のブランチがベースブランチ自身の時は git がチェックアウト中のブランチへの fetch を拒否するので、一致した時は行わない）。この fetch は best-effort で、失敗しても（ネットワーク不可・リモートが無い・fast-forward できない等）止まらず、そのまま下の確認に進む。`git branch --show-current` の出力が空（detached HEAD）の時は、この fetch の後で `git rev-parse HEAD` の出力と `git rev-parse --verify <ベースブランチ>` の出力を比べ、同じなら `git checkout <ベースブランチ>` してベースブランチ上とみなす（`git checkout -f`・`git reset`・`git stash` は使わない非破壊の操作）。違う時、`git rev-parse --verify <ベースブランチ>` が失敗した時、`git checkout <ベースブランチ>` が失敗した時（未コミットの変更とぶつかる等）は、ブランチを切らず、下のどちらの条件も満たさない時と同じ案内を伝えて**止まる**。一致しなくても、`echo "${HARNESS_PUSH_BRANCH:-}"` の出力（前後の空白を除いた値。空なら未設定）が設定され、現在のブランチ（`git branch --show-current`）がその値で、`git rev-parse HEAD` の出力と `git rev-parse --verify <ベースブランチ>` の出力が同じ（ローカルのベースブランチの ref とだけ比べる。`origin/<ベース>` とは比べない）なら、ベース上とみなし、現在の HEAD から`work/<計画IDの英小文字>`を切る。どちらの条件も満たさず、下の切り直しもできなければ従来どおり、ブランチを切らず「ベースブランチ（`<値>`）に戻ってから `/plan` を実行してください」と伝えて**止まる**。`git rev-parse --verify <ベースブランチ>` が失敗した時（ローカルにベースブランチが無い）も止まる。環境変数に無く、実行環境の指示で push 先が決められている時（クラウドセッションなど）は、オーケストレーターがその値を `env HARNESS_PUSH_BRANCH=<指定ブランチ> …` でコマンドに渡す（開始条件の確認と `vcs_finish.sh` の両方。`env` で始めると許可リストの `Bash(env *)` で通る）。（既存の作業ブランチに別の計画を重ねる運用は入れない）
   - 切り直し：既存の条件（ベースブランチ上・detached HEAD・`HARNESS_PUSH_BRANCH` の条件）のどれも満たさない時に、既存の `git fetch origin <ベースブランチ>:<ベースブランチ>` の後で判定する。1つ目の計画の PR がマージされた後に、同じセッションで2つ目の `/plan` を始めるためである（Issue #206）。以下 `<push先>` は `HARNESS_PUSH_BRANCH` の値（前後の空白を除いたもの）。各 git コマンドは1回の Bash 呼び出しに1つずつ書く（`&&`・`;`・コマンド置換で組み合わせない）
   - (1) `HARNESS_PUSH_BRANCH` が設定され、現在のブランチ（`git branch --show-current`）が `work/` で始まるか `<push先>` である
   - (2) `git status --porcelain` の出力が空である（未コミットの変更・未追跡のファイルが無い。前の計画の作業を新しい計画に持ち込まないため）
   - (3) `HEAD` と、ローカルに `<push先>` のブランチがあれば（`git rev-parse --verify refs/heads/<push先>` が成功すれば）`<push先>` も、内容がベースブランチに取り込み済みである。判定は対象ごとに `git merge-tree --write-tree <ベースブランチ> <対象>` を実行し、終了コードが0で出力の1行目が `git rev-parse <ベースブランチ>^{tree}` の出力と同じなら取り込み済みとする。スカッシュマージでも取り込み済みなら同じになる（スカッシュマージの後は祖先の判定が偽になるので、この判定には祖先の判定を使わない）。終了コードが0でない時（衝突、git 2.38 より古く `--write-tree` が無い時を含む）は取り込まれていないとみなす
   - (4) `git ls-remote --heads origin <push先>` が終了コード0で、出力が空（リモートに push 先ブランチが無い）か、出力の1列目の sha について `git merge-base --is-ancestor <sha> <ベースブランチ>` が終了コード0である。ls-remote が失敗した時（ネットワーク不可など）は止まる。祖先の判定が0でない時（スカッシュマージの後でリモートの push 先ブランチが残っている時、ローカルにそのコミットが無い時を含む）は、「push 先ブランチ（`<push先>`）のリモートに、ベースブランチ（`<値>`）に取り込まれていないコミットがあります。スカッシュマージした後なら、リモートの push 先ブランチを削除してから `/plan` を実行してください」と伝えて**止まる**。切り直しても、次の `vcs_finish.sh` の push が non-fast-forward で失敗し、force はしないためである
   - (1)〜(3) のどれかを満たさない時は切り直さず、上の従来の案内（「ベースブランチ（`<値>`）に戻ってから `/plan` を実行してください」）で止まる
   - すべて満たせば `git checkout -B <push先> <ベースブランチ>` で push 先ブランチをベースブランチから切り直す。失敗した時は止まる。`git checkout -f`・`git reset`・`git stash`・`git branch -D` は使わない。前の `work/…` ブランチは消さない
   - 切り直した後は、現在のブランチが `<push先>` で `git rev-parse HEAD` がローカルのベースブランチと同じになるので、上の `HARNESS_PUSH_BRANCH` の条件でベース上とみなし、手順3へ進む
3. `git checkout -b work/<計画IDの英小文字>` でブランチを作る
4. Agent ツールで `planner` サブエージェントを呼ぶ。prompt にはゴールと、手順1で決めた計画 ID、関係するファイルのパスがあればそれを渡す。planner はこの計画 ID をそのまま使ってファイルを書く。この Agent ツール呼び出しは `run_in_background: false` を指定し、同期的に完了を待つこと（手順5以降で生成物を読んで判定するため、結果に依存する）
   - それでも Agent ツールの結果が起動通知（バックグラウンド起動）だった時は、ターンを終えて完了通知を待ち、完了通知が来るまで手順5以降に進まない。起動通知かどうかは、結果に「Async agent launched」「バックグラウンド」など起動を表す文言があり、planner の完了の報告（計画 ID・タスク一覧）が無いことで見分ける（文言の完全一致には頼らない）
   - 起動通知に含まれる出力ファイル（transcript）の最終更新時刻を `stat` などで見て、10分進まなければハングとみなし、出力ファイルの更新が止まった planner を TaskStop で止める。止めた後は planner を自動で呼び直さず、計画票は draft のまま、ハングしたことを人に報告して止まる（人が `/plan` をやり直すか指示する）。出力ファイルのパスが分からない時はハングを判定せず、人に状況を報告して待つ
5. 生成された `vault/plans/<計画ID>.md` と各タスク票を読み、粒度基準（受け入れ基準3〜7行、成果物1つ、依存に循環なし）を満たしているか確認する。あわせて、計画の中で新しく作るファイルのパス（例：`scripts/<name>.sh`）へのバッククォート参照が、smoke の `(ref-1)` の対象文書（`scripts/smoke.sh` の `refcheck` が見る文書）を成果物に持つタスクのうち、そのファイルを作るタスクより前のタスク（`after` でそのタスクに依存させていないタスク）に入っていないかも確認する（入っていると `(ref-1)` が NG になる）。さらに、コードを変更するタスクがある計画では最後に計画単位のレビュータスクがあり全タスクを `after` に持つか、無い計画にはそれが無いかを確かめる（判定の正本は `.claude/agents/planner.md` の「計画単位のレビュータスク」節）。満たしていなければ planner に修正を依頼する
6. 人に提示する：計画 ID、タスクの一覧（ID / title / after / 受け入れ基準の要約）
7. 計画票に「## 人への質問」があれば、質問を提示して**止まる**（`status` は draft のまま）。人が会話で答えたら、回答を計画票とタスク票の「決定済み」に反映し（大きな直しは planner を呼び直す）、手順5からやり直す。回答を反映したら、見出しを「## 人への質問（回答済み）」にして各質問の後ろに回答を書く。質問が残っている間は手順8へ進まない（全部解消するまで止まる）。質問が無ければ止まらずに手順8へ進む（人の回答で確定。計画票の「人への質問」3）
8. `vault/plans/<計画ID>.md` の frontmatter `status` を `draft` から `approved` にする（Edit）
9. `TZ=Asia/Tokyo date '+%Y-%m-%d %H:%M'` で日時を取り、`vault/log/` が無ければ先に `mkdir -p vault/log` で作り、`vault/log/<計画ID>.md` に次の1行を追記する（ファイルが無ければ作る。`>>` はファイルを作るがディレクトリは作らないため。Issue #205）：`- <日時> - draft→approved /plan による自動承認`
10. `git add vault/plans/<計画ID>.md vault/tasks/<計画ID>/ vault/log/<計画ID>.md` でファイルを名前で指定して stage し、`git commit`（メッセージ例：`<計画ID>: 計画を作り自動承認する`）する。work ブランチ上で行う。`git add .` や `git add -A` は使わない。stage とコミットは別々の Bash 呼び出しにし、コミットメッセージにコマンド置換を使わない
11. 続けて `/run`（`.claude/skills/run/SKILL.md`）の手順1から実行する。セッションのモデルは変えない（creator・verifier はサブエージェントで、それぞれの定義のモデルで動く）

## B. blocked を解除する（引数が `unblock <計画ID> <id> [--fresh] [回答]` のコマンドの時）
`--fresh` は `<id>` の直後にだけ書ける。回答の中の `--fresh` の文字列は回答の一部として扱う。`--fresh` が無い既定は worktree の引き継ぎ：unblock では worktree に触れず、再着手の時に `/run` が `scripts/transition.py` の `--resume-worktree` で log のその id の最後の記録行の worktree を引き継ぐ（残っていなければ `/run` が新しい worktree で作り直す）。`--fresh` の時は、unblock の中で前回の worktree を破棄するので、再着手は新しい worktree で始まる。

unblock では verdict（`vault/verdicts/<計画ID>/<id>.json`）に触れない（消すことも書き換えることもしない）。再着手の todo→doing で `scripts/transition.py` が前回の verdict を削除するので、`--fresh` の有無に関係なく、前回の PASS で done にはできない。

1. 解除の指示が `/plan unblock <計画ID> <id> [--fresh] [回答]` のコマンドで来たことを確認する。人が自然文で解除を伝えた場合（引数が `unblock <計画ID> <id>` の形でない場合）は解除せず、「`/plan unblock <計画ID> <id> [--fresh] [回答]` を打ってください」と案内して**止まる**
2. `vault/plans/<計画ID>.md` のタスク表で、`<id>` の行の status が `blocked` であることを確認する。`blocked` でなければ解除せず状況を伝えて止まる
3. 回答が成果物の追加（宣言されていないファイルを変えてよい）や受け入れ基準の変更を含む時は、タスク票の「成果物」「受け入れ基準」を Edit で直さず、次のコマンドで直す（タスク票と log をコミットするので、手順4の「決定済み」への追記より前に行う）：
   `python3 scripts/amend_task.py <計画ID> <id> [--add-deliverable <パス>]... [--replace-criterion <番号> <文>]...`
   受け入れ基準と食い違う回答は、「決定済み」に読み替えの注記を書いて済ませず、`--replace-criterion` で基準そのものを差し替える（verifier は基準を判定するので、注記と基準が食い違うと判定不能になる）。基準の行の追加・削除が要る時（行数が変わる時）や、成果物の主を変えるほどの書き換えの時は、amend_task.py では行わず、人にその旨を伝えて**止まる**
4. 回答があれば、タスク票 `vault/tasks/<計画ID>/<id>.md` の「決定済み」に回答を追記する。回答が無い時は何も追記しない（ハングやマージコンフリクトなど、答える質問が無い blocked）
5. 回答が、解除する `<id>` 以外のタスクにも効く時は、回答文に書かれたタスク ID に頼らず追記先を探す。blocked の question と回答が関わる受け入れ基準の行（または「決定済み」の前提の行）から、タスク ID を含まない特徴的な部分文字列を選び、次のコマンドで同じ文字列を持つタスク票を探す：
   `grep -l -F -e '<文字列>' vault/tasks/<計画ID>/`
   見つかった票のうち、計画票のタスク表で todo の票だけに、同じ回答を「決定済み」に追記する。成果物の追加・基準の差し替えが要るものは、手順3と同じく amend_task.py で直す（基準の番号はその票で数え直す）。追記した票は手順9の git add に名前を指定して含める。todo 以外の票には追記しない（done の票はフックが書き込みを拒否する。doing・review・blocked の票はそれぞれの流れで扱う）
6. `--fresh` の時だけ、status を todo に戻す前に、`vault/log/<計画ID>.md` のその id の最後の記録行のパスとブランチ名を取り、そのパスが `git worktree list` にあれば `bash scripts/discard_worktree.sh <パス> <ブランチ名>` で破棄する（記録行が無い・パスが無い時は何もしない）。`--fresh` が無い時は何もしない
7. 計画票の `<id>` の行の status を `todo`、attempt を `0`、question を空にする
8. `TZ=Asia/Tokyo date '+%Y-%m-%d %H:%M'` で日時を取り、`vault/log/` が無ければ先に `mkdir -p vault/log` で作り、`vault/log/<計画ID>.md` に次の1行を追記する：`- <日時> <id> blocked→todo 人の指示: /plan unblock <計画ID> <id>`。`--fresh` の時は末尾を `/plan unblock <計画ID> <id> --fresh` にする
9. `git add vault/plans/<計画ID>.md vault/tasks/<計画ID>/<id>.md vault/log/<計画ID>.md` でファイルを名前で指定して stage し、`git commit`（メッセージ例：`<計画ID>: <id> の blocked を解除する`）する。回答が無く、タスク票を変えなかった時は、タスク票を add に含めない。work ブランチ上で行う。`git add .` や `git add -A` は使わない
10. 解除したことを報告し、worktree を引き継ぐか作り直すか（`--fresh` の有無）も伝え、「`/run` で再開できます」と伝える

1回のコマンドで解除するのは1行だけ。複数行を解除する時は、人がコマンドを行の数だけ打つ。

## 注意
- 計画の修正指示を受けたら planner を再度呼ぶか自分で計画票・タスク票を直し、再提示する
- 同じブランチに複数の計画を重ねない（1ブランチ1計画。`plan_guard.py` が approved 2件以上を検出する）
- 既存の done と重複するタスクを作らない
