#!/usr/bin/env python3
"""計画票のタスク表の状態遷移を1コマンドで行う（D-012 フェーズ2・フェーズ4）。

使い方:
    python3 scripts/transition.py <計画ID> <id>[,<id>...] <遷移先>
        [--question <文> | --question-file <パス>] [--note <補足>] [--no-model]
        [--worktree <パス> --branch <ブランチ> --plan-head <sha>]
    python3 scripts/transition.py <計画ID> <id> doing --resume-worktree [--note <補足>]
    python3 scripts/transition.py <計画ID> <id>[,<id>...] doing|review --no-model --keep-attempt --note <補足>

やること（すべての id の検査を先に済ませ、通った時だけ行う）:
  0. todo→doing（--resume-worktree を含む）では、検査を通った後に、その id の古い verdict
     （vault/verdicts/<計画ID>/<id>.json。unblock 前の blocked の時のもの）をメイン側から除去する。
     追跡済みなら git rm して、状態のコミットの前に別のコミット（`古い verdict を除去`）にする。
  1. 計画票 vault/plans/<計画ID>.md のタスク表の status・attempt・question を書き換える
  2. vault/log/<計画ID>.md に `- <日時> <id> <旧>→<新> attempt=<n>[ <補足>]` を id の順に追記する
     （日時は UTC+9 固定のスクリプトの実時刻）
  3. 計画票と log だけを `git commit` する（ほかに staged な変更があっても混ぜない）

遷移表は todo→doing・doing→doing・doing→review・doing→blocked・review→done・
review→doing・review→blocked の7つだけ。承認と blocked の解除は扱わない。
（例外：--keep-attempt の doing→doing・review→review は attempt を変えずに log に1行足すだけ。）
review→done は、各 id に正しい PASS の verdict があり（_hooklib.done_rows_without_pass）
attempt が一致する時だけ行い、verdict もコミットに含める。
doing→review・doing→blocked の行に creator=<model>、review→done・review→doing・
review→blocked の行に verifier=<model> を付ける（対象リポジトリの .claude/agents/<name>.md の
frontmatter の model。無ければ付けない）。`--no-model` で付けない。
creator= の値は環境変数 HARNESS_CREATOR_MODEL（空白を除いて空でなければ）を優先し、無ければ
creator.md の frontmatter の model。値の検査はしない。verifier= は環境変数を見ない。

--worktree（フェーズ4。遷移先 review・done・doing・blocked。id は1つ）:
  creator が作業した worktree を渡すと、review の前の処理を1コマンドで行う。
  --worktree と --branch は両方そろえ、review では --plan-head も必須。--note は下で決まる
  自動の補足の後ろに付く。
  検査（どれかに当たれば何も変えず終了コード1）: フェーズ2の検査、worktree とブランチの検証
  （ブランチ名が worktree-agent- で始まる・git worktree list にそのパスがありブランチが
  一致する。scripts/discard_worktree.sh と同じ条件）、--plan-head が40桁の sha に解決できる。
  1. worktree の未コミット分があれば git add -A して
     `<計画ID>/<id>: creator 成果物をオーケストレーターが収集` でコミットする
  2. plan_head..branch の新規コミットが無ければ doing→blocked にして worktree を残す（終了コード4）
  3. scripts/diff_gate.py の check で宣言外の変更を調べる（GateError は終了コード1）
  4. 違反なし: log に `<id> worktree path=<realpath> branch=<ブランチ> plan_head=<sha>` の
     記録行と doing→review の行を書いてコミットする（終了コード0）
  5. 違反あり: attempt+1 が HARNESS_MAX_ATTEMPTS 以内なら、タスク票の「進捗」に差し戻しの
     1行を足し、doing→doing（attempt+1）にして worktree とブランチを破棄する（終了コード3）。
     超えるなら doing→blocked にして worktree を残す（終了コード4）

--worktree の doing（review→doing。FAIL の再試行。id は1つ。--worktree と --branch。
  --plan-head は使わない）:
  今の status が review で、verdict が JSON として読め task・attempt が一致し result が FAIL
  （大文字小文字を区別しない）の時だけ行う（それ以外・doing に付けた場合は終了コード1）。
  reasons は verdict の reasons（空なら「verdict の reasons が空」）。log の補足は
  clean_text(reasons[0]) の先頭80文字。
  - attempt+1 が HARNESS_MAX_ATTEMPTS 以内: review→doing（attempt+1）の計画票と log を
    コミットし（verdict は含めない）、worktree とブランチを破棄する（終了コード3）
  - 超える: review→blocked（attempt はそのまま）にし、question は reasons を `／` でつないだ
    ものを clean_text して先頭200文字。worktree は残す（終了コード4）

--worktree の blocked（doing→blocked。creator の blocked の報告。--plan-head 必須。
  --question／--question-file も必須）:
  今の status が doing の時だけ行う（review に付けたら終了コード1）。worktree の中身には
  触れない（収集・新規コミットの判定・差分ゲートはしない）。log に再開情報の記録行と
  doing→blocked の行をこの順に書いてコミットし、worktree は残す（終了コード4）。

--worktree の done（review→done。--plan-head 必須。worktree の未コミット・未追跡分は
  マージに入れない＝収集しない）:
  検査（どれかに当たれば何も変えず終了コード1）: フェーズ2の検査と PASS の verdict の検査、
  worktree とブランチの検証、--plan-head の40桁への解決。通った後:
  1. plan_head..branch の新規コミットが無ければ review→blocked（終了コード4）
  2. diff_gate の check で宣言外の変更を調べる（GateError は終了コード1）。違反があれば
     review→blocked（終了コード4。タスク票の「進捗」には書かない）
  2.5 再検証の判定: メインの作業ツリーで `git rev-list --count --merges --first-parent
     <plan-head>..HEAD` が1以上（別のタスクが先に done になりマージ済み）なら、マージせず計画
     ブランチの HEAD H を worktree に取り込む（H が既に祖先なら取り込まない。失敗したら
     衝突ファイルを取り merge --abort して review→blocked、終了コード4）。成功したら log に
     記録行（plan_head=H）と review→review の行を書いて log だけをコミットし、verdict を消し、
     標準出力に `plan_head=<H>` を出して終了コード6（状態は review のまま）。run は verifier を
     呼び直し、`--plan-head <H>` で done を呼び直す
  3. メインの作業ツリーで `git merge --no-ff <branch> -m "<計画ID>/<id>: マージ"` を行う
  4. 成功したらフェーズ2と同じ review→done（計画票・log・verdict をコミット）をして、
     `git worktree remove --force` と `git branch -d` で後始末する（終了コード0。後始末の
     失敗は警告だけで0のまま。状態のコミットに失敗したらマージ済みと断って終了コード1）
  5. マージに失敗したら衝突ファイルを取ってから merge --abort で中止し、review→blocked にして
     worktree とブランチを残す（終了コード4）

--resume-worktree（todo→doing。unblock した id の再着手。id は1つ、遷移先は doing だけ。
  --worktree／--branch／--plan-head／--question／--question-file とは併用できない＝終了コード2）:
  blocked の時に残した worktree を破棄せず引き継ぐ。前提の検査は通常の todo→doing と同じ
  （その行が todo でなければ終了コード1）。引き継ぐ worktree は log のその id の最後の
  `worktree path=… branch=… plan_head=…` の記録行から取る。
  0. worktree の検証に通った後、収集の前に worktree 側の古い verdict も除去する（追跡済みなら
     git rm。worktree 側ではコミットせず、次の収集コミットが記録する）。メイン側の除去は取り込みより前
  1. worktree の未コミット分があれば `<計画ID>/<id>: creator 成果物をオーケストレーターが収集` でコミットする
  2. 計画ブランチの今の HEAD を H とし、H が worktree のブランチの祖先でなければ worktree の中で
     `git merge --no-ff H` を行う（衝突・失敗したら merge --abort して終了コード5）
  3. 計画票の行を doing・attempt=1 にし、log に `todo→doing attempt=1 worktree を引き継ぎ`
     （モデルは付けない）を追記して、計画票と log だけをコミットする
  成功（終了コード0）の標準出力の `plan_head=<H>` を、run はその id の review・blocked・done の
  `--plan-head` に使う（diff_gate は base と branch の2点比較なので、base は worktree に取り込み済みの H）。
  引き継げない時（記録行が無い・worktree の検証に通らない・マージの衝突）は、古い verdict の除去のほかは何も変えず終了コード5で、
  標準出力に `<計画ID>/<id>: 引き継げない（<理由>）` を出す。run はその id を通常の todo→doing に回す。
  状態のコミットに失敗したら計画票・log を戻して終了コード1（worktree 側のマージは取り消さない）。

--keep-attempt（doing→doing・review→review。attempt を変えず log に1行足すだけ。遷移先は
  doing か review。今の status が遷移先と同じ時だけ行い、違えば終了コード1。--worktree／
  --branch／--plan-head／--resume-worktree／--question／--question-file とは併用できない＝
  終了コード2）: レート制限での停止・再開や、verifier のエラーによる再試行の回数を log に残すのに使う。
  モデル（creator=・verifier=）は付けない。

終了コード:
    0  review／done にした
    1  前提を満たさず何も変えていない（理由は標準エラーに `[transition] ` で出す）
    2  引数の誤り
    3  差し戻した（doing→doing／review→doing。creator を呼び直す）
    4  blocked にした
    5  --resume-worktree で worktree を引き継げなかった（古い verdict の除去のほかは何も変えていない）
    6  再検証のため計画ブランチを worktree に取り込んだ（verifier を呼び直す）
"""
import sys

sys.dont_write_bytecode = True

import argparse
import datetime
import json
import os
import re
import subprocess

sys.path.insert(
    0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".claude", "hooks")
)
try:
    import _hooklib
except Exception as exc:  # noqa: BLE001
    sys.stderr.write("[transition] _hooklib を import できません: %s\n" % exc)
    sys.exit(1)

TRANSITIONS = (
    ("todo", "doing"),
    ("doing", "doing"),
    ("doing", "review"),
    ("doing", "blocked"),
    ("review", "done"),
    ("review", "doing"),
    ("review", "blocked"),
)
ATTEMPT_PLUS = (("doing", "doing"), ("review", "doing"))
BRANCH_PREFIX = "worktree-agent-"


# モデルを記録する遷移 -> 行のキー名（agents のファイル名と同じ）
MODEL_AGENT = {
    ("doing", "review"): "creator",
    ("doing", "blocked"): "creator",
    ("review", "done"): "verifier",
    ("review", "doing"): "verifier",
    ("review", "blocked"): "verifier",
}


def agent_model(root, name):
    """対象リポジトリの .claude/agents/<name>.md の frontmatter の model。取れなければ None。"""
    try:
        with open(os.path.join(root, ".claude", "agents", name + ".md"), encoding="utf-8") as f:
            return _hooklib.frontmatter_value(f.read(), "model")
    except (OSError, UnicodeDecodeError):
        return None


def creator_model(root):
    """creator のモデル。環境変数 HARNESS_CREATOR_MODEL（空白を除いて空でなければ）を優先し、無ければ frontmatter の model。"""
    env = os.environ.get("HARNESS_CREATOR_MODEL", "").strip()
    if env:
        return env
    return agent_model(root, "creator")


def transition_model(root, name):
    return creator_model(root) if name == "creator" else agent_model(root, name)


class Refuse(Exception):
    """前提を満たさない（終了コード1）。"""


def fail(msg):
    sys.stderr.write("[transition] %s\n" % msg)
    sys.exit(1)


def clean_text(s):
    s = s.replace("|", "／")
    s = re.sub(r"\r\n|\r|\n", " ", s)
    return s.strip()


def max_attempts():
    try:
        return int(os.environ.get("HARNESS_MAX_ATTEMPTS", "3"))
    except ValueError:
        return 3


def run_git(root, *args):
    return subprocess.run(
        ["git", "-C", root] + list(args),
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        universal_newlines=True,
    )


def parse_args(argv):
    p = argparse.ArgumentParser(prog="transition.py", description="計画票のタスク表の状態遷移")
    p.add_argument("plan_id")
    p.add_argument("ids")
    p.add_argument("target")
    g = p.add_mutually_exclusive_group()
    g.add_argument("--question")
    g.add_argument("--question-file")
    p.add_argument("--note", default=None)
    p.add_argument("--no-model", action="store_true")
    p.add_argument("--worktree", default=None)
    p.add_argument("--branch", default=None)
    p.add_argument("--plan-head", dest="plan_head", default=None)
    p.add_argument("--resume-worktree", dest="resume_worktree", action="store_true")
    p.add_argument("--keep-attempt", dest="keep_attempt", action="store_true")
    args = p.parse_args(argv)

    if args.keep_attempt:
        if args.target not in ("doing", "review"):
            p.error("--keep-attempt は遷移先 doing・review にだけ対応しています")
        if (
            args.worktree is not None
            or args.branch is not None
            or args.plan_head is not None
            or args.resume_worktree
            or args.question is not None
            or args.question_file is not None
        ):
            p.error("--keep-attempt は --worktree／--branch／--plan-head／--resume-worktree／--question／--question-file と併用できません")

    ids = [x.strip() for x in args.ids.split(",")]
    if any(x == "" for x in ids) or len(set(ids)) != len(ids):
        p.error("id の指定が不正です（空の要素または重複）: %s" % args.ids)
    args.id_list = ids

    if args.resume_worktree:
        if (
            args.worktree is not None
            or args.branch is not None
            or args.plan_head is not None
            or args.question is not None
            or args.question_file is not None
        ):
            p.error("--resume-worktree は --worktree／--branch／--plan-head／--question／--question-file と併用できません")
        if len(ids) != 1:
            p.error("--resume-worktree を使う時の id は1つだけです")
        if args.target != "doing":
            p.error("--resume-worktree は遷移先 doing にだけ対応しています")

    if args.worktree is None:
        if args.branch is not None or args.plan_head is not None:
            p.error("--branch／--plan-head は --worktree と一緒に指定します")
    else:
        if args.branch is None:
            p.error("--worktree には --branch も指定します")
        if len(ids) != 1:
            p.error("--worktree を使う時の id は1つだけです")
        if args.target not in ("review", "done", "doing", "blocked"):
            p.error(
                "--worktree は遷移先 review・done・doing・blocked にだけ対応しています（%s は対応していません）"
                % args.target
            )
        if args.target != "doing" and args.plan_head is None:
            p.error("%s で --worktree を使う時は --plan-head が必要です" % args.target)

    question = None
    if args.question is not None or args.question_file is not None:
        if args.target != "blocked":
            p.error("--question／--question-file は遷移先が blocked の時だけ指定できます")
        if args.question is not None:
            question = args.question
        else:
            try:
                with open(args.question_file, encoding="utf-8") as f:
                    question = f.read()
            except (OSError, UnicodeDecodeError) as exc:
                p.error("--question-file を読めません: %s" % exc)
    args.question_text = clean_text(question) if question is not None else ""
    args.note_text = clean_text(args.note) if args.note is not None else ""
    return args


def find_row_indexes(lines):
    """タスク表の中の行の位置を {id: 行番号} で返す（raw_rows と同じ規則）。"""
    found = {}
    in_table = False
    for i, line in enumerate(lines):
        if line.startswith("## "):
            in_table = line.strip().startswith("## タスク表")
            continue
        stripped = line.strip()
        if not in_table or not stripped.startswith("|"):
            continue
        cells = [c.strip() for c in stripped.strip("|").split("|")]
        if not cells or cells[0] == "id" or re.fullmatch(r"-*", cells[0]):
            continue
        found.setdefault(cells[0], i)
    return found


def read_bytes(path):
    with open(path, "rb") as f:
        return f.read()


# ---- 共通部品（フェーズ2の書き換え・コミットと、フェーズ4の worktree 用） ----


def now_jst():
    return datetime.datetime.now(datetime.timezone(datetime.timedelta(hours=9))).strftime(
        "%Y-%m-%d %H:%M"
    )


def rewrite_rows(plan_lines, positions, plans, question_text):
    """plans: (id, old, new, attempt)。計画票の行を書き換えた全文（bytes）を返す。"""
    new_lines = list(plan_lines)
    for tid, _old, new, attempt in plans:
        i = positions[tid]
        line = plan_lines[i]
        body = line.rstrip("\r\n")
        eol = line[len(body):]
        indent = body[: len(body) - len(body.lstrip())]
        cells = [c.strip() for c in body.strip().strip("|").split("|")]
        cells = cells + [""] * (6 - len(cells))
        question = question_text if new == "blocked" else ""
        row = "| %s | %s | %d | %s | %s |" % (cells[0], new, attempt, cells[3], cells[4])
        row += (" %s |" % question) if question else " |"
        new_lines[i] = indent + row + eol
    return "".join(new_lines).encode("utf-8")


def log_with_lines(log_path, lines):
    """log の現在の中身に lines（改行なしの文字列のリスト）を足した bytes と、元の bytes を返す。"""
    existed = os.path.exists(log_path)
    before = read_bytes(log_path) if existed else b""
    add = ""
    if existed and before and not before.endswith(b"\n"):
        add = "\n"
    for line in lines:
        add += line + "\n"
    return before + add.encode("utf-8"), before


def commit_files(root, files, subject, paths):
    """files: (相対パス, 新しい bytes) のリストを書き、paths だけを1回でコミットする。

    失敗したら書いたファイルを元に戻して終了コード1（fail）。
    """
    saved = []  # (絶対パス, 元の bytes または None)
    created_dirs = []
    err = ""
    try:
        for rel, data in files:
            path = os.path.join(root, rel)
            saved.append((path, read_bytes(path) if os.path.exists(path) else None))
        for rel, data in files:
            path = os.path.join(root, rel)
            d = os.path.dirname(path)
            if not os.path.isdir(d):
                os.makedirs(d)
                created_dirs.append(d)
            with open(path, "wb") as f:
                f.write(data)
        r = run_git(root, "add", "--", *paths)
        if r.returncode == 0:
            r = run_git(root, "commit", "-q", "-m", subject, "--", *paths)
        if r.returncode != 0:
            # 出力の無い pre-commit フックなどは標準エラーが空になるので、終了コードで判定する
            err = r.stderr.strip() or r.stdout.strip() or "git の終了コード %d" % r.returncode
    except OSError as exc:
        err = str(exc)

    if err:
        for path, before in saved:
            try:
                if before is not None:
                    with open(path, "wb") as f:
                        f.write(before)
                elif os.path.exists(path):
                    os.remove(path)
            except OSError:
                pass
        for d in reversed(created_dirs):
            try:
                os.rmdir(d)
            except OSError:
                pass
        run_git(root, "reset", "-q", "--", *paths)
        fail("git の操作に失敗したため元に戻しました: %s" % err.strip())


def check_worktree(root, worktree, branch):
    """discard_worktree.sh と同じ条件で検証し、(realpath, 問題の文面または None) を返す。"""
    if not branch.startswith(BRANCH_PREFIX):
        return None, "ブランチ名が '%s' で始まっていません: %s" % (BRANCH_PREFIX, branch)
    target = os.path.realpath(worktree)
    r = run_git(root, "worktree", "list", "--porcelain")
    if r.returncode != 0:
        return None, "git worktree list に失敗しました: %s" % r.stderr.strip()
    found = False
    matching = False
    actual = ""
    for line in r.stdout.splitlines():
        if line.startswith("worktree "):
            matching = os.path.realpath(line[len("worktree "):]) == target
            if matching:
                found = True
                actual = ""
        elif line.startswith("branch refs/heads/") and matching:
            actual = line[len("branch refs/heads/"):]
    if not found:
        return None, "指定パスは登録済み worktree ではありません: %s" % target
    if actual != branch:
        return None, "登録済み worktree のブランチが指定と一致しません: 実際=%s 指定=%s" % (actual, branch)
    return target, None


def verify_worktree(root, worktree, branch):
    """check_worktree の結果を返す。通らなければ fail。"""
    target, problem = check_worktree(root, worktree, branch)
    if problem:
        fail(problem)
    return target


def resolve_commit(root, ref):
    r = run_git(root, "rev-parse", "--verify", "--quiet", ref + "^{commit}")
    sha = r.stdout.strip()
    if r.returncode != 0 or len(sha) != 40:
        fail("--plan-head を commit に解決できません: %s" % ref)
    return sha


def collect_worktree(worktree, plan_id, tid):
    """worktree の未コミット分があればコミットする。失敗したら index を戻して fail。"""
    r = run_git(worktree, "status", "--porcelain")
    if r.returncode != 0:
        fail("worktree の git status に失敗しました: %s" % r.stderr.strip())
    if not r.stdout.strip():
        return
    msg = "%s/%s: creator 成果物をオーケストレーターが収集" % (plan_id, tid)
    r = run_git(worktree, "add", "-A")
    if r.returncode == 0:
        r = run_git(worktree, "commit", "-q", "-m", msg)
    if r.returncode != 0:
        err = r.stderr.strip()
        run_git(worktree, "reset", "-q")
        fail("worktree の収集コミットに失敗しました: %s" % err)


def count_new_commits(root, plan_head, branch):
    r = run_git(root, "rev-list", "--count", "--no-merges", "%s..%s" % (plan_head, branch))
    try:
        if r.returncode != 0:
            raise ValueError(r.stderr)
        return int(r.stdout.strip())
    except ValueError:
        fail("新規コミットの数を数えられません: %s" % r.stderr.strip())


def run_diff_gate(root, plan_id, tid, plan_head, branch):
    """宣言外の変更を [(パス, 理由), ...] で返す。解決できなければ fail。"""
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
    try:
        import diff_gate
    except Exception as exc:  # noqa: BLE001
        fail("diff_gate を import できません: %s" % exc)
    try:
        return diff_gate.check(root, plan_id, tid, plan_head, branch)
    except diff_gate.GateError as exc:
        fail("差分ゲートを実行できません: %s" % exc)


def discard_worktree(root, worktree, branch):
    """worktree とブランチを破棄する。失敗したら警告を出して False。"""
    ok = True
    r = run_git(root, "worktree", "remove", "--force", worktree)
    if r.returncode != 0:
        sys.stderr.write("[transition] worktree の破棄に失敗しました: %s\n" % r.stderr.strip())
        ok = False
    r = run_git(root, "branch", "-D", branch)
    if r.returncode != 0:
        sys.stderr.write("[transition] ブランチの破棄に失敗しました: %s\n" % r.stderr.strip())
        ok = False
    return ok


def remove_stale_verdict(root, rel):
    """root の rel の verdict を除去する。追跡済みなら git rm（commit は呼び出し側）。

    追跡済みを除去したら True。失敗したら fail。
    """
    tracked = run_git(root, "ls-files", "--error-unmatch", "--", rel).returncode == 0
    if tracked:
        r = run_git(root, "rm", "-q", "-f", "--", rel)
        if r.returncode != 0:
            fail("古い verdict を git rm できません: %s" % r.stderr.strip())
    try:
        os.remove(os.path.join(root, rel))
    except FileNotFoundError:
        pass
    except OSError as e:
        fail("古い verdict を消せません: %s" % e)
    return tracked


def clear_stale_verdicts(root, plan_id, ids):
    """todo→doing の入口で、ids の古い verdict をメイン側から除去する。

    追跡済みの除去があれば、除去したパスだけを別のコミットにする。
    """
    removed = []  # (id, 相対パス)
    for tid in ids:
        rel = "vault/verdicts/%s/%s.json" % (plan_id, tid)
        if remove_stale_verdict(root, rel):
            removed.append((tid, rel))
    if removed:
        r = run_git(
            root, "commit", "-q", "-m",
            "%s/%s: 古い verdict を除去" % (plan_id, ",".join(t for t, _ in removed)),
            "--", *[p for _, p in removed]
        )
        if r.returncode != 0:
            fail("古い verdict の除去のコミットに失敗しました: %s" % r.stderr.strip())


def worktree_record(now, tid, path, branch, plan_head):
    return "- %s %s worktree path=%s branch=%s plan_head=%s" % (now, tid, path, branch, plan_head)


def transition_line(now, tid, old, new, attempt, model, note):
    line = "- %s %s %s→%s attempt=%d" % (now, tid, old, new, attempt)
    if model:
        line += " %s=%s" % (MODEL_AGENT[(old, new)], model)
    if note:
        line += " " + note
    return line


def review_with_worktree(args, root, plan_id, plan_rel, log_rel, plan_bytes, plan_lines,
                         positions, tid, cur, model):
    """--worktree 付きの doing→review。終了コードを返す。"""
    worktree = verify_worktree(root, args.worktree, args.branch)
    plan_head = resolve_commit(root, args.plan_head)
    branch = args.branch
    plan_path = os.path.join(root, plan_rel)
    log_path = os.path.join(root, log_rel)

    collect_worktree(worktree, plan_id, tid)

    violations = None
    if count_new_commits(root, plan_head, branch) > 0:
        violations = run_diff_gate(root, plan_id, tid, plan_head, branch)
        paths_text = ", ".join(v[0] for v in violations)
    now = now_jst()
    record = worktree_record(now, tid, worktree, branch, plan_head)
    limit = max_attempts()

    def finish(old, new, attempt, question, note, extra_files, discard):
        new_plan = rewrite_rows(plan_lines, positions, [(tid, old, new, attempt)], question)
        user_note = args.note_text
        full_note = (note + " " + user_note).strip() if user_note else note
        m = model if (old, new) in MODEL_AGENT else None
        lines = [] if discard else [record]
        lines.append(transition_line(now, tid, old, new, attempt, m, full_note))
        new_log, _before = log_with_lines(log_path, lines)
        files = [(plan_rel, new_plan), (log_rel, new_log)] + extra_files
        paths = [f[0] for f in files]
        commit_files(root, files, "%s/%s: %s→%s" % (plan_id, tid, old, new), paths)
        return note

    if violations is None:
        # 新規コミット無し
        question = clean_text("worktree に新規コミットが無い（マージ対象の差分が無い）")
        finish("doing", "blocked", cur, question, "新規コミット無し", [], False)
        print("%s/%s: doing→blocked attempt=%d %s。worktree を残した" % (plan_id, tid, cur, question))
        return 4

    if not violations:
        finish("doing", "review", cur, "", "", [], False)
        print("%s/%s: doing→review attempt=%d" % (plan_id, tid, cur))
        return 0

    note = clean_text("宣言外の変更: %s" % paths_text)
    progress_line = clean_text("- 差し戻し（attempt=%d）: 宣言外の変更 %s" % (cur, paths_text))
    task_rel = "vault/tasks/%s/%s.md" % (plan_id, tid)
    try:
        task_bytes = read_bytes(os.path.join(root, task_rel))
    except OSError as exc:
        fail("タスク票を読めません: %s (%s)" % (task_rel, exc))
    if task_bytes and not task_bytes.endswith(b"\n"):
        task_bytes += b"\n"
    task_new = task_bytes + (progress_line + "\n").encode("utf-8")

    if cur + 1 <= limit:
        finish("doing", "doing", cur + 1, "", note, [(task_rel, task_new)], True)
        ok = discard_worktree(root, worktree, branch)
        print("%s/%s: doing→doing attempt=%d %s。worktree を破棄した" % (plan_id, tid, cur + 1, note))
        return 3

    finish("doing", "blocked", cur, note, note, [(task_rel, task_new)], False)
    print("%s/%s: doing→blocked attempt=%d %s。worktree を残した" % (plan_id, tid, cur, note))
    return 4


def merge_branch(root, plan_id, tid, branch):
    """計画ブランチへ --no-ff でマージする。(成功か, question, 補足) を返す。

    失敗したら衝突ファイルを取り、マージ中の状態があれば中止して残さない。
    """
    r = run_git(root, "merge", "--no-ff", branch, "-m", "%s/%s: マージ" % (plan_id, tid))
    if r.returncode == 0:
        return True, "", ""
    err_first = (r.stderr.strip().splitlines() or [""])[0]
    u = run_git(root, "diff", "--name-only", "--diff-filter=U")
    conflicts = [x for x in u.stdout.splitlines() if x.strip()]
    gp = run_git(root, "rev-parse", "--git-path", "MERGE_HEAD").stdout.strip()
    if gp:
        if not os.path.isabs(gp):
            gp = os.path.join(root, gp)
        if os.path.exists(gp):
            run_git(root, "merge", "--abort")
    if conflicts:
        return False, clean_text("マージで衝突したファイル: %s" % ", ".join(conflicts)), "マージコンフリクト"
    return False, clean_text("マージに失敗した: %s" % err_first), "マージ失敗"


def done_with_worktree(args, root, plan_id, plan_rel, log_rel, plan_lines, positions, tid, cur,
                       model):
    """--worktree 付きの review→done。終了コードを返す。"""
    worktree = verify_worktree(root, args.worktree, args.branch)
    plan_head = resolve_commit(root, args.plan_head)
    branch = args.branch
    log_path = os.path.join(root, log_rel)
    verdict_rel = "vault/verdicts/%s/%s.json" % (plan_id, tid)

    def finish(new, question, note):
        new_plan = rewrite_rows(plan_lines, positions, [(tid, "review", new, cur)], question)
        full_note = (note + " " + args.note_text).strip() if args.note_text else note
        m = model if ("review", new) in MODEL_AGENT else None
        now = now_jst()
        new_log, _before = log_with_lines(
            log_path, [transition_line(now, tid, "review", new, cur, m, full_note)]
        )
        files = [(plan_rel, new_plan), (log_rel, new_log)]
        paths = [plan_rel, log_rel]
        if new == "done":
            paths.append(verdict_rel)
        commit_files(root, files, "%s/%s: review→%s" % (plan_id, tid, new), paths)

    def block(question, note):
        finish("blocked", question, note)
        print("%s/%s: review→blocked attempt=%d %s。worktree を残した" % (plan_id, tid, cur, question))
        return 4

    if count_new_commits(root, plan_head, branch) == 0:
        return block(
            clean_text("worktree に新規コミットが無い（マージ対象の差分が無い）"), "新規コミット無し"
        )
    violations = run_diff_gate(root, plan_id, tid, plan_head, branch)
    if violations:
        text = clean_text("宣言外の変更: %s" % ", ".join(v[0] for v in violations))
        return block(text, text)

    r = run_git(root, "rev-list", "--count", "--merges", "--first-parent", "%s..HEAD" % plan_head)
    try:
        if r.returncode != 0:
            raise ValueError(r.stderr)
        need_recheck = int(r.stdout.strip()) >= 1
    except ValueError:
        fail("計画ブランチのマージ数を数えられません: %s" % r.stderr.strip())
    if need_recheck:
        head, problem, pnote = import_plan_head(root, worktree, branch, plan_id, tid)
        if problem:
            return block(problem, pnote)
        now = now_jst()
        note = "計画ブランチを取り込み再検証"
        full_note = (note + " " + args.note_text).strip() if args.note_text else note
        # 古い PASS を先に消す（消せないまま log を書くと、再開時に古い PASS で done になる）
        try:
            os.remove(os.path.join(root, verdict_rel))
        except FileNotFoundError:
            pass
        except OSError as e:
            fail("古い verdict を消せません: %s" % e)
        new_log, _before = log_with_lines(
            log_path,
            [
                worktree_record(now, tid, worktree, branch, head),
                transition_line(now, tid, "review", "review", cur, None, full_note),
            ],
        )
        commit_files(
            root, [(log_rel, new_log)], "%s/%s: review→review" % (plan_id, tid), [log_rel]
        )
        print("%s/%s: review→review attempt=%d 計画ブランチを取り込み再検証 plan_head=%s"
              % (plan_id, tid, cur, head))
        return 6

    ok, question, note = merge_branch(root, plan_id, tid, branch)
    if not ok:
        return block(question, note)

    try:
        finish("done", "", "")
    except SystemExit:
        sys.stderr.write(
            "[transition] マージは済んでいます（マージコミットは取り消していません）。"
            "状態のコミットだけ失敗したため、計画票と log は元に戻しました\n"
        )
        raise

    r = run_git(root, "worktree", "remove", "--force", worktree)
    if r.returncode != 0:
        sys.stderr.write("[transition] worktree の削除に失敗しました: %s\n" % r.stderr.strip())
    r = run_git(root, "branch", "-d", branch)
    if r.returncode != 0:
        sys.stderr.write("[transition] ブランチの削除に失敗しました: %s\n" % r.stderr.strip())
    print("%s/%s: review→done attempt=%d" % (plan_id, tid, cur))
    return 0


def load_fail_reasons(root, plan_id, tid, cur):
    """FAIL の verdict の reasons（文字列のリスト）を返す。前提を満たさなければ fail。"""
    rel = "vault/verdicts/%s/%s.json" % (plan_id, tid)
    try:
        with open(os.path.join(root, rel), encoding="utf-8") as f:
            v = json.load(f)
    except (OSError, UnicodeDecodeError, ValueError):
        fail("verdict を JSON として読めません: %s" % rel)
    if not isinstance(v, dict):
        fail("verdict がオブジェクトではありません: %s" % rel)
    if v.get("task") != "%s/%s" % (plan_id, tid):
        fail("verdict の task が一致しません: %r" % (v.get("task"),))
    if str(v.get("attempt")) != str(cur):
        fail("verdict の attempt=%r が表の attempt=%d と一致しません" % (v.get("attempt"), cur))
    if not isinstance(v.get("result"), str) or v["result"].upper() != "FAIL":
        fail("verdict の result が FAIL ではありません: %r" % (v.get("result"),))
    reasons = v.get("reasons")
    if not isinstance(reasons, list) or not reasons:
        return ["verdict の reasons が空"]
    return [r if isinstance(r, str) else str(r) for r in reasons]


def doing_with_worktree(args, root, plan_id, plan_rel, log_rel, plan_lines, positions, tid, cur,
                        model, reasons):
    """--worktree 付きの review→doing（FAIL の再試行）。上限なら review→blocked。終了コードを返す。"""
    worktree = verify_worktree(root, args.worktree, args.branch)
    branch = args.branch
    log_path = os.path.join(root, log_rel)
    note = clean_text(reasons[0])[:80]
    full_note = (note + " " + args.note_text).strip() if args.note_text else note
    retry = cur + 1 <= max_attempts()
    new = "doing" if retry else "blocked"
    attempt = cur + 1 if retry else cur
    question = "" if retry else clean_text("／".join(reasons))[:200]

    new_plan = rewrite_rows(plan_lines, positions, [(tid, "review", new, attempt)], question)
    new_log, _before = log_with_lines(
        log_path, [transition_line(now_jst(), tid, "review", new, attempt, model, full_note)]
    )
    commit_files(
        root, [(plan_rel, new_plan), (log_rel, new_log)],
        "%s/%s: review→%s" % (plan_id, tid, new), [plan_rel, log_rel],
    )
    if retry:
        discard_worktree(root, worktree, branch)
        print("%s/%s: review→doing attempt=%d %s。worktree を破棄した" % (plan_id, tid, attempt, full_note))
        return 3
    print("%s/%s: review→blocked attempt=%d %s。worktree を残した" % (plan_id, tid, attempt, question))
    return 4


def blocked_with_worktree(args, root, plan_id, plan_rel, log_rel, plan_lines, positions, tid, cur,
                          model):
    """--worktree 付きの doing→blocked（creator の blocked の報告）。worktree は残す。"""
    worktree = verify_worktree(root, args.worktree, args.branch)
    plan_head = resolve_commit(root, args.plan_head)
    branch = args.branch
    log_path = os.path.join(root, log_rel)
    now = now_jst()

    new_plan = rewrite_rows(plan_lines, positions, [(tid, "doing", "blocked", cur)], args.question_text)
    new_log, _before = log_with_lines(
        log_path,
        [
            worktree_record(now, tid, worktree, branch, plan_head),
            transition_line(now, tid, "doing", "blocked", cur, model, args.note_text),
        ],
    )
    commit_files(
        root, [(plan_rel, new_plan), (log_rel, new_log)],
        "%s/%s: doing→blocked" % (plan_id, tid), [plan_rel, log_rel],
    )
    print("%s/%s: doing→blocked attempt=%d %s。worktree を残した" % (plan_id, tid, cur, args.question_text))
    return 4


def import_plan_head(root, worktree, branch, plan_id, tid):
    """計画ブランチの今の HEAD（H）を worktree に取り込む。(H, 問題の文面, 補足) を返す。

    H が既に branch の祖先ならマージしない。失敗したら中止して文面を返す（成功なら None）。
    """
    r = run_git(root, "rev-parse", "HEAD")
    head = r.stdout.strip()
    if r.returncode != 0 or len(head) != 40:
        fail("計画ブランチの HEAD を解決できません: %s" % r.stderr.strip())
    if run_git(root, "merge-base", "--is-ancestor", head, branch).returncode == 0:
        return head, None, ""
    r = run_git(
        worktree, "merge", "--no-ff", head, "-m", "%s/%s: 計画ブランチを取り込み" % (plan_id, tid)
    )
    if r.returncode == 0:
        return head, None, ""
    err_first = (r.stderr.strip().splitlines() or [""])[0]
    u = run_git(worktree, "diff", "--name-only", "--diff-filter=U")
    conflicts = [x for x in u.stdout.splitlines() if x.strip()]
    gp = run_git(worktree, "rev-parse", "--git-path", "MERGE_HEAD").stdout.strip()
    if gp:
        if not os.path.isabs(gp):
            gp = os.path.join(worktree, gp)
        if os.path.exists(gp):
            run_git(worktree, "merge", "--abort")
    if conflicts:
        return head, clean_text("計画ブランチの取り込みで衝突したファイル: %s" % ", ".join(conflicts)), "マージコンフリクト"
    return head, clean_text("計画ブランチの取り込みに失敗した: %s" % err_first), "マージ失敗"


RECORD_RE = r"^- \S+ \S+ %s worktree path=(.+) branch=(\S+) plan_head=([0-9a-f]{40})\s*$"


def resume_worktree(args, root, plan_id, plan_rel, log_rel, plan_lines, positions, tid):
    """todo→doing（blocked の worktree の引き継ぎ）。終了コードを返す。"""
    log_path = os.path.join(root, log_rel)

    def cannot(reason):
        print("%s/%s: 引き継げない（%s）" % (plan_id, tid, reason))
        return 5

    rec = None
    try:
        with open(log_path, encoding="utf-8") as f:
            for line in f.read().splitlines():
                m = re.match(RECORD_RE % re.escape(tid), line)
                if m:
                    rec = m
    except (OSError, UnicodeDecodeError):
        pass
    if rec is None:
        return cannot("log に worktree の記録行が無い")
    path, branch = rec.group(1), rec.group(2)
    worktree, problem = check_worktree(root, path, branch)
    if problem:
        return cannot(problem)

    remove_stale_verdict(worktree, "vault/verdicts/%s/%s.json" % (plan_id, tid))

    collect_worktree(worktree, plan_id, tid)

    head, problem, _note = import_plan_head(root, worktree, branch, plan_id, tid)
    if problem:
        return cannot(problem)

    new_plan = rewrite_rows(plan_lines, positions, [(tid, "todo", "doing", 1)], "")
    note = "worktree を引き継ぎ"
    if args.note_text:
        note += " " + args.note_text
    new_log, _before = log_with_lines(
        log_path, [transition_line(now_jst(), tid, "todo", "doing", 1, None, note)]
    )
    try:
        commit_files(
            root, [(plan_rel, new_plan), (log_rel, new_log)],
            "%s/%s: todo→doing" % (plan_id, tid), [plan_rel, log_rel],
        )
    except SystemExit:
        sys.stderr.write(
            "[transition] worktree 側の計画ブランチの取り込みは取り消していません。"
            "状態のコミットだけ失敗したため、計画票と log は元に戻しました\n"
        )
        raise
    print(
        "%s/%s: todo→doing attempt=1 worktree を引き継いだ path=%s branch=%s plan_head=%s"
        % (plan_id, tid, worktree, branch, head)
    )
    return 0


def main(argv):
    args = parse_args(argv)
    plan_id = args.plan_id

    r = run_git(os.getcwd(), "rev-parse", "--show-toplevel")
    if r.returncode != 0 or not r.stdout.strip():
        fail("git リポジトリではありません")
    root = r.stdout.strip()

    plan_rel = "vault/plans/%s.md" % plan_id
    log_rel = "vault/log/%s.md" % plan_id
    plan_path = os.path.join(root, plan_rel)
    log_path = os.path.join(root, log_rel)

    try:
        plan_bytes = read_bytes(plan_path)
        plan_text = plan_bytes.decode("utf-8")
    except (OSError, UnicodeDecodeError):
        fail("計画票を読めません: %s" % plan_rel)
    if _hooklib.frontmatter_status(plan_text) != "approved":
        fail("計画票 %s の status が approved ではありません" % plan_rel)

    r = run_git(root, "rev-parse", "--abbrev-ref", "HEAD")
    branch = r.stdout.strip()
    expected = "work/" + plan_id.lower()
    if r.returncode != 0 or branch != expected:
        fail("現在のブランチ %r が %r ではありません" % (branch, expected))

    tasks = _hooklib.parse_tasks(plan_text)
    by_id = {}
    for t in tasks:
        by_id.setdefault(t["id"], t)
    plan_lines = plan_text.splitlines(True)
    positions = find_row_indexes(plan_lines)

    target = args.target
    limit = max_attempts()
    plans = []  # (id, old, new, attempt)
    olds = set()
    cur_attempts = {}
    for tid in args.id_list:
        if tid not in by_id or tid not in positions:
            fail("%s はタスク表にありません" % tid)
        row = by_id[tid]
        old = row["status"]
        olds.add(old)
        if args.keep_attempt:
            if old != target:
                fail("%s: --keep-attempt は status が %s の時だけ行えます（今は %s）" % (tid, target, old))
        elif (old, target) not in TRANSITIONS:
            fail("%s: %s→%s は遷移表にありません" % (tid, old, target))
        try:
            cur = int(row["attempt"])
        except ValueError:
            fail("%s: attempt が整数ではありません: %r" % (tid, row["attempt"]))
        cur_attempts[tid] = cur
        if args.keep_attempt:
            new_attempt = cur
        elif old == "todo":
            for dep in [x.strip() for x in row["after"].split(",")]:
                if dep in ("", "-"):
                    continue
                if dep not in by_id or by_id[dep]["status"] != "done":
                    fail("%s: after の %s が done ではありません" % (tid, dep))
            new_attempt = 1
        elif (old, target) in ATTEMPT_PLUS:
            new_attempt = cur + 1
        else:
            new_attempt = cur
        if args.resume_worktree and old != "todo":
            fail("%s: --resume-worktree は todo の時だけ行えます（今は %s）" % (tid, old))
        wt_retry = args.worktree is not None and target == "doing"
        if wt_retry and old != "review":
            fail("%s: --worktree 付きの doing は review の時だけ行えます（今は %s）" % (tid, old))
        if args.worktree is not None and target == "blocked" and old != "doing":
            fail("%s: --worktree 付きの blocked は doing の時だけ行えます（今は %s）" % (tid, old))
        if new_attempt > limit and not wt_retry:
            fail("%s: attempt=%d が上限 %d を超えます" % (tid, new_attempt, limit))
        if target == "blocked" and not args.question_text:
            fail("%s: blocked にするには question が必要です" % tid)
        plans.append((tid, old, target, new_attempt))
    if len(olds) != 1:
        fail("渡した id の現在の status がそろっていません: %s" % ", ".join(sorted(olds)))
    old_all = plans[0][1]

    if (old_all, target) == ("review", "done"):
        done_rows = []
        for tid, _old, _new, _attempt in plans:
            row = dict(by_id[tid])
            row["status"] = "done"
            done_rows.append(row)
        bad = _hooklib.done_rows_without_pass(root, plan_id, done_rows)
        if bad:
            for tid, reason in bad:
                sys.stderr.write("[transition] %s/%s: %s\n" % (plan_id, tid, reason))
            sys.exit(1)

    if old_all == "todo":
        clear_stale_verdicts(root, plan_id, args.id_list)

    if args.resume_worktree:
        return resume_worktree(
            args, root, plan_id, plan_rel, log_rel, plan_lines, positions, args.id_list[0]
        )

    wt_reasons = None
    if args.worktree is not None and target == "doing":
        wt_reasons = load_fail_reasons(root, plan_id, args.id_list[0], cur_attempts[args.id_list[0]])

    model = None
    if not args.no_model:
        if (old_all, target) in MODEL_AGENT:
            model = transition_model(root, MODEL_AGENT[(old_all, target)])
        elif args.worktree is not None:
            model = creator_model(root)

    if args.worktree is not None and target == "doing":
        tid = args.id_list[0]
        return doing_with_worktree(
            args, root, plan_id, plan_rel, log_rel, plan_lines, positions, tid,
            cur_attempts[tid], model, wt_reasons,
        )

    if args.worktree is not None and target == "blocked":
        tid = args.id_list[0]
        return blocked_with_worktree(
            args, root, plan_id, plan_rel, log_rel, plan_lines, positions, tid,
            cur_attempts[tid], model,
        )

    if args.worktree is not None and target == "done":
        tid = args.id_list[0]
        return done_with_worktree(
            args, root, plan_id, plan_rel, log_rel, plan_lines, positions, tid,
            cur_attempts[tid], model,
        )

    if args.worktree is not None:
        tid = args.id_list[0]
        return review_with_worktree(
            args, root, plan_id, plan_rel, log_rel, plan_bytes, plan_lines, positions,
            tid, cur_attempts[tid], model,
        )

    # 書き換え
    new_plan_bytes = rewrite_rows(plan_lines, positions, plans, args.question_text)
    now = now_jst()
    lines = [
        transition_line(now, tid, old, new, attempt, model, args.note_text)
        for tid, old, new, attempt in plans
    ]
    new_log_bytes, _before = log_with_lines(log_path, lines)

    paths = [plan_rel, log_rel]
    if (old_all, target) == ("review", "done"):
        paths += ["vault/verdicts/%s/%s.json" % (plan_id, tid) for tid in args.id_list]
    subject = "%s/%s: %s→%s" % (plan_id, ",".join(args.id_list), old_all, target)

    commit_files(root, [(plan_rel, new_plan_bytes), (log_rel, new_log_bytes)], subject, paths)

    for tid, old, new, attempt in plans:
        print("%s/%s: %s→%s attempt=%d" % (plan_id, tid, old, new, attempt))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
