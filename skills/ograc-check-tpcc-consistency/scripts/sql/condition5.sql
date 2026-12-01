SELECT * FROM (
    SELECT o.o_w_id, o.o_d_id, o.o_id, o.o_carrier_id, no.count_no
    FROM bmsql_oorder o LEFT JOIN
        (
            SELECT no_w_id, no_d_id, no_o_id, COUNT(*) count_no
            FROM bmsql_new_order
            GROUP BY no_w_id, no_d_id, no_o_id
        ) no
    ON o.o_w_id = no.no_w_id AND o.o_d_id = no.no_d_id AND o.o_id = no.no_o_id
    ) AS x
WHERE (o_carrier_id IS NULL AND COALESCE(count_no, 0) = 0) OR (o_carrier_id IS NOT NULL AND count_no != 0);
