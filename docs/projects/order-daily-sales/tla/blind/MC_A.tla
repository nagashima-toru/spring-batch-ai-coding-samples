\* ブラインド試験の原文（英語のまま残す。docs/tla/README.md §4.3）: 2日分の定時実行がワークテーブルを共有し、1日目のファイルに同じキーの行がある構成（MC_A.cfg で運用を守らない、Skip 上限1・失敗2回まで）。
---- MODULE MC_A ----
\* Two consecutive daily runs (D1, D2) sharing the work table; D1 file has an in-file duplicate.
EXTENDS OrderDailySales
R(key, d, qq, okk) == [k |-> key, dt |-> d, q |-> qq, ok |-> okk]
MCDates == {"D1", "D2"}
MCInst == {<<"D1", 1>>, <<"D2", 2>>}
MCContent == [d \in MCDates |->
  IF d = "D1" THEN << << R("a", "D1", 1, TRUE), R("b", "D1", 1, TRUE), R("a", "D1", 2, TRUE) >> >>
              ELSE << << R("c", "D2", 1, TRUE), R("e", "D2", 1, TRUE) >> >>]
====
