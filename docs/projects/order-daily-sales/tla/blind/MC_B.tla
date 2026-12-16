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
