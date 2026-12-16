\* ブラインド試験の原文（英語のまま残す。docs/tla/README.md §4.3）: MC_L と同じ入力で、MC_Ld.cfg で運用を守り（Disciplined）、失敗を2回まで（MC_L より1回多く）起こす構成。
---- MODULE MC_Ld ----
\* Two consecutive daily runs (D1, D2) sharing the work table; D1 file has an in-file duplicate.
EXTENDS OrderDailySales
R(key, d, qq, okk) == [k |-> key, dt |-> d, q |-> qq, ok |-> okk]
MCDates == {"D1", "D2"}
MCInst == {<<"D1", 1>>, <<"D2", 2>>}
MCContent == [d \in MCDates |->
  IF d = "D1" THEN << << R("a", "D1", 1, TRUE), R("b", "D1", 1, TRUE), R("a", "D1", 2, TRUE) >> >>
              ELSE << << R("c", "D2", 1, TRUE), R("e", "D2", 1, TRUE) >> >>]
====
