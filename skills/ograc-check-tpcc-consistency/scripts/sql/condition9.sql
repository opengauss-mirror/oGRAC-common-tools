SELECT * FROM (
    SELECT d.d_w_id, d.d_id, d.d_ytd, h.sum_h_amount
    FROM bmsql_district d,
        (
            SELECT h_w_id, h_d_id, SUM(h_amount) sum_h_amount
            FROM bmsql_history
            GROUP BY h_w_id, h_d_id
            ) h
    WHERE d.d_w_id = h.h_w_id AND d.d_id = h.h_d_id
    ) AS x
WHERE d_ytd != sum_h_amount;
