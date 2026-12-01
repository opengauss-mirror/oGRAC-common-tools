#!/usr/bin/env bash
# Linux / Bash 4+ / Python 3.8+。每组重装；首次可选编译；监测 Core 并生成周对比报告。
# 密码通过 --password 传入；未传时隐藏输入一次，报告与计数模式无需密码。
# 副作用：完整测试会重装 ograc 单节点数据库、修改权限和系统 Core 配置；仅用于授权测试实例。
set +x
set -Eeuo pipefail

BUILD_DIR=/data/ograc/oGRAC
REPORT_BUILD_DIR=
TEST_DIR=/home/regress/gauss100-oltp-testcase/Zengine_SQL_Testcase
REPORT_TEST_DIR=
INSTALL_DIR=/home/ograc/install
DB_USER=ograc
DB_GROUP=ograc
DB_CONNECT=
PASSWORD_INPUT=
PASSWORD_PROVIDED=0
NEED_COMPILE=0
USE_BISON=0
YAT_TIMEOUT=3600
# 首次安装失败后，最多再重试 10 次；每次重试前等待 10 秒。
INSTALL_MAX_RETRIES=10
INSTALL_RETRY_DELAY=10
CORE_DIR=/home/core
CORE_PATTERN_FILE=/proc/sys/kernel/core_pattern
CORE_PATTERN="$CORE_DIR/core-%e-%u-%s-%t-%h"
ARCH_ROOT=
ARCH_NAME=
BASELINE_ARG=
BASELINE_DIR=
REPORT_ONLY=
THRESHOLDS_FILE=
COUNT_SCHEDULE_FILES=()

SCHEDULE_LIST=(
    schedule/schedule_BusCon_1_CI11.schd
    schedule/schedule_BusCon_1_CI10.schd
    schedule/schedule_BusCon_1_CI12.schd
    schedule/schedule_BusCon_1_CI13.schd
    schedule/schedule_BusCon_1_CI6.schd
    schedule/schedule_BusCon_1_CI9.schd
    schedule/schedule_BusCon_2_CI10.schd
    schedule/schedule_BusCon_2_CI12.schd
    schedule/schedule_BusCon_1_SQKkiller.schd
    schedule/schedule_BusCon_2_CI11.schd
    schedule/schedule_BusCon_2_CI13.schd
    schedule/schedule_BusCon_2_CI15.schd
    schedule/schedule_BusCon_2_CI21.schd
    schedule/bus2_1_9_success.schd
    schedule/gs_schedule_sql_arm.schd
    schedule/schedule_BusCon_1_CI1.schd
    schedule/schedule_BusCon_1_CI15.schd
    schedule/schedule_BusCon_1_CI16.schd
    schedule/schedule_BusCon_1_CI2.schd
    schedule/schedule_BusCon_1_CI3.schd
    schedule/schedule_BusCon_1_CI4.schd
    schedule/schedule_BusCon_1_CI5.schd
    schedule/schedule_BusCon_1_CI8.schd
)

usage() {
    cat <<'HELP'
oGRAC 单节点全量 YAT 测试、归档及周报

用法：
  bash run_weekly_yat_single.sh [归档名称] [选项]             完整测试
  bash run_weekly_yat_single.sh --report-only 归档目录 [选项]  只重建报告
  bash run_weekly_yat_single.sh --count-schedule SCHD文件 ...  只统计用例数

运行模式与权限：
  完整测试：在专用单节点测试机以 root 启动；安装会终止并清理旧数据库。
    需要 Linux Bash 4+、Python 3.8+、flock、su 等；安装脚本要求 /bin/sh 兼容 Bash。
    SQL 和 YAT 切换到 ograc 登录环境并加载 ~/.bashrc，yat 必须在其 PATH 中可用。
  重建报告：需 Bash、Python 3.8+，本次归档可读写、对照归档可读；不要求 root/YAT/数据库。
  只统计：需 Bash、Python 3.8+ 和可读 SCHD；不连接数据库、不修改归档。
  帮助：-h、-help、--help 等价，直接退出，不要求 root 或 Python。

参数（DIR/FILE/SECONDS 均为紧随选项的独立参数）：
  --need_compile          第一组重装前编译一次 debug；别名 --need-compile，默认不编译
  --bison                 每组重装成功后启用并回读 use_bison_parser=true，默认不额外设置
  --password PASSWORD     数据库密码；未传时隐藏输入一次
  --build-dir DIR         编译目录，默认 /data/ograc/oGRAC；别名 --build_dir
  --test-dir DIR          用例目录，默认 /home/regress/gauss100-oltp-testcase/Zengine_SQL_Testcase
  --archive-root DIR      完整测试的归档根目录，默认 <用例目录>/archive
  --timeout SECONDS       每次 YAT 的 --timeout，正整数秒，默认 3600
  --baseline DIR          显式指定 Excel 基线归档；新测试默认选最近已结束的同清单归档
  --no-baseline           关闭 Excel 基线对比，仍生成“相比上次”明细和 Markdown 周报
  --thresholds FILE       阈值 JSON，可仅填写要覆盖的字段，默认值见下方
  --report-only DIR       用已有归档重建报告，不编译、安装或执行 YAT
  --count-schedule FILE   仅计数，可重复传入此选项分别统计多个文件；路径相对当前目录
  -h, -help, --help       显示本帮助
  --baseline 与 --no-baseline 互斥；--count-schedule 与 --report-only 互斥。
  编译、Bison 和 YAT 超时选项只影响完整测试，不会让重建/计数模式执行测试。

完整测试流程：
  按脚本内置 SCHEDULE_LIST 顺序执行 23 组；没有 --schedule 或 --no-report 参数。
  更换测试清单需修改 SCHEDULE_LIST；--count-schedule 不会运行所给 SCHD。
  开始前统计并保存全部 SCHD 快照；重复条目和 valid=false 均计数，不跨组去重。
  带 --need_compile 时仅第一组执行 sh build/local_install.sh compile -b debug。
  每组执行 install -u ograc；失败后间隔 10 秒重试，最多再重试 10 次，共 11 次尝试。
  安装后复制前置文件，可选设置 Bison，执行前置 SQL，再修改 cluster.sh 的指定 NUMA 块。
  普通前置 SQL 报错只记录警告；编译、安装、Bison 或文件配置失败则停止后续组。
  YAT 用例失败、超时或发现 Core 后仍继续下一组；每组 result 分开归档。
  完整测试设置 /home/core 为 777，core_pattern 为 /home/core/core-%e-%u-%s-%t-%h。
  YAT 期间新增/变化的 Core 或监测异常强制标红；只记录元数据，不复制 /home/core 文件。
  完整测试未传 --password 时提示“请输入数据库安装密码（注意用例执行调用的默认密码）：”。
  输入不回显，每次运行只输入一次；传入 --password 后不再提示。
  密码供各组前置 SQL 与 Bison 设置登录使用，须与 local_install.sh 的安装密码和用例配置一致。
  脚本不内置密码，不修改安装器或用例的密码配置。
  密码为空或未能读取时，在编译、重装及创建归档前退出；报告、计数和帮助模式无需输入。

归档和产物：
  归档名称须为单层目录名；省略时生成 full_年月日_时分秒_进程号，同名已存在即退出。
  weekly_report.xlsx 有四页：Schedule 对比、新增劣化明细（相比基线）、Core记录、相比上次劣化明细。
  汇总页共 15 列，按 schedule 文件名字典序排列；本周正确数、静态总数为两列数值，基线仍合并显示。
  “实际测试总数”列表示 SCHD 静态总数；分析优先级列和颜色保留，不影响展示排序。
  weekly_digest.md 保留固定基线和最近 5 次后续历史，显示两项劣化数及本周五项总量。
  weekly_details.zip 包含报告、白名单 TXT/CSV 和本次各组完整 result 目录树。
  result 内所有文件、隐藏项和空目录均保留，不按后缀、是否有 .diff 或连接错误筛选。
  result 外不打包安装/编译日志、归档 JSON、外部 Core、其他 ZIP、SCHD 快照或 preexisting_result。
  原始日志、JSON 和未入 ZIP 的文件仍留在归档，不删除。

基线、上次测试与重建：
  自动对照允许失败运行，但要求已结束且 SCHD 清单一致；“上次”独立选本次开始前最近一档。
  --report-only 默认复用 run.json.baseline（含原先无基线），不会自动改成最新一次测试。
  可用 --baseline/--no-baseline 改本次 Excel 基线，不回写 run.json，也不重置 Markdown 固定历史。
  Excel“上次”从当前归档父目录独立选择；Markdown 分别比较其固定基线和前次测试。
  Bison 开/关共用历史；同档重建不重复追加，旧档重建不引入未来运行、不修改其他归档。
  缺少结果时标明不可比较或不完整；没有对照不会被写成已确认无劣化。
  SCHD 总数优先用各归档已存计数，再读自身快照；历史仍缺失时显示 —，不借用本周 SCHD。
  仅本次报告归档仍缺计数时，可从 --test-dir、其 test_dir 或默认目录补算。
  Git 优先用原快照或成功补采缓存；缺失时按 --build-dir、归档 build_dir、默认目录补采。
  补采不是测试时版本；来源/错误留在 git_commit.txt 和 JSON，邮件正文只显示 Commit 与日期。

统计与明细：
  五项总量只累计本周：总数=sum(SCHD静态数)，实际=sum(YAT total)，正确=sum(correct)，
  失败=sum(total-correct)，阻塞=仅 yat_exit=4 各组的 sum(max(SCHD静态数-total,0))。
  已确认未启动组实际/正确/失败按 0；其余缺失项对应总量显示 —，不补 0。
  新增劣化按同 SCHD + result 相对路径匹配：本周有 .diff，对照无 .diff 且输出存在。
  明细每用例一行，仅对本周实际输出全文做不区分大小写的以下短语过滤：
    tcp connection is closed；tcp connection closed；Failed to establish tcp connection to；
    Connection refused, all hosts failed to connect
  过滤影响明细及 Markdown 劣化展示数，不改 YAT 正确/失败数、原始文件或 ZIP 内容。

阈值 JSON（只支持以下三个键，允许部分覆盖；2 表示 2%，不是 0.02）：
  {"yellow_percent": 2, "red_percent": 10, "time_correct_tolerance_percent": 2}
  正确数降幅或可比较耗时增幅达到 2% 标黄、10% 标红；百分比均相对基线值。
  耗时仅在正确数绝对偏差不超过基线的 2% 时参与；零/缺失基线不算百分比。
  yellow_percent > 0，red_percent >= yellow_percent，time_correct_tolerance_percent >= 0。
  无红行时，按正确数下降优先、再按耗时上升，最多将前三个黄色行升红。
  Core/执行异常独立标红；普通用例失败不因退出码 1 就强制标红。

脚本退出码：
  0：本模式正常完成；重建/计数成功不代表测试全通过，统计红黄本身不改变运行退出码。
  1：完整测试出现用例失败、执行/准备异常、Core 或监测异常等，已尽力保留报告。
  2：参数/环境检查或报告生成失败；130/143：收到 INT/TERM 中断。
  意外系统错误也可能保留原退出码；本脚本退出码与每组保存的 YAT 退出码不同。

常用示例（前三项在 root 环境执行；路径按实际环境替换）：
  bash run_weekly_yat_single.sh
  bash run_weekly_yat_single.sh weekly_test --need_compile --bison --archive-root /data/yat_archive
  bash run_weekly_yat_single.sh --need_compile --bison --password '数据库密码' --baseline /data/yat_archive/base
  bash run_weekly_yat_single.sh --report-only /data/yat_archive/weekly_test
  bash run_weekly_yat_single.sh --report-only /data/yat_archive/weekly_test --baseline /data/yat_archive/base
  bash run_weekly_yat_single.sh --report-only /data/yat_archive/weekly_test --no-baseline
  bash run_weekly_yat_single.sh --report-only /data/yat_archive/weekly_test --thresholds thresholds.json
  bash run_weekly_yat_single.sh --report-only /data/yat_archive/weekly_test --test-dir /data/testcases --build-dir /data/ograc/oGRAC
  bash run_weekly_yat_single.sh --count-schedule /data/testcases/schedule/a.schd --count-schedule /data/testcases/schedule/b.schd
  bash run_weekly_yat_single.sh -help
HELP
}

die() { printf '错误：%s\n' "$*" >&2; exit 2; }
while (($#)); do
    case "$1" in
        --need_compile|--need-compile) NEED_COMPILE=1; shift ;;
        --bison) USE_BISON=1; shift ;;
        --password)
            [[ $# -ge 2 && -n $2 ]] || die '--password 缺少密码'
            PASSWORD_INPUT=$2; PASSWORD_PROVIDED=1; shift 2 ;;
        --build-dir|--build_dir)
            [[ $# -ge 2 && -n $2 ]] || die "$1 缺少目录"
            BUILD_DIR=$2; REPORT_BUILD_DIR=$2; shift 2 ;;
        --test-dir)
            [[ $# -ge 2 && -n $2 ]] || die "$1 缺少目录"
            TEST_DIR=$2; REPORT_TEST_DIR=$2; shift 2 ;;
        --archive-root)
            [[ $# -ge 2 && -n $2 ]] || die "$1 缺少目录"
            ARCH_ROOT=$2; shift 2 ;;
        --timeout)
            [[ $# -ge 2 && $2 =~ ^[1-9][0-9]*$ ]] || die '--timeout 必须是正整数'
            YAT_TIMEOUT=$2; shift 2 ;;
        --baseline)
            [[ $# -ge 2 && -n $2 ]] || die "$1 缺少目录"
            [[ -z $BASELINE_ARG ]] || die '--baseline 与 --no-baseline 只能指定一次'
            BASELINE_ARG=$2; shift 2 ;;
        --no-baseline)
            [[ -z $BASELINE_ARG ]] || die '--baseline 与 --no-baseline 不能同时指定'
            BASELINE_ARG=__NONE__; shift ;;
        --thresholds)
            [[ $# -ge 2 && -n $2 ]] || die "$1 缺少文件"
            THRESHOLDS_FILE=$2; shift 2 ;;
        --report-only)
            [[ $# -ge 2 && -n $2 ]] || die "$1 缺少目录"
            REPORT_ONLY=$2; shift 2 ;;
        --count-schedule)
            [[ $# -ge 2 && -n $2 ]] || die "$1 缺少文件"
            COUNT_SCHEDULE_FILES+=("$2"); shift 2 ;;
        -h|-help|--help) usage; exit 0 ;;
        -*) die "未知参数：$1" ;;
        *) [[ -z $ARCH_NAME ]] || die '只能指定一个归档名称'; ARCH_NAME=$1; shift ;;
    esac
done

# 内嵌 Python 标准库工具；无需安装额外 Python 包。
helper() {
    python3 - "$@" <<'PY'
"""Small, dependency-free XLSX writer for the weekly YAT report.

Public API::

    write_xlsx(path, [{
        "name": "统计汇总",
        "widths": [36, 14, 14],
        "freeze_rows": 1,       # Number of top rows to freeze; default 0.
        "filter_row": 1,        # One-based header row; omit to disable.
        "rows": [
            {"height": 28, "cells": [
                {"value": "Schedule", "style": "header"},
                {"value": "正确数", "style": "header"},
                {"value": "正确率", "style": "header"},
            ]},
            {"cells": ["example.schd", 8,
                       {"value": 0.8, "style": "percent"}]},
        ],
    }])

Cells accept str, int, float, Decimal, bool, None, or a dict containing
``value`` and an optional ``style``. Strings are ALWAYS literal inlineStr
cells, including strings beginning with '='. No formulas or hyperlinks are
created. Numeric percentages are fractions (0.8 displays as 80.00%).

Styles: body, header, title, note, integer, decimal, percent, wrap, yellow,
red, yellow_integer, red_integer, yellow_decimal, red_decimal,
yellow_percent, red_percent, yellow_wrap, red_wrap, muted,
ratio_current, ratio_baseline, yellow_ratio_current, red_ratio_current,
yellow_ratio_baseline, red_ratio_baseline. Ratio styles use 14pt bold text;
current values are black, baseline values are dark gray (#595959).

XML-illegal control characters become visible \\xNN escapes. Illegal
surrogates/noncharacters become visible \\uNNNN escapes. This makes data
loss explicit. A cell exceeding 32767 UTF-16 code units AFTER this
conversion raises ValueError with its sheet/cell location; callers must
split long output across rows. The limit is deliberately conservative for
Excel versions that count a non-BMP character as two code units.

Uses Python 3 standard library only. An existing destination is replaced
atomically only after the complete workbook has been written.
"""

import math
import os
import re
import tempfile
import zipfile
from decimal import Decimal
from pathlib import Path
from xml.etree import ElementTree as ET


_MAIN_NS = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
_REL_NS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
_PACKAGE_REL_NS = "http://schemas.openxmlformats.org/package/2006/relationships"
_CONTENT_NS = "http://schemas.openxmlformats.org/package/2006/content-types"
_XML_NS = "http://www.w3.org/XML/1998/namespace"
_MAX_ROWS = 1048576
_MAX_COLUMNS = 16384
_MAX_CELL_UNITS = 32767
_MAX_CELL_LINE_FEEDS = 253
_ESCAPED_LITERAL = re.compile(r"_x[0-9a-fA-F]{4}_")
_ILLEGAL_XML = re.compile(r"[\x00-\x08\x0b\x0c\x0e-\x1f\ud800-\udfff\ufffe\uffff]")

# (name, fontId, fillId, numFmtId, wrap, borderId)
# Built-in Excel number formats: 1 = 0, 2 = 0.00, 10 = 0.00%.
_STYLE_DEFS = [
    ("body", 0, 0, 0, False, 1),
    ("header", 1, 3, 0, True, 1),
    ("title", 2, 2, 0, True, 0),
    ("note", 3, 4, 0, True, 0),
    ("integer", 0, 0, 1, False, 1),
    ("decimal", 0, 0, 2, False, 1),
    ("percent", 0, 0, 10, False, 1),
    ("wrap", 0, 0, 0, True, 1),
    ("yellow", 0, 5, 0, True, 1),
    ("red", 0, 6, 0, True, 1),
    ("yellow_integer", 0, 5, 1, False, 1),
    ("red_integer", 0, 6, 1, False, 1),
    ("yellow_decimal", 0, 5, 2, False, 1),
    ("red_decimal", 0, 6, 2, False, 1),
    ("yellow_percent", 0, 5, 10, False, 1),
    ("red_percent", 0, 6, 10, False, 1),
    ("yellow_wrap", 0, 5, 0, True, 1),
    ("red_wrap", 0, 6, 0, True, 1),
    ("muted", 3, 0, 0, True, 1),
    ("ratio_current", 4, 0, 0, False, 1),
    ("ratio_baseline", 5, 0, 0, False, 1),
    ("yellow_ratio_current", 4, 5, 0, False, 1),
    ("red_ratio_current", 4, 6, 0, False, 1),
    ("yellow_ratio_baseline", 5, 5, 0, False, 1),
    ("red_ratio_baseline", 5, 6, 0, False, 1),
]
STYLE_NAMES = tuple(item[0] for item in _STYLE_DEFS)
_STYLE_IDS = {name: index for index, name in enumerate(STYLE_NAMES)}


def _element(parent, tag, attributes=None, text=None):
    child = ET.SubElement(parent, tag, attributes or {})
    if text is not None:
        child.text = text
    return child


def _xml_bytes(root):
    return ET.tostring(root, encoding="utf-8", xml_declaration=True)


def _column_name(number):
    name = ""
    while number:
        number, remainder = divmod(number - 1, 26)
        name = chr(65 + remainder) + name
    return name


def _visible_escape(match):
    code = ord(match.group())
    return "\\x{:02X}".format(code) if code < 256 else "\\u{:04X}".format(code)


def truncate_cell_text(value):
    """Keep one output in one cell, with an explicit omission only at Excel limits."""
    # Normalize visible characters only. OOXML escaping is left to _cell_text().
    value = _ILLEGAL_XML.sub(_visible_escape, value)
    units = len(value.encode('utf-16-le')) // 2
    if units <= _MAX_CELL_UNITS and value.count('\n') <= _MAX_CELL_LINE_FEEDS:
        return value
    marker = ('\n\n【内容超过 Excel 单元格长度或换行上限，中间省略；'
              '完整输出见归档 comparison.json 或原始 result 文件】\n\n')
    unit_budget = _MAX_CELL_UNITS - len(marker.encode('utf-16-le')) // 2
    line_budget = _MAX_CELL_LINE_FEEDS - marker.count('\n')

    def take(characters, max_units, max_lines):
        kept, used_units, used_lines = [], 0, 0
        for char in characters:
            char_units, char_lines = (2 if ord(char) > 0xFFFF else 1), int(char == '\n')
            if used_units + char_units > max_units or used_lines + char_lines > max_lines:
                break
            kept.append(char)
            used_units += char_units
            used_lines += char_lines
        return kept, used_units, used_lines

    head, used_units, used_lines = take(iter(value), unit_budget // 2, line_budget // 2)
    tail, _, _ = take(reversed(value), unit_budget - used_units, line_budget - used_lines)
    return ''.join(head) + marker + ''.join(reversed(tail))


def _cell_text(value, location):
    value = _ILLEGAL_XML.sub(_visible_escape, value)
    units = len(value.encode("utf-16-le")) // 2
    if units > _MAX_CELL_UNITS:
        raise ValueError(
            "{}: cell text contains {} UTF-16 units (Excel maximum {}); "
            "split this output across multiple rows before write_xlsx()".format(
                location, units, _MAX_CELL_UNITS
            )
        )
    # Protect literal OOXML escape-looking strings from Excel decoding them.
    # Encode real CR only after this replacement to preserve CR/LF exactly.
    value = _ESCAPED_LITERAL.sub(lambda match: "_x005F_" + match.group()[1:], value)
    return value.replace("\r", "_x000D_")


def _finite_number(value, location):
    if isinstance(value, Decimal):
        finite = value.is_finite()
    elif isinstance(value, int):
        finite = True
    else:
        finite = math.isfinite(value)
    if not finite:
        raise ValueError("{}: Excel numeric cells cannot contain NaN or infinity".format(location))
    return str(value)


def _nonnegative_integer(value, label):
    if isinstance(value, bool) or not isinstance(value, int) or value < 0:
        raise ValueError("{} must be a nonnegative integer".format(label))
    return value


def _styles_xml():
    root = ET.Element("styleSheet", {"xmlns": _MAIN_NS})
    fonts = _element(root, "fonts", {"count": "6"})
    for size, color, bold in [(11, "FF243746", False), (11, "FFFFFFFF", True),
                              (18, "FFFFFFFF", True), (10, "FF526879", False),
                              (14, "FF000000", True), (14, "FF595959", True)]:
        font = _element(fonts, "font")
        _element(font, "sz", {"val": str(size)})
        _element(font, "color", {"rgb": color})
        _element(font, "name", {"val": "Microsoft YaHei"})
        _element(font, "family", {"val": "2"})
        if bold:
            _element(font, "b")
    fills = _element(root, "fills", {"count": "7"})
    for pattern in ["none", "gray125"]:
        _element(_element(fills, "fill"), "patternFill", {"patternType": pattern})
    for color in ["FF17354A", "FF285F7F", "FFEAF1F6", "FFFFE699", "FFFFB3B3"]:
        pattern = _element(_element(fills, "fill"), "patternFill", {"patternType": "solid"})
        _element(pattern, "fgColor", {"rgb": color})
        _element(pattern, "bgColor", {"indexed": "64"})
    borders = _element(root, "borders", {"count": "2"})
    for bordered in [False, True]:
        border = _element(borders, "border")
        for side in ["left", "right", "top", "bottom", "diagonal"]:
            edge = _element(border, side, {"style": "thin"} if bordered and side != "diagonal" else {})
            if bordered and side != "diagonal":
                _element(edge, "color", {"rgb": "FFD9E2E8"})
    base = _element(root, "cellStyleXfs", {"count": "1"})
    _element(base, "xf", {"numFmtId": "0", "fontId": "0", "fillId": "0", "borderId": "0"})
    formats = _element(root, "cellXfs", {"count": str(len(_STYLE_DEFS))})
    for name, font_id, fill_id, number_format, wrap, border_id in _STYLE_DEFS:
        attrs = {
            "numFmtId": str(number_format), "fontId": str(font_id),
            "fillId": str(fill_id), "borderId": str(border_id), "xfId": "0",
            "applyFont": "1", "applyFill": "1", "applyBorder": "1",
            "applyAlignment": "1", "applyNumberFormat": "1",
        }
        alignment = {"vertical": "top", "wrapText": "1" if wrap else "0"}
        if number_format:
            alignment["horizontal"] = "right"
        elif name.endswith(("ratio_current", "ratio_baseline")):
            alignment.update({"horizontal": "center", "vertical": "center"})
        elif name == "header":
            alignment["vertical"] = "center"
        _element(_element(formats, "xf", attrs), "alignment", alignment)
    names = _element(root, "cellStyles", {"count": "1"})
    _element(names, "cellStyle", {"name": "Normal", "xfId": "0", "builtinId": "0"})
    return _xml_bytes(root)


def _sheet_xml(sheet):
    name = sheet["name"]
    rows = list(sheet.get("rows", []))
    widths = list(sheet.get("widths", []))
    if len(rows) > _MAX_ROWS:
        raise ValueError("{}: Excel permits at most {} rows".format(name, _MAX_ROWS))
    prepared_rows = []
    max_columns = len(widths)
    for row_index, row in enumerate(rows, 1):
        if not isinstance(row, dict):
            raise TypeError("{} row {} must be a dict with 'cells'".format(name, row_index))
        cells = list(row.get("cells", []))
        max_columns = max(max_columns, len(cells))
        prepared_rows.append((row, cells))
    if max_columns > _MAX_COLUMNS:
        raise ValueError("{}: Excel permits at most {} columns".format(name, _MAX_COLUMNS))
    last_column = _column_name(max(1, max_columns))
    last_row = max(1, len(rows))
    freeze_rows = _nonnegative_integer(sheet.get("freeze_rows", 0), "freeze_rows")
    if freeze_rows >= _MAX_ROWS:
        raise ValueError("freeze_rows must be less than {}".format(_MAX_ROWS))
    filter_row = sheet.get("filter_row")
    if filter_row is not None:
        _nonnegative_integer(filter_row, "filter_row")
        if not 1 <= filter_row <= len(rows):
            raise ValueError("{}: filter_row must refer to an existing one-based row".format(name))
    root = ET.Element("worksheet", {"xmlns": _MAIN_NS})
    _element(root, "dimension", {"ref": "A1:{}{}".format(last_column, last_row)})
    views = _element(root, "sheetViews")
    view = _element(views, "sheetView", {"workbookViewId": "0", "showGridLines": "0"})
    if freeze_rows:
        _element(view, "pane", {"ySplit": str(freeze_rows),
                                "topLeftCell": "A{}".format(freeze_rows + 1),
                                "activePane": "bottomLeft", "state": "frozen"})
        _element(view, "selection", {"pane": "bottomLeft", "activeCell": "A{}".format(freeze_rows + 1),
                                     "sqref": "A{}".format(freeze_rows + 1)})
    _element(root, "sheetFormatPr", {"defaultRowHeight": "18"})
    if widths:
        columns = _element(root, "cols")
        for index, width in enumerate(widths, 1):
            if width is None:
                continue
            if isinstance(width, bool) or not isinstance(width, (int, float, Decimal)):
                raise ValueError("{}: column {} width must be numeric".format(name, index))
            _finite_number(width, "{} column width {}".format(name, index))
            if not 0 < width <= 255:
                raise ValueError("{}: column {} width must be in (0, 255]".format(name, index))
            _element(columns, "col", {"min": str(index), "max": str(index),
                                      "width": str(width), "customWidth": "1"})
    data = _element(root, "sheetData")
    for row_index, (row, cells) in enumerate(prepared_rows, 1):
        row_attrs = {"r": str(row_index)}
        if row.get("height") is not None:
            height = row["height"]
            if isinstance(height, bool) or not isinstance(height, (int, float, Decimal)):
                raise ValueError("{} row {}: height must be numeric".format(name, row_index))
            _finite_number(height, "{} row {} height".format(name, row_index))
            if not 0 < height <= 409:
                raise ValueError("{} row {}: height must be in (0, 409]".format(name, row_index))
            row_attrs.update({"ht": str(height), "customHeight": "1"})
        row_node = _element(data, "row", row_attrs)
        for column_index, cell in enumerate(cells, 1):
            reference = "{}{}".format(_column_name(column_index), row_index)
            location = "{}!{}".format(name, reference)
            if isinstance(cell, dict):
                value, style = cell.get("value"), cell.get("style", "body")
            else:
                value, style = cell, "body"
            if style not in _STYLE_IDS:
                raise ValueError("{}: unknown style {!r}; choose from {}".format(location, style, STYLE_NAMES))
            attrs = {"r": reference, "s": str(_STYLE_IDS[style])}
            if value is None:
                _element(row_node, "c", attrs)
            elif isinstance(value, str):
                attrs["t"] = "inlineStr"
                cell_node = _element(row_node, "c", attrs)
                inline = _element(cell_node, "is")
                _element(inline, "t", {"{" + _XML_NS + "}space": "preserve"}, _cell_text(value, location))
            elif isinstance(value, bool):
                attrs["t"] = "b"
                _element(_element(row_node, "c", attrs), "v", text="1" if value else "0")
            elif isinstance(value, (int, float, Decimal)):
                attrs["t"] = "n"
                _element(_element(row_node, "c", attrs), "v", text=_finite_number(value, location))
            else:
                raise TypeError("{}: unsupported cell type {}".format(location, type(value).__name__))
    if filter_row is not None:
        _element(root, "autoFilter", {"ref": "A{}:{}{}".format(filter_row, last_column, last_row)})
    _element(root, "pageMargins", {"left": "0.25", "right": "0.25", "top": "0.5", "bottom": "0.5",
                                   "header": "0.2", "footer": "0.2"})
    return _xml_bytes(root)


def write_xlsx(path, sheets):
    """Write sheets to an atomic .xlsx file; return its pathlib.Path.

    ``filter_row`` is a one-based header-row number, not a boolean.
    ``freeze_rows`` is the count of rows frozen at the top. Unknown cell
    styles, invalid sheet names, non-finite numbers and oversized cells
    fail explicitly instead of producing a partially valid workbook.
    """
    sheets = list(sheets)
    if not sheets:
        raise ValueError("An XLSX workbook must have at least one sheet")
    seen_names = set()
    sheet_files = []
    for sheet in sheets:
        if not isinstance(sheet, dict):
            raise TypeError("Each sheet must be a dict")
        name = sheet.get("name")
        if not isinstance(name, str) or not name.strip():
            raise ValueError("Sheet name must be a nonempty string")
        if len(name.encode("utf-16-le", errors="surrogatepass")) // 2 > 31:
            raise ValueError("Sheet name exceeds Excel's 31-character limit: {!r}".format(name))
        if re.search(r"[\[\]:*?/\\]", name) or _ILLEGAL_XML.search(name) or name.startswith("'") or name.endswith("'"):
            raise ValueError("Invalid Excel sheet name: {!r}".format(name))
        if name.casefold() in seen_names:
            raise ValueError("Duplicate Excel sheet name: {!r}".format(name))
        seen_names.add(name.casefold())
        sheet_files.append(_sheet_xml(sheet))

    workbook = ET.Element("workbook", {"xmlns": _MAIN_NS, "xmlns:r": _REL_NS})
    book_views = _element(workbook, "bookViews")
    _element(book_views, "workbookView", {"activeTab": "0"})
    sheets_node = _element(workbook, "sheets")
    relationships = ET.Element("Relationships", {"xmlns": _PACKAGE_REL_NS})
    content_types = ET.Element("Types", {"xmlns": _CONTENT_NS})
    _element(content_types, "Default", {"Extension": "rels", "ContentType": "application/vnd.openxmlformats-package.relationships+xml"})
    _element(content_types, "Default", {"Extension": "xml", "ContentType": "application/xml"})
    for part, content_type in [
        ("/xl/workbook.xml", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"),
        ("/xl/styles.xml", "application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"),
    ]:
        _element(content_types, "Override", {"PartName": part, "ContentType": content_type})
    for index, sheet in enumerate(sheets, 1):
        relation_id = "rId{}".format(index)
        _element(sheets_node, "sheet", {"name": sheet["name"], "sheetId": str(index), "r:id": relation_id})
        _element(relationships, "Relationship", {"Id": relation_id, "Type": _REL_NS + "/worksheet",
                                                 "Target": "worksheets/sheet{}.xml".format(index)})
        _element(content_types, "Override", {"PartName": "/xl/worksheets/sheet{}.xml".format(index),
                                             "ContentType": "application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"})
    _element(relationships, "Relationship", {"Id": "rId{}".format(len(sheets) + 1),
                                             "Type": _REL_NS + "/styles", "Target": "styles.xml"})
    package_relationships = ET.Element("Relationships", {"xmlns": _PACKAGE_REL_NS})
    _element(package_relationships, "Relationship", {"Id": "rId1", "Type": _REL_NS + "/officeDocument",
                                                     "Target": "xl/workbook.xml"})
    destination = Path(path)
    # Do not touch the destination until all input validation has succeeded.
    temporary_name = None
    try:
        with tempfile.NamedTemporaryFile(prefix=".yat_xlsx_", suffix=".tmp", dir=str(destination.parent), delete=False) as handle:
            temporary_name = handle.name
        with zipfile.ZipFile(temporary_name, "w", compression=zipfile.ZIP_DEFLATED) as archive:
            archive.writestr("[Content_Types].xml", _xml_bytes(content_types))
            archive.writestr("_rels/.rels", _xml_bytes(package_relationships))
            archive.writestr("xl/workbook.xml", _xml_bytes(workbook))
            archive.writestr("xl/_rels/workbook.xml.rels", _xml_bytes(relationships))
            archive.writestr("xl/styles.xml", _styles_xml())
            for index, contents in enumerate(sheet_files, 1):
                archive.writestr("xl/worksheets/sheet{}.xml".format(index), contents)
        os.replace(temporary_name, destination)
        temporary_name = None
    finally:
        if temporary_name is not None:
            try:
                os.unlink(temporary_name)
            except FileNotFoundError:
                pass
    return destination


"""Count declared YAT .schd case occurrences without executing test cases.

The official RegressLex/RegressParser allow whitespace and newlines between
cases and treat parentheses as case attributes. RegressionExecutor executes a
case before applying valid=false, so those occurrences remain in ``total``.
Reference: opengauss/Yat, commit 0d88d48f327a8005e7203a52cef493ebdcbc7eea,
yat-master/yat/{schedule-parser,framework}/src/main/kotlin/com/huawei/gauss/yat/.

Only test/group declarations are counted. Other directives are rejected rather
than silently omitting imported, setup, cleanup, or otherwise generated cases.
Empty declarations (including test:#comment) contribute zero occurrences.
"""
import collections
import hashlib
import pathlib
import re


class ScheduleCountError(ValueError):
    """The schedule cannot be counted safely with the supported grammar."""


class _ScheduleToken:
    __slots__ = ('kind', 'value', 'line', 'column')

    def __init__(self, kind, value, line, column):
        self.kind, self.value = kind, value
        self.line, self.column = line, column


def _schedule_error(source, token, message):
    raise ScheduleCountError('{}:{}:{}: {}'.format(source, token.line, token.column, message))


def _schedule_tokens(text, source):
    # Normalize newlines for locations only; count_schedule_bytes hashes the
    # original bytes before decoding, so BOM/CRLF are preserved in its digest.
    text = text.removeprefix('\ufeff') if hasattr(text, 'removeprefix') else text.lstrip('\ufeff')
    text = text.replace('\r\n', '\n').replace('\r', '\n')
    offset, line, column = 0, 1, 1
    length = len(text)
    while offset < length:
        char = text[offset]
        if char.isspace():
            offset += 1
            if char == '\n':
                line, column = line + 1, 1
            else:
                column += 1
            continue
        if char == '#':
            while offset < length and text[offset] != '\n':
                offset, column = offset + 1, column + 1
            continue
        start_line, start_column = line, column
        if char in ':=()':
            yield _ScheduleToken(char, char, line, column)
            offset, column = offset + 1, column + 1
            continue
        if char == "'":
            offset, column = offset + 1, column + 1
            value = []
            while offset < length and text[offset] != "'":
                char = text[offset]
                if char == '\\':
                    offset, column = offset + 1, column + 1
                    if offset >= length or text[offset] not in ("'", '\\'):
                        _schedule_error(source, _ScheduleToken('', '', line, column),
                                        "不支持的引号转义；仅支持 \\\\ 和 \\'")
                    char = text[offset]
                value.append(char)
                offset += 1
                if char == '\n':
                    line, column = line + 1, 1
                else:
                    column += 1
            if offset >= length:
                _schedule_error(source, _ScheduleToken('', '', start_line, start_column),
                                '单引号字符串未结束')
            offset, column = offset + 1, column + 1
            yield _ScheduleToken('word', ''.join(value), start_line, start_column)
            continue
        start = offset
        while (offset < length and not text[offset].isspace()
               and text[offset] not in ":=()'"):
            offset, column = offset + 1, column + 1
        value = text[start:offset]
        if value.startswith('------'):
            _schedule_error(source, _ScheduleToken('', value, start_line, start_column),
                            '不支持子测试套分隔符 ------，不能安全统计其展开次数')
        yield _ScheduleToken('word', value, start_line, start_column)
    yield _ScheduleToken('eof', '', line, column)


class _ScheduleCounter:
    def __init__(self, text, source):
        self.source = source
        self.tokens = list(_schedule_tokens(text, source))
        self.index = 0

    def peek(self, ahead=0):
        return self.tokens[min(self.index + ahead, len(self.tokens) - 1)]

    def take(self, kind, description):
        token = self.peek()
        if token.kind != kind:
            found = '文件结束' if token.kind == 'eof' else repr(token.value)
            _schedule_error(self.source, token, '需要{}，实际为{}'.format(description, found))
        self.index += 1
        return token

    def attributes(self):
        opening = self.take('(', "'('")
        attributes = {}
        while self.peek().kind != ')':
            if self.peek().kind == 'eof':
                _schedule_error(self.source, opening, '用例属性括号未结束，缺少 )')
            key = self.take('word', '属性名称')
            if self.peek().kind not in (':', '='):
                _schedule_error(self.source, self.peek(), '属性名称后需要 = 或 :')
            self.index += 1
            value = self.take('word', '属性值')
            if key.value in ('valid', 'diff') and value.value not in ('true', 'false'):
                _schedule_error(self.source, value, '{} 属性只能是 true 或 false'.format(key.value))
            if key.value == 'timeout' and not re.fullmatch(r'[+-]?\d+', value.value):
                _schedule_error(self.source, value, 'timeout 属性必须是整数')
            attributes[key.value] = value.value
        self.take(')', "')'")
        return attributes

    def count(self):
        names = collections.Counter()
        no_validation = 0
        groups, empty_groups = 0, 0
        while self.peek().kind != 'eof':
            directive = self.take('word', 'test: 或 group: 指令')
            self.take(':', "指令后的 ':'")
            if directive.value not in ('test', 'group'):
                _schedule_error(self.source, directive,
                                '不支持指令 {!r}，未进行可能漏项的统计；仅支持 test/group'.format(directive.value))
            groups += 1
            group_size = 0
            while self.peek().kind != 'eof':
                if self.peek().kind == 'word' and self.peek(1).kind == ':':
                    break
                case = self.take('word', '用例名称或下一个指令')
                if not case.value:
                    _schedule_error(self.source, case, '用例名称不能为空')
                attributes = self.attributes() if self.peek().kind == '(' else {}
                names[case.value] += 1
                group_size += 1
                no_validation += attributes.get('valid') == 'false'
            empty_groups += group_size == 0
        total = sum(names.values())
        return dict(total=total, unique_total=len(names),
                    duplicate_occurrences=total - len(names),
                    duplicate_name_total=sum(count > 1 for count in names.values()),
                    no_validation_total=no_validation, group_total=groups,
                    empty_group_total=empty_groups, source_path=self.source)


def parse_schedule(text, source='<text>'):
    """Count test/group case occurrences, retaining duplicates and valid=false."""
    if not isinstance(text, str):
        raise TypeError('parse_schedule 的 text 必须为字符串')
    return _ScheduleCounter(text, str(source)).count()


def decode_schedule_bytes(data, source='<bytes>'):
    """Decode the exact bytes that a caller may also save as a source snapshot."""
    if not isinstance(data, bytes):
        raise TypeError('调度文件内容必须为 bytes')
    try:
        return data.decode('utf-8-sig')
    except UnicodeDecodeError as error:
        raise ScheduleCountError('{}: 字节位置 {} 不是有效 UTF-8；未统计'.format(source, error.start)) from error


def count_schedule_bytes(data, source='<bytes>'):
    """Count and hash one byte buffer; never reread a changing input file."""
    result = parse_schedule(decode_schedule_bytes(data, source), source)
    result['sha256'] = hashlib.sha256(data).hexdigest()
    return result


def count_schedule(path):
    """Read once and return counts plus SHA-256 of the original file bytes."""
    source = pathlib.Path(path).absolute()
    return count_schedule_bytes(source.read_bytes(), str(source))


"""Read immutable YAT archives and prepare weekly comparisons and core metadata."""
if 'write_xlsx' not in globals():
    from xlsx_writer import write_xlsx, truncate_cell_text

import csv
import contextlib
import datetime
import json
import math
import os
import pathlib
import re
import sys
import unicodedata

if 'count_schedule' not in globals():
    from schedule_counter import count_schedule


_SCHEDULE_FALLBACK_STATE = None
REGRESSION_OUTPUT_FILTER_PHRASES = (
    'tcp connection is closed',
    'tcp connection closed',
    'failed to establish tcp connection to',
    'connection refused, all hosts failed to connect',
)


@contextlib.contextmanager
def schedule_count_fallback(test_dir):
    """Scope latest-SCHD fallback and its cache to one report generation."""
    global _SCHEDULE_FALLBACK_STATE
    previous = _SCHEDULE_FALLBACK_STATE
    _SCHEDULE_FALLBACK_STATE = (pathlib.Path(test_dir).resolve(), {})
    try:
        yield
    finally:
        _SCHEDULE_FALLBACK_STATE = previous


def _fallback_schedule_metadata(schedule):
    if _SCHEDULE_FALLBACK_STATE is None:
        return _schedule_total_metadata()
    root, cache = _SCHEDULE_FALLBACK_STATE
    if schedule not in cache:
        try:
            count = count_schedule(_child(root, schedule))
            cache[schedule] = dict(total=count['total'], source='最新 SCHD 补算', source_note='')
        except (OSError, ValueError) as error:
            print('提示：无法补算用例总数：' + str(error), file=sys.stderr)
            cache[schedule] = {}
    return _schedule_total_metadata(cache[schedule])


def _archive(path):
    path = pathlib.Path(path).absolute()
    if path.is_symlink() or not path.is_dir():
        raise ValueError('归档目录不存在或是符号链接：' + str(path))
    return path.resolve()


def _child(root, relative):
    """Never follow a path supplied by an archive outside its own directory."""
    relative = str(relative)
    parts = pathlib.PurePosixPath(relative).parts
    if (not relative or '\\' in relative or ':' in relative or
            pathlib.PurePosixPath(relative).is_absolute() or
            any(part in ('.', '..') for part in parts)):
        raise ValueError('归档包含不安全的相对路径：' + repr(relative))
    node = root
    for part in parts:
        node = node / part
        if node.is_symlink():
            raise ValueError('归档中不允许符号链接：' + str(node))
    try:
        node.resolve().relative_to(root.resolve())
    except ValueError:
        raise ValueError('归档路径越界：' + str(node))
    return node


def _number(value, integer=False):
    if value is None or isinstance(value, bool) or value in ('', 'NA', 'N/A'):
        return None
    try:
        number = float(value)
    except (TypeError, ValueError):
        return None
    if not math.isfinite(number) or number < 0:
        return None
    if integer:
        return int(number) if number.is_integer() else None
    return number


def _counts(record):
    return (record.get('correct') is not None and record.get('total') is not None
            and 0 <= record['correct'] <= record['total'] and record['total'] > 0)


def _exit_code(value):
    """Retain signed integer return codes; a signal return must not become unknown."""
    if value is None or isinstance(value, bool) or value in ('', 'NA', 'N/A'):
        return None
    if isinstance(value, int):
        return value
    if isinstance(value, str):
        return int(value.strip()) if re.fullmatch(r'[+-]?\d+', value.strip()) else None
    if isinstance(value, float) and math.isfinite(value) and value.is_integer():
        return int(value)
    return None


def _classify_yat(exit_code, correct, total):
    """Use the same exit/result classification in live runs and rebuilt reports."""
    if exit_code not in (0, 1):
        return 'YAT_ERROR'
    if correct is None or total is None or correct > total:
        return 'NO_RESULT'
    if total == 0:
        return 'EMPTY_SUITE'
    if exit_code == 1 and correct == total:
        return 'YAT_ERROR'
    if correct != total:
        return 'CASE_FAILED'
    return 'PASS'


def _effective_status(record, result_exists=None):
    original = record.get('status', 'UNKNOWN')
    exit_code = record.get('yat_exit')
    if exit_code is not None and exit_code not in (0, 1):
        return 'YAT_ERROR'
    # Repair the earlier blanket nonzero-exit classification. Keep explicit
    # setup/interruption/missing-result states, which carry independent evidence.
    if exit_code == 1 and original in ('PASS', 'CASE_FAILED', 'YAT_ERROR'):
        original = _classify_yat(exit_code, record.get('correct'), record.get('total'))
    if result_exists is False and original in ('PASS', 'CASE_FAILED', 'NO_RESULT', 'EMPTY', 'EMPTY_SUITE'):
        return 'RESULT_MISSING'
    return original


def _timestamp(value):
    try:
        return datetime.datetime.fromisoformat(str(value).replace('Z', '+00:00')).timestamp()
    except (TypeError, ValueError, OverflowError):
        return None


def _result_dir(run, record):
    folder = record.get('folder')
    if not folder:
        return None
    return _child(pathlib.Path(run['archive_path']), folder + '/result')


def _core_metadata(record):
    """Normalize recorded metadata only; never access a core's original path."""
    if 'core_events' not in record and 'core_detection' not in record:
        return [], None
    errors = []
    warnings = []
    source = record.get('core_events')
    events = []
    if not isinstance(source, list):
        errors.append('Core 文件记录不是有效列表')
    else:
        for index, source_event in enumerate(source, 1):
            if not isinstance(source_event, dict):
                errors.append('Core 文件记录第 {} 项格式无效'.format(index))
                continue
            event = dict(source_event)
            if not isinstance(event.get('path'), str) or not event['path']:
                errors.append('Core 文件记录第 {} 项缺少原路径'.format(index))
            for key in ('size_bytes', 'mtime_ns'):
                value = event.get(key)
                # Keep nanosecond integers exact; float normalization loses precision.
                if isinstance(value, bool) or not isinstance(value, int) or value < 0:
                    errors.append('Core 文件记录第 {} 项缺少有效 {}'.format(index, key))
            for key in ('mtime', 'first_seen_at', 'change'):
                if not isinstance(event.get(key), str) or not event[key]:
                    errors.append('Core 文件记录第 {} 项缺少有效 {}'.format(index, key))
            if not isinstance(event.get('still_present'), bool):
                errors.append('Core 文件记录第 {} 项缺少是否仍存在标记'.format(index))
            events.append(event)
    source_detection = record.get('core_detection')
    if not isinstance(source_detection, dict):
        state = 'error'
        errors.append('Core 检测状态缺失或格式无效')
    else:
        state = source_detection.get('state')
        if state not in ('complete', 'error', 'not_run'):
            state = 'error'
            errors.append('Core 检测状态无效')
        detection_errors = source_detection.get('errors', [])
        if not isinstance(detection_errors, list) or not all(isinstance(item, str) for item in detection_errors):
            errors.append('Core 检测错误记录格式无效')
        else:
            errors.extend(detection_errors)
        source_warnings = source_detection.get('warnings', [])
        if not isinstance(source_warnings, list) or not all(isinstance(item, str) for item in source_warnings):
            errors.append('Core 检测提示记录格式无效')
        else:
            warnings.extend(source_warnings)
    if state == 'not_run' and events:
        errors.append('Core 状态为未执行但存在文件记录')
    if errors:
        state = 'error'
    if state == 'error' and not errors:
        errors.append('Core 检测未正常完成，未提供详细原因')
    return events, dict(state=state, errors=errors, warnings=warnings)


def _schedule_total_metadata(*sources):
    """Static SCHD counts are display metadata, never YAT executed counts."""
    candidates = []
    for source in sources:
        if not isinstance(source, dict):
            continue
        metadata = dict(schedule_total=_number(source.get('total'), integer=True),
                        schedule_total_source=source.get('source') if isinstance(source.get('source'), str) else None,
                        schedule_total_note=source.get('source_note') if isinstance(source.get('source_note'), str) else None)
        if metadata['schedule_total'] is not None:
            return metadata
        candidates.append(metadata)
    return next((item for item in candidates if item['schedule_total_note'] or item['schedule_total_source']),
                dict(schedule_total=None, schedule_total_source=None, schedule_total_note=None))


def _saved_schedule_metadata(root, schedule, *sources):
    """Recover a missing count only from SCHD bytes inside this archive."""
    paths = [source['snapshot_path'] for source in sources
             if isinstance(source, dict) and isinstance(source.get('snapshot_path'), str)
             and source['snapshot_path']]
    paths.append('schedule_snapshots/' + schedule)
    missing = _schedule_total_metadata()
    for relative in dict.fromkeys(paths):
        try:
            snapshot = _child(root, relative)
            if not snapshot.exists():
                continue
            count = count_schedule(snapshot)
            return _schedule_total_metadata(dict(total=count['total'], source='归档 SCHD 快照补算', source_note=''))
        except (OSError, ValueError) as error:
            note = '无法读取或统计归档 SCHD 快照：' + str(error)
            print('提示：' + note, file=sys.stderr)
            missing = _schedule_total_metadata(dict(source='归档 SCHD 快照补算', source_note=note))
    return missing


def load_run(archive_path, *, allow_current_fallback=False):
    """Read an archive independently; latest SCHD fallback is opt-in for the current run."""
    root = _archive(archive_path)
    manifest = _child(root, 'run.json')
    if manifest.is_file():
        with manifest.open(encoding='utf-8-sig') as stream:
            raw = json.load(stream)
        if raw.get('schema') != 2 or not isinstance(raw.get('records'), list):
            raise ValueError('不支持的 run.json 格式：' + str(manifest))
        schedules = raw.get('schedules')
        if not isinstance(schedules, list) or not all(isinstance(s, str) and s for s in schedules):
            raise ValueError('run.json 缺少有效 schedule 清单')
        records = [dict(record) for record in raw['records']]
        run = dict(raw)
        run.update(source_format='json', schedules=schedules, records=records)
    else:
        csv_path = _child(root, 'yat_result_stat_once.csv')
        if not csv_path.is_file():
            raise ValueError('归档缺少 run.json 或 yat_result_stat_once.csv：' + str(root))
        with csv_path.open(encoding='utf-8-sig', newline='') as stream:
            reader = csv.DictReader(stream)
            required = {'Schedule文件', '正确数', '状态', '日志目录'}
            fields = set(reader.fieldnames or [])
            if not required.issubset(fields) or not fields.intersection(('总数', 'YAT已执行数')):
                raise ValueError('旧 CSV 缺少必要列：' + str(csv_path))
            records = []
            for index, row in enumerate(reader, 1):
                records.append(dict(
                    schedule=row['Schedule文件'], index=index, folder=row['日志目录'],
                    started_at=row.get('开始时间'), finished_at=row.get('结束时间'),
                    correct=row['正确数'], total=row.get('YAT已执行数', row.get('总数')), yat_seconds=None,
                    schedule_total=row.get('用例总数', row.get('schedule_total')),
                    schedule_total_source=row.get('用例总数来源', row.get('schedule_total_source')),
                    schedule_total_note=row.get('用例总数说明', row.get('schedule_total_note')),
                    status=row['状态'], yat_exit=row.get('YAT退出码')))
        listing = _child(root, 'executed_schedule_list.txt')
        content = listing.read_text(encoding='utf-8-sig') if listing.is_file() else ''
        finish = re.search(r'^(?:执行完成时间|提前结束时间)[：:][ \t]*([^；;\r\n]+)', content, re.M)
        start = re.search(r'^执行开始时间[：:]\s*(.+)$', content, re.M)
        run = dict(schema=1, source_format='legacy_csv', records=records,
                   schedules=[r['schedule'] for r in records],
                   started_at=start.group(1).strip() if start else None,
                   finished_at=finish.group(1).strip() if finish else None,
                   complete=bool(finish and '提前结束时间' not in content))
    run['archive_path'] = str(root)
    schedules = run['schedules']
    if len(set(schedules)) != len(schedules):
        raise ValueError('归档 schedule 清单有重复，不能唯一匹配：' + str(root))
    schedule_counts = run.get('schedule_counts') or {}
    if not isinstance(schedule_counts, dict):
        raise ValueError('归档 schedule_counts 不是有效映射：' + str(root))
    sidecar_path = _child(root, 'schedule_counts.json')
    sidecar_counts = {}
    if sidecar_path.exists():
        with sidecar_path.open(encoding='utf-8-sig') as stream:
            sidecar = json.load(stream)
        if (not isinstance(sidecar, dict) or sidecar.get('schema') != 1 or
                not isinstance(sidecar.get('counts'), dict)):
            raise ValueError('不支持的 schedule_counts.json 格式：' + str(sidecar_path))
        sidecar_counts = sidecar['counts']
    # Include metadata for listed schedules whose YAT record is missing, without
    # synthesizing records or changing their execution classification.
    run['_schedule_totals'] = {
        schedule: _schedule_total_metadata(schedule_counts.get(schedule), sidecar_counts.get(schedule))
        for schedule in schedules}
    seen = set()
    for record in run['records']:
        schedule = record.get('schedule')
        if schedule not in schedules or schedule in seen:
            raise ValueError('归档记录 schedule 未在清单内或重复：' + str(schedule))
        seen.add(schedule)
        for name in ('correct', 'total'):
            record[name] = _number(record.get(name), integer=True)
        record.update(_schedule_total_metadata(
            schedule_counts.get(schedule),
            dict(total=record.get('schedule_total'), source=record.get('schedule_total_source'),
                 source_note=record.get('schedule_total_note')),
            sidecar_counts.get(schedule)))
        run['_schedule_totals'][schedule] = {name: record[name] for name in (
            'schedule_total', 'schedule_total_source', 'schedule_total_note')}
        record['yat_exit'] = _exit_code(record.get('yat_exit'))
        record['yat_seconds'] = (_number(record.get('yat_seconds'))
                                 if run['source_format'] == 'json' else None)
        record['core_events'], record['core_detection'] = _core_metadata(record)
        if record.get('folder'):
            _result_dir(run, record)
    for schedule, metadata in run['_schedule_totals'].items():
        if metadata['schedule_total'] is None:
            recovered = _saved_schedule_metadata(root, schedule, schedule_counts.get(schedule),
                                                 sidecar_counts.get(schedule))
            if recovered['schedule_total'] is not None or recovered['schedule_total_note']:
                metadata.update(recovered)
            if (metadata['schedule_total'] is None and allow_current_fallback
                    and not recovered['schedule_total_note']):
                metadata.update(_fallback_schedule_metadata(schedule))
    for record in run['records']:
        if record['schedule_total'] is None:
            record.update(run['_schedule_totals'][record['schedule']])
    return run


def _baseline_eligible(run, schedules):
    # A finished weekly run is useful even when some schedules failed or never
    # ran. Missing data is handled per schedule; do not fall back to an older week.
    return (_timestamp(run.get('finished_at')) is not None
            and set(run['schedules']) == set(schedules))


def choose_baseline(archive_root, explicit, schedules, exclude):
    """Return the latest ended compatible run, regardless of test outcome."""
    excluded = pathlib.Path(exclude).resolve() if exclude else None
    if explicit:
        candidate = _archive(explicit)
        if excluded is not None and (candidate == excluded or candidate in excluded.parents or excluded in candidate.parents):
            raise ValueError('本次归档与基线不能相同或互相嵌套')
        run = load_run(candidate)
        if not _baseline_eligible(run, schedules):
            raise ValueError('指定基线尚未结束、结束时间无效或 schedule 清单不匹配：' + str(candidate))
        return candidate
    cutoff = None
    if excluded is not None and excluded.is_dir():
        try:
            excluded_run = load_run(excluded)
            cutoff = _timestamp(excluded_run.get('started_at'))
            if cutoff is None:
                cutoff = _timestamp(excluded_run.get('finished_at'))
        except (ValueError, OSError, TypeError, KeyError):
            # A fresh destination may not yet contain its initial run manifest.
            pass
    root = pathlib.Path(archive_root)
    if not root.exists():
        return None
    root = _archive(root)
    candidates = []
    # Enumerate directories without individually probing unrelated files (e.g. core dumps).
    with os.scandir(root) as entries:
        archive_paths = [pathlib.Path(entry.path) for entry in entries
                         if not entry.is_symlink() and entry.is_dir(follow_symlinks=False)]
    for path in archive_paths:
        resolved = path.resolve()
        if excluded is not None and (resolved == excluded or resolved in excluded.parents or excluded in resolved.parents):
            continue
        try:
            run = load_run(path)
            finished = _timestamp(run.get('finished_at'))
            if _baseline_eligible(run, schedules) and (cutoff is None or finished < cutoff):
                candidates.append((finished, str(path), path))
        except (ValueError, OSError, TypeError, KeyError, json.JSONDecodeError):
            continue
    return max(candidates)[2] if candidates else None


def _diff_paths(result):
    if result is None or not result.is_dir():
        return []
    found = []
    for parent, dirs, files in os.walk(result, followlinks=False):
        for name in dirs + files:
            node = pathlib.Path(parent) / name
            if node.is_symlink():
                raise ValueError('result 中不允许符号链接：' + str(node))
        for name in files:
            if name.endswith('.diff'):
                node = pathlib.Path(parent) / name
                if not node.is_file():
                    raise ValueError('diff 不是普通文件：' + str(node))
                found.append(node.relative_to(result).as_posix())
    return sorted(found)


def _read_output(path):
    # Invalid UTF-8 bytes remain visible as escaped bytes instead of disappearing.
    return path.read_bytes().decode('utf-8', errors='backslashreplace')


def _thresholds(values):
    keys = ('yellow_percent', 'red_percent', 'time_correct_tolerance_percent')
    result = {}
    for key in keys:
        number = _number(values.get(key))
        if number is None:
            raise ValueError('缺少有效颜色阈值：' + key)
        result[key] = number
    if result['yellow_percent'] <= 0 or result['red_percent'] < result['yellow_percent']:
        raise ValueError('颜色阈值必须满足 0 < 黄色阈值 <= 红色阈值')
    return result


def _execution_reasons(record, result):
    """Explain execution failures independently from result counts and comparisons."""
    status = _effective_status(record, result is not None and result.is_dir())
    exit_code = record.get('yat_exit')
    reasons = []
    if exit_code is not None and exit_code not in (0, 1):
        reasons.append('YAT 执行异常，退出码为 {}；汇总可能只覆盖部分用例，强制标红；归档状态为 {}'.format(
            exit_code, record.get('status', 'UNKNOWN')))
    status_reasons = {
        'SETUP_FAILED': '编译、安装或用例前置操作失败（SETUP_FAILED），本组未完成 YAT 测试',
        'INSTALL_FAILED': '数据库安装失败（INSTALL_FAILED），本组未完成 YAT 测试',
        'COMPILE_FAILED': '数据库编译失败（COMPILE_FAILED），本组未完成 YAT 测试',
        'NOT_RUN': '本组未执行（NOT_RUN），没有本周测试结果',
        'NO_RESULT': 'YAT 未输出可解析的 Testing Result 汇总（NO_RESULT）',
        'EMPTY': 'YAT 执行用例数为 0（EMPTY），未完成有效测试',
        'EMPTY_SUITE': 'YAT 执行用例数为 0（EMPTY_SUITE），未完成有效测试',
        'INTERRUPTED': '本组执行被中断（INTERRUPTED），结果不完整',
        'RESULT_MISSING': '本组 result 结果目录未生成或归档缺失（RESULT_MISSING）',
    }
    if status in status_reasons:
        reasons.append(status_reasons[status])
    elif status == 'YAT_ERROR':
        if exit_code == 1:
            reasons.append('YAT 退出码为 1，但汇总未报告失败用例，返回码与汇总不一致；按执行异常标红，不据此断言超时')
        elif exit_code in (None, 0):
            reasons.append('归档标记 YAT_ERROR，按 YAT 执行异常强制标红（退出码{}）'.format(
                '未知' if exit_code is None else '为 0'))
    elif status not in ('PASS', 'CASE_FAILED'):
        reasons.append('无法确认本组执行成功：未知执行状态 {}'.format(status))
    before_yat = status in ('SETUP_FAILED', 'INSTALL_FAILED', 'COMPILE_FAILED', 'NOT_RUN', 'INTERRUPTED')
    if not _counts(record) and not before_yat and status not in ('NO_RESULT', 'EMPTY', 'EMPTY_SUITE'):
        if record.get('total') == 0:
            reasons.append('YAT 执行用例数为 0，未完成有效测试')
        elif record.get('correct') is None or record.get('total') is None:
            reasons.append('未提取到有效 Testing Result 正确数和总数，无法确认用例执行完整')
        else:
            reasons.append('Testing Result 正确数与总数不合法，无法确认用例执行完整')
    if (result is None or not result.is_dir()) and not before_yat and status != 'RESULT_MISSING':
        reasons.append('本组 result 结果目录未生成或归档缺失（RESULT_MISSING）')
    return reasons


def compare_runs(current_dir, baseline_dir, thresholds):
    thresholds = _thresholds(thresholds)
    current = load_run(current_dir, allow_current_fallback=True)
    baseline = load_run(baseline_dir) if baseline_dir else None
    if baseline:
        current_path, baseline_path = pathlib.Path(current['archive_path']), pathlib.Path(baseline['archive_path'])
        if current_path == baseline_path or current_path in baseline_path.parents or baseline_path in current_path.parents:
            raise ValueError('本次归档与基线不能相同或互相嵌套')
    current_map = {r['schedule']: r for r in current['records']}
    baseline_map = {r['schedule']: r for r in baseline['records']} if baseline else {}
    summary, regressions, unbased_cases = [], [], []
    for schedule in current['schedules']:
        record = current_map.get(schedule, {'schedule': schedule, 'status': 'NOT_RUN'})
        previous = baseline_map.get(schedule)
        core_events = record.get('core_events', [])
        core_detection = record.get('core_detection')
        core_count = (len(core_events) if core_detection is not None and
                      core_detection['state'] != 'not_run' else None)
        if core_detection is not None and core_detection['state'] == 'error' and not core_events:
            core_count = None
        original_status = record.get('status', 'UNKNOWN')
        yat_exit = record.get('yat_exit')
        result = _result_dir(current, record)
        row = dict(schedule=schedule,
                   status=_effective_status(record, result is not None and result.is_dir()),
                   original_status=original_status, yat_exit=yat_exit,
                   current_correct=record.get('correct'), current_total=record.get('total'),
                   current_schedule_total=current['_schedule_totals'][schedule]['schedule_total'],
                   current_schedule_total_source=current['_schedule_totals'][schedule]['schedule_total_source'],
                   current_schedule_total_note=current['_schedule_totals'][schedule]['schedule_total_note'],
                   current_yat_seconds=record.get('yat_seconds'),
                   baseline_correct=previous.get('correct') if previous else None,
                   baseline_total=previous.get('total') if previous else None,
                   baseline_schedule_total=(baseline['_schedule_totals'].get(schedule, {}).get('schedule_total')
                                            if baseline else None),
                   baseline_schedule_total_source=(baseline['_schedule_totals'].get(schedule, {}).get('schedule_total_source')
                                                   if baseline else None),
                   baseline_schedule_total_note=(baseline['_schedule_totals'].get(schedule, {}).get('schedule_total_note')
                                                 if baseline else None),
                   baseline_yat_seconds=previous.get('yat_seconds') if previous else None,
                   baseline_status=_effective_status(previous) if previous else None,
                   baseline_yat_exit=previous.get('yat_exit') if previous else None,
                   correct_delta_percent=None, time_delta_seconds=None, time_delta_percent=None,
                   time_comparable=False, degradation_percent=None, exception=False,
                   promoted=False, initial_color='none',
                   core_count=core_count, core_events=core_events, core_detection=core_detection,
                   new_regressions=0, hidden_regressions=0, displayed_regressions=0,
                   unbased_cases=0, color='none', reasons=[])
        severity = 0
        previous_result = _result_dir(baseline, previous) if previous else None
        if core_events:
            severity = 2
            row['exception'] = True
            row['reasons'].append('YAT 期间发现 {} 份 Core 文件记录，强制标红；仅归档元数据'.format(len(core_events)))
        if core_detection is not None and core_detection['state'] == 'error':
            severity = 2
            row['exception'] = True
            row['reasons'].append('Core 检测异常，无法确认是否存在遗漏；完整错误见 Core记录 页')
        execution_reasons = _execution_reasons(record, result)
        if execution_reasons:
            severity = 2
            row['exception'] = True
            row['reasons'].extend(execution_reasons)
        if yat_exit == 1 and row['status'] == 'CASE_FAILED':
            row['reasons'].append('YAT 返回用例失败（退出码 1），不因普通失败强制标红；按统计比较和排序规则处理')
        for label, prefix in [('本周', 'current')] + ([('基线', 'baseline')] if baseline else []):
            if row[prefix + '_schedule_total'] is None:
                row['reasons'].append(label + '用例总数未取得')
        if (row['current_schedule_total'] is not None and row['baseline_schedule_total'] is not None
                and row['current_schedule_total'] != row['baseline_schedule_total']):
            row['reasons'].append('计划用例总数变化（基线 {} → 本周 {}，分别使用各自记录，不独立判定劣化）'.format(
                row['baseline_schedule_total'], row['current_schedule_total']))
        if previous:
            previous_exit = previous.get('yat_exit')
            previous_status = _effective_status(previous)
            if previous_exit is not None and previous_exit not in (0, 1):
                row['reasons'].append('基线该组 YAT 退出码为 {}（{}），按上次已记录数据比较，可能仅有部分结果'.format(
                    previous_exit, previous_status))
            elif previous_status not in ('PASS', 'CASE_FAILED'):
                row['reasons'].append('基线该组状态为 {}，按上次已记录数据比较，缺失项不参与比较'.format(previous_status))
            if (previous.get('core_detection') or {}).get('state') == 'error':
                row['reasons'].append('基线该组 Core 检测异常；仍比较已保存测试数据，不据此认定本周异常')
            if previous_result is None or not previous_result.is_dir():
                row['reasons'].append('基线该组 result 目录缺失，不比较用例输出；已保存统计仍可比较')
        if baseline is None:
            row['reasons'].append('本次未使用基线；仅展示本周')
        elif previous is None or not _counts(previous):
            row['reasons'].append('基线缺少此 schedule 的有效统计')
        else:
            if _counts(record):
                if previous['correct'] > 0:
                    row['correct_delta_percent'] = (record['correct'] - previous['correct']) / previous['correct'] * 100
                    row['degradation_percent'] = max(0.0, -row['correct_delta_percent'])
                else:
                    row['reasons'].append('基线正确数为 0，正确数偏差及耗时比较不可计算')
                if record['total'] != previous['total']:
                    row['reasons'].append('YAT 已执行数变化（{} → {}，仅提示，不独立判定劣化）'.format(
                        previous['total'], record['total']))
            seconds, old_seconds = record.get('yat_seconds'), previous.get('yat_seconds')
            if old_seconds is None:
                row['reasons'].append('基线无仅 YAT 耗时，不比较耗时')
            elif seconds is None:
                row['reasons'].append('本周无仅 YAT 耗时，不比较耗时')
            else:
                increase = seconds - old_seconds
                row['time_delta_seconds'] = increase
                if old_seconds > 0:
                    percent = increase / old_seconds * 100
                    row['time_delta_percent'] = percent
                    deviation = row['correct_delta_percent']
                    if deviation is not None and abs(deviation) <= thresholds['time_correct_tolerance_percent'] + 1e-10:
                        row['time_comparable'] = True
                        row['degradation_percent'] = max(row['degradation_percent'] or 0.0, percent)
                    else:
                        row['reasons'].append('正确数偏差超出允许范围或不可计算，耗时变化不参与劣化判定')
                else:
                    row['reasons'].append('基线耗时为 0，仅展示秒数差，不计算耗时增幅')
            score = row['degradation_percent']
            if score is not None and score + 1e-10 >= thresholds['red_percent']:
                severity = 2
                row['reasons'].append('劣化幅度达到红色阈值')
            elif score is not None and score + 1e-10 >= thresholds['yellow_percent']:
                severity = max(severity, 1)
                row['reasons'].append('劣化幅度达到黄色阈值')
        for diff in _diff_paths(result):
            case = diff[:-len('.diff')]
            if not case:
                row['reasons'].append('发现无输出文件名的 .diff，未计劣化')
                severity = 2
                row['exception'] = True
                continue
            if previous_result is None or not previous_result.is_dir():
                unbased_cases.append(dict(schedule=schedule, case_path=case, reason='无基线 result'))
                row['unbased_cases'] += 1
                continue
            old_diff = _child(previous_result, diff)
            if old_diff.exists():
                continue
            old_output = _child(previous_result, case)
            if not old_output.is_file():
                unbased_cases.append(dict(schedule=schedule, case_path=case, reason='新增用例或基线输出缺失'))
                row['unbased_cases'] += 1
                continue
            output = _child(result, case)
            output_missing = not output.is_file()
            if output_missing:
                severity = 2
                row['exception'] = True
                row['reasons'].append('新增 diff 对应的本周输出缺失：' + case)
            current_output = (_read_output(output) if not output_missing else
                              '【本周对应输出文件缺失，无法读取全文】')
            # 只过滤明细展示，原始输出、劣化计数及执行异常仍完整保留。
            folded_output = current_output.casefold()
            filter_reason = next((phrase for phrase in REGRESSION_OUTPUT_FILTER_PHRASES
                                  if phrase in folded_output), None)
            regressions.append(dict(schedule=schedule, case_path=case,
                                    baseline_output=_read_output(old_output),
                                    current_output=current_output,
                                    current_output_missing=output_missing,
                                    hidden_from_report=filter_reason is not None,
                                    report_filter_reason=filter_reason,
                                    baseline_file=str(old_output), current_file=str(output)))
            row['new_regressions'] += 1
            if filter_reason is not None:
                row['hidden_regressions'] += 1
            else:
                row['displayed_regressions'] += 1
        if row['new_regressions']:
            row['reasons'].append('新增劣化 ' + str(row['new_regressions']) + ' 项')
        if row['hidden_regressions']:
            row['reasons'].append('本周输出含 TCP 连接失败或关闭提示，已屏蔽 {} 项劣化明细，展示 {} 项；原始劣化计数及 YAT 统计保留'.format(
                row['hidden_regressions'], row['displayed_regressions']))
        if row['unbased_cases']:
            row['reasons'].append('新增/无基线输出 ' + str(row['unbased_cases']) + ' 项，不计新增劣化')
        row['color'] = ('none', 'yellow', 'red')[severity]
        row['initial_color'] = row['color']
        if not row['reasons']:
            row['reasons'].append('未触发劣化标记')
        summary.append(row)
    # Any existing red row (including an execution exception) disables promotion.
    if not any(row['color'] == 'red' for row in summary):
        candidates = sorted((row for row in summary if row['color'] == 'yellow' and not row['exception']),
                            key=lambda row: (
                                -max(0.0, -(row['correct_delta_percent'] or 0.0)),
                                -max(0.0, (row['time_delta_percent'] or 0.0) if row['time_comparable'] else 0.0)))
        for row in candidates[:3]:
            row['color'] = 'red'
            row['promoted'] = True
            row['reasons'].append('无红色行，按正确数下降优先列入前三；升红不表示达到红色阈值')
    # Presentation priority is separate from colors and preserves schedule order
    # within core/execution groups. It does not change threshold or promotion rules.
    for row in summary:
        if row['core_events']:
            priority, category, label = 1, 'core', '1 Core'
        elif row['exception']:
            priority, category, label = 2, 'execution_error', '2 执行异常'
        elif (row['degradation_percent'] or 0.0) > 0:
            priority, category, label = 3, 'statistical_degradation', '3 统计劣化'
        elif (row['status'] == 'CASE_FAILED' and row['current_correct'] is not None and
              row['current_total'] is not None and row['current_total'] > 0):
            priority, category, label = 4, 'case_failure', '4 普通用例失败'
        else:
            priority, category, label = 5, 'normal', '5 其他'
        row.update(analysis_priority=priority, analysis_category=category, analysis_priority_label=label)

    def analysis_key(row):
        priority = row['analysis_priority']
        if priority == 3:
            return (priority, -max(0.0, -(row['correct_delta_percent'] or 0.0)),
                    -max(0.0, (row['time_delta_percent'] or 0.0) if row['time_comparable'] else 0.0))
        if priority == 4:
            return (priority, row['current_correct'] / row['current_total'], 0.0)
        return (priority, 0.0, 0.0)

    summary.sort(key=analysis_key)
    return dict(schema=2, current_archive=current['archive_path'],
                baseline_archive=baseline['archive_path'] if baseline else None,
                thresholds=thresholds, summary=summary, regressions=regressions,
                unbased_cases=unbased_cases,
                stats=dict(schedules=len(summary), new_regressions=len(regressions),
                           hidden_regressions=sum(r['hidden_regressions'] for r in summary),
                           displayed_regressions=sum(r['displayed_regressions'] for r in summary),
                           unbased_cases=len(unbased_cases),
                           promoted=sum(r['promoted'] for r in summary),
                           red=sum(r['color'] == 'red' for r in summary),
                           yellow=sum(r['color'] == 'yellow' for r in summary)))


def _segments(text, max_chars=2000, max_lines=20, width=80):
    """Split into contiguous chunks; concatenating them restores the exact text."""
    if not text:
        return ['']
    chunks, part = [], []
    lines, column = 1, 0
    for char in text:
        size = 2 if unicodedata.east_asian_width(char) in ('W', 'F') else 1
        next_lines, next_column = lines, column
        if char == '\n':
            next_lines, next_column = lines + 1, 0
        elif char != '\r':
            if column + size > width:
                next_lines, next_column = lines + 1, size
            else:
                next_column = column + size
        if part and (len(part) >= max_chars or next_lines > max_lines):
            chunks.append(''.join(part))
            part, lines, column = [], 1, 0
            next_lines, next_column = (2, 0) if char == '\n' else (1, size)
        part.append(char)
        lines, column = next_lines, next_column
    if part:
        chunks.append(''.join(part))
    return chunks


def _core_report_rows(summary):
    """Format metadata into a dedicated sheet without reading core contents."""
    rows = []
    for row in summary:
        schedule, detection = row['schedule'], row['core_detection']
        for event in row['core_events']:
            path = str(event.get('path') or '【原路径缺失】')
            path_parts = _segments(path, width=82)
            note = '仅记录元数据，脚本未移动或复制原文件'
            event_note = event.get('note')
            if isinstance(event_note, str) and event_note:
                note += '；' + event_note
            modified_note = '同名覆盖或既有 core 继续写入，单靠元数据无法区分'
            if event.get('change') == 'modified' and modified_note not in note:
                note += '；' + modified_note
            note_parts = _segments(note, width=68, max_lines=18)
            part_count = max(len(path_parts), len(note_parts))
            present = event.get('still_present')
            for index in range(part_count):
                part = path_parts[index] if index < len(path_parts) else None
                note = note_parts[index] if index < len(note_parts) else ''
                if part_count > 1:
                    note += '\n元数据分段 {}/{}，按序拼接还原；续行不重复计数'.format(index + 1, part_count)
                if index:
                    rows.append([schedule, part, None, None, None, None, None, note])
                else:
                    size = event.get('size_bytes')
                    rows.append([schedule, part, size if isinstance(size, int) and not isinstance(size, bool) else None,
                                 event.get('first_seen_at') if isinstance(event.get('first_seen_at'), str) else '未知',
                                 event.get('mtime') if isinstance(event.get('mtime'), str) else '未知',
                                 event.get('change') if isinstance(event.get('change'), str) else '未知',
                                 '是' if present is True else '否' if present is False else '未知', note])
        if detection is not None and detection['state'] == 'error':
            for error in detection['errors']:
                for part in _segments('Core 检测异常：' + error, width=68):
                    rows.append([schedule, None, None, None, None, None, None, part])
        elif not row['core_events']:
            note = ('旧归档未检测 Core，无法判断是否出现过 Core 文件' if detection is None else
                    '未执行 Core 检测' if detection['state'] == 'not_run' else
                    '本次未检测到新增或变化的 Core 文件')
            rows.append([schedule, None, None, None, None, None, None, note])
        if detection is not None:
            for warning in detection.get('warnings', []):
                for part in _segments('Core 检测提示：' + warning, width=68):
                    rows.append([schedule, None, None, None, None, None, None, part])
    return rows


def _report_schedule_key(schedule):
    return pathlib.PurePosixPath(schedule).name.casefold(), schedule


def _report_archive_source(label, run, missing_text):
    if run is None:
        return label + '：' + missing_text
    return '{}：{}；归档：{}'.format(
        label, run.get('finished_at') or run.get('started_at') or '日期未记录', run['archive_path'])


def _report_missing_results(current, previous):
    if previous is None:
        return set(current['schedules'])
    missing = set()
    for run in (current, previous):
        records = {record['schedule']: record for record in run['records']}
        for schedule in current['schedules']:
            result = _result_dir(run, records.get(schedule, {}))
            if result is None or not result.is_dir():
                missing.add(schedule)
    return missing


def _report_regression_details(comparison, source, comparison_source, label, missing_results):
    rows = [[source], [comparison_source], ['Schedule', '用例相对路径', label + '输出', '本周输出']]
    if comparison is None or not comparison['baseline_archive']:
        rows.append(['未找到可比较的上次测试，未进行此次用例劣化对比。' if label == '上次' else
                     '本次未使用基线，未进行基线用例劣化对比。'])
        return rows
    for regression in sorted(comparison['regressions'], key=lambda row: _report_schedule_key(row['schedule'])):
        if regression['hidden_from_report']:
            continue
        rows.append([regression['schedule'], regression['case_path'],
                     truncate_cell_text(regression['baseline_output']),
                     truncate_cell_text(regression['current_output'])])
    if comparison['stats']['hidden_regressions']:
        rows.append(['新增劣化共 {} 项；本周输出含 TCP 连接失败或关闭提示的 {} 项已从本页屏蔽，展示 {} 项。原始计数、输出文件及 comparison.json 保留。'.format(
            comparison['stats']['new_regressions'], comparison['stats']['hidden_regressions'],
            comparison['stats']['displayed_regressions'])])
    elif not comparison['regressions']:
        if comparison['unbased_cases'] or missing_results:
            rows.append(['未确认新增劣化；部分用例因本周或{}结果缺失无法比较，不能据此认定没有劣化。'.format(label)])
        else:
            rows.append(['无新增劣化。'])
    if missing_results:
        rows.append(['有 {} 个 schedule 缺少本周或{} result 目录，未进行这些组的输出比较；详见 comparison.json。'.format(
            len(missing_results), label)])
    if comparison['unbased_cases']:
        rows.append(['有 {} 项缺少{}对应输出，无法确认是否新增劣化；不计入已确认数量。'.format(
            len(comparison['unbased_cases']), label)])
    return rows


def write_report(current_dir, baseline_dir, thresholds, previous_dir=None):
    comparison = compare_runs(current_dir, baseline_dir, thresholds)
    root = pathlib.Path(comparison['current_archive'])
    current = load_run(root, allow_current_fallback=True)
    baseline = load_run(comparison['baseline_archive']) if comparison['baseline_archive'] else None
    if previous_dir is None:
        previous_dir = choose_baseline(root.parent, '', current['schedules'], root)
    previous = load_run(previous_dir) if previous_dir else None
    previous_archive = previous['archive_path'] if previous else None
    if previous_archive is None:
        previous_comparison = None
    elif previous_archive == comparison['baseline_archive']:
        # Copy before attaching either new field: a self-reference cannot be serialized.
        previous_comparison = {key: value for key, value in comparison.items()
                               if key not in ('previous_archive', 'previous_comparison')}
    else:
        previous_comparison = compare_runs(root, previous_archive, thresholds)
    comparison.update(previous_archive=previous_archive, previous_comparison=previous_comparison)
    data_path = _child(root, 'comparison.json')
    temporary = _child(root, 'comparison.json.tmp')
    temporary.write_text(json.dumps(comparison, ensure_ascii=False, indent=2), encoding='utf-8')
    temporary.replace(data_path)
    source = _report_archive_source('本周测试', current, '日期未记录')
    baseline_source = _report_archive_source('基线对比', baseline, '未选择基线')
    previous_source = _report_archive_source('上次测试对比', previous, '未找到本次之前可比较的上次测试')
    comparison_sources = baseline_source + '\n' + previous_source
    missing_previous_results = _report_missing_results(current, previous)
    previous_rows = {row['schedule']: row for row in previous_comparison['summary']} if previous_comparison else {}
    presentation_summary = sorted(comparison['summary'], key=lambda row: _report_schedule_key(row['schedule']))
    summary_rows = [[source], [comparison_sources], [
        'Schedule', '正确数', '实际测试总数', '本周 YAT 耗时(秒)',
        '基线正确数 / 用例总数', '基线 YAT 耗时(秒)', '正确数变化(%)',
        '耗时变化(%)', '劣化幅度(%)', '新增劣化数', '执行状态', '判定原因', '本周 Core 文件数', '分析优先级', '相比上次新增劣化数']]
    colors = {}
    def count_ratio(correct, total):
        return '{} / {}'.format('—' if correct is None else correct,
                                '—' if total is None else total)

    for row in presentation_summary:
        core_count = row['core_count']
        if core_count is None:
            core_count = ('未检测' if row['core_detection'] is None else '检测失败'
                          if row['core_detection']['state'] == 'error' else '未执行')
        elif row['core_detection']['state'] == 'error':
            core_count = '至少 {}（检测不全）'.format(core_count)
        previous_row = previous_rows.get(row['schedule'])
        previous_count = (previous_row['new_regressions'] if previous_row is not None and
                          row['schedule'] not in missing_previous_results else '—')
        summary_rows.append([row['schedule'], row['current_correct'], row['current_schedule_total'],
                             row['current_yat_seconds'], count_ratio(row['baseline_correct'], row['baseline_schedule_total']),
                             row['baseline_yat_seconds'], row['correct_delta_percent'], row['time_delta_percent'],
                             row['degradation_percent'], row['new_regressions'],
                             row['status'], '；'.join(row['reasons']), core_count, row['analysis_priority_label'], previous_count])
        colors[len(summary_rows)] = row['color']
    details = _report_regression_details(comparison, source, baseline_source, '基线',
                                         _report_missing_results(current, baseline))
    previous_details = _report_regression_details(previous_comparison, source, previous_source, '上次',
                                                  missing_previous_results)
    core_rows = [[source], [comparison_sources], [
        'Schedule', 'Core 原路径', '文件大小(bytes)', '首次检测时间', '修改时间',
        '变化类型', '结束时是否存在', '检测说明']]
    core_rows.extend(_core_report_rows(presentation_summary))
    # 无基线用例只在汇总原因和 comparison.json 提示；此页只列已确认新增劣化。
    def styled_rows(rows, row_colors, detail=False, core=False):
        formatted = []
        for index, values in enumerate(rows, 1):
            cells = []
            color = row_colors.get(index, 'none')
            for column, value in enumerate(values):
                if index <= 2:
                    style = 'note'
                elif index == 3:
                    style = 'header'
                elif detail:
                    style = 'wrap'
                elif core:
                    style = 'integer' if column == 2 else 'wrap'
                else:
                    suffix = ('ratio_current' if column in (1, 2) else 'ratio_baseline' if column == 4 else
                              'decimal' if column in (3, 5, 6, 7, 8) else
                              'integer' if column == 9 or (column == 14 and not isinstance(value, str)) or
                              (column == 12 and not isinstance(value, str)) else 'wrap')
                    style = (color + '_' + suffix) if color in ('yellow', 'red') else suffix
                cells.append({'value': value, 'style': style})
            if index == 3:
                height = 36
            else:
                widths = ([45, 52, 90, 90] if detail else [48, 90, 24, 34, 40, 20, 22, 76] if core else
                          [48, 16, 20, 21, 24, 21, 20, 20, 20, 16, 20, 76, 22, 26, 26])
                display_lines = max((sum(max(1, math.ceil(sum(
                    2 if unicodedata.east_asian_width(char) in ('W', 'F') else 1
                    for char in line) / max(1, widths[column] - 8)))
                    for line in str(value if value is not None else '').split('\n'))
                    for column, value in enumerate(values)), default=1)
                height = min(400, max(30, 18 * display_lines + 12))
            formatted.append({'cells': cells, 'height': height})
        return formatted

    sheets = [
        dict(name='Schedule 对比', rows=styled_rows(summary_rows, colors),
             widths=[48, 16, 20, 21, 24, 21, 20, 20, 20, 16, 20, 76, 22, 26, 26], freeze_rows=3, filter_row=3),
        dict(name='新增劣化明细', rows=styled_rows(details, {}, detail=True),
             widths=[45, 52, 90, 90], freeze_rows=3, filter_row=3),
        dict(name='Core记录', rows=styled_rows(core_rows, {}, core=True),
             widths=[48, 90, 24, 34, 40, 20, 22, 76], freeze_rows=3, filter_row=3),
        dict(name='相比上次劣化明细', rows=styled_rows(previous_details, {}, detail=True),
             widths=[45, 52, 90, 90], freeze_rows=3, filter_row=3),
    ]
    write_xlsx(_child(root, 'weekly_report.xlsx'), sheets)
    return comparison


"""Metadata-only core monitoring around one YAT subprocess (stdlib, Python 3.8+)."""
import datetime
import json
import os
import pathlib
import signal
import stat
import subprocess
import sys
import tempfile
import time


_CORE_POLL_SECONDS = 0.5
# su -c starts a child session and forwards termination itself, waiting two
# seconds before its own SIGKILL. Let it finish that cleanup before killing su.
_CORE_STOP_GRACE_SECONDS = 3.0


def _core_now():
    return datetime.datetime.now().astimezone().isoformat(timespec='milliseconds')


def _core_path(value):
    path = pathlib.Path(value).absolute()
    for node in (path,) + tuple(path.parents):
        if node.is_symlink():
            raise ValueError('core 路径不允许符号链接：' + str(node))
    return path


def _core_read_pattern(pattern_file):
    path = _core_path(pattern_file)
    if not stat.S_ISREG(path.stat().st_mode):
        raise ValueError('core_pattern 不是普通配置文件：' + str(path))
    return path.read_text(encoding='utf-8').strip()


def core_configure(core_dir, pattern_file, expected_pattern):
    """Configure the explicitly selected directory and kernel pattern; verify both."""
    directory, config = _core_path(core_dir), _core_path(pattern_file)
    if not expected_pattern or '\n' in expected_pattern or '\r' in expected_pattern:
        raise ValueError('core_pattern 必须是非空单行字符串')
    directory.mkdir(parents=True, exist_ok=True)
    _core_path(directory)
    if not directory.is_dir():
        raise ValueError('core 输出路径不是目录：' + str(directory))
    directory.chmod(0o777)
    if stat.S_IMODE(directory.stat().st_mode) != 0o777 and os.name == 'posix':
        raise ValueError('未能将 core 目录权限设置为 777：' + str(directory))
    if config.exists() and not stat.S_ISREG(config.stat().st_mode):
        raise ValueError('core_pattern 不是普通配置文件：' + str(config))
    flags = os.O_WRONLY | os.O_TRUNC | os.O_CREAT | getattr(os, 'O_NOFOLLOW', 0)
    descriptor = os.open(str(config), flags, 0o644)
    try:
        with os.fdopen(descriptor, 'w', encoding='utf-8') as stream:
            descriptor = None
            stream.write(expected_pattern + '\n')
    finally:
        if descriptor is not None:
            os.close(descriptor)
    actual = _core_read_pattern(config)
    if actual != expected_pattern:
        raise ValueError('core_pattern 回读与请求值不一致：' + actual)
    return dict(directory=str(directory), pattern_file=str(config), pattern=actual,
                permissions='777', configured_at=_core_now())


def _core_scan(core_dir, pattern_file, expected_pattern):
    directory = _core_path(core_dir)
    actual = _core_read_pattern(pattern_file)
    if actual != expected_pattern:
        raise ValueError('运行中 core_pattern 已改变，监测覆盖不完整：' + actual)
    if not directory.is_dir():
        raise ValueError('core 目录不存在或不是目录：' + str(directory))
    snapshot = {}
    with os.scandir(str(directory)) as entries:
        for entry in entries:
            if not entry.name.startswith('core-'):
                continue
            try:
                # os.stat also returns real file IDs on Windows, where cached
                # DirEntry.stat may report st_ino=0 (used by offline tests).
                info = os.stat(entry.path, follow_symlinks=False)
            except FileNotFoundError:
                # A concurrent removal between scandir and stat is normal.
                continue
            if not stat.S_ISREG(info.st_mode):
                continue
            path = str(directory / entry.name)
            snapshot[path] = dict(device=info.st_dev, inode=info.st_ino,
                                  size_bytes=info.st_size, mtime_ns=info.st_mtime_ns,
                                  ctime_ns=info.st_ctime_ns,
                                  mtime=datetime.datetime.fromtimestamp(info.st_mtime).astimezone().isoformat(timespec='milliseconds'))
    return snapshot


def _core_atomic_json(case_dir, report):
    directory = _core_path(case_dir)
    directory.mkdir(parents=True, exist_ok=True)
    target = _core_path(directory / 'core_events.json')
    descriptor, temporary = tempfile.mkstemp(prefix='.core_events_', suffix='.tmp', dir=str(directory))
    try:
        with os.fdopen(descriptor, 'w', encoding='utf-8') as stream:
            json.dump(report, stream, ensure_ascii=False, indent=2)
            stream.write('\n')
        os.replace(temporary, str(target))
    finally:
        if os.path.exists(temporary):
            os.unlink(temporary)


def _core_signal_group(process, signum):
    try:
        if os.name == 'posix':
            os.killpg(process.pid, signum)
        elif process.poll() is None:
            if signum == getattr(signal, 'SIGKILL', 9):
                process.kill()
            else:
                process.terminate()
    except ProcessLookupError:
        pass


def _core_stop_process(process, signum):
    """Bounded shutdown of our isolated process group; never signal unrelated jobs."""
    _core_signal_group(process, signum)
    try:
        process.wait(timeout=_CORE_STOP_GRACE_SECONDS)
    except subprocess.TimeoutExpired:
        pass
    finally:
        # Also remove descendants that remain after the group leader exits.
        _core_signal_group(process, getattr(signal, 'SIGKILL', 9))
    try:
        process.wait(timeout=_CORE_STOP_GRACE_SECONDS)
    except subprocess.TimeoutExpired:
        raise RuntimeError('YAT 子进程在终止信号后仍未退出，可能处于不可中断状态')


def core_run(case_dir, core_dir, pattern_file, expected_pattern, command):
    """Run YAT with inherited output, observe only metadata, and always save a report."""
    report = dict(schema=1, directory=str(pathlib.Path(core_dir).absolute()), pattern=expected_pattern,
                  started_at=None, finished_at=None, yat_seconds=None, yat_exit=127, events=[],
                  detection=dict(state='complete', errors=[], warnings=[],
                                 poll_interval_seconds=_CORE_POLL_SECONDS))
    events = {}
    baseline = None
    latest = None
    process = None
    launched = False
    started_clock = None
    ended_clock = None
    received_signal = [None]
    original_handlers = {}

    def warning(message):
        if message not in report['detection']['warnings']:
            report['detection']['warnings'].append(message)

    def error(message):
        report['detection']['state'] = 'error'
        if message not in report['detection']['errors']:
            report['detection']['errors'].append(message)
            print('CORE 监测警告：' + message, file=sys.stderr, flush=True)

    def scan(initial=False):
        nonlocal baseline, latest
        try:
            snapshot = _core_scan(core_dir, pattern_file, expected_pattern)
        except (OSError, ValueError, UnicodeError, OverflowError) as failure:
            error(str(failure))
            return
        if baseline is None:
            baseline = dict(snapshot)
            latest = dict(snapshot)
            if not initial:
                warning('开始快照失败；首次成功扫描仅补建基线，此前的新 core 无法可靠识别')
            return
        previous = latest or {}
        for path, info in snapshot.items():
            old = previous.get(path)
            change = None
            if old is None:
                change = 'created'
            elif (old['device'], old['inode']) != (info['device'], info['inode']):
                change = 'replaced'
            elif (old['size_bytes'], old['mtime_ns']) != (info['size_bytes'], info['mtime_ns']):
                change = 'modified'
            # ctime-only changes (e.g. chmod/chown) do not prove a new dump.
            if path not in events and change:
                event = dict(path=path, size_bytes=info['size_bytes'], mtime_ns=info['mtime_ns'],
                             mtime=info['mtime'], first_seen_at=_core_now(), change=change,
                             still_present=True)
                if change == 'modified':
                    event['note'] = '同名覆盖或既有 core 继续写入，单靠元数据无法区分'
                    warning('modified 表示同名覆盖或既有 core 继续写入，不能单凭元数据判断崩溃起始阶段')
                events[path] = event
                print('CORE 文件变化：' + change + ' ' + path, file=sys.stderr, flush=True)
            if path in events:
                events[path].update(size_bytes=info['size_bytes'], mtime_ns=info['mtime_ns'],
                                    mtime=info['mtime'], still_present=True)
        for path in events:
            if path not in snapshot:
                events[path]['still_present'] = False
        latest = snapshot

    def on_signal(signum, frame):
        received_signal[0] = signum

    try:
        for signum in (signal.SIGINT, signal.SIGTERM):
            try:
                original_handlers[signum] = signal.getsignal(signum)
                signal.signal(signum, on_signal)
            except ValueError:
                # Library callers in non-main threads cannot install handlers.
                warning('当前线程不能安装信号处理器；应从主线程运行 core_run')
                original_handlers.pop(signum, None)
        scan(initial=True)
        if received_signal[0] is not None:
            report['yat_exit'] = 128 + received_signal[0]
        else:
            if not command or not all(isinstance(item, str) for item in command):
                raise ValueError('YAT command 必须是非空字符串参数列表')
            report['started_at'] = _core_now()
            started_clock = time.monotonic()
            try:
                process = subprocess.Popen(command, start_new_session=(os.name == 'posix'))
            except (OSError, ValueError) as failure:
                error('YAT 命令启动失败：' + str(failure))
                report['yat_exit'] = 127
            else:
                launched = True
                while True:
                    if received_signal[0] is not None:
                        _core_stop_process(process, received_signal[0])
                        report['yat_exit'] = 128 + received_signal[0]
                        break
                    try:
                        result = process.wait(timeout=_CORE_POLL_SECONDS)
                    except subprocess.TimeoutExpired:
                        scan()
                    else:
                        ended_clock = time.monotonic()
                        report['yat_exit'] = result if result >= 0 else 128 - result
                        if result < 0:
                            _core_stop_process(process, signal.SIGTERM)
                        break
                if ended_clock is None:
                    ended_clock = time.monotonic()
    except BaseException as failure:
        if isinstance(failure, KeyboardInterrupt):
            received_signal[0] = signal.SIGINT
            report['yat_exit'] = 130
        else:
            error('YAT 包装器异常：' + str(failure))
            if launched:
                report['yat_exit'] = 1
        if process is not None:
            try:
                _core_stop_process(process, received_signal[0] or signal.SIGTERM)
            except (OSError, RuntimeError) as stop_failure:
                error(str(stop_failure))
    finally:
        if ended_clock is None and started_clock is not None:
            ended_clock = time.monotonic()
        if received_signal[0] is not None:
            report['yat_exit'] = 128 + received_signal[0]
        report['finished_at'] = _core_now()
        if launched:
            report['yat_seconds'] = round(max(0.0, ended_clock - started_clock), 6)
        scan()
        if received_signal[0] is not None:
            report['yat_exit'] = 128 + received_signal[0]
        report['events'] = sorted(events.values(), key=lambda event: (event['first_seen_at'], event['path']))
        try:
            _core_atomic_json(case_dir, report)
        except (OSError, ValueError) as failure:
            error('无法保存 core_events.json：' + str(failure))
        finally:
            for signum, previous_handler in original_handlers.items():
                signal.signal(signum, previous_handler)
    return report['yat_exit']


"""Rolling, human-readable weekly mail report. Only the current archive is written."""
import contextlib
import datetime
from email.utils import parsedate_to_datetime
import hashlib
import html
import json
import os
import pathlib
import re
import subprocess
import tempfile
import zipfile

if 'load_run' not in globals():
    from weekly_helper import (load_run, compare_runs, _timestamp, _child, _effective_status,
                               _result_dir, _number)


WEEKLY_HISTORY_LIMIT = 5


def capture_git_snapshot(build_dir):
    """Read the local checkout without changing its branch, files, or remotes."""
    result = dict(build_dir=str(build_dir), branch=None, commit=None, text=None, error=None,
                  captured_at=datetime.datetime.now().astimezone().isoformat(timespec='seconds'))
    try:
        def git(*args):
            process = subprocess.run(['git', '-C', str(build_dir), *args],
                                     stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                     encoding='utf-8', errors='replace', timeout=15)
            if process.returncode:
                raise ValueError(process.stderr.strip() or 'git 返回非零退出码')
            return process.stdout.rstrip()
        result['branch'] = git('branch', '--show-current') or 'detached HEAD'
        result['commit'] = git('rev-parse', 'HEAD')
        result['text'] = git('log', '-1', '--format=fuller', '--date=iso-strict',
                             '--decorate=short', '--no-color', result['commit'])
        result['commit_date'] = _git_commit_date(result)
        result['dirty'] = bool(git('status', '--porcelain', '--untracked-files=no'))
    except (OSError, ValueError, subprocess.TimeoutExpired) as error:
        result['error'] = str(error)
    return result


def _git_report_snapshot(current, build_dir):
    """Prefer test-time evidence; keep report-time fallback in this archive only."""
    saved = current.get('git_snapshot')
    if isinstance(saved, dict) and saved.get('text'):
        return saved
    path = _child(pathlib.Path(current['archive_path']), 'git_report_snapshot.json')
    if path.exists():
        cached = json.loads(path.read_text(encoding='utf-8-sig'))
        if (not isinstance(cached, dict) or cached.get('schema') != 1 or
                cached.get('run_id') != _digest_id(current) or
                not isinstance(cached.get('snapshot'), dict)):
            raise ValueError('Git 补采记录格式或归档身份不匹配：' + str(path))
        snapshot = cached['snapshot']
        if snapshot.get('text') and snapshot.get('commit') and not snapshot.get('error'):
            return dict(snapshot, origin='report_rebuild')
    snapshot = capture_git_snapshot(build_dir)
    snapshot['origin'] = 'report_rebuild'
    _digest_atomic_text(path, json.dumps(dict(schema=1, run_id=_digest_id(current),
                                            snapshot=snapshot), ensure_ascii=False, indent=2) + '\n')
    return snapshot


@contextlib.contextmanager
def report_lock(archive):
    """Serialize all report outputs for one archive, including --report-only."""
    lock_path = _child(pathlib.Path(archive).resolve(), '.weekly_report.lock')
    with lock_path.open('a+b') as stream:
        if os.name == 'nt':
            import msvcrt
            if stream.seek(0, 2) == 0:
                stream.write(b'0')
                stream.flush()
            stream.seek(0)
            msvcrt.locking(stream.fileno(), msvcrt.LK_LOCK, 1)
            try:
                yield
            finally:
                stream.seek(0)
                msvcrt.locking(stream.fileno(), msvcrt.LK_UNLCK, 1)
        else:
            import fcntl
            fcntl.flock(stream.fileno(), fcntl.LOCK_EX)
            try:
                yield
            finally:
                fcntl.flock(stream.fileno(), fcntl.LOCK_UN)


def _digest_atomic_text(path, text):
    path = pathlib.Path(path)
    descriptor, temporary = tempfile.mkstemp(prefix='.' + path.name + '.', dir=str(path.parent))
    try:
        with os.fdopen(descriptor, 'w', encoding='utf-8', newline='\n') as stream:
            stream.write(text)
        os.replace(temporary, path)
    finally:
        if os.path.exists(temporary):
            os.unlink(temporary)


def _digest_id(run):
    if run.get('run_id'):
        return str(run['run_id'])
    # A copied archive keeps its identity when its directory name and timestamps stay the same.
    identity = [pathlib.Path(run['archive_path']).name, run.get('started_at'),
                run.get('finished_at'), sorted(run['schedules'])]
    return 'legacy-' + hashlib.sha256(json.dumps(identity, ensure_ascii=False).encode('utf-8')).hexdigest()


def _digest_mode(run):
    value = run.get('bison_requested')
    return value if isinstance(value, bool) else None


def _digest_snapshot(run):
    records = []
    for record in run['records']:
        detection = record.get('core_detection')
        result_dir = _result_dir(run, record)
        records.append(dict(schedule=record['schedule'], correct=record.get('correct'),
                            total=record.get('total'), yat_exit=record.get('yat_exit'),
                            schedule_total=record.get('schedule_total'),
                            schedule_total_source=record.get('schedule_total_source'),
                            schedule_total_note=record.get('schedule_total_note'),
                            status=_effective_status(record, result_dir is not None and result_dir.is_dir()),
                            core_count=len(record.get('core_events') or []),
                            core_state=detection.get('state') if detection else None))
    date = str(run.get('finished_at') or run.get('started_at') or '')[:10]
    return dict(run_id=_digest_id(run), archive_path=run['archive_path'],
                started_at=run.get('started_at'), finished_at=run.get('finished_at'),
                date=date or '日期未记录', bison=_digest_mode(run),
                schedules=list(run['schedules']), records=records,
                schedule_totals={schedule: dict(metadata) for schedule, metadata in
                                 run.get('_schedule_totals', {}).items()})


def _digest_refresh_schedule_metadata(current, state, baseline_dir):
    """Refresh only SCHD metadata; historical counts and dates remain frozen."""
    known = {_digest_id(current): current}
    searched_prior = False
    snapshots = [state['fixed_baseline'], *state['history']]
    if state.get('comparison_previous'):
        snapshots.append(state['comparison_previous'])
    fields = ('schedule_total', 'schedule_total_source', 'schedule_total_note')
    for snapshot in snapshots:
        run_id = snapshot['run_id']
        run = known.get(run_id)
        if run is None:
            try:
                candidate = load_run(snapshot['archive_path'])
                if (_digest_id(candidate) == run_id and
                        set(candidate['schedules']) == set(snapshot.get('schedules', current['schedules']))):
                    run = candidate
            except (OSError, ValueError, TypeError, KeyError):
                pass
            if run is None:
                if not searched_prior:
                    known.update((_digest_id(candidate), candidate)
                                 for candidate in _digest_prior_runs(current, baseline_dir))
                    searched_prior = True
                run = known.get(run_id)
            if run is not None:
                known[run_id] = run
        available = run.get('_schedule_totals', {}) if run is not None else {}
        saved_totals = snapshot.get('schedule_totals')
        saved_totals = dict(saved_totals) if isinstance(saved_totals, dict) else {}
        records = {record['schedule']: record for record in snapshot['records']}
        schedules = dict.fromkeys([*snapshot.get('schedules', current['schedules']), *records])
        for schedule in schedules:
            record = records.get(schedule)
            metadata = next((candidate for candidate in (
                record or {}, saved_totals.get(schedule, {}), available.get(schedule, {}))
                if candidate.get('schedule_total') is not None), None)
            if metadata is None:
                metadata = available.get(schedule, {})
            metadata = {name: metadata.get(name) for name in fields}
            if record is not None:
                record.update(metadata)
            saved_totals[schedule] = metadata
        snapshot['schedule_totals'] = saved_totals


def _digest_schedule_metadata(snapshot, schedule):
    record = next((item for item in snapshot['records'] if item['schedule'] == schedule), {})
    if record.get('schedule_total') is not None:
        return record
    return snapshot.get('schedule_totals', {}).get(schedule, record)


def _digest_read_state(path, run):
    path = pathlib.Path(path)
    if not path.exists():
        return None
    if path.is_symlink():
        raise ValueError('周报历史不能是符号链接：' + str(path))
    state = json.loads(path.read_text(encoding='utf-8'))
    if (not isinstance(state, dict) or state.get('schema') != 1 or state.get('current_run_id') != _digest_id(run)
            or state.get('bison') != _digest_mode(run)
            or set(state.get('schedules', [])) != set(run['schedules'])
            or not isinstance(state.get('fixed_baseline'), dict)
            or not isinstance(state.get('history'), list)):
        raise ValueError('周报历史格式或运行身份不匹配，已保留原文件：' + str(path))
    snapshots = [state['fixed_baseline'], *state['history']]
    if not all(isinstance(item, dict) for item in snapshots):
        raise ValueError('周报历史包含无效快照，已保留原文件：' + str(path))
    ids = [item.get('run_id') for item in snapshots]
    if (any(not value for value in ids) or len(set(ids)) != len(ids)
            # Schema 1 previously retained ten entries; validate those before trimming.
            or len(state['history']) > 10
            or any(not isinstance(item.get('records'), list) for item in snapshots)):
        raise ValueError('周报历史包含重复或无效记录，已保留原文件：' + str(path))
    state['history'] = state['history'][-WEEKLY_HISTORY_LIMIT:]
    return state


def _digest_prior_runs(current, baseline_dir):
    current_path = pathlib.Path(current['archive_path'])
    cutoff = _timestamp(current.get('started_at')) or _timestamp(current.get('finished_at'))
    paths = list(current_path.parent.iterdir())
    if baseline_dir:
        paths.append(pathlib.Path(baseline_dir))
    found = {}
    for path in paths:
        if path.is_symlink() or not path.is_dir() or path.resolve() == current_path:
            continue
        if not (path / 'run.json').is_file() and not (path / 'yat_result_stat_once.csv').is_file():
            continue
        try:
            candidate = load_run(path)
            end = _timestamp(candidate.get('finished_at'))
            if (end is None or cutoff is None or end > cutoff
                    or _digest_id(candidate) == _digest_id(current)
                    or set(candidate['schedules']) != set(current['schedules'])):
                continue
            found[_digest_id(candidate)] = candidate
        except (OSError, ValueError, TypeError, KeyError):
            continue
    return sorted(found.values(), key=lambda run: (_timestamp(run['finished_at']), _digest_id(run)))


def _digest_state(current, baseline_dir):
    root = pathlib.Path(current['archive_path'])
    snapshot = _digest_snapshot(current)
    saved = _digest_read_state(root / 'weekly_history.json', current)
    if saved:
        # Rebuilding an older report reproduces its own history; it never edits later archives.
        key = 'fixed_baseline' if saved['fixed_baseline']['run_id'] == snapshot['run_id'] else None
        if key:
            saved[key] = snapshot
        else:
            saved['history'] = [snapshot if row['run_id'] == snapshot['run_id'] else row
                                for row in saved['history']]
            if not any(row['run_id'] == snapshot['run_id'] for row in saved['history']):
                raise ValueError('周报历史中缺少本次运行，未覆盖历史文件')
        return saved
    prior = _digest_prior_runs(current, baseline_dir)
    previous = _digest_snapshot(prior[-1]) if prior else None
    inherited = None
    inherited_run = None
    for run in reversed(prior):
        candidate = _digest_read_state(pathlib.Path(run['archive_path']) / 'weekly_history.json', run)
        if candidate:
            inherited, inherited_run = candidate, run
            break
    if inherited:
        fixed = inherited['fixed_baseline']
        history = list(inherited['history'])
        since = _timestamp(inherited_run['finished_at'])
        known_ids = {fixed['run_id'], *(row['run_id'] for row in history)}
        history.extend(_digest_snapshot(run) for run in prior
                       if _timestamp(run['finished_at']) >= since and _digest_id(run) not in known_ids)
    else:
        fixed, history = previous or snapshot, []
    if snapshot['run_id'] != fixed['run_id']:
        history.append(snapshot)
    unique = {row['run_id']: row for row in history if row['run_id'] != fixed['run_id']}
    history = sorted(unique.values(), key=lambda row: (_timestamp(row['finished_at']) or 0, row['run_id']))[-WEEKLY_HISTORY_LIMIT:]
    return dict(schema=1, bison=_digest_mode(current), current_run_id=snapshot['run_id'],
                schedules=list(current['schedules']), fixed_baseline=fixed, history=history,
                comparison_previous=previous)


def _digest_regression_count(current, reference, thresholds, comparisons, label, baseline_dir=None):
    """Compare one reference independently; absence must not become zero failures."""
    notes, regressions = [], None
    regression_incomplete = False
    if reference and reference['run_id'] != _digest_id(current):
        path = pathlib.Path(reference['archive_path'])
        try:
            try:
                reference_run = load_run(path)
                if (_digest_id(reference_run) != reference['run_id'] or
                        set(reference_run['schedules']) != set(current['schedules'])):
                    raise ValueError(label + '归档身份或 schedule 清单不匹配')
            except (OSError, ValueError, TypeError, KeyError):
                # A directory move must not lose a comparison whose exact run still exists.
                reference_run = next((run for run in _digest_prior_runs(current, baseline_dir)
                                      if _digest_id(run) == reference['run_id']), None)
                if reference_run is None:
                    raise ValueError(label + '归档不存在或身份不匹配：' + str(path))
                reference['archive_path'] = reference_run['archive_path']
                path = pathlib.Path(reference_run['archive_path'])
            key = (current['archive_path'], reference_run['archive_path'])
            comparison = comparisons.get(key)
            if comparison is None:
                comparison = compare_runs(current['archive_path'], path, thresholds)
                comparisons[key] = comparison
            regressions = comparison['stats']['displayed_regressions']
            if comparison['stats']['unbased_cases']:
                notes.append('有 {} 项因基线输出缺失无法确认劣化。'.format(comparison['stats']['unbased_cases']))
            for side, run in (('本周', current), (label, reference_run)):
                records = {row['schedule']: row for row in run['records']}
                missing = 0
                for schedule in current['schedules']:
                    result_dir = _result_dir(run, records.get(schedule, {}))
                    missing += result_dir is None or not result_dir.is_dir()
                if missing:
                    regression_incomplete = True
                    notes.append('{}有 {} 个 schd 的 result 目录缺失，劣化数仅覆盖可读取的结果。'.format(side, missing))
        except (OSError, ValueError, TypeError, KeyError) as error:
            notes.append('无法读取{}完整结果，劣化数不可用：'.format(label) + str(error))
    else:
        notes.append('没有可比较的{}测试，暂不计算新增劣化。'.format(label))
    return dict(count=regressions, incomplete=regression_incomplete, notes=notes)


def _digest_case_totals(current):
    """Aggregate planned occurrences and raw YAT counts; timeout gaps are separate."""
    totals = dict(planned=0, executed=0, correct=0, failed=0, blocked=0)
    records = {record['schedule']: record for record in current['records']}
    not_started = ('NOT_RUN', 'SETUP_FAILED', 'INSTALL_FAILED', 'COMPILE_FAILED')
    for schedule in current['schedules']:
        record = records.get(schedule, {})
        metadata = current.get('_schedule_totals', {}).get(schedule, record)
        planned = _number(metadata.get('schedule_total'), integer=True)
        executed = _number(record.get('total'), integer=True)
        correct = _number(record.get('correct'), integer=True)
        if (record.get('status') in not_started and record.get('yat_exit') is None
                and executed is None and correct is None):
            executed = correct = 0
        if executed is not None and correct is not None and correct > executed:
            correct = None
        failed = executed - correct if executed is not None and correct is not None else None
        blocked = 0
        if record.get('yat_exit') == 4:
            blocked = max(planned - executed, 0) if planned is not None and executed is not None else None
        for key, value in dict(planned=planned, executed=executed, correct=correct,
                               failed=failed, blocked=blocked).items():
            totals[key] = totals[key] + value if totals[key] is not None and value is not None else None
    return totals


def _digest_analysis(current, state, thresholds, comparison=None, baseline_dir=None):
    previous, fixed = state.get('comparison_previous'), state['fixed_baseline']
    comparisons = {}
    if comparison is not None:
        for cached in (comparison, comparison.get('previous_comparison')):
            if cached is not None:
                comparisons[(cached.get('current_archive'), cached.get('baseline_archive'))] = cached
    last_result = _digest_regression_count(current, previous, thresholds, comparisons, '上次', baseline_dir)
    baseline_result = _digest_regression_count(current, fixed, thresholds, comparisons, '固定基线', baseline_dir)
    notes = last_result['notes'] + baseline_result['notes']
    records = _digest_snapshot(current)['records']
    unknown_core = sum(row['core_state'] not in ('complete', 'not_run') for row in records)
    unrun = sum(row['status'] in ('NOT_RUN', 'SETUP_FAILED', 'INSTALL_FAILED', 'COMPILE_FAILED') for row in records)
    if unknown_core:
        notes.append('{} 个 schd 的 Core 检测未完成或未记录，Core 数量仅为已观察到的记录。'.format(unknown_core))
    if unrun:
        notes.append('{} 个 schd 未完成测试准备或未执行。'.format(unrun))
    return dict(case_totals=_digest_case_totals(current),
                comparison_date=previous['date'] if previous else None,
                new_regressions=last_result['count'],
                regression_incomplete=last_result['incomplete'],
                baseline_date=fixed['date'],
                baseline_regressions=baseline_result['count'],
                baseline_regression_incomplete=baseline_result['incomplete'],
                timeout_schedules=sum(row['yat_exit'] == 4 for row in records),
                core_records=sum(row['core_count'] for row in records),
                core_incomplete_schedules=unknown_core, notes=notes)


def _digest_escape(value):
    return html.escape(str(value), quote=True).replace('|', '&#124;').replace('\r\n', '\n').replace('\r', '\n').replace('\n', '<br>')


def _digest_result(snapshot, schedule, baseline=False):
    row = next((item for item in snapshot['records'] if item['schedule'] == schedule), {})
    def value(key):
        return str(row[key]) if row.get(key) is not None else '—'
    metadata = _digest_schedule_metadata(snapshot, schedule)
    schedule_total = metadata.get('schedule_total')
    text = value('correct') + ' / ' + (str(schedule_total) if schedule_total is not None else '—')
    correct, total = _number(row.get('correct'), integer=True), _number(schedule_total, integer=True)
    percent = ('{:.2f}'.format(correct / total * 100).rstrip('0').rstrip('.') + '%'
               if correct is not None and total is not None and total > 0 else '—')
    text += '（' + percent + '）'
    color = '#595959' if baseline else '#000000'
    return '<span style="color:{};font-size:14px"><strong>{}</strong></span>'.format(color, _digest_escape(text))


def _digest_git_text(current, report_snapshot=None):
    snapshot = report_snapshot if report_snapshot is not None else current.get('git_snapshot')
    if not snapshot:
        return '此归档未保存测试时的 Git 提交信息，不能用当前源码版本代替。'
    rebuilt = snapshot.get('origin') == 'report_rebuild'
    parts = []
    if rebuilt:
        parts.append('原归档未保存有效的测试 Git 信息；以下为报告重建时补采的当前源码信息，'
                     '不代表当时测试版本。采集时间：' + str(snapshot.get('captured_at') or '未记录'))
    parts.extend(['编译目录：' + str(snapshot.get('build_dir') or current.get('build_dir') or ''),
                  '分支：' + str(snapshot.get('branch') or '未获取')])
    if snapshot.get('dirty'):
        parts.append(('补采时' if rebuilt else '测试开始时') + '存在未提交的已跟踪文件改动。')
    if snapshot.get('text'):
        parts.append(snapshot['text'])
    if snapshot.get('error'):
        parts.append('Git 信息获取失败：' + snapshot['error'])
    return '\n'.join(parts)


def _git_commit_date(snapshot):
    """Read the commit date from saved evidence, never use the capture date."""
    candidates = [snapshot.get('commit_date')]
    text = snapshot.get('text') or ''
    for label in ('CommitDate', 'Date'):
        match = re.search(r'^' + label + r':[ \t]*(.+)$', text, re.M)
        if match:
            candidates.append(match.group(1).strip())
    for value in candidates:
        if not isinstance(value, str) or not value.strip():
            continue
        value = value.strip()
        try:
            if re.match(r'^\d{4}-\d{2}-\d{2}(?:$|[ T])', value):
                return datetime.date.fromisoformat(value[:10]).isoformat()
            return parsedate_to_datetime(value).date().isoformat()
        except (ValueError, TypeError, OverflowError):
            continue
    return None


def _digest_git_summary(snapshot):
    snapshot = snapshot or {}
    commit = snapshot.get('commit')
    if not commit:
        match = re.search(r'^commit\s+([0-9a-fA-F]{7,64})(?:\s|$)', snapshot.get('text') or '', re.M)
        commit = match.group(1) if match else None
    return 'Commit：{}\n日期：{}'.format(commit or '—', _git_commit_date(snapshot) or '—')


def _digest_markdown(current, state, git_text):
    mode = 'true' if state['bison'] is True else 'false' if state['bison'] is False else '未记录'
    fixed, history, analysis = state['fixed_baseline'], state['history'], state['analysis']
    lines = ['# oGRAC每周用例测试周报（bison = {}）'.format(mode), '',
             '| 测试日期 | 基线<br>{} |{} '.format(_digest_escape(fixed['date']),
                 ''.join(' {} |'.format(_digest_escape(row['date'])) for row in history)),
             '| --- | --- |' + ' --- |' * len(history)]
    for schedule in current['schedules']:
        cells = [_digest_escape(pathlib.PurePosixPath(schedule).name), _digest_result(fixed, schedule, True)]
        cells.extend(_digest_result(row, schedule) for row in history)
        lines.append('| ' + ' | '.join(cells) + ' |')
    def regression_text(count, incomplete):
        return (str(count) + ('（结果不完整）' if incomplete else '')
                if count is not None else '—（不可比较）')
    totals = {key: str(value) + '个' if value is not None else '—'
              for key, value in analysis['case_totals'].items()}
    lines += ['', '## 本周测试结果分析', '',
              ('总共用例数：{planned}；实际执行数量：{executed}；正确数量：{correct}；'
               '失败数量：{failed}；阻塞用例：{blocked}（由于schd超时导致没执行）').format(**totals), '',
              '| 较上次劣化用例数<br>{} | 较基线劣化用例数<br>{} | 本周超时schd个数 | 本周待解决core问题数 |'.format(
                  _digest_escape(analysis['comparison_date'] or '—'), _digest_escape(analysis['baseline_date'])),
              '| --- | --- | --- | --- |', '| {} | {} | {} | {} |'.format(
                  regression_text(analysis['new_regressions'], analysis['regression_incomplete']),
                  regression_text(analysis['baseline_regressions'], analysis['baseline_regression_incomplete']),
                  analysis['timeout_schedules'],
                  str(analysis['core_records']) + ('（检测不完整）' if analysis['core_incomplete_schedules'] else ''))]
    lines += ['', '## 本周测试 Git 提交信息', '', '<table><tr><td>' + _digest_escape(git_text) + '</td></tr></table>',
              '', '## 详细测试文件', '',
              '| 本周测试压缩包 |', '| --- |', '| [weekly_details.zip](weekly_details.zip) |', '']
    return '\n'.join(lines)


def _digest_result_paths(result):
    """Include the complete result tree, including empty directories; never follow links."""
    if result is None:
        return []
    if result.is_symlink():
        raise ValueError('result 不能是符号链接：' + str(result))
    if not result.exists():
        return []
    if not result.is_dir():
        raise ValueError('result 不是目录：' + str(result))
    paths = ['']  # Keep the result root itself, even when it is empty.

    def walk_error(error):
        raise error

    for parent, dirs, files in os.walk(result, followlinks=False, onerror=walk_error):
        dirs.sort()
        files.sort()
        for name in dirs + files:
            node = pathlib.Path(parent) / name
            if node.is_symlink():
                raise ValueError('result 中不允许符号链接：' + str(node))
            is_directory = name in dirs
            if not (node.is_dir() if is_directory else node.is_file()):
                raise ValueError('result 中只能包含普通文件和目录：' + str(node))
            paths.append(node.relative_to(result).as_posix() + ('/' if is_directory else ''))
    return paths


def _digest_zip(root, current):
    # Keep the report allowlist and every file/directory inside each current result.
    names = ['weekly_digest.md', 'weekly_report.xlsx', 'git_commit.txt', 'executed_schedule_list.txt',
             'yat_result_stat_once.csv']
    result_members = set()
    for record in current['records']:
        folder = record.get('folder')
        if not folder:
            continue
        names.append(folder + '/' + pathlib.PurePosixPath(record['schedule']).stem + '.txt')
        members = [folder + '/result/' + relative
                   for relative in _digest_result_paths(_result_dir(current, record))]
        names.extend(members)
        result_members.update(members)
    destination = _child(root, 'weekly_details.zip')
    descriptor, temporary = tempfile.mkstemp(prefix='.weekly_details.', suffix='.tmp', dir=str(root))
    os.close(descriptor)
    members = []
    try:
        with zipfile.ZipFile(temporary, 'w', zipfile.ZIP_DEFLATED, allowZip64=True) as bundle:
            for name in dict.fromkeys(names):
                file = _child(root, name.rstrip('/'))
                available = file.is_dir() if name.endswith('/') else file.is_file()
                if not available:
                    if name in result_members:
                        raise ValueError('result 内容在打包期间缺失或类型改变：' + str(file))
                    continue
                bundle.write(file, arcname=name)
                members.append(name)
        os.replace(temporary, destination)
    finally:
        if os.path.exists(temporary):
            os.unlink(temporary)
    return members


def write_weekly_digest(current_dir, baseline_dir, thresholds, comparison=None, git_build_dir=None):
    current = load_run(current_dir, allow_current_fallback=True)
    if _timestamp(current.get('finished_at')) is None:
        raise ValueError('周报需要已结束运行的 finished_at，未修改历史')
    root = pathlib.Path(current['archive_path'])
    state = _digest_state(current, baseline_dir)
    _digest_refresh_schedule_metadata(current, state, baseline_dir)
    state['analysis'] = _digest_analysis(current, state, thresholds, comparison, baseline_dir)
    git_snapshot = _git_report_snapshot(current, git_build_dir) if git_build_dir is not None else None
    git_text = _digest_git_text(current, git_snapshot)
    _digest_atomic_text(_child(root, 'git_commit.txt'), git_text + '\n')
    git_summary = _digest_git_summary(git_snapshot if git_snapshot is not None else current.get('git_snapshot'))
    _digest_atomic_text(_child(root, 'weekly_digest.md'), _digest_markdown(current, state, git_summary))
    state['zip_members'] = _digest_zip(root, current)
    _digest_atomic_text(_child(root, 'weekly_history.json'), json.dumps(state, ensure_ascii=False, indent=2) + '\n')
    return state


# Embedded command dispatcher. The deployed script needs only Python's standard library.
import csv
import datetime
import json
import math
import os
import pathlib
import re
import shutil
import sys
import time
import uuid

if 'core_run' not in globals():
    from core_monitor import core_configure, core_run
if 'write_weekly_digest' not in globals():
    from weekly_digest import capture_git_snapshot, report_lock, write_weekly_digest
if 'count_schedule_bytes' not in globals():
    from schedule_counter import count_schedule, count_schedule_bytes
if 'schedule_count_fallback' not in globals():
    from weekly_helper import schedule_count_fallback

DEFAULT_THRESHOLDS = {
    'yellow_percent': 2.0,
    'red_percent': 10.0,
    'time_correct_tolerance_percent': 2.0,
}


def _cli_now():
    return datetime.datetime.now().astimezone().isoformat(timespec='seconds')


def _cli_json_write(path, value):
    path = pathlib.Path(path)
    temporary = path.with_name(path.name + '.tmp')
    temporary.write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    os.replace(str(temporary), str(path))


def _cli_number(value, integer=False):
    if value in ('', 'NA', 'None', None):
        return None
    result = int(value) if integer else float(value)
    if not math.isfinite(result) or result < 0:
        raise ValueError('invalid non-negative number: ' + str(value))
    return result


def _cli_core_load(case_dir, yat_ran):
    """Read only saved metadata, never the core dump itself."""
    if not yat_ran:
        return dict(events=[], detection=dict(state='not_run', errors=[], warnings=[]))
    path = pathlib.Path(case_dir) / 'core_events.json'
    try:
        if path.is_symlink():
            raise ValueError('Core 元数据文件不能是符号链接')
        data = json.loads(path.read_text(encoding='utf-8'))
        if not isinstance(data, dict) or not isinstance(data.get('events'), list):
            raise ValueError('Core 元数据格式无效')
        detection = data.get('detection')
        if (not isinstance(detection, dict) or detection.get('state') not in ('complete', 'error')
                or not isinstance(detection.get('errors'), list)):
            raise ValueError('Core 检测状态缺失或无效')
        return data
    except (OSError, ValueError, TypeError) as error:
        return dict(events=[], detection=dict(state='error', errors=[str(error)], warnings=[]))


def _cli_core_record(record, archive, yat_ran):
    data = _cli_core_load(pathlib.Path(archive) / (record.get('folder') or ''), yat_ran)
    record['core_events'] = data['events']
    record['core_detection'] = data['detection']


def _cli_snapshot_schedules(archive, test_dir, schedules):
    """Count the exact source bytes saved before any database operations."""
    root, source_root = pathlib.Path(archive).resolve(), pathlib.Path(test_dir).resolve()
    counts = {}
    for schedule in schedules:
        source = _child(source_root, schedule)
        raw = source.read_bytes()
        item = count_schedule_bytes(raw, str(source))
        relative = 'schedule_snapshots/' + schedule
        snapshot = _child(root, relative)
        snapshot.parent.mkdir(parents=True, exist_ok=True)
        snapshot.write_bytes(raw)
        item.update(source='运行前 SCHD 快照', snapshot_path=relative, source_note='',
                    count_rule='重复条目和 valid=false 均计入用例总数；忽略 # 注释')
        counts[schedule] = item
    return counts


def _cli_schedule_fields(record, data):
    count = (data.get('schedule_counts') or {}).get(record['schedule']) or {}
    record['schedule_total'] = count.get('total')
    record['schedule_total_source'] = count.get('source')
    record['schedule_total_note'] = count.get('source_note')


def _cli_backfill_current_counts(archive):
    """Persist only this report's missing totals; never rewrite other archives."""
    run = load_run(archive, allow_current_fallback=True)
    path = _child(pathlib.Path(archive).resolve(), 'schedule_counts.json')
    counts = (json.loads(path.read_text(encoding='utf-8-sig'))['counts'] if path.exists() else {})
    changed = False
    for schedule, metadata in run['_schedule_totals'].items():
        if (metadata['schedule_total_source'] in ('最新 SCHD 补算', '归档 SCHD 快照补算') and
                metadata['schedule_total'] is not None and
                _schedule_total_metadata(counts.get(schedule))['schedule_total'] is None):
            counts[schedule] = dict(total=metadata['schedule_total'], source=metadata['schedule_total_source'],
                                    source_note=metadata['schedule_total_note'] or '')
            changed = True
    if changed:
        _cli_json_write(path, dict(schema=1, counts=counts))


def _cli_save_run(archive, data):
    archive = pathlib.Path(archive)
    _cli_json_write(archive / 'run.json', data)
    path = archive / 'yat_result_stat_once.csv'
    temporary = path.with_name(path.name + '.tmp')
    with temporary.open('w', encoding='utf-8-sig', newline='') as stream:
        writer = csv.writer(stream)
        writer.writerow(['序号', '开始时间', '结束时间', 'YAT耗时(秒)', 'Schedule文件',
                         '正确数', '用例总数', 'YAT已执行数', 'YAT汇总正确率', '状态', 'YAT退出码', '日志目录',
                         'Core文件数', 'Core检测状态', 'Core原路径'])
        for item in sorted(data['records'], key=lambda r: r['index']):
            correct, total = item.get('correct'), item.get('total')
            rate = correct / total if correct is not None and total else None
            row = [item.get('index'), item.get('started_at'), item.get('finished_at'),
                   item.get('yat_seconds'), item['schedule'], correct, item.get('schedule_total'), total,
                   '{:.2%}'.format(rate) if rate is not None else None,
                   item['status'], item.get('yat_exit'), item.get('folder')]
            detection = item.get('core_detection') or {}
            events = item.get('core_events') or []
            row.extend([len(events) if detection.get('state') == 'complete' or events else None,
                        detection.get('state', 'not_checked'),
                        '\n'.join(str(e.get('path', '')) for e in events)])
            writer.writerow(["'" + v if isinstance(v, str) and v.startswith(('=', '+', '-', '@'))
                             else v for v in row])
    os.replace(str(temporary), str(path))


def _cli_contained(path, parent):
    try:
        path.resolve().relative_to(parent.resolve())
        return True
    except ValueError:
        return False


def _cli_validate_locations(build_dir, test_dir, archive_dir, baseline_dir):
    build, test, archive = map(pathlib.Path, (build_dir, test_dir, archive_dir))
    forbidden = [test / 'result', pathlib.Path('/home/ograc/install'),
                 pathlib.Path('/home/ograc/data'), pathlib.Path('/data/data'),
                 build.parent / 'ograc_data']
    for path in [archive] + ([pathlib.Path(baseline_dir)] if baseline_dir else []):
        if any(_cli_contained(path, p) for p in forbidden):
            raise ValueError('归档或基线目录位于结果目录或重装清理范围内：' + str(path))
    for path in (build, test):
        if any(_cli_contained(path, p) for p in forbidden[1:]):
            raise ValueError('编译或用例目录位于重装清理范围内：' + str(path))
    if baseline_dir and archive.resolve() == pathlib.Path(baseline_dir).resolve():
        raise ValueError('当前归档和基线不能相同')


def _cli_chmod_test_tree(test_dir, archive_root, baseline_dir):
    root = pathlib.Path(test_dir).resolve()
    excluded = [pathlib.Path(archive_root).resolve()]
    if baseline_dir:
        excluded.append(pathlib.Path(baseline_dir).resolve())
    for directory, subdirs, files in os.walk(str(root), followlinks=False):
        current = pathlib.Path(directory)
        if any(_cli_contained(current, p) for p in excluded):
            subdirs[:] = []
            continue
        current.chmod(0o777)
        subdirs[:] = [d for d in subdirs if not (current / d).is_symlink()
                      and not any(_cli_contained(current / d, p) for p in excluded)]
        for filename in files:
            path = current / filename
            if not path.is_symlink() and not any(_cli_contained(path, p) for p in excluded):
                path.chmod(0o777)


def helper_main(args):
    mode, *args = args
    if mode == 'count_schedule':
        for path in args:
            count = count_schedule(path)
            print('{}\t用例总数：{}\t去重名称：{}\t重复出现：{}\tvalid=false：{}'.format(
                count['source_path'], count['total'], count['unique_total'],
                count['duplicate_occurrences'], count['no_validation_total']))
    elif mode == 'schedule_total':
        archive, schedule = args
        data = json.loads((pathlib.Path(archive) / 'run.json').read_text(encoding='utf-8'))
        print(data['schedule_counts'][schedule]['total'])
    elif mode == 'core_config':
        archive, core_dir, pattern_file, expected_pattern = args
        archive, core_root = pathlib.Path(archive), pathlib.Path(core_dir)
        data = json.loads((archive / 'run.json').read_text(encoding='utf-8'))
        # 保证不会把 core 本体随 result 或归档目录移动，也不位于重装清理目录。
        forbidden = [archive, pathlib.Path(data['test_dir']) / 'result',
                     pathlib.Path('/home/ograc/install'), pathlib.Path('/home/ograc/data'),
                     pathlib.Path('/data/data'), pathlib.Path(data['build_dir']).parent / 'ograc_data']
        if any(_cli_contained(core_root, p) or _cli_contained(p, core_root) for p in forbidden):
            raise ValueError('Core 目录不能与归档、result 或重装清理目录重叠')
        data['core_config'] = core_configure(core_dir, pattern_file, expected_pattern)
        _cli_save_run(archive, data)
        print('Core 目录：' + str(core_root) + '；目录权限：777')
        print('已设置系统 core_pattern：' + expected_pattern)
    elif mode == 'core_run':
        case_dir, core_dir, pattern_file, expected_pattern, *command = args
        sys.exit(core_run(case_dir, core_dir, pattern_file, expected_pattern, command))
    elif mode == 'core_result':
        case_dir, fallback_started = args
        data = _cli_core_load(case_dir, True)
        seconds = _cli_number(data.get('yat_seconds'))
        if seconds is None:
            seconds = max(0, time.monotonic() - float(fallback_started))
        print('{:.3f} {} {}'.format(seconds, len(data['events']), data['detection']['state']))
    elif mode == 'clock':
        print('{:.9f}'.format(time.monotonic()))
    elif mode == 'duration':
        print('{:.3f}'.format(max(0, time.monotonic() - float(args[0]))))
    elif mode == 'baseline':
        root, explicit, exclude, *schedules = args
        if not schedules and pathlib.Path(exclude).is_dir():
            schedules = load_run(exclude)['schedules']
        baseline = None if explicit == '__NONE__' else choose_baseline(
            root, explicit or None, schedules, exclude)
        print(str(baseline) if baseline else '')
    elif mode == 'validate':
        _cli_validate_locations(*args)
    elif mode == 'validate_root':
        test, archive_root = map(pathlib.Path, args)
        if _cli_contained(test, archive_root):
            raise ValueError('归档根目录不能等于或包含整个用例目录，请指定独立目录或用例目录下的 archive')
    elif mode == 'chmod_cases':
        _cli_chmod_test_tree(*args)
    elif mode == 'init':
        archive, baseline, build, test, thresholds_file, bison, *schedules = args
        if bison not in ('0', '1'):
            raise ValueError('Bison 开关必须为 0 或 1')
        thresholds = dict(DEFAULT_THRESHOLDS)
        if thresholds_file:
            custom = json.loads(pathlib.Path(thresholds_file).read_text(encoding='utf-8-sig'))
            if not isinstance(custom, dict) or set(custom) - set(thresholds):
                raise ValueError('阈值配置包含未知字段，或不是 JSON 对象')
            thresholds.update(custom)
        for key, value in thresholds.items():
            if isinstance(value, bool) or not isinstance(value, (int, float)) or not math.isfinite(value) or value < 0:
                raise ValueError('阈值必须是非负数：' + key)
        thresholds = _thresholds(thresholds)
        schedule_counts = _cli_snapshot_schedules(archive, test, schedules)
        data = dict(schema=2, started_at=_cli_now(), finished_at=None, complete=False,
                    run_id=str(uuid.uuid4()),
                    schedules=schedules, records=[], baseline=baseline or None,
                    build_dir=build, test_dir=test, thresholds=thresholds, exit_code=None,
                    bison_requested=(bison == '1'), git_snapshot=capture_git_snapshot(build),
                    schedule_counts=schedule_counts)
        _cli_save_run(archive, data)
    elif mode == 'record':
        (archive, index, schedule, folder, started, finished, correct, total,
         seconds, status, yat_exit, total_seconds) = args
        archive = pathlib.Path(archive)
        data = json.loads((archive / 'run.json').read_text(encoding='utf-8'))
        record = dict(index=int(index), schedule=schedule, folder=folder,
                      started_at=started or None, finished_at=finished or None,
                      correct=_cli_number(correct, True), total=_cli_number(total, True),
                      yat_seconds=_cli_number(seconds), status=status,
                      yat_exit=_cli_number(yat_exit, True), elapsed_seconds=_cli_number(total_seconds))
        _cli_core_record(record, archive, record['yat_exit'] is not None)
        _cli_schedule_fields(record, data)
        data['records'] = [r for r in data['records'] if r['schedule'] != schedule] + [record]
        _cli_save_run(archive, data)
    elif mode == 'finish':
        archive, exit_code, interrupted_index = args
        archive = pathlib.Path(archive)
        data = json.loads((archive / 'run.json').read_text(encoding='utf-8'))
        recorded = {r['schedule'] for r in data['records']}
        for index, schedule in enumerate(data['schedules'], 1):
            if schedule not in recorded:
                folder = '{:02d}_{}'.format(index, pathlib.PurePosixPath(schedule).stem)
                interrupted = index == int(interrupted_index)
                if not interrupted or not (archive / folder).is_dir():
                    folder = None
                record = dict(index=index, schedule=schedule, folder=folder,
                    started_at=None, finished_at=None, correct=None, total=None,
                    yat_seconds=None, yat_exit=None, status='INTERRUPTED'
                    if interrupted else 'NOT_RUN')
                _cli_core_record(record, archive, interrupted)
                _cli_schedule_fields(record, data)
                data['records'].append(record)
        data['finished_at'] = _cli_now()
        data['exit_code'] = int(exit_code)
        data['complete'] = len(data['records']) == len(data['schedules']) and all(
            r.get('correct') is not None and r.get('total', 0) and
            r.get('status') in ('PASS', 'CASE_FAILED') and r.get('yat_exit') in (0, 1) and
            (r.get('core_detection') or {}).get('state') != 'error' and
            r.get('folder') and (archive / r['folder'] / 'result').is_dir() and
            not (archive / r['folder'] / 'result').is_symlink()
            for r in data['records'])
        _cli_save_run(archive, data)
    elif mode == 'report':
        archive, baseline, thresholds_file = args[:3]
        test_override = args[3] if len(args) > 3 else ''
        build_override = args[4] if len(args) > 4 else ''
        metadata = pathlib.Path(archive) / 'run.json'
        saved = json.loads(metadata.read_text(encoding='utf-8')) if metadata.exists() else {}
        test_dir = (test_override or saved.get('test_dir') or
                    '/home/regress/gauss100-oltp-testcase/Zengine_SQL_Testcase')
        build_dir = build_override or saved.get('build_dir') or '/data/ograc/oGRAC'
        thresholds = dict(saved.get('thresholds') or DEFAULT_THRESHOLDS)
        if thresholds_file:
            custom = json.loads(pathlib.Path(thresholds_file).read_text(encoding='utf-8-sig'))
            if not isinstance(custom, dict) or set(custom) - set(thresholds):
                raise ValueError('阈值配置包含未知字段，或不是 JSON 对象')
            thresholds.update(custom)
        with report_lock(archive), schedule_count_fallback(test_dir):
            _cli_backfill_current_counts(archive)
            report = write_report(archive, baseline or None, thresholds)
            digest = write_weekly_digest(archive, baseline or None, thresholds, report,
                                         git_build_dir=build_dir)
        print('Excel 报告：' + str(pathlib.Path(archive) / 'weekly_report.xlsx'))
        print('邮件周报：' + str(pathlib.Path(archive) / 'weekly_digest.md'))
        print('详细测试压缩包：' + str(pathlib.Path(archive) / 'weekly_details.zip'))
        print('Excel 比较基线：' + (baseline or '无，未进行基线对比'))
        print('Excel 上次测试归档：' + (report['previous_archive'] or '无符合条件的上次测试'))
        print('周报分析对比日期：' + (digest['analysis']['comparison_date'] or '无上次测试'))
        print('相比基线展示的劣化用例：' + (str(report['stats']['displayed_regressions']) if baseline else '不可比较'))
        previous_report = report['previous_comparison']
        print('相比上次展示的劣化用例：' + (str(previous_report['stats']['displayed_regressions'])
                                        if previous_report is not None else '不可比较'))
    elif mode == 'classify':
        exit_code, correct, total = args
        print(_classify_yat(_exit_code(exit_code), _number(correct, integer=True), _number(total, integer=True)))
    elif mode == 'parse':
        latest = ''
        ansi = re.compile(r'\x1b\[[0-?]*[ -/]*[@-~]')
        with open(args[0], encoding='utf-8', errors='replace') as stream:
            for line in stream:
                line = ansi.sub('', line)
                if 'Testing Result' in line:
                    latest = line.split('Testing Result', 1)[1]
        match = re.search(r'(?<![\d/])(\d+)\s*/\s*(\d+)(?![\d/])', latest)
        if not match or int(match[1]) > int(match[2]):
            print('NA NA NA')
        else:
            correct, total = int(match[1]), int(match[2])
            print(correct, total, '{:.2%}'.format(correct / total) if total else 'NA')
    elif mode in ('check_sql', 'check_bison'):
        output = pathlib.Path(args[0]).read_text(encoding='utf-8', errors='replace')
        failed = re.search(r'\b(?:OG|CT|ZS|ORA|SP2)-\d+', output)
        marker = re.search(r'^\s*' + re.escape(args[1]) + r'\s*$', output, re.M)
        if failed or not marker:
            if mode == 'check_bison':
                raise ValueError('Bison 参数设置报错或未确认配置值、运行值均为 TRUE，请检查 bison.log')
            raise ValueError('前置 SQL 出错或未执行到结束，请检查 prepare_sql.log')
        if mode == 'check_bison':
            print('已确认 USE_BISON_PARSER 的配置值和运行值均为 TRUE。')
    elif mode == 'patch':
        path, backup = map(pathlib.Path, args)
        lines = path.read_text(encoding='utf-8').splitlines(keepends=True)
        target = '''if [[ ${OS_ARCH} =~ "aarch64" ]]; then
result_str=$(python3 ${GET_CONFIG} "OGRAC_NUMA_CPU_INFO")
if [ -z "$result_str" ]; then
log "[START]OGRAC_NUMA_CPU_INFO is empty"
echo "Error: OGRAC_NUMA_CPU_INFO is empty."
exit 1
fi
numactl_str="numactl -C ${result_str}"
fi'''.splitlines()

        def mismatch(reason, first=0, last=None):
            actual = ''.join('{}: {}\n'.format(i + 1, lines[i].rstrip('\r\n'))
                             for i in range(first, len(lines) if last is None else last))
            raise ValueError(
                'NUMA 配置块与预期不同：{}\n文件：{}\n'
                '当前预期检测的内容为（log 行可省略；允许空行、整行注释和缩进差异）：\n{}\n'
                '当前实际检测的内容为（带行号）：\n{}\n'
                '未修改 cluster.sh。请检查 cluster.sh 是否更新，并同步更新脚本后重试。'.format(
                    reason, path, '\n'.join(target), actual or '（文件为空）'))

        starts = [i for i, line in enumerate(lines)
                  if re.match(r'^\s*(?:function\s+)?start_ograc\s*\(\s*\)\s*\{\s*$', line)]
        if len(starts) != 1:
            mismatch('无法唯一定位 start_ograc()，检测到 {} 个函数定义。'.format(len(starts)))
        start = starts[0]
        end = next((i for i in range(start + 1, len(lines)) if re.match(r'^}\s*$', lines[i])), None)
        next_function = next((i for i in range(start + 1, end if end is not None else len(lines))
                              if re.match(r'^\s*(?:function\s+[\w-]+\s*(?:\(\s*\)\s*)?|'
                                          r'[\w-]+\s*\(\s*\)\s*)(?:\{|(?:#.*)?$)', lines[i])), None)
        if next_function is not None:
            mismatch('无法定位 start_ograc() 结束位置：结束前出现了其他函数定义。', start, next_function + 1)
        if end is None:
            mismatch('无法定位 start_ograc() 结束位置。', start)
        # Match only the known old/new block, while retaining original line positions.
        # Unknown commands or extra references must not cause a partial deletion.
        significant = [(i, line) for i, line in enumerate(lines[start + 1:end], start + 1)
                       if line.strip() and not line.lstrip().startswith('#')]
        compact = lambda s: re.sub(r'\s+', '', s)
        normalized = [compact(line) for _, line in significant]
        matches = []
        for variant in (target, target[:3] + target[4:]):
            wanted = list(map(compact, variant))
            for i in range(len(significant) - len(wanted) + 1):
                if normalized[i:i + len(wanted)] == wanted:
                    matches.append((significant[i][0], significant[i + len(wanted) - 1][0] + 1))
        references = [i for i, line in significant if 'OGRAC_NUMA_CPU_INFO' in line]
        shutil.copy2(path, backup)
        if not matches and not references:
            print('指定 NUMA 配置块已不存在，无需修改。')
        elif len(matches) != 1:
            reason = ('当前没有检测到符合预期的完整 NUMA 配置块。' if not matches else
                      '检测到 {} 个符合预期的 NUMA 配置块，无法唯一定位。'.format(len(matches)))
            mismatch(reason, start, end + 1)
        else:
            first, last = matches[0]
            if any(not first <= i < last for i in references):
                mismatch('目标块之外仍有 OGRAC_NUMA_CPU_INFO 引用，无法确认完整修改范围。', start, end + 1)
            del lines[first:last]
            path.write_text(''.join(lines), encoding='utf-8')
            print('已删除指定 NUMA 配置块，原文件已备份。')
    else:
        raise ValueError('未知 helper 命令：' + mode)


if __name__ == '__main__':
    try:
        helper_main(sys.argv[1:])
    except (ValueError, OSError, KeyError, TypeError) as error:
        print('错误：' + str(error), file=sys.stderr)
        sys.exit(2)

PY
}

command -v python3 >/dev/null || die '缺少命令：python3'
python3 -c 'import sys; sys.exit(0 if sys.version_info >= (3, 8) else 1)' || die '需要 Python 3.8 或更新版本'
if (( ${#COUNT_SCHEDULE_FILES[@]} )); then
    [[ -z $REPORT_ONLY ]] || die '--count-schedule 不能与 --report-only 同时使用'
    helper count_schedule "${COUNT_SCHEDULE_FILES[@]}"
    exit 0
fi
if [[ -n $THRESHOLDS_FILE ]]; then
    [[ -f $THRESHOLDS_FILE ]] || die '阈值配置文件不存在'
    THRESHOLDS_FILE=$(python3 -c 'import pathlib,sys; print(pathlib.Path(sys.argv[1]).resolve())' "$THRESHOLDS_FILE")
fi
if [[ -n $BASELINE_ARG && $BASELINE_ARG != __NONE__ ]]; then
    BASELINE_ARG=$(cd -- "$BASELINE_ARG" && pwd -P) || die '指定的基线目录不存在'
fi
if [[ -n $REPORT_ONLY ]]; then
    REPORT_ONLY=$(cd -- "$REPORT_ONLY" && pwd -P) || die '报告归档目录不存在'
    ARCH_ROOT=${ARCH_ROOT:-"$(dirname -- "$REPORT_ONLY")"}
    if [[ -z $BASELINE_ARG && -f $REPORT_ONLY/run.json ]]; then
        # 离线重建优先使用这次运行当时选择的基线，避免改拿更晚的运行作比较。
        BASELINE_DIR=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1], encoding="utf-8")).get("baseline") or "")' "$REPORT_ONLY/run.json")
        [[ -z $BASELINE_DIR ]] || BASELINE_DIR=$(helper baseline "$ARCH_ROOT" "$BASELINE_DIR" "$REPORT_ONLY")
    else
        BASELINE_DIR=$(helper baseline "$ARCH_ROOT" "$BASELINE_ARG" "$REPORT_ONLY")
    fi
    helper report "$REPORT_ONLY" "$BASELINE_DIR" "$THRESHOLDS_FILE" "$REPORT_TEST_DIR" "$REPORT_BUILD_DIR"
    exit 0
fi

[[ $(id -u) == 0 ]] || die '请使用 root 运行'
for command in python3 sh bash su tee flock chmod chown cp mv date sleep; do
    command -v "$command" >/dev/null || die "缺少命令：$command"
done
# local_install.sh 使用 Bash 语法且内部继续调用 sh，不能在 dash 环境直接运行。
sh -c 'test -n "${BASH_VERSION:-}"' || die '/bin/sh 必须兼容 Bash（当前安装脚本的要求）'
BUILD_DIR=$(cd -- "$BUILD_DIR" && pwd -P) || die '编译目录不存在'
TEST_DIR=$(cd -- "$TEST_DIR" && pwd -P) || die '用例目录不存在'
[[ -f $BUILD_DIR/build/local_install.sh ]] || die '编译目录中缺少 build/local_install.sh'
for file in zctl.py ora-dialect.sql "${SCHEDULE_LIST[@]}"; do
    [[ -f $TEST_DIR/$file ]] || die "缺少用例文件：$TEST_DIR/$file"
done

read_db_password() {
    local db_password=$PASSWORD_INPUT
    if (( ! PASSWORD_PROVIDED )); then
        printf '请输入数据库安装密码（注意用例执行调用的默认密码）：' >&2
        if ! IFS= read -r -s db_password; then
            printf '\n' >&2
            die '未读取到数据库安装密码，已停止；尚未编译或重装数据库'
        fi
        printf '\n' >&2
    fi
    [[ -n $db_password ]] || die '数据库安装密码不能为空，已停止；尚未编译或重装数据库'
    DB_CONNECT="sys/${db_password}@127.0.0.1:1611"
    unset db_password PASSWORD_INPUT PASSWORD_PROVIDED
}
read_db_password

ARCH_NAME=${ARCH_NAME:-"full_$(date +%Y%m%d_%H%M%S)_$$"}
[[ $ARCH_NAME != . && $ARCH_NAME != .. && $ARCH_NAME != */* && $ARCH_NAME != *\\* &&
   $ARCH_NAME != *$'\n'* && $ARCH_NAME != *$'\r'* && $ARCH_NAME != *$'\t'* ]] || die '归档名称必须是单层目录名'
ARCH_ROOT=${ARCH_ROOT:-"$TEST_DIR/archive"}
RESULT_DIR=$TEST_DIR/result
[[ ! -L $RESULT_DIR ]] || die 'result 不能是符号链接'
[[ ! -e $RESULT_DIR || -d $RESULT_DIR ]] || die 'result 已存在但不是目录'
helper validate "$BUILD_DIR" "$TEST_DIR" "$ARCH_ROOT/$ARCH_NAME" ''
helper validate_root "$TEST_DIR" "$ARCH_ROOT"
mkdir -p -- "$ARCH_ROOT"
ARCH_ROOT=$(cd -- "$ARCH_ROOT" && pwd -P)
case "$ARCH_ROOT/" in "$RESULT_DIR/"*) die '归档目录不能放在 result 内部' ;; esac
# 锁在本机 /tmp 中；子进程关闭描述符，避免数据库后台进程长期持有锁。
exec 9>/tmp/ograc_full_yat_ograc.lock
flock -n 9 || die '已有另一个 ograc 全量测试脚本正在运行'
ARCH_DIR=$ARCH_ROOT/$ARCH_NAME
BASELINE_DIR=$(helper baseline "$ARCH_ROOT" "$BASELINE_ARG" "$ARCH_DIR" "${SCHEDULE_LIST[@]}")
helper validate "$BUILD_DIR" "$TEST_DIR" "$ARCH_DIR" "$BASELINE_DIR"
mkdir -- "$ARCH_DIR" || die "归档目录已存在或无法创建：$ARCH_DIR"
FULL_LOG=$ARCH_DIR/yat_full_exec_once.log
STAT_LOG=$ARCH_DIR/yat_result_stat_once.csv
LIST_FILE=$ARCH_DIR/executed_schedule_list.txt
touch "$FULL_LOG"
helper init "$ARCH_DIR" "$BASELINE_DIR" "$BUILD_DIR" "$TEST_DIR" "$THRESHOLDS_FILE" "$USE_BISON" "${SCHEDULE_LIST[@]}"
START_TIME=$(date '+%Y-%m-%d %H:%M:%S')
CURRENT_INDEX=0
FINISHED=0
OVERALL_RC=0
ABORT=0

log() { printf '[%s] %s\n' "$(date '+%F %T')" "$*" | tee -a "$FULL_LOG"; }
on_exit() {
    local rc=$?
    trap - EXIT
    if (( ! FINISHED )); then
        printf '\n运行提前结束，退出码：%s；当前序号：%s。已有统计和日志保留在：%s\n' \
            "$rc" "$CURRENT_INDEX" "$ARCH_DIR" >&2
        printf '\n提前结束时间：%s；退出码：%s；当前序号：%s\n' \
            "$(date '+%F %T')" "$rc" "$CURRENT_INDEX" >> "$LIST_FILE"
        # 中断时保留原地 result，避免在子进程仍写入时搬动目录。
        set +e
        helper finish "$ARCH_DIR" "$rc" "$CURRENT_INDEX"
        helper report "$ARCH_DIR" "$BASELINE_DIR" "$THRESHOLDS_FILE" "$TEST_DIR" >> "$FULL_LOG" 2>&1
        if [[ $? != 0 ]]; then
            printf '未能生成中断报告；原始日志和 run.json 已保留。\n' >&2
        fi
    fi
    exit "$rc"
}
trap on_exit EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

run_logged() {
    local output=$1
    shift
    local -a codes
    if "$@" 9>&- 2>&1 | tee -a "$FULL_LOG" "$output" 9>&-; then
        codes=("${PIPESTATUS[@]}")
    else
        codes=("${PIPESTATUS[@]}")
    fi
    # 日志保存失败不能当成一次正常测试。
    (( codes[1] == 0 )) || { printf '写日志失败\n' >&2; exit 2; }
    return "${codes[0]}"
}

prepare_files() {
    cd -- "$TEST_DIR" || return
    # 用例文件保持原要求的权限；跳过历史归档/基线，避免每组改动历史结果。
    helper chmod_cases "$TEST_DIR" "$ARCH_ROOT" "$BASELINE_DIR" || return
    cp -- zctl.py "$INSTALL_DIR/bin/zctl.py" || return
    chown "$DB_USER:$DB_GROUP" "$INSTALL_DIR/bin/zctl.py" || return
    chmod 755 "$INSTALL_DIR/bin/zctl.py" || return
}

run_bison_sql() {
    local sql_command
    printf -v sql_command 'source ~/.bashrc && cd -- %q && exec %q %q -q' \
        "$TEST_DIR" "$INSTALL_DIR/bin/ogsql" "$DB_CONNECT"
    {
        # ogsql 支持 EXIT ROLLBACK，但 SQL 出错时可能仍返回 0，必须回读检查。
        printf 'whenever sqlerror exit rollback\n'
        printf 'set heading off\nset feedback off\nset echo off\n'
        printf 'alter system set use_bison_parser=true;\n'
        printf "select name, value, runtime_value from SYS.DV_PARAMETERS where name = 'USE_BISON_PARSER';\n"
        # 使用固定列别名，避免将字符串列标题误判为查询到的成功标记。
        printf "select '%s' as BISON_CHECK from SYS.DV_PARAMETERS where name = 'USE_BISON_PARSER' and value = 'TRUE' and runtime_value = 'TRUE';\n" "$BISON_MARKER"
        printf 'quit\n'
    } | su - "$DB_USER" -s /bin/bash -c "$sql_command"
}

run_prepare_sql() {
    local sql_command
    # 用 %q 引用连接串和路径；不会将连接串写入日志。
    printf -v sql_command 'source ~/.bashrc && cd -- %q && exec %q %q -q' \
        "$TEST_DIR" "$INSTALL_DIR/bin/ogsql" "$DB_CONNECT"
    {
        printf 'whenever sqlerror continue\n'
        # 上面的 su 命令已切到用例目录；ogsql 的 @ 文件名不能加双引号。
        printf '@ora-dialect.sql\n'
        printf "select '%s' from SYS_DUMMY;\n" "$SQL_MARKER"
        printf 'quit\n'
    } | su - "$DB_USER" -s /bin/bash -c "$sql_command"
}

run_yat() {
    local yat_command
    # 使用 ograc 的登录环境和 PATH；日志仍由 root 主脚本保存。
    printf -v yat_command 'source ~/.bashrc && cd -- %q && ulimit -c unlimited && exec yat suite run -s %q --test-dir %q --timeout=%q' \
        "$TEST_DIR" "$SCHEDULE" "$TEST_DIR" "$YAT_TIMEOUT"
    helper core_run "$CASE_DIR" "$CORE_DIR" "$CORE_PATTERN_FILE" "$CORE_PATTERN" \
        su - "$DB_USER" -s /bin/bash -c "$yat_command"
}

install_database_with_retry() {
    local attempt install_rc=0
    local max_attempts=$((INSTALL_MAX_RETRIES + 1))
    for ((attempt=1; attempt<=max_attempts; attempt++)); do
        # 所有轮次追加到同一安装日志，保留失败输出和尝试边界。
        run_logged "$CASE_DIR/install.log" printf '\n[%s] 重装单节点数据库：第 %s/%s 次安装尝试\n' \
            "$(date '+%F %T')" "$attempt" "$max_attempts" || return
        if run_logged "$CASE_DIR/install.log" bash -c \
            'cd -- "$1" && sh build/local_install.sh install -u ograc' _ "$BUILD_DIR"; then
            run_logged "$CASE_DIR/install.log" printf '[%s] 第 %s/%s 次安装成功\n' \
                "$(date '+%F %T')" "$attempt" "$max_attempts" || return
            return 0
        else
            install_rc=$?
        fi
        if (( attempt == max_attempts )); then
            run_logged "$CASE_DIR/install.log" printf '[%s] 错误：安装连续 %s 次失败（已重试 %s 次），最后退出码：%s；停止后续测试\n' \
                "$(date '+%F %T')" "$max_attempts" "$INSTALL_MAX_RETRIES" "$install_rc" || return
            return "$install_rc"
        fi
        run_logged "$CASE_DIR/install.log" printf '[%s] 安装失败，退出码：%s；等待 %s 秒后进行第 %s/%s 次重试\n' \
            "$(date '+%F %T')" "$install_rc" "$INSTALL_RETRY_DELAY" "$attempt" "$INSTALL_MAX_RETRIES" || return
        sleep "$INSTALL_RETRY_DELAY" 9>&- || return
    done
}

prepare_database() {
    local sql_rc=0 sql_check_rc=0
    if (( NEED_COMPILE && CURRENT_INDEX == 1 )); then
        log '首次编译 debug 安装包（本次全量测试仅编译一次）'
        run_logged "$CASE_DIR/compile.log" bash -c \
            'cd -- "$1" && sh build/local_install.sh compile -b debug' _ "$BUILD_DIR" || return
    fi
    install_database_with_retry || return
    run_logged "$CASE_DIR/prepare_files.log" prepare_files || return
    if (( USE_BISON )); then
        log '启用 Bison 解析器并检查配置值、运行值均为 TRUE'
        run_logged "$CASE_DIR/bison.log" run_bison_sql || {
            log 'Bison 参数设置命令失败，本组不执行 YAT；详见 bison.log'
            return 1
        }
        run_logged "$CASE_DIR/bison_check.log" helper check_bison "$CASE_DIR/bison.log" "$BISON_MARKER" || {
            log '未能确认 Bison 参数生效，本组不执行 YAT；详见 bison.log / bison_check.log'
            return 1
        }
    fi
    # 前置 SQL 允许报错；保存原始输出和检查结果后继续本组测试。
    run_logged "$CASE_DIR/prepare_sql.log" run_prepare_sql || sql_rc=$?
    run_logged "$CASE_DIR/prepare_check.log" helper check_sql \
        "$CASE_DIR/prepare_sql.log" "$SQL_MARKER" || sql_check_rc=$?
    if (( sql_rc != 0 || sql_check_rc != 0 )); then
        log "警告：前置 SQL 报错或未执行到结束（命令退出码=$sql_rc，检查退出码=$sql_check_rc），已忽略，继续修改 cluster.sh 和执行 YAT；详见 prepare_sql.log / prepare_check.log"
    fi
    run_logged "$CASE_DIR/patch_cluster.log" helper patch \
        "$INSTALL_DIR/bin/cluster.sh" "$CASE_DIR/cluster.sh.before" || return
    run_logged "$CASE_DIR/patch_cluster.log" bash -n "$INSTALL_DIR/bin/cluster.sh" || return
}

{
    printf 'YAT 全量测试清单\n执行开始时间：%s\n' "$START_TIME"
    printf '编译目录：%s\n用例目录：%s\n首次编译：%s\n' "$BUILD_DIR" "$TEST_DIR" "$NEED_COMPILE"
    printf '每组启用 Bison 解析器：%s（1=启用并回读检查，0=不额外设置）\n' "$USE_BISON"
    printf 'SQL 和 YAT 执行用户：%s\n' "$DB_USER"
    printf '安装失败最多重试：%s 次；重试间隔：%s 秒\n' "$INSTALL_MAX_RETRIES" "$INSTALL_RETRY_DELAY"
    printf 'Core 目录：%s\nCore 命名规则：%s\n' "$CORE_DIR" "$CORE_PATTERN"
    printf 'Schedule 总数：%s\n归档目录：%s\n\n' "${#SCHEDULE_LIST[@]}" "$ARCH_DIR"
    printf '比较基线：%s\n\n' "${BASELINE_DIR:-无（本次仅展示本周）}"
    for i in "${!SCHEDULE_LIST[@]}"; do printf '%02d. %s\n' "$((i+1))" "${SCHEDULE_LIST[$i]}"; done
} > "$LIST_FILE"
log "开始执行 ${#SCHEDULE_LIST[@]} 组测试，归档目录：$ARCH_DIR"
log "比较基线：${BASELINE_DIR:-无（本次仅显示本周数据）}"
# 在第一次安装前设置，让新启动的子进程继承此资源限制。
ulimit -c unlimited || die '无法启用 core 文件大小限制，请检查运行环境'
run_logged "$ARCH_DIR/core_config.log" helper core_config \
    "$ARCH_DIR" "$CORE_DIR" "$CORE_PATTERN_FILE" "$CORE_PATTERN"
if [[ -d $RESULT_DIR ]]; then
    mv -- "$RESULT_DIR" "$ARCH_DIR/preexisting_result"
    log '原有 result 已移至 preexisting_result，不纳入本次统计'
fi

for i in "${!SCHEDULE_LIST[@]}"; do
    CURRENT_INDEX=$((i+1))
    SCHEDULE=${SCHEDULE_LIST[$i]}
    SCHEDULE_TOTAL=$(helper schedule_total "$ARCH_DIR" "$SCHEDULE")
    NAME=${SCHEDULE##*/}
    NAME=${NAME%.schd}
    printf -v CASE_FOLDER '%02d_%s' "$CURRENT_INDEX" "$NAME"
    CASE_DIR=$ARCH_DIR/$CASE_FOLDER
    if (( ABORT )); then
        helper record "$ARCH_DIR" "$CURRENT_INDEX" "$SCHEDULE" "$CASE_FOLDER" \
            '' '' NA NA NA NOT_RUN NA NA
        continue
    fi
    mkdir -- "$CASE_DIR"
    EXEC_TIME=$(date '+%F %T')
    EXEC_EPOCH=$(date +%s)
    SQL_MARKER="YAT_PREPARE_OK_$$_${CURRENT_INDEX}"
    BISON_MARKER="YAT_BISON_OK_$$_${CURRENT_INDEX}"
    CORRECT=NA TOTAL=NA RATE=NA YAT_RC=NA YAT_SECONDS=NA
    CORE_COUNT=0 CORE_STATE=not_run
    log "[$CURRENT_INDEX/${#SCHEDULE_LIST[@]}] 开始：$SCHEDULE"
    if prepare_database; then
        YAT_LOG=$CASE_DIR/$NAME.txt
        YAT_RC=0
        log "以 $DB_USER 用户执行 YAT：$SCHEDULE"
        YAT_STARTED=$(helper clock)
        run_logged "$YAT_LOG" run_yat || YAT_RC=$?
        CORE_SUMMARY=$(helper core_result "$CASE_DIR" "$YAT_STARTED")
        read -r YAT_SECONDS CORE_COUNT CORE_STATE <<< "$CORE_SUMMARY"
        if (( CORE_COUNT > 0 )); then
            log "检测到 $CORE_COUNT 个 Core 文件新增/变化：本组强制标红，原文件保留在 $CORE_DIR；元数据见 $CASE_DIR/core_events.json"
            OVERALL_RC=1
        fi
        if [[ $CORE_STATE != complete ]]; then
            log 'Core 监测未完整完成：本组标红，不能据此认为没有 Core；详见本组日志及最终报告的 Core记录 页'
            OVERALL_RC=1
        fi
        PARSED=$(helper parse "$YAT_LOG")
        read -r CORRECT TOTAL RATE <<< "$PARSED"
        # 与离线报表共享退出码分类，普通用例失败不等于执行异常。
        STATUS=$(helper classify "$YAT_RC" "$CORRECT" "$TOTAL")
    else
        STATUS=SETUP_FAILED
        ABORT=1
        log '编译/安装/前置操作失败，本组不执行 YAT，剩余组标记 NOT_RUN'
    fi

    # 每组独立保存 result；不递归删除测试结果，也不混入上一组。
    [[ ! -L $RESULT_DIR ]] || die 'YAT 生成的 result 是符号链接，请人工检查'
    if [[ -d $RESULT_DIR ]]; then
        mv -- "$RESULT_DIR" "$CASE_DIR/result"
    elif [[ -e $RESULT_DIR ]]; then
        die 'YAT 生成的 result 不是目录'
    elif [[ $YAT_RC != NA ]]; then
        [[ $STATUS == YAT_ERROR ]] || STATUS=RESULT_MISSING
        log '本组未生成 result 目录，报告会标记为结果缺失'
    fi
    END_TIME=$(date '+%F %T')
    ELAPSED=$(( $(date +%s) - EXEC_EPOCH ))
    helper record "$ARCH_DIR" "$CURRENT_INDEX" "$SCHEDULE" "$CASE_FOLDER" \
        "$EXEC_TIME" "$END_TIME" "$CORRECT" "$TOTAL" "$YAT_SECONDS" "$STATUS" "$YAT_RC" "$ELAPSED"
    log "完成：$SCHEDULE | $STATUS | 正确数 $CORRECT / 用例总数 $SCHEDULE_TOTAL | YAT已执行数 $TOTAL | YAT耗时 $YAT_SECONDS 秒"
    [[ $STATUS == PASS ]] || OVERALL_RC=1
done

FINISH_TIME=$(date '+%F %T')
printf '\n执行完成时间：%s\n最终退出码：%s\n' "$FINISH_TIME" "$OVERALL_RC" >> "$LIST_FILE"
log "运行结束，统计表：$STAT_LOG"
log "完整日志：$FULL_LOG"
helper finish "$ARCH_DIR" "$OVERALL_RC" 0
# 即使有用例失败或前置失败，也生成本次已完成部分的报告。
REPORT_RC=0
run_logged "$ARCH_DIR/report.log" helper report "$ARCH_DIR" "$BASELINE_DIR" "$THRESHOLDS_FILE" "$TEST_DIR" || REPORT_RC=$?
if (( REPORT_RC != 0 )); then
    log '报告生成失败，原始结果和 run.json 已保留，可用 --report-only 重建'
    OVERALL_RC=2
fi
FINISHED=1
exit "$OVERALL_RC"
