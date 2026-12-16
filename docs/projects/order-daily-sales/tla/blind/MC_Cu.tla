\* ブラインド試験の原文（英語のまま残す。docs/tla/README.md §4.3）: MC_C と同じ入力（訂正ファイルで1日目を再実行）で、MC_Cu.cfg で運用を守らない構成。
---- MODULE MC_Cu ----
\* Daily D1, daily D2, and a re-run of D1 with a corrected file (v2) at the same path.
EXTENDS OrderDailySales
R(key, d, qq, okk) == [k |-> key, dt |-> d, q |-> qq, ok |-> okk]
MCDates == {"D1", "D2"}
MCInst == {<<"D1", 1>>, <<"D2", 2>>, <<"D1", 3>>}
MCContent == [d \in MCDates |->
  IF d = "D1" THEN << << R("a", "D1", 1, TRUE), R("b", "D1", 1, FALSE), R("a", "D1", 2, TRUE) >>,
                      << R("a", "D1", 1, TRUE), R("b", "D1", 2, TRUE) >> >>
              ELSE << << R("c", "D2", 1, TRUE), R("e", "D2", 1, TRUE) >> >>]
====
