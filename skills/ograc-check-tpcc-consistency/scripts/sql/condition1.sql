SELECT w_id, d_w_id, w_ytd, SUM(d_ytd)
FROM bmsql_warehouse w, bmsql_district d
WHERE w.w_id = d.d_w_id AND w.w_id >= 1
GROUP BY d_w_id, w_id, w_ytd
HAVING w_ytd != SUM(d_ytd);
