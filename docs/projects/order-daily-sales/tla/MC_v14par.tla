---- MODULE MC_v14par ----
EXTENDS OrderDailySales
MCRows == [d \in {"d11", "d12"} |-> IF d = "d11" THEN <<{"o1"}, {"o2"}>> ELSE <<{"o3"}, {"o4"}>>]
====
