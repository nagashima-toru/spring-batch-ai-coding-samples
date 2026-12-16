\* ブラインド試験の原文（英語のまま残す。docs/tla/README.md §4.3）: 1日分のファイルに不正行が2件ある入力で、Skip 上限1なら取り込まれないことを確かめる構成（MC_B.cfg で障害は注入しない）。
---- MODULE MC_B ----
\* One date, a file with 2 bad rows, skipLimit = 1: the job must never load it.
EXTENDS OrderDailySales
R(key, d, qq, okk) == [k |-> key, dt |-> d, q |-> qq, ok |-> okk]
MCDates == {"D1"}
MCInst == {<<"D1", 1>>}
MCContent == [d \in MCDates |->
  << << R("a", "D1", 1, TRUE), R("x", "D1", 1, FALSE), R("b", "D1", 1, TRUE),
        R("y", "D1", 1, FALSE), R("c", "D1", 1, TRUE) >> >>]
====
