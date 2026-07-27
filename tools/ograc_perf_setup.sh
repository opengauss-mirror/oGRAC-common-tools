#!/bin/bash
###############################################################################
# oGRAC Performance Test Environment Setup Script
#
# Automates OS optimization, NIC interrupt binding, database parameter
# configuration, database restart, and test user creation for oGRAC
# performance testing.
#
# Prerequisites:
#   - oGRAC two-node cluster installed and running
#   - Run as root for full functionality (OS + NIC + DB operations)
#   - Run as DB user for DB operations only (OS/NIC steps will be skipped)
#
# Usage:
#   ./ograc_perf_setup.sh [OPTIONS]
#
# Options:
#   --tpcc-password <pass>    TPCC user password (default: Huawei@123)
#   --data-buffer-size <sz>   DATA_BUFFER_SIZE (default: 768G)
#   --skip-os                 Skip OS optimization
#   --skip-nic                Skip NIC interrupt binding
#   --skip-db-config          Skip database parameter configuration
#   --skip-restart            Skip database restart
#   --skip-create-user        Skip test user creation
#   --dry-run                 Print actions without executing
#   -h, --help                Show this help message
#
# Note: Run this script on BOTH nodes (node 0 and node 1) to ensure all
#       parameters are applied and both databases are restarted.
###############################################################################

set -uo pipefail

#==============================================================================
# Configuration - MODIFY THESE FOR YOUR ENVIRONMENT
#==============================================================================
DB_USER="***"
NIC_INTERFACES="enp24s0f0"
TPCC_PASSWORD="***"
DATA_BUFFER_SIZE="768G"

#==============================================================================
# Runtime options (overridable via command line)
#==============================================================================
SKIP_OS=false
SKIP_NIC=false
SKIP_DB_CONFIG=false
SKIP_RESTART=false
SKIP_CREATE_USER=false
DRY_RUN=false

#==============================================================================
# Global variables (computed at runtime)
#==============================================================================
OGDB_DATA=""
INSTANCE_ID=""
LSNR_ADDR=""
CLUSTER_SIZE=0
TOTAL_CPUS=0
NUM_CLUSTERS=0
NUM_NUMA_NODES=0
CLUSTERS_PER_NODE=0
declare -a NIC_CPU_POOL=()
CPU_GROUP_INFO=""

#==============================================================================
# Temp directory for SQL files
#==============================================================================
TMP_DIR=$(mktemp -d /tmp/ograc_perf_XXXXXX)
chmod 755 "$TMP_DIR"
trap 'rm -rf "$TMP_DIR"' EXIT

#==============================================================================
# Helper functions
#==============================================================================

show_help() {
    cat << 'HELP'
Usage: ograc_perf_setup.sh [OPTIONS]

Options:
  --tpcc-password <pass>    TPCC user password (default: Huawei@123)
  --data-buffer-size <sz>   DATA_BUFFER_SIZE (default: 768G)
  --skip-os                 Skip OS optimization
  --skip-nic                Skip NIC interrupt binding
  --skip-db-config          Skip database parameter configuration
  --skip-restart            Skip database restart
  --skip-create-user        Skip test user creation
  --dry-run                 Print actions without executing
  -h, --help                Show this help message

Note: Run on BOTH nodes to ensure all parameters are applied.

Configuration (edit in script):
  DB_USER           Database install user
  NIC_INTERFACES    Network interfaces for interrupt binding
HELP
    exit 0
}

die() {
    echo "ERROR: $*" >&2
    exit 1
}

# Run a command as the DB user (su if root, direct otherwise).
# Uses -s /bin/bash to handle service accounts with /sbin/nologin shell.
# Sources .bashrc explicitly since login shell only sources .bash_profile.
run_as_db() {
    if [ "$(id -u)" -eq 0 ]; then
        su - "$DB_USER" -s /bin/bash -c '. ~/.bashrc 2>/dev/null; '"$*"
    else
        eval "$*"
    fi
}

# Get the IPv4 address of a network interface
get_iface_ip() {
    local iface=$1
    ip -o -4 addr show "$iface" 2>/dev/null | awk '{split($4,a,"/"); print a[1]}'
}

#==============================================================================
# Environment detection
#==============================================================================

# Get OGDB_DATA from DB_USER's environment (available after oGRAC installation)
# Tries multiple methods since OGDB_DATA may be set in .bashrc (not sourced by
# login shells) or .bash_profile (not sourced by non-login shells).
detect_ogdb_data() {
    # Already set in environment (e.g., running as DB_USER)?
    if [ -n "${OGDB_DATA:-}" ] && [ -f "${OGDB_DATA}/cfg/ogracd.ini" ]; then
        return
    fi

    if [ "$(id -u)" -eq 0 ]; then
        # Method 1: Login shell + explicit .bashrc source (covers both profiles)
        OGDB_DATA=$(su - "$DB_USER" -s /bin/bash -c '. ~/.bashrc 2>/dev/null; echo $OGDB_DATA' 2>/dev/null | tr -d '\r\n')

        # Method 2: From running ogracd process (-D parameter)
        if [ -z "$OGDB_DATA" ] || [ ! -f "${OGDB_DATA}/cfg/ogracd.ini" ]; then
            OGDB_DATA=$(ps -eo args 2>/dev/null | grep '[o]gracd' \
                | awk '{for(i=1;i<=NF;i++) if($i=="-D") print $(i+1)}' | head -1)
        fi
    fi

    if [ -z "${OGDB_DATA:-}" ]; then
        die "Cannot determine OGDB_DATA from ${DB_USER}'s environment or running process. Please ensure oGRAC is installed and running."
    fi

    if [ ! -f "$OGDB_DATA/cfg/ogracd.ini" ]; then
        die "ogracd.ini not found at $OGDB_DATA/cfg/ogracd.ini"
    fi
}

# Read INSTANCE_ID from ogracd.ini to determine which node we are on
detect_instance_id() {
    INSTANCE_ID=$(grep -E '^[[:space:]]*INSTANCE_ID[[:space:]]*=' "$OGDB_DATA/cfg/ogracd.ini" \
        | awk -F'=' '{gsub(/[[:space:]]/, "", $2); print $2}')

    if [ -z "$INSTANCE_ID" ]; then
        die "Cannot determine INSTANCE_ID from $OGDB_DATA/cfg/ogracd.ini"
    fi
}

#==============================================================================
# CPU topology computation
#==============================================================================

compute_cpu_topology() {
    local cluster_list

    # Read cluster_cpus_list for cpu0
    cluster_list=$(cat /sys/devices/system/cpu/cpu0/topology/cluster_cpus_list 2>/dev/null)
    if [ -z "$cluster_list" ]; then
        echo "ERROR: Cannot read /sys/devices/system/cpu/cpu0/topology/cluster_cpus_list" >&2
        echo "       This requires kernel support for CPU cluster topology." >&2
        exit 1
    fi

    # Parse "N-M" format to get cluster size
    if [[ "$cluster_list" == *-* ]]; then
        local c_start c_end
        c_start=${cluster_list%-*}
        c_end=${cluster_list#*-}
        CLUSTER_SIZE=$((c_end - c_start + 1))
    else
        CLUSTER_SIZE=1
    fi

    if [ "$CLUSTER_SIZE" -lt 4 ]; then
        die "Cluster size ($CLUSTER_SIZE) is too small for CPU_GROUP_INFO calculation. cluster_cpus_list=$cluster_list"
    fi

    TOTAL_CPUS=$(nproc)
    NUM_CLUSTERS=$((TOTAL_CPUS / CLUSTER_SIZE))

    if [ $((TOTAL_CPUS % CLUSTER_SIZE)) -ne 0 ]; then
        echo "WARNING: Total CPUs ($TOTAL_CPUS) not evenly divisible by cluster size ($CLUSTER_SIZE)"
    fi

    # Count NUMA nodes
    NUM_NUMA_NODES=$(ls -d /sys/devices/system/node/node[0-9]* 2>/dev/null | wc -l)
    if [ -z "$NUM_NUMA_NODES" ] || [ "$NUM_NUMA_NODES" -eq 0 ]; then
        echo "WARNING: No NUMA nodes detected, assuming 4"
        NUM_NUMA_NODES=4
    fi

    CLUSTERS_PER_NODE=$((NUM_CLUSTERS / NUM_NUMA_NODES))
    if [ "$CLUSTERS_PER_NODE" -eq 0 ]; then
        CLUSTERS_PER_NODE=1
    fi

    if [ $((NUM_CLUSTERS % NUM_NUMA_NODES)) -ne 0 ]; then
        echo "WARNING: Number of clusters ($NUM_CLUSTERS) not evenly divisible by NUMA nodes ($NUM_NUMA_NODES)"
    fi

    # Build NIC CPU pool: last 2 CPUs of each cluster
    NIC_CPU_POOL=()
    local i
    for ((i = 0; i < NUM_CLUSTERS; i++)); do
        local s=$((i * CLUSTER_SIZE))
        local e=$((s + CLUSTER_SIZE - 1))
        NIC_CPU_POOL+=("$((e - 1))" "$e")
    done

    # Compute CPU_GROUP_INFO
    compute_cpu_group_info
}

# Compute CPU_GROUP_INFO string based on NUMA cluster topology
#
# Strategy:
#   - Group CPUs by NUMA cluster
#   - Remove last 2 CPUs of each cluster (bound to NIC interrupts)
#   - Remove first CPU of each cluster
#   - For the first cluster of each NUMA node, remove first 3 CPUs instead of 1
#     (the first CPU of the cluster overlaps with the NUMA node's first 3 CPUs)
compute_cpu_group_info() {
    CPU_GROUP_INFO=""
    local i
    for ((i = 0; i < NUM_CLUSTERS; i++)); do
        local s=$((i * CLUSTER_SIZE))
        local e=$((s + CLUSTER_SIZE - 1))
        local ne=$((e - 2))   # Remove last 2 for NIC interrupts

        local ns
        if (( i % CLUSTERS_PER_NODE == 0 )); then
            # First cluster of NUMA node: remove first 3 CPUs
            ns=$((s + 3))
        else
            # Other clusters: remove first CPU
            ns=$((s + 1))
        fi

        if [ -n "$CPU_GROUP_INFO" ]; then
            CPU_GROUP_INFO="$CPU_GROUP_INFO "
        fi
        CPU_GROUP_INFO="${CPU_GROUP_INFO}${ns}-${ne}"
    done
}

# Compute LSNR_ADDR as "127.0.0.1,<IP1>,<IP2>,..." from NIC_INTERFACES
compute_lsnr_addr() {
    LSNR_ADDR="127.0.0.1"
    local iface iface_ip
    for iface in $NIC_INTERFACES; do
        iface_ip=$(get_iface_ip "$iface")
        if [ -n "$iface_ip" ]; then
            LSNR_ADDR="${LSNR_ADDR},${iface_ip}"
        else
            echo "  WARNING: No IPv4 address found for interface $iface"
        fi
    done
}

#==============================================================================
# Step 1: OS optimization
#==============================================================================

os_optimization() {
    echo "========================================"
    echo "Step 1: OS Optimization"
    echo "========================================"

    if [ "$(id -u)" -ne 0 ]; then
        echo "  WARNING: Not root, skipping OS optimization"
        return 0
    fi

    if $DRY_RUN; then
        echo "  [DRY RUN] systemctl stop irqbalance"
        echo "  [DRY RUN] echo 0 > /proc/sys/kernel/numa_balancing"
        echo "  [DRY RUN] echo never > /sys/kernel/mm/transparent_hugepage/enabled"
        echo "  [DRY RUN] echo never > /sys/kernel/mm/transparent_hugepage/defrag"
        return 0
    fi

    echo "  Disabling irqbalance..."
    systemctl stop irqbalance 2>/dev/null || true
    systemctl disable irqbalance 2>/dev/null || true

    echo "  Disabling numa_balancing..."
    echo 0 > /proc/sys/kernel/numa_balancing

    echo "  Disabling transparent huge pages..."
    echo never > /sys/kernel/mm/transparent_hugepage/enabled
    echo never > /sys/kernel/mm/transparent_hugepage/defrag

    echo "  Done"
}

#==============================================================================
# Step 2: NIC interrupt binding
#==============================================================================

bind_nic_interrupts() {
    echo "========================================"
    echo "Step 2: NIC Interrupt Binding"
    echo "========================================"

    if [ "$(id -u)" -ne 0 ]; then
        echo "  WARNING: Not root, skipping NIC binding"
        return 0
    fi

    echo "  Interfaces: $NIC_INTERFACES"
    echo "  NIC CPU pool (${#NIC_CPU_POOL[@]} CPUs): ${NIC_CPU_POOL[*]}"

    local iface
    for iface in $NIC_INTERFACES; do
        echo "  --- $iface ---"
        bind_single_nic "$iface"
    done
}

bind_single_nic() {
    local iface=$1

    # Set combined queues to maximum
    local max_combined
    max_combined=$(ethtool -l "$iface" 2>/dev/null \
        | awk 'BEGIN{s=0} /Pre-set maximums/{s=1} /Current hardware settings/{s=0} s&&/Combined:/{print $2; exit}')

    if [ -n "$max_combined" ] && [ "$max_combined" -gt 0 ] 2>/dev/null; then
        echo "    Max combined queues: $max_combined"
        if $DRY_RUN; then
            echo "    [DRY RUN] ethtool -L $iface combined $max_combined"
        else
            ethtool -L "$iface" combined "$max_combined" 2>/dev/null \
                || echo "    WARNING: Failed to set combined queues for $iface"
        fi
    else
        echo "    Could not determine max combined queues for $iface"
    fi

    # Get interrupt numbers for this interface
    local irqs
    irqs=$(grep "$iface" /proc/interrupts | awk -F: '{gsub(/^[[:space:]]+/,"",$1); print $1}')

    if [ -z "$irqs" ]; then
        echo "    WARNING: No interrupts found for $iface, try grep bus-info"
        local nic_bus_info
        nic_bus_info=$(ethtool -i "$iface" 2>/dev/null | awk 'BEGIN{s=0} /bus-info:/{print $2; exit}')
        irqs=$(grep "$nic_bus_info" /proc/interrupts | grep TxRx | awk -F: '{gsub(/^[[:space:]]+/,"",$1); print $1}')
        if [ -z "$irqs" ]; then
            echo "    WARNING: No interrupts found for $iface, may be mellox cx5 nic"
            return 0
        fi
    fi

    # Assign CPUs from pool cyclically
    local idx=0
    local pool_size=${#NIC_CPU_POOL[@]}
    local irq cpu
    for irq in $irqs; do
        cpu=${NIC_CPU_POOL[$((idx % pool_size))]}
        if $DRY_RUN; then
            echo "    [DRY RUN] echo $cpu > /proc/irq/$irq/smp_affinity_list"
        else
            echo "$cpu" > /proc/irq/$irq/smp_affinity_list 2>/dev/null \
                && echo "    IRQ $irq -> CPU $cpu" \
                || echo "    WARNING: Failed to set affinity for IRQ $irq"
        fi
        idx=$((idx + 1))
    done
}

#==============================================================================
# SQL execution with error checking
#==============================================================================

# Execute a SQL file via ogsql and check for errors.
# On failure, prints the failing output and SQL content to screen, returns 1.
execute_sql_file() {
    local sql_file=$1
    local desc=$2

    echo "  Executing SQL: $desc"

    if $DRY_RUN; then
        echo "    [DRY RUN] ogsql / as sysdba -q -f $sql_file"
        echo "    --- SQL content ---"
        cat "$sql_file" | sed 's/^/      /'
        return 0
    fi

    local output ret
    if [ "$(id -u)" -eq 0 ]; then
        output=$(su - "$DB_USER" -s /bin/bash -c ". ~/.bashrc 2>/dev/null; ogsql / as sysdba -q -f '$sql_file'" 2>&1)
    else
        output=$(ogsql / as sysdba -q -f "$sql_file" 2>&1)
    fi
    ret=$?

    # Check for errors: non-zero exit code or error patterns in output
    if [ $ret -ne 0 ] || echo "$output" | grep -qE "^ERROR:|^FATAL:|^OG-[0-9]|^ZS-[0-9]"; then
        echo "    FAILED!"
        echo "    Exit code: $ret"
        echo "    Output:"
        echo "$output" | sed 's/^/      /'
        echo ""
        echo "    SQL file content ($sql_file):"
        cat "$sql_file" | sed 's/^/      /'
        return 1
    fi

    echo "    OK"
    return 0
}

#==============================================================================
# Step 3: Database parameter configuration
#==============================================================================

set_db_parameters() {
    echo "========================================"
    echo "Step 3: Database Parameter Configuration"
    echo "========================================"

    # Compute LSNR_ADDR from configured NIC interfaces
    compute_lsnr_addr
    echo "  LSNR_ADDR:       $LSNR_ADDR"
    echo "  DATA_BUFFER_SIZE: $DATA_BUFFER_SIZE"
    echo "  CPU_GROUP_INFO:   $CPU_GROUP_INFO"

    # Write SQL file with all performance parameters
    local sql_file="$TMP_DIR/perf_params.sql"
    cat > "$sql_file" << EOFSQL
alter system set ENABLE_SYSDBA_REMOTE_LOGIN = TRUE;
alter system set ENABLE_SYS_REMOTE_LOGIN = TRUE;
alter system set _OPTIM_SUBQUERY_REWRITE = true;
alter system set CHECKPOINT_PERIOD = 60;
alter system set CHECKPOINT_PAGES = 2000000;
alter system set LOG_BUFFER_COUNT = 128;
alter system set _UNDO_ACTIVE_SEGMENTS = 1024;
alter system set UNDO_RETENTION_TIME = 60;
alter system set DATA_BUFFER_SIZE = '$DATA_BUFFER_SIZE';
alter system set ENABLE_MERGE_JOIN = false;
alter system set TIMED_STATS = false;
alter system set SQL_STAT = false;
alter system set STATS_LEVEL = basic;
alter system set JOB_QUEUE_PROCESSES = 0;
alter system set JOB_THREADS = 0;
alter system add LSNR_ADDR '$LSNR_ADDR';
alter system add hba entry 'host * 0.0.0.0/0';
alter system reload hba config;
alter system set BUF_POOL_NUM = 128;
alter system set UNDO_RESERVE_SIZE = 512;
alter system set _UNDO_AUTO_SHRINK = TRUE;
alter system set _UNDO_PERF_PREALLOC = TRUE;
alter system set _UNDO_PREALLOC_PAGES = 4000;
alter system set DTC_CKPT_NOTIFY_TASK_RATIO = 0.125;
alter system set DTC_CLEAN_EDP_TASK_RATIO = 0.125;
alter system set DTC_TXN_INFO_TASK_RATIO = 0.25;
alter system set AUDIT_LEVEL = 0;
alter system set CPU_GROUP_INFO = '$CPU_GROUP_INFO';
EOFSQL

    chmod 644 "$sql_file"

    execute_sql_file "$sql_file" "Performance Parameters" || exit 1
}

#==============================================================================
# Step 4: Database restart
#==============================================================================

restart_database() {
    echo "========================================"
    echo "Step 4: Database Restart (Node $INSTANCE_ID)"
    echo "========================================"

    if $DRY_RUN; then
        echo "  [DRY RUN] cms res -stop db -node $INSTANCE_ID"
        echo "  [DRY RUN] cms res -start dss -node $INSTANCE_ID"
        echo "  [DRY RUN] cms res -start db -node $INSTANCE_ID"
        return 0
    fi

    echo "  Stopping database on node $INSTANCE_ID..."
    run_as_db "cms res -stop db -node $INSTANCE_ID" 2>&1 || true
    sleep 3

    echo "  Starting DSS on node $INSTANCE_ID..."
    run_as_db "cms res -start dss -node $INSTANCE_ID" 2>&1 || true
    sleep 3

    echo "  Starting database on node $INSTANCE_ID..."
    run_as_db "cms res -start db -node $INSTANCE_ID" 2>&1

    # Wait for database to be ready
    echo "  Waiting for database to be ready..."
    local retries=30
    while [ $retries -gt 0 ]; do
        if run_as_db "ogsql / as sysdba -q -c 'select 1 from dual'" >/dev/null 2>&1; then
            echo "  Database is ready"
            return 0
        fi
        sleep 2
        retries=$((retries - 1))
    done

    echo "  WARNING: Database did not become ready within 60 seconds"
    echo "           Please check the database status manually."
    return 0
}

#==============================================================================
# Step 5: Create test database and user (node 0 only)
#==============================================================================

create_test_user() {
    echo "========================================"
    echo "Step 5: Create Test User (Node 0)"
    echo "========================================"

    local sql_file="$TMP_DIR/create_user.sql"
    cat > "$sql_file" << EOFSQL
create user TPCC identified by '$TPCC_PASSWORD';
grant create session to TPCC;
grant create table to TPCC;
grant dba to TPCC;
grant inherit privileges on user SYS to TPCC;
EOFSQL

    chmod 644 "$sql_file"

    execute_sql_file "$sql_file" "Create TPCC User" || exit 1
}

#==============================================================================
# Print configuration summary
#==============================================================================

print_summary() {
    echo ""
    echo "========================================"
    echo "Configuration Summary"
    echo "========================================"
    echo "  DB User:          $DB_USER"
    echo "  OGDB_DATA:        $OGDB_DATA"
    echo "  INSTANCE_ID:      $INSTANCE_ID"
    echo "  NIC Interfaces:   $NIC_INTERFACES"
    echo "  Cluster size:     $CLUSTER_SIZE CPUs"
    echo "  Total CPUs:       $TOTAL_CPUS"
    echo "  NUMA clusters:    $NUM_CLUSTERS"
    echo "  NUMA nodes:       $NUM_NUMA_NODES"
    echo "  Clusters/node:    $CLUSTERS_PER_NODE"
    echo "  NIC CPU pool:     ${#NIC_CPU_POOL[@]} CPUs"
    echo "  CPU_GROUP_INFO:   $CPU_GROUP_INFO"
    echo "  LSNR_ADDR:        $LSNR_ADDR"
    echo ""
    if [ "$INSTANCE_ID" = "0" ]; then
        echo "  This is node 0 - test user creation will be included."
    else
        echo "  This is node $INSTANCE_ID - test user creation will be skipped."
    fi
    echo ""
    echo "  NOTE: Run this script on BOTH nodes to ensure all"
    echo "        parameters are applied and both databases restarted."
    echo "========================================"
}

#==============================================================================
# Parse arguments
#==============================================================================

while [ $# -gt 0 ]; do
    case "$1" in
        --tpcc-password)    TPCC_PASSWORD="$2"; shift 2 ;;
        --data-buffer-size) DATA_BUFFER_SIZE="$2"; shift 2 ;;
        --skip-os)          SKIP_OS=true; shift ;;
        --skip-nic)         SKIP_NIC=true; shift ;;
        --skip-db-config)   SKIP_DB_CONFIG=true; shift ;;
        --skip-restart)     SKIP_RESTART=true; shift ;;
        --skip-create-user) SKIP_CREATE_USER=true; shift ;;
        --dry-run)          DRY_RUN=true; shift ;;
        -h|--help)          show_help ;;
        *)
            echo "Unknown option: $1" >&2
            echo "Use --help for usage." >&2
            exit 1
            ;;
    esac
done

#==============================================================================
# Main execution
#==============================================================================

echo "========================================"
echo "oGRAC Performance Test Environment Setup"
echo "========================================"

if [ "$(id -u)" -ne 0 ]; then
    echo "WARNING: Not running as root."
    echo "         OS optimization and NIC binding will be skipped."
    echo "         Run as root for full functionality."
    echo ""
fi

# Detect environment
detect_ogdb_data
detect_instance_id

# Compute CPU topology
compute_cpu_topology

# Compute LSNR_ADDR (needed for summary display)
compute_lsnr_addr

# Print summary before proceeding
print_summary

echo ""

# Step 1: OS optimization
if ! $SKIP_OS; then
    os_optimization
    echo ""
fi

# Step 2: NIC interrupt binding
if ! $SKIP_NIC; then
    bind_nic_interrupts
    echo ""
fi

# Step 3: Database parameter configuration
if ! $SKIP_DB_CONFIG; then
    set_db_parameters
    echo ""
fi

# Step 4: Database restart
if ! $SKIP_RESTART; then
    restart_database
    echo ""
fi

# Step 5: Create test user (node 0 only)
if [ "$INSTANCE_ID" = "0" ] && ! $SKIP_CREATE_USER; then
    create_test_user
    echo ""
elif [ "$INSTANCE_ID" != "0" ]; then
    echo "========================================"
    echo "Step 5: Create Test User - SKIPPED"
    echo "  (INSTANCE_ID=$INSTANCE_ID, only node 0 creates users)"
    echo "========================================"
    echo ""
fi

echo "========================================"
echo "Setup Complete"
echo "========================================"
