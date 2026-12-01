SELECT * FROM (
    SELECT o.o_w_id, o.o_d_id, o.o_id, o.o_ol_cnt, ol.count_ol
    FROM bmsql_oorder o,
        (
            SELECT ol_w_id, ol_d_id, ol_o_id, COUNT(*) count_ol
            FROM bmsql_order_line
            GROUP BY ol_w_id, ol_d_id, ol_o_id
            ) ol
    WHERE o.o_w_id = ol.ol_w_id AND o.o_d_id = ol.ol_d_id AND o.o_id = ol.ol_o_id
    ) AS x
WHERE o_ol_cnt != count_ol;
