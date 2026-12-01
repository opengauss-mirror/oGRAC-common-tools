SELECT * FROM (
    SELECT no_w_id, no_d_id, MAX(no_o_id) max_no_o_id, MIN(no_o_id) min_no_o_id, COUNT(*) count_no
    FROM bmsql_new_order
    GROUP BY no_w_id, no_d_Id
    ) AS x
WHERE max_no_o_id - min_no_o_id + 1 != count_no;
