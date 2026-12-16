#!/usr/bin/env bash
# docs 配下の TLA+ 仕様を TLC でモデル検査し、docs/tla/expected-results.tsv の期待どおりかを確かめる。
# 違反を期待するモデル（直す前の設計で不具合が起きることを示すもの）は、その違反が出れば合格とする。
# tla2tools.jar はリポジトリに入れず、版とハッシュを固定して target/tla/ に取得する。
# 使い方: bash scripts/tla-check.sh   （Java 11 以上と curl・sha256sum が要る）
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

mkdir -p "$WORK/logs" "$WORK/states"
if [ ! -f "$JAR" ]; then
  curl -fsSL -o "$JAR.part" "https://github.com/tlaplus/tlaplus/releases/download/$TLA_VERSION/tla2tools.jar"
  mv "$JAR.part" "$JAR"
fi
echo "$TLA_SHA256  $JAR" | sha256sum -c --quiet - || { echo "tla2tools.jar のハッシュが一致しません: $JAR" >&2; exit 1; }

# 期待する結果の表に無いモデルが無いか（足し忘れると検査されないまま残るため）
missing=0
while IFS= read -r cfg; do
  if ! grep -q -P "^\Q$cfg\E\t" "$MANIFEST"; then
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
  rm -rf "$WORK/states/$key"
  ( cd "$dir" && "$JAVA" -XX:+UseParallelGC -cp "$JAR" tlc2.TLC -workers auto -deadlock \
      -metadir "$WORK/states/$key" -config "$model.cfg" "$model.tla" ) > "$log" 2>&1 || true

  if grep -q "No error has been found" "$log"; then
    actual="ok"
  elif name=$(grep -m1 -oP "Error: Invariant \K\S+(?= is violated)" "$log"); then
    actual="Invariant:$name"
  elif name=$(grep -m1 -oP "Error: Temporal property \K\S+(?= was violated)" "$log"); then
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
