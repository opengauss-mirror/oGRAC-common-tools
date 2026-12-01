#!/usr/bin/env python3
"""在 Jenkins 上创建 / 更新 freestyle 作业：把 bash 脚本挂成流水线。

只做创建与更新，不触发构建；构建交给 Jenkins 页面或后续自动化。

用法要点：
  * 视图、节点、名字、参数由使用者提供，CLI 不设默认值；
  * Jenkins 凭据只从 JENKINS_URL / JENKINS_USER / JENKINS_PASSWORD 读取，不落盘；
  * 参数是 Jenkins 级的，声明后由 Jenkins 注入为环境变量，脚本里写不写 $VAR 都行；
  * `update` 未给出的脚本 / 参数 / 策略沿用作业现有值，所以「只加一个参数」不必重发脚本。

只依赖 Python 标准库。

示例：
    export JENKINS_URL=... JENKINS_USER=... JENKINS_PASSWORD=...

    python3 publish_job.py views
    python3 publish_job.py nodes
    python3 publish_job.py create --script-file ./collect.sh --name node_inspect \\
        --view PERSONAL --agent DCS20_lk --param PKG_URL --param LOG_LEVEL=info
    python3 publish_job.py update --name node_inspect --param LOG_LEVEL=debug
    python3 publish_job.py get-config --job node_inspect --out check.xml
"""

from __future__ import annotations

import argparse
import http.cookiejar
import html
import json
import os
import re
import sys
import urllib.error
import urllib.parse
import urllib.request

SKILL_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


# --------------------------------------------------------------------------- #
# Jenkins 客户端
# --------------------------------------------------------------------------- #
class Jenkins:
    """最小实现：cookie 会话 + CSRF crumb + basic 认证。"""

    def __init__(self, url: str, user: str, password: str) -> None:
        self.url = url.rstrip("/")
        self.jar = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.jar))
        import base64

        token = base64.b64encode(f"{user}:{password}".encode("utf-8")).decode("ascii")
        self.opener.addheaders = [("Authorization", "Basic " + token)]
        self._crumb: dict | None = None

    def _request(self, path: str, data: bytes | None = None, ctype: str | None = None):
        req = urllib.request.Request(
            self.url + path, data=data, method="POST" if data is not None else "GET"
        )
        if ctype:
            req.add_header("Content-Type", ctype)
        try:
            with self.opener.open(req, timeout=120) as resp:
                return resp.status, resp.read()
        except urllib.error.HTTPError as exc:
            body = exc.read()[:300].decode("utf-8", "replace")
            raise SystemExit(f"HTTP {exc.code} on {path}\n{body}") from None

    def get_text(self, path: str) -> str:
        return self._request(path)[1].decode("utf-8", "replace")

    def get_json(self, path: str) -> dict:
        return json.loads(self.get_text(path))

    def crumb(self) -> dict:
        if self._crumb is None:
            info = self.get_json("/crumbIssuer/api/json")
            self._crumb = {info["crumbRequestField"]: info["crumb"]}
        return self._crumb

    def post(self, path: str, data: bytes = b"", ctype: str | None = None) -> int:
        sep = "&" if "?" in path else "?"
        for field, value in self.crumb().items():
            path += f"{sep}{urllib.parse.quote(field)}={urllib.parse.quote(value)}"
            sep = "&"
        return self._request(path, data=data, ctype=ctype)[0]

    def post_text(self, path: str, text: str, ctype: str = "application/xml; charset=UTF-8") -> int:
        return self.post(path, text.encode("utf-8"), ctype)

    def job_exists(self, name: str) -> bool:
        try:
            self._request("/job/" + urllib.parse.quote(name) + "/api/json")
            return True
        except SystemExit:
            return False


def load_credentials(args) -> Jenkins:
    url = args.url or os.environ.get("JENKINS_URL")
    user = args.user or os.environ.get("JENKINS_USER")
    secret = os.environ.get("JENKINS_PASSWORD")
    missing = [
        name
        for name, value in (
            ("JENKINS_URL", url),
            ("JENKINS_USER", user),
            ("JENKINS_PASSWORD", secret),
        )
        if not value
    ]
    if missing:
        raise SystemExit(
            "缺少凭据: " + ", ".join(missing) + "\n"
            "请向使用者索取，并在当前 shell 中导出（不要写入文件）：\n"
            "  export JENKINS_URL=<jenkins-url> JENKINS_USER=<user> JENKINS_PASSWORD=<口令>"
        )
    return Jenkins(url, user, secret)


# --------------------------------------------------------------------------- #
# 作业 XML（freestyle）
# --------------------------------------------------------------------------- #
def _param_xml(params: list[dict]) -> str:
    """只产出 parameterDefinitions 这层；外层 <properties> 由调用方负责。"""
    if not params:
        return ""
    items = ""
    for param in params:
        kind = (
            "hudson.model.PasswordParameterDefinition"
            if param["secret"]
            else "hudson.model.StringParameterDefinition"
        )
        items += (
            f"        <{kind}>\n"
            f"          <name>{html.escape(param['name'])}</name>\n"
            f"          <description>{html.escape(param['description'])}</description>\n"
        )
        if param["secret"]:
            pass  # 口令参数不写默认值，构建时输入
        else:
            items += f"          <defaultValue>{html.escape(param['default'])}</defaultValue>\n"
            items += "          <trim>false</trim>\n"
        items += f"        </{kind}>\n"
    return (
        "    <hudson.model.ParametersDefinitionProperty>\n"
        "      <parameterDefinitions>\n"
        f"{items}"
        "      </parameterDefinitions>\n"
        "    </hudson.model.ParametersDefinitionProperty>\n"
    )


def _log_rotator_xml(opts: dict) -> str:
    num, days = opts.get("keep_builds"), opts.get("days_to_keep")
    if num is None and days is None:
        return ""
    return (
        '  <logRotator class="hudson.tasks.LogRotator">\n'
        f"    <daysToKeep>{int(days) if days is not None else -1}</daysToKeep>\n"
        f"    <numToKeep>{int(num) if num is not None else -1}</numToKeep>\n"
        "    <artifactDaysToKeep>-1</artifactDaysToKeep>\n"
        "    <artifactNumToKeep>-1</artifactNumToKeep>\n"
        "  </logRotator>\n"
    )


def _triggers_xml(opts: dict) -> str:
    crons = opts.get("cron") or []
    if not crons:
        return "  <triggers/>\n"
    body = "".join(
        "    <hudson.triggers.TimerTrigger>\n"
        f"      <spec>{html.escape(spec)}</spec>\n"
        "    </hudson.triggers.TimerTrigger>\n"
        for spec in crons
    )
    return f"  <triggers>\n{body}  </triggers>\n"


def _publishers_xml(opts: dict) -> str:
    glob = opts.get("archive")
    if not glob:
        return "  <publishers/>\n"
    return (
        "  <publishers>\n"
        "    <hudson.tasks.ArtifactArchiver>\n"
        f"      <artifacts>{html.escape(glob)}</artifacts>\n"
        "      <allowEmptyArchive>true</allowEmptyArchive>\n"
        "      <onlyIfSuccessful>false</onlyIfSuccessful>\n"
        "      <fingerprint>false</fingerprint>\n"
        "      <defaultExcludes>true</defaultExcludes>\n"
        "      <caseSensitive>true</caseSensitive>\n"
        "      <followSymlinks>false</followSymlinks>\n"
        "    </hudson.tasks.ArtifactArchiver>\n"
        "  </publishers>\n"
    )


def render_freestyle(
    script: str,
    agent: str,
    workspace: str | None,
    params: list[dict],
    opts: dict,
    description: str = "",
) -> str:
    cmd = html.escape(script, quote=True)
    room = "<canRoam>false</canRoam>" if agent else "<canRoam>true</canRoam>"
    node = f"  <assignedNode>{html.escape(agent)}</assignedNode>\n" if agent else ""
    ws = f"  <customWorkspace>{html.escape(workspace)}</customWorkspace>\n" if workspace else ""
    quiet = (
        f"  <quietPeriod>{int(opts['quiet_period'])}</quietPeriod>\n"
        if opts.get("quiet_period") is not None
        else ""
    )
    return f"""<?xml version='1.1' encoding='UTF-8'?>
<project>
  <actions/>
  <description>{html.escape(description)}</description>
  <keepDependencies>false</keepDependencies>
  <properties>
{_param_xml(params)}  </properties>
{_log_rotator_xml(opts)}  <scm class="hudson.scm.NullSCM"/>
{node}  {room}
  <disabled>{'true' if opts.get('disabled') else 'false'}</disabled>
  <blockBuildWhenDownstreamBuilding>false</blockBuildWhenDownstreamBuilding>
  <blockBuildWhenUpstreamBuilding>false</blockBuildWhenUpstreamBuilding>
{_triggers_xml(opts)}  <concurrentBuild>{'true' if opts.get('concurrent') else 'false'}</concurrentBuild>
{quiet}{ws}  <builders>
    <hudson.tasks.Shell>
      <command>{cmd}</command>
      <configuredLocalRules/>
    </hudson.tasks.Shell>
  </builders>
{_publishers_xml(opts)}  <buildWrappers>
    <EnvInjectPasswordWrapper plugin="envinject@2.926.v69c9b_3896a_96">
      <injectGlobalPasswords>true</injectGlobalPasswords>
      <maskPasswordParameters>true</maskPasswordParameters>
      <passwordEntries/>
    </EnvInjectPasswordWrapper>
  </buildWrappers>
</project>
"""


# --------------------------------------------------------------------------- #
# 从现有作业读回内容（update 用）
# --------------------------------------------------------------------------- #
def _extract_script(xml: str) -> str | None:
    blocks = re.findall(r"<command[^>]*>(.*?)</command>", xml, re.S)
    return "\n\n".join(html.unescape(block) for block in blocks) if blocks else None


def _extract_params(xml: str) -> list[dict]:
    found: list[dict] = []
    block = re.search(r"<parameterDefinitions>(.*?)</parameterDefinitions>", xml, re.S)
    if not block:
        return found
    pattern = re.compile(
        r"<hudson\.model\.(String|Password)ParameterDefinition>(.*?)"
        r"</hudson\.model\.\1ParameterDefinition>",
        re.S,
    )
    for match in pattern.finditer(block.group(1)):
        body = match.group(2)
        name = re.search(r"<name>(.*?)</name>", body)
        if not name:
            continue
        default = re.search(r"<defaultValue>(.*?)</defaultValue>", body, re.S)
        desc = re.search(r"<description>(.*?)</description>", body, re.S)
        found.append(
            {
                "name": html.unescape(name.group(1)),
                "default": html.unescape(default.group(1)) if default else "",
                "description": html.unescape(desc.group(1)) if desc else "",
                "secret": match.group(1) == "Password",
            }
        )
    return found


def _extract_opts(xml: str) -> dict:
    def number(pattern: str):
        found = re.search(pattern, xml)
        if not found:
            return None
        value = int(found.group(1))
        return None if value < 0 else value

    crons = re.findall(r"<spec>(.*?)</spec>", xml)
    archive = re.search(r"<artifacts>(.*?)</artifacts>", xml)
    return {
        "keep_builds": number(r"<numToKeep>(-?\d+)</numToKeep>"),
        "days_to_keep": number(r"<daysToKeep>(-?\d+)</daysToKeep>"),
        "quiet_period": number(r"<quietPeriod>(\d+)</quietPeriod>"),
        "cron": crons or [],
        "archive": html.unescape(archive.group(1)) if archive else None,
        "concurrent": bool(re.search(r"<concurrentBuild>true</concurrentBuild>", xml)),
        "disabled": bool(re.search(r"<disabled>true</disabled>", xml)),
    }


def _extract_description(xml: str) -> str:
    found = re.search(r"<description>(.*?)</description>", xml, re.S)
    return html.unescape(found.group(1)) if found else ""


# --------------------------------------------------------------------------- #
# 参数与策略
# --------------------------------------------------------------------------- #
def _params(args) -> list[dict]:
    """--param NAME / NAME=DEFAULT / --secret NAME；update 时与现有参数按名合并。"""
    descriptions: dict[str, str] = {}
    for spec in args.param_description or []:
        name, _, desc = spec.partition("=")
        descriptions[name.strip()] = desc.strip()

    ordered: dict[str, dict] = {}
    for spec in args.param or []:
        name, _, default = spec.partition("=")
        name = name.strip()
        if not name:
            raise SystemExit("--param 需要参数名，形式为 NAME 或 NAME=DEFAULT")
        ordered[name] = {
            "name": name,
            "default": default,
            "description": descriptions.get(name, "参数"),
            "secret": name in set(args.secret or []),
        }
    for name in args.secret or []:
        name = name.strip()
        if not name:
            raise SystemExit("--secret 需要变量名")
        ordered.setdefault(
            name,
            {"name": name, "default": "", "description": descriptions.get(name, "口令"), "secret": True},
        )

    existing = getattr(args, "_existing_params", None)
    if existing is None:
        return list(ordered.values())
    merged = {p["name"]: p for p in existing}
    merged.update(ordered)
    for name in getattr(args, "drop_param", None) or []:
        merged.pop(name.strip(), None)
    return list(merged.values())


def _opts(args) -> dict:
    override = getattr(args, "_opts_override", None)
    if override is not None:
        return dict(override)
    return {
        "keep_builds": args.keep_builds,
        "days_to_keep": args.days_to_keep,
        "quiet_period": args.quiet_period,
        "concurrent": bool(args.concurrent),
        "disabled": bool(args.disabled),
        "cron": args.cron or [],
        "archive": args.archive,
    }


def _policy_text(opts: dict) -> str:
    policy = []
    if opts["keep_builds"] is not None:
        policy.append(f"保留最近 {opts['keep_builds']} 次构建")
    if opts["days_to_keep"] is not None:
        policy.append(f"保留最近 {opts['days_to_keep']} 天")
    if opts["quiet_period"] is not None:
        policy.append(f"静默期 {opts['quiet_period']}s")
    policy.append("允许并发" if opts["concurrent"] else "串行")
    if opts["cron"]:
        policy.append("定时 " + " / ".join(opts["cron"]))
    if opts["archive"]:
        policy.append(f"归档 {opts['archive']}")
    if opts["disabled"]:
        policy.append("已禁用")
    return " · ".join(policy)


def _param_text(params: list[dict]) -> str:
    return ", ".join(
        f"{p['name']}({'口令' if p['secret'] else '文本'}，"
        + ("无默认值" if p["secret"] else f"默认 {p['default']!r}") + ")"
        for p in params
    ) or "(无)"


def _read_script(path: str) -> str:
    with open(path, encoding="utf-8") as handle:
        body = handle.read()
    return body.rstrip("\n") + "\n"


def build_job_xml(args) -> str:
    override = getattr(args, "_existing_script", None)
    script = override if override is not None else _read_script(args.script_file)
    return render_freestyle(
        script, args.agent, args.workspace, _params(args), _opts(args), args.description
    )


# --------------------------------------------------------------------------- #
# 命令
# --------------------------------------------------------------------------- #
def cmd_whoami(j: Jenkins, args) -> None:
    data = j.get_json("/me/api/json?tree=id,fullName")
    print(f"url  : {j.url}")
    print(f"user : {data.get('id')} ({data.get('fullName')})")


def cmd_views(j: Jenkins, args) -> None:
    data = j.get_json("/api/json?tree=views[name,_class]")
    print(f"{'VIEW':<24}TYPE")
    for view in data.get("views", []):
        print(f"{view['name']:<24}{view['_class'].rsplit('.', 1)[-1]}")


def cmd_nodes(j: Jenkins, args) -> None:
    data = j.get_json(
        "/computer/api/json?tree=computer[displayName,offline,numExecutors,assignedLabels[name]]"
    )
    print(f"{'NODE':<20}{'STATE':<10}{'EXEC':<6}LABELS")
    for computer in data["computer"]:
        state = "OFFLINE" if computer["offline"] else "online"
        labels = ",".join(sorted(item["name"] for item in computer["assignedLabels"]))
        print(f"{computer['displayName']:<20}{state:<10}{computer['numExecutors']:<6}{labels}")


def cmd_jobs(j: Jenkins, args) -> None:
    prefix = f"/view/{urllib.parse.quote(args.view)}" if args.view else ""
    data = j.get_json(prefix + "/api/json?tree=jobs[name,color,_class]")
    for job in data.get("jobs", []):
        print(f"{job['name']:<44}{job['color']:<10}{job['_class'].rsplit('.', 1)[-1]}")


def cmd_get_config(j: Jenkins, args) -> None:
    text = j.get_text(f"/job/{urllib.parse.quote(args.job)}/config.xml")
    if args.out:
        with open(args.out, "w", encoding="utf-8", newline="\n") as handle:
            handle.write(text)
        print(f"已写入 {args.out}")
    else:
        print(text)


def _ensure_view(j: Jenkins, name: str) -> None:
    try:
        j.get_json(f"/view/{urllib.parse.quote(name)}/api/json?tree=name")
    except SystemExit:
        views = [v["name"] for v in j.get_json("/api/json?tree=views[name]").get("views", [])]
        raise SystemExit(
            f"视图 '{name}' 不存在。可用视图: {views or '无'}\n先跑 `views` 让使用者确认挂到哪个视图下。"
        ) from None


def _warn_agent(j: Jenkins, label: str) -> None:
    try:
        data = j.get_json(
            "/computer/api/json?tree=computer[displayName,offline,assignedLabels[name]]"
        )
    except SystemExit:
        return
    matched = [
        computer
        for computer in data.get("computer", [])
        if label in {item["name"] for item in computer.get("assignedLabels", [])}
    ]
    if not matched:
        sys.stderr.write(f"[WARN] 标签 '{label}' 没有代理机匹配，作业会一直排队；先跑 nodes 核对\n")
    elif all(computer["offline"] for computer in matched):
        sys.stderr.write(f"[WARN] 标签 '{label}' 的代理机全部离线，作业会排队\n")


def cmd_create(j: Jenkins, args) -> None:
    if not args.script_file:
        raise SystemExit(
            "create 需要 --script-file：把使用者的脚本发布上去。示例：\n"
            '  --script-file "$SKILL/assets/collect_node_info.sh.tmpl"'
        )
    if not args.view:
        raise SystemExit(
            "创建流水线需要指定视图：--view <name>\n"
            "先跑 `views` 列出可用视图，让使用者确认挂到哪个视图下（如 PERSONAL）。"
        )
    xml = build_job_xml(args)
    if args.dry_run:
        print(xml)
        return
    _ensure_view(j, args.view)
    _warn_agent(j, args.agent)
    if j.job_exists(args.name):
        raise SystemExit(f"作业 '{args.name}' 已存在；改用 update，或换名字")
    j.post_text("/createItem?name=" + urllib.parse.quote(args.name), xml)
    params = _params(args)
    print(f"已创建作业 '{args.name}'（freestyle）-> {j.url}/job/{args.name}/")
    print(f"  视图  : {args.view}")
    print(f"  节点  : {args.agent}")
    print(f"  参数  : {_param_text(params)}")
    print(f"  策略  : {_policy_text(_opts(args))}")
    saved = j.get_text(f"/job/{urllib.parse.quote(args.name)}/config.xml")
    missing = [t for t in (args.agent, *(p["name"] for p in params)) if t and t not in saved]
    if missing:
        print(f"  [WARN] 回读 config.xml 未发现: {missing}（配置可能被 Jenkins 拒绝）")
    j.post(
        f"/view/{urllib.parse.quote(args.view)}/addJobToView?name="
        + urllib.parse.quote(args.name)
    )
    print(f"  已挂到视图 '{args.view}' 下")
    print(f"之后可在该视图下构建: {j.url}/view/{urllib.parse.quote(args.view)}/job/{args.name}/")


def cmd_update(j: Jenkins, args) -> None:
    """整体替换作业定义；未显式给出的部分沿用作业当前值。"""
    if not j.job_exists(args.name):
        raise SystemExit(f"作业 '{args.name}' 不存在；改用 create")
    quoted = urllib.parse.quote(args.name)
    current = j.get_text(f"/job/{quoted}/config.xml")

    if not args.script_file:
        existing = _extract_script(current)
        if existing is None:
            raise SystemExit("无法从现有作业提取脚本；请用 --script-file 指定新脚本")
        args._existing_script = existing
        print(f"  脚本  : 沿用现有作业（{len(existing.splitlines())} 行）")

    old_params = _extract_params(current)
    args._existing_params = old_params
    old_opts = _extract_opts(current)
    args._opts_override = {
        key: (getattr(args, key) if getattr(args, key) is not None else old_opts.get(key))
        for key in ("keep_builds", "days_to_keep", "quiet_period", "cron", "archive",
                    "concurrent", "disabled")
    }
    if args._opts_override["cron"] is None:
        args._opts_override["cron"] = []
    if not args.workspace:
        found = re.search(r"<customWorkspace>(.*?)</customWorkspace>", current)
        if found:
            args.workspace = html.unescape(found.group(1))
    if not args.description:
        args.description = _extract_description(current)

    xml = build_job_xml(args)
    if args.dry_run:
        print(xml)
        return
    j.post_text(f"/job/{quoted}/config.xml", xml)
    params = _params(args)
    print(f"已更新作业 '{args.name}'")
    print(f"  节点  : {args.agent}")
    print(f"  参数  : {_param_text(params)}")
    print(f"  策略  : {_policy_text(_opts(args))}")
    saved = j.get_text(f"/job/{quoted}/config.xml")
    missing = [t for t in (args.agent, *(p["name"] for p in params)) if t and t not in saved]
    if missing:
        print(f"  [WARN] 回读 config.xml 未发现: {missing}")


def cmd_delete(j: Jenkins, args) -> None:
    if not args.yes:
        raise SystemExit("删除需要显式 --yes")
    j.post(f"/job/{urllib.parse.quote(args.name)}/doDelete")
    print(f"已删除作业 '{args.name}'")


# --------------------------------------------------------------------------- #
# CLI
# --------------------------------------------------------------------------- #
def add_job_args(parser: argparse.ArgumentParser) -> None:
    parser.add_argument("--name", required=True, help="作业名（问使用者）")
    parser.add_argument("--agent", required=True, help="代理标签（先跑 nodes 查）")
    parser.add_argument("--view", help="创建时必填：挂到哪个视图下（先跑 views 查）")
    parser.add_argument("--script-file", help="要发布的 bash 脚本；update 时省略则沿用现有脚本")
    parser.add_argument("--param", action="append", metavar="NAME[=DEFAULT]",
                        help="字符串参数，默认值可省略（可重复）")
    parser.add_argument("--secret", action="append", metavar="NAME",
                        help="声明为口令参数，无默认值、日志掩码（可重复）")
    parser.add_argument("--param-description", action="append", metavar="NAME=TEXT",
                        help="参数说明（可重复）")
    parser.add_argument("--drop-param", action="append", metavar="NAME",
                        help="update 时删除某个参数（可重复）")
    parser.add_argument("--description", help="作业描述")
    parser.add_argument("--workspace", help="固定工作区（一般不需要，会与并发冲突）")
    parser.add_argument("--keep-builds", type=int, metavar="N", help="只保留最近 N 次构建")
    parser.add_argument("--days-to-keep", type=int, metavar="N", help="只保留最近 N 天的构建")
    parser.add_argument("--quiet-period", type=int, metavar="SEC", help="静默期（秒）")
    parser.add_argument("--concurrent", action=argparse.BooleanOptionalAction, default=None,
                        help="允许并发构建（create 默认串行）")
    parser.add_argument("--disabled", action=argparse.BooleanOptionalAction, default=None,
                        help="创建后先禁用")
    parser.add_argument("--cron", action="append", metavar="SPEC",
                        help="定时触发，cron 语法，如 'H 3 * * *'（可重复）")
    parser.add_argument("--archive", metavar="GLOB", help="归档产物，如 '**/*.log'")
    parser.add_argument("--dry-run", action="store_true", help="只打印 XML，不提交")


def main(argv: list[str]) -> int:
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            stream.reconfigure(encoding="utf-8", errors="replace")

    parser = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter
    )
    parser.add_argument("--url", help="Jenkins 地址（或 JENKINS_URL）")
    parser.add_argument("--user", help="Jenkins 账号（或 JENKINS_USER）")
    sub = parser.add_subparsers(dest="command", required=True)

    sub.add_parser("whoami", help="确认凭据可用").set_defaults(func=cmd_whoami)
    sub.add_parser("views", help="列出可用视图").set_defaults(func=cmd_views)
    sub.add_parser("nodes", help="列出代理、状态与标签").set_defaults(func=cmd_nodes)

    p = sub.add_parser("jobs", help="列出作业")
    p.add_argument("--view")
    p.set_defaults(func=cmd_jobs)

    p = sub.add_parser("get-config", help="导出作业 config.xml")
    p.add_argument("--job", required=True)
    p.add_argument("--out")
    p.set_defaults(func=cmd_get_config)

    p = sub.add_parser("create", help="创建作业")
    add_job_args(p)
    p.set_defaults(func=cmd_create)

    p = sub.add_parser("update", help="更新作业（未给出的部分沿用现有值）")
    add_job_args(p)
    p.set_defaults(func=cmd_update)

    p = sub.add_parser("delete", help="删除作业")
    p.add_argument("--name", required=True)
    p.add_argument("--yes", action="store_true")
    p.set_defaults(func=cmd_delete)

    args = parser.parse_args(argv)
    args.func(load_credentials(args), args)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
