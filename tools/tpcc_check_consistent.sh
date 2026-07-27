#!/bin/bash

#================================================================
# 脚本名称: tpcc_check_consistent.sh
# 功能描述: TPCC 一致性检查工具，对 master/standby 并发执行一致性校验SQL
# 用法:     ./tpcc_check_consistent.sh
#================================================================

set -o pipefail

function prepare_condition1()
{
    [ -f ${sqldir}/condition1.sql ] && rm -f ${sqldir}/condition1.sql
    echo "SPOOL ./condition1.ret
SELECT w_id, d_w_id, w_ytd, SUM(d_ytd)
FROM bmsql_warehouse w, bmsql_district d
WHERE w.w_id = d.d_w_id AND w.w_id >= 1
GROUP BY d_w_id, w_id, w_ytd
HAVING w_ytd != SUM(d_ytd);

" >  ${sqldir}/condition1.sql
}

function prepare_condition2()
{
    [ -f ${sqldir}/condition2.sql ] && rm -f ${sqldir}/condition2.sql
    echo "SPOOL ./condition2.ret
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

" >  ${sqldir}/condition2.sql
}

function prepare_condition3()
{
    [ -f ${sqldir}/condition3.sql ] && rm -f ${sqldir}/condition3.sql
    echo "SPOOL ./condition3.ret
SELECT * FROM (
    SELECT no_w_id, no_d_id, MAX(no_o_id) max_no_o_id, MIN(no_o_id) min_no_o_id, COUNT(*) count_no
    FROM bmsql_new_order
    GROUP BY no_w_id, no_d_Id
    ) AS x
WHERE max_no_o_id - min_no_o_id + 1 != count_no;

" >  ${sqldir}/condition3.sql
}

function prepare_condition4()
{
    [ -f ${sqldir}/condition4.sql ] && rm -f ${sqldir}/condition4.sql
    echo "SPOOL ./condition4.ret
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

" >  ${sqldir}/condition4.sql
}

function prepare_condition5()
{
    [ -f ${sqldir}/condition5.sql ] && rm -f ${sqldir}/condition5.sql
    echo "SPOOL ./condition5.ret
SELECT * FROM (
    SELECT o.o_w_id, o.o_d_id, o.o_id, o.o_carrier_id, no.count_no
    FROM bmsql_oorder o,
        (
            SELECT no_w_id, no_d_id, no_o_id, COUNT(*) count_no
            FROM bmsql_new_order
            GROUP BY no_w_id, no_d_id, no_o_id
        ) no
    WHERE o.o_w_id = no.no_w_id AND o.o_d_id = no.no_d_id AND o.o_id = no.no_o_id
    ) AS x
WHERE (o_carrier_id IS NULL AND count_no = 0) OR (o_carrier_id IS NOT NULL AND count_no != 0);

" >  ${sqldir}/condition5.sql
}

function prepare_condition67()
{
    [ -f ${sqldir}/condition67.sql ] && rm -f ${sqldir}/condition67.sql
    echo "SPOOL ./condition67.ret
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


SELECT * FROM (
    SELECT ol.ol_w_id, ol.ol_d_id, ol.ol_o_id, ol.ol_delivery_d, o.o_carrier_id
    FROM bmsql_order_line ol, bmsql_oorder o
    WHERE ol.ol_w_id = o.o_w_id AND ol.ol_d_id = o.o_d_id AND ol.ol_o_id = o.o_id
    ) AS x
WHERE (ol_delivery_d IS NULL AND o_carrier_id IS NOT NULL) OR (ol_delivery_d IS NOT NULL AND o_carrier_id IS NULL);

" >  ${sqldir}/condition67.sql
}

function prepare_condition8()
{
    [ -f ${sqldir}/condition8.sql ] && rm -f ${sqldir}/condition8.sql
    echo "SPOOL ./condition8.ret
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

" >  ${sqldir}/condition8.sql
}

function prepare_condition9()
{
    [ -f ${sqldir}/condition9.sql ] && rm -f ${sqldir}/condition9.sql
    echo "SPOOL ./condition9.ret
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

" >  ${sqldir}/condition9.sql
}

function prepare_condition10()
{
    [ -f ${sqldir}/condition10.sql ] && rm -f ${sqldir}/condition10.sql
    echo "SPOOL ./condition10.ret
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

" >  ${sqldir}/condition10.sql
}

function prepare_condition11()
{
    [ -f ${sqldir}/condition11.sql ] && rm -f ${sqldir}/condition11.sql
    echo "SPOOL ./condition11.ret
SELECT c1.c_w_id, c1.c_d_id, c1.c_id, c1.c_balance, c1.c_ytd_payment
FROM bmsql_customer c1,
    (
        SELECT c.c_w_id, c.c_d_id, c.c_id, sum(ol.ol_amount) ol_tot_amount
        FROM bmsql_customer c, bmsql_order_line ol, bmsql_oorder o
        WHERE c.c_w_id = ol.ol_w_id AND c.c_d_id = ol.ol_d_id AND o.o_w_id = c.c_w_id AND o_d_id = c.c_d_id AND o.o_c_id = c.c_id AND ol.ol_o_id = o.o_id AND ol.ol_delivery_d IS NOT NULL
        GROUP BY c.c_w_id, c.c_d_id, c.c_id
    ) AS t
WHERE t.c_w_id = c1.c_w_id AND t.c_d_id = c1.c_d_id AND t.c_id = c1.c_id AND c1.c_balance + c1.c_ytd_payment != t.ol_tot_amount;

" >  ${sqldir}/condition11.sql
}

function prepare_kill_script()
{
echo "#!/bin/bash
   ps ux | grep check_consis | grep -v grep | awk '{print $2}' | xargs kill -9
   ps ux | grep 'jTPCC' | grep -v grep | awk '{print $2}' | xargs kill -9
" > ${sqldir}/stoptest.sh
chmod +x ${sqldir}/stoptest.sh
}

function testcondition()
{
    local cond=$1
    local times=$2
    local ip=$3
    local port=$4
    local tag=$5
    local runsql=${sqldir}/${cond}_${tag}.sql
    local retfile=${logdir}/${cond}_${tag}.ret

    sed "s#SPOOL .*#SPOOL ${retfile}#" ${sqldir}/${cond}.sql > ${runsql}
    echo "SPOOL OFF" >> ${runsql}

    for((i=1;i<=times;i++))
    do
        echo "########## ${cond} [${tag}] current times: $i ##########"
        date '+%Y-%m-%d %H:%M:%S'
        ogsql ${dbuser}/${password}@${ip}:${port} -q -f ${runsql}

        if [ ! -f "${retfile}" ]; then
            echo "[FAIL] ${retfile} not found."
            continue
        fi

        if grep -qE "ERROR|OG-[0-9]+" "${retfile}"; then
            echo "[FAIL] ${cond} [${tag}] contains error:"
            grep -E "ERROR|OG-[0-9]+" "${retfile}"
            continue
        fi

        if ! grep -q "rows fetched" "${retfile}"; then
            echo "[FAIL] ${cond} [${tag}] no 'rows fetched' found."
            continue
        fi

        if grep -qE "[1-9][0-9]* rows fetched" "${retfile}"; then
            echo "[FAIL] ${cond} [${tag}] inconsistent:"
            grep -E "[1-9][0-9]* rows fetched" "${retfile}"
        else
            echo "[PASS] ${cond} [${tag}] consistent, 0 rows fetched."
        fi
    done
}

standby_ip=x.x.x.x
master_ip=x.x.x.x
dbuser=***
password=*******
dbport=****
sdbport=****
max_run_times=2

currdir=$(dirname "$(readlink -f "$0")")
sqldir=${currdir}/testsql
mkdir -p ${sqldir}
logdir=${sqldir}/log$(date '+%Y%m%d%H%M')
mkdir -p ${logdir}

prepare_condition1
prepare_condition2
prepare_condition3
prepare_condition4
prepare_condition5
prepare_condition67
prepare_condition8
prepare_condition9
prepare_condition10
prepare_condition11
prepare_kill_script

conditions=(condition1 condition2 condition3 condition4 condition5 condition67 condition8 condition9 condition10 condition11)
for cond in "${conditions[@]}"; do
    testcondition ${cond} ${max_run_times} ${standby_ip} ${sdbport} standby > ${logdir}/${cond}_standby.log 2>&1 &
    testcondition ${cond} ${max_run_times} ${master_ip} ${dbport} master > ${logdir}/${cond}_master.log 2>&1 &
done

wait
echo "=========================================="
echo "All consistency checks finished. Logs: ${logdir}"
echo "---------- Summary of failures ----------"
grep -h "\[FAIL\]" ${logdir}/*.log 2>/dev/null || echo "No failures."
