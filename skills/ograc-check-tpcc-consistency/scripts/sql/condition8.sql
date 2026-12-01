SELECT * FROM (
    SELECT w.w_id, w.w_ytd, h.sum_h_amount
    FROM bmsql_warehouse w,
        (
            SELECT h_w_id, SUM(h_amount) sum_h_amount
            FROM bmsql_history
            GROUP BY h_w_id
        ) h
    WHERE w.w_id = h.h_w_id
    ) AS x
WHERE w_ytd != sum_h_amount;
