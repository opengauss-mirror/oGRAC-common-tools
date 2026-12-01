SELECT c.c_w_id, c.c_d_id, c.c_id, c.c_balance, c_ol_amount, c_h_amount
FROM bmsql_customer c
JOIN (
    SELECT o.o_w_id, o.o_d_id, o.o_c_id, sum(ol_amount) AS c_ol_amount
    FROM bmsql_order_line ol, bmsql_oorder o
    WHERE ol.ol_w_id = o.o_w_id AND ol.ol_d_id = o.o_d_id AND ol.ol_o_id = o.o_id AND ol.ol_delivery_d IS NOT NULL
    GROUP BY o.o_w_id, o.o_d_id, o.o_c_id
    ) o2
ON o2.o_w_id = c.c_w_id AND o2.o_d_id = c.c_d_id AND o2.o_c_id = c.c_id
JOIN (
    SELECT h.h_c_w_id, h.h_c_d_id, h.h_c_id, sum(h_amount) AS c_h_amount
    FROM bmsql_history h
    GROUP BY h.h_c_w_id, h.h_c_d_id, h.h_c_id
    ) h
ON h.h_c_w_id = c.c_w_id AND h.h_c_d_id = c.c_d_id AND h.h_c_id = c.c_id
WHERE c.c_balance != c_ol_amount - c_h_amount;
