---- MODULE MC_v14big ----
EXTENDS OrderDailySales
MCRows == [d \in {"d11", "d12", "d13"} |-> CASE d = "d11" -> <<{"o1"}, {"o2"}, {"o3"}>>
                                          [] d = "d12" -> <<{"o4"}, {"o5"}>>
                                          [] d = "d13" -> <<{"o6", "o7"}>>]
====
