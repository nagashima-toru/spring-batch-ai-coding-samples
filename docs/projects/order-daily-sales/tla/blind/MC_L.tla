\* ブラインド試験の原文（英語のまま残す。docs/tla/README.md §4.3）: MC_A と同じ入力（2日分、1日目に同じキーの行）で、主キー違反で失敗した後のリスタートが直るかを確かめる構成（MC_L.cfg で運用を守らない、失敗1回まで）。
---- MODULE MC_L ----
\* Two consecutive daily runs (D1, D2) sharing the work table; D1 file has an in-file duplicate.
EXTENDS OrderDailySales
R(key, d, qq, okk) == [k |-> key, dt |-> d, q |-> qq, ok |-> okk]
MCDates == {"D1", "D2"}
MCInst == {<<"D1", 1>>, <<"D2", 2>>}
MCContent == [d \in MCDates |->
  IF d = "D1" THEN << << R("a", "D1", 1, TRUE), R("b", "D1", 1, TRUE), R("a", "D1", 2, TRUE) >> >>
              ELSE << << R("c", "D2", 1, TRUE), R("e", "D2", 1, TRUE) >> >>]
====
