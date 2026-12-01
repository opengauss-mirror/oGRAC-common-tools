SELECT * FROM (
    SELECT d.d_w_id, d.d_id, d.d_next_o_id, o.max_o_id, no.max_no_o_id
    FROM bmsql_district d,
        (
            SELECT o_w_id, o_d_id, MAX(o_id) max_o_id
            FROM bmsql_oorder
            GROUP BY o_w_id, o_d_id
        ) o,
        (
            SELECT no_w_id, no_d_id, MAX(no_o_id) max_no_o_id
            FROM bmsql_new_order
            GROUP BY no_w_id, no_d_id
        ) no
    WHERE d.d_w_id = o.o_w_id AND d.d_w_id = no.no_w_id AND d.d_id = o.o_d_id AND d.d_id = no.no_d_id
    ) AS x
WHERE d_next_o_id - 1 != max_o_id OR d_next_o_id - 1 != max_no_o_id;
