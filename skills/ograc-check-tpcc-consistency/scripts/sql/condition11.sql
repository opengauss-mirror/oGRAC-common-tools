SELECT c1.c_w_id, c1.c_d_id, c1.c_id, c1.c_balance, c1.c_ytd_payment
FROM bmsql_customer c1,
    (
        SELECT c.c_w_id, c.c_d_id, c.c_id, sum(ol.ol_amount) ol_tot_amount
        FROM bmsql_customer c, bmsql_order_line ol, bmsql_oorder o
        WHERE c.c_w_id = ol.ol_w_id AND c.c_d_id = ol.ol_d_id AND o.o_w_id = c.c_w_id AND o_d_id = c.c_d_id AND o.o_c_id = c.c_id AND ol.ol_o_id = o.o_id AND ol.ol_delivery_d IS NOT NULL
        GROUP BY c.c_w_id, c.c_d_id, c.c_id
    ) AS t
WHERE t.c_w_id = c1.c_w_id AND t.c_d_id = c1.c_d_id AND t.c_id = c1.c_id AND c1.c_balance + c1.c_ytd_payment != t.ol_tot_amount;
