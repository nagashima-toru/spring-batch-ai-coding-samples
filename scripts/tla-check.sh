#!/usr/bin/env bash
# docs 配下の TLA+ 仕様を TLC でモデル検査し、docs/tla/expected-results.tsv の期待どおりかを確かめる。
# 違反を期待するモデル（直す前の設計で不具合が起きることを示すもの）は、その違反が出れば合格とする。
# tla2tools.jar はリポジトリに入れず、版とハッシュを固定して target/tla/ に取得する。
# 違反を期待するモデルは1ワーカー（-workers 1）で検査する。1ワーカーの幅優先探索は決定的で、
# 不変条件を複数並べた構成でも最初に報告される違反が実行ごとに変わらないため。
# GNU 固有の指定（Perl 互換の正規表現など）は使わず、macOS 標準のツールでも動くようにしている。
# 使い方: bash scripts/tla-check.sh   （Java 11 以上と curl、sha256sum または shasum が要る）
set -euo pipefail
export LC_ALL=C

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

TLA_VERSION="v1.7.4"
TLA_SHA256="936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88"
WORK="$ROOT/target/tla"
JAR="$WORK/tla2tools-$TLA_VERSION.jar"
MANIFEST="docs/tla/expected-results.tsv"
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"

# SHA-256 を求めるコマンド（GNU coreutils の sha256sum が無ければ macOS 標準の shasum を使う）
if command -v sha256sum >/dev/null 2>&1; then
  sha256_of() { sha256sum "$1" | awk '{ print $1 }'; }
elif command -v shasum >/dev/null 2>&1; then
  sha256_of() { shasum -a 256 "$1" | awk '{ print $1 }'; }
else
  echo "SHA-256 を求めるコマンドがありません（sha256sum または shasum を入れてください）" >&2
  exit 1
fi

mkdir -p "$WORK/logs" "$WORK/states"
if [ -f "$JAR" ]; then
  if [ "$(sha256_of "$JAR")" != "$TLA_SHA256" ]; then
    echo "tla2tools.jar のハッシュが一致しません: $JAR（消してから実行し直すと取得し直します）" >&2
    exit 1
  fi
else
  # .part に取得し、ハッシュを確かめてから正式な名前にする（壊れた jar を正式な名前で残さないため）
  rm -f "$JAR.part"
  if ! curl -fsSL -o "$JAR.part" "https://github.com/tlaplus/tlaplus/releases/download/$TLA_VERSION/tla2tools.jar"; then
    rm -f "$JAR.part"
    echo "tla2tools.jar（$TLA_VERSION）を取得できませんでした" >&2
    exit 1
  fi
  if [ "$(sha256_of "$JAR.part")" != "$TLA_SHA256" ]; then
    rm -f "$JAR.part"
    echo "取得した tla2tools.jar のハッシュが一致しません（$TLA_VERSION）。取得したファイルは消しました" >&2
    exit 1
  fi
  mv "$JAR.part" "$JAR"
fi

# TLC のログから、前置き pre と後置き post に挟まれた名前（空白を含まない）を最初の1つだけ取り出す
first_name() {
  awk -v pre="$1" -v post="$2" '
    {
      i = index($0, pre)
      if (i == 0) next
      rest = substr($0, i + length(pre))
      j = index(rest, post)
      if (j <= 1) next
      name = substr(rest, 1, j - 1)
      if (name ~ /[ \t]/) next
      print name
      exit
    }' "$3"
}

# 期待する結果の表に無いモデルが無いか（足し忘れると検査されないまま残るため）
missing=0
while IFS= read -r cfg; do
  # タブ区切りの1列目と完全一致する行があるか
  if ! awk -F '\t' -v cfg="$cfg" '$1 == cfg { found = 1 } END { exit !found }' "$MANIFEST"; then
    echo "期待する結果の表に無いモデルがあります: $cfg（$MANIFEST に1行足してください）" >&2
    missing=1
  fi
done < <(find docs -name 'MC_*.cfg' -type f | sort)
[ "$missing" -eq 0 ] || exit 1

failed=0
total=0
while IFS=$'\t' read -r cfg expected; do
  case "$cfg" in ''|'#'*) continue ;; esac
  total=$((total + 1))
  dir="$(dirname "$cfg")"
  model="$(basename "$cfg" .cfg)"
  key="$(echo "$dir/$model" | tr '/' '_')"
  log="$WORK/logs/$key.log"
  # 違反を期待するモデルは1ワーカーで検査し、最初に報告される違反を決定的にする
  if [ "$expected" = "ok" ]; then
    workers="auto"
  else
    workers="1"
  fi
  rm -rf "$WORK/states/$key"
  ( cd "$dir" && "$JAVA" -XX:+UseParallelGC -cp "$JAR" tlc2.TLC -workers "$workers" -deadlock \
      -metadir "$WORK/states/$key" -config "$model.cfg" "$model.tla" ) > "$log" 2>&1 || true

  if grep -q "No error has been found" "$log"; then
    actual="ok"
  elif name=$(first_name "Error: Invariant " " is violated" "$log") && [ -n "$name" ]; then
    actual="Invariant:$name"
  elif name=$(first_name "Error: Temporal property " " was violated" "$log") && [ -n "$name" ]; then
    actual="Property:$name"
  elif grep -q "Error: Temporal properties were violated" "$log"; then
    # TLC の版によっては違反した性質の名前を出さないため、構成ファイルの PROPERTY が1つならその名前とする
    props=$(awk '/^(CONSTANTS?|INIT|NEXT|SPECIFICATION|INVARIANTS?|PROPERT(Y|IES)|CONSTRAINTS?|ACTION_CONSTRAINTS?|SYMMETRY|VIEW|CHECK_DEADLOCK|POSTCONDITION|ALIAS)([ \t]|$)/ { inprop = ($1 ~ /^PROPERT/); start = 2 } !/^[A-Z_]+([ \t]|$)/ { start = 1 } inprop { for (i = start; i <= NF; i++) print $i }' "$cfg")
    if [ "$(printf '%s\n' "$props" | grep -c .)" -eq 1 ]; then
      actual="Property:$props"
    else
      actual="Property:（名前を特定できず）"
    fi
  else
    actual="検査できず（$log を参照）"
  fi

  if [ "$actual" = "$expected" ]; then
    echo "OK   $cfg: $actual"
  else
    echo "NG   $cfg: 期待 $expected / 実際 $actual" >&2
    failed=$((failed + 1))
  fi
done < "$MANIFEST"

echo "TLA+ モデル検査: $total 件中 $((total - failed)) 件が期待どおり"
[ "$failed" -eq 0 ]
