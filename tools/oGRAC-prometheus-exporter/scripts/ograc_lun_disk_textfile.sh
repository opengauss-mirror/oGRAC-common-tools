#!/usr/bin/env bash
set -euo pipefail

TEXTFILE_DIR="${NODE_EXPORTER_TEXTFILE_DIR:-/var/lib/node_exporter/textfile_collector}"
OUTPUT_FILE="${TEXTFILE_DIR}/ograc_lun_disks.prom"
LUN_DISKS="${OGRAC_LUN_DISKS:-}"

trim() {
  local value="$1"
  value="${value#"${value%%[![:space:]]*}"}"
  value="${value%"${value##*[![:space:]]}"}"
  printf '%s' "$value"
}

escape_label() {
  local value="$1"
  value="${value//\\/\\\\}"
  value="${value//\"/\\\"}"
  value="${value//$'\n'/ }"
  printf '%s' "$value"
}

if [[ -z "$LUN_DISKS" ]]; then
  echo "OGRAC_LUN_DISKS is required, for example: /dev/mapper/mpatha,/dev/mapper/mpathb,/dev/mapper/mpathc,/dev/mapper/mpathd" >&2
  exit 1
fi

mkdir -p "$TEXTFILE_DIR"
tmp_file="$(mktemp "${OUTPUT_FILE}.XXXXXX")"
trap 'rm -f "$tmp_file"' EXIT

IFS=',' read -r -a disk_specs <<< "$LUN_DISKS"
expected_total=0
present_total=0

{
  echo '# HELP ograc_lun_disk_present Whether an expected oGRAC LUN disk exists on this node (1 present, 0 missing).'
  echo '# TYPE ograc_lun_disk_present gauge'

  for raw_spec in "${disk_specs[@]}"; do
    spec="$(trim "$raw_spec")"
    if [[ -z "$spec" ]]; then
      continue
    fi

    expected_total=$((expected_total + 1))
    present=0
    matched_path=""

    if [[ "$spec" == *[\*\?\[]* ]]; then
      while IFS= read -r path; do
        if [[ -e "$path" ]]; then
          matched_path="$path"
          present=1
          break
        fi
      done < <(compgen -G "$spec" || true)
    elif [[ -e "$spec" ]]; then
      matched_path="$spec"
      present=1
    fi

    if [[ "$present" -eq 1 ]]; then
      present_total=$((present_total + 1))
    fi

    printf 'ograc_lun_disk_present{disk="%s",path="%s"} %d\n' \
      "$(escape_label "$spec")" \
      "$(escape_label "$matched_path")" \
      "$present"
  done

  echo '# HELP ograc_lun_disk_expected_total Number of expected oGRAC LUN disks on this node.'
  echo '# TYPE ograc_lun_disk_expected_total gauge'
  printf 'ograc_lun_disk_expected_total %d\n' "$expected_total"

  echo '# HELP ograc_lun_disk_present_total Number of present oGRAC LUN disks on this node.'
  echo '# TYPE ograc_lun_disk_present_total gauge'
  printf 'ograc_lun_disk_present_total %d\n' "$present_total"

  echo '# HELP ograc_lun_disk_all_present Whether all expected oGRAC LUN disks are present on this node (1 yes, 0 no).'
  echo '# TYPE ograc_lun_disk_all_present gauge'
  if [[ "$expected_total" -gt 0 && "$present_total" -eq "$expected_total" ]]; then
    echo 'ograc_lun_disk_all_present 1'
  else
    echo 'ograc_lun_disk_all_present 0'
  fi
} > "$tmp_file"

mv "$tmp_file" "$OUTPUT_FILE"
trap - EXIT
