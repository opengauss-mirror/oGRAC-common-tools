SELECT * FROM (
    SELECT o.o_w_id, o.o_d_id, o.sum_o_ol_cnt, ol.count_ol
    FROM (
        SELECT o_w_id, o_d_id, SUM(o_ol_cnt) sum_o_ol_cnt
        FROM bmsql_oorder
        GROUP BY o_w_id, o_d_id
        ) o,
        (
            SELECT ol_w_id, ol_d_id, COUNT(*) count_ol
            FROM bmsql_order_line
            GROUP BY ol_w_id, ol_d_id
        ) ol
    WHERE o.o_w_id = ol.ol_w_id AND o.o_d_id = ol.ol_d_id
    ) AS x
WHERE sum_o_ol_cnt != count_ol;
