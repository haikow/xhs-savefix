#!/usr/bin/env python3
"""云端无人值守 PR 审合编排器（评论渲染 / 自动 Approval / 零延迟自动合入发版 / 维护者指令放行）。"""

from __future__ import annotations

import argparse
import datetime as dt
import json
import os
import pathlib
import re
import subprocess
import sys
import time
import urllib.request

COMMENT_MARKER = "<!-- xhs-savefix-auto-review -->"
META_RE = re.compile(r"<!--\s*automerge-meta:\s*(\{.*?\})\s*-->")

LABELS_SPEC = {
    "automerge:pending": ("0E8A16", "通过门禁与AI复核，自动审批合入并发版"),
    "automerge:hold": ("D93F0B", "维护者已挂起，禁止自动合入"),
    "automerge:blocked": ("B60205", "命中安全硬门禁或高危拦截"),
    "needs-human-signoff": ("FBCA04", "存在重大问题或涉及受保护构建配置，等待维护者确认"),
}


def run_gh(args: list[str], check: bool = True) -> subprocess.CompletedProcess[str]:
    res = subprocess.run(["gh", *args], capture_output=True, text=True, check=False)
    if check and res.returncode != 0:
        raise RuntimeError(f"gh {' '.join(args)} failed: {res.stderr.strip()}")
    return res


def parse_paginated_json_list(raw: str) -> list[dict]:
    items: list[dict] = []
    s = (raw or "").strip()
    if not s:
        return items
    dec = json.JSONDecoder()
    idx = 0
    while idx < len(s):
        obj, end = dec.raw_decode(s, idx)
        if isinstance(obj, list):
            items.extend(x for x in obj if isinstance(x, dict))
        idx = end
        while idx < len(s) and s[idx].isspace():
            idx += 1
    return items


def ensure_labels(repo: str) -> None:
    for name, (color, desc) in LABELS_SPEC.items():
        run_gh(
            ["label", "create", name, "-R", repo, "--color", color, "--description", desc, "--force"],
            check=False,
        )


def notify_webhook(title: str, text: str) -> None:
    webhook = os.environ.get("NOTIFY_WEBHOOK_URL", "").strip()
    if webhook:
        try:
            if "feishu.cn" in webhook or "larksuite.com" in webhook:
                payload = {"msg_type": "text", "content": {"text": f"{title}\n\n{text}"}}
            else:
                payload = {"title": title, "text": f"{title}\n\n{text}", "content": f"{title}\n\n{text}"}
            req = urllib.request.Request(
                webhook,
                data=json.dumps(payload).encode("utf-8"),
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            urllib.request.urlopen(req, timeout=10).read()
        except Exception as e:
            sys.stderr.write(f"WARN: webhook notify failed: {e}\n")

    tg_token = os.environ.get("TG_BOT_TOKEN", "").strip()
    tg_chat = os.environ.get("TG_CHAT_ID", "").strip()
    if tg_token and tg_chat:
        try:
            url = f"https://api.telegram.org/bot{tg_token}/sendMessage"
            payload = {"chat_id": tg_chat, "text": f"{title}\n\n{text}", "disable_web_page_preview": True}
            req = urllib.request.Request(
                url,
                data=json.dumps(payload).encode("utf-8"),
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            urllib.request.urlopen(req, timeout=10).read()
        except Exception as e:
            sys.stderr.write(f"WARN: telegram notify failed: {e}\n")


def upsert_review_comment(repo: str, pr: int, body: str) -> None:
    res = run_gh(["api", "--paginate", f"repos/{repo}/issues/{pr}/comments?per_page=100"])
    comments = parse_paginated_json_list(res.stdout)

    existing_id = None
    for c in comments:
        if COMMENT_MARKER in (c.get("body") or ""):
            existing_id = c.get("id")
            break

    if existing_id:
        run_gh(
            [
                "api",
                "-X",
                "PATCH",
                f"repos/{repo}/issues/comments/{existing_id}",
                "-f",
                f"body={body}",
            ]
        )
    else:
        run_gh(
            [
                "api",
                "-X",
                "POST",
                f"repos/{repo}/issues/{pr}/comments",
                "-f",
                f"body={body}",
            ]
        )


def build_coauthor_trailer(login: str) -> str:
    if not login:
        return ""
    res = run_gh(["api", f"users/{login}", "--jq", ".id"], check=False)
    uid = res.stdout.strip()
    if uid.isdigit():
        return f"Co-authored-by: {login} <{uid}+{login}@users.noreply.github.com>"
    return ""


def set_pr_labels(repo: str, pr: int, add: list[str], remove: list[str]) -> None:
    for lb in remove:
        run_gh(["pr", "edit", str(pr), "-R", repo, "--remove-label", lb], check=False)
    for lb in add:
        run_gh(["pr", "edit", str(pr), "-R", repo, "--add-label", lb], check=False)


def write_gh_output(path: str, kv: dict[str, str]) -> None:
    if not path:
        return
    with open(path, "a", encoding="utf-8") as f:
        for k, v in kv.items():
            f.write(f"{k}={v}\n")


def resolve_mergeable(repo: str, pr: int, initial: str) -> str:
    state = (initial or "").upper()
    if state and state != "UNKNOWN":
        return state
    for _ in range(6):
        time.sleep(3)
        res = run_gh(["pr", "view", str(pr), "-R", repo, "--json", "mergeable", "--jq", ".mergeable"], check=False)
        state = res.stdout.strip().upper()
        if state and state != "UNKNOWN":
            return state
    return state or "UNKNOWN"


def cmd_review(args: argparse.Namespace) -> int:
    gate = json.loads(pathlib.Path(args.gate_json).read_text(encoding="utf-8"))
    ai = json.loads(pathlib.Path(args.ai_json).read_text(encoding="utf-8"))
    pr = int(args.pr)
    repo = args.repo
    owner = repo.split("/")[0]
    delay_hours = float(args.delay_hours)

    pr_info = json.loads(
        run_gh(["pr", "view", str(pr), "-R", repo, "--json", "state,isDraft,labels,headRefOid,url"]).stdout
    )
    state = pr_info.get("state", "")
    is_draft = bool(pr_info.get("isDraft", False) or gate.get("is_draft", False))
    cur_labels = {lb["name"] for lb in (pr_info.get("labels") or [])}
    has_hold = "automerge:hold" in cur_labels or owner_placed_hold(repo, pr, owner)
    pr_url = pr_info.get("url", f"https://github.com/{repo}/pull/{pr}")

    if is_draft:
        decision = "DRAFT"
        badge = "📝 **草稿 PR（待标记为 Ready for review 后将自动执行审批与合入）**"
    elif gate["tier"] == "BLOCKED" or ai["verdict"] == "REJECT" or int(ai["risk_score"]) >= 8:
        decision = "BLOCKED"
        badge = "🛑 **拦截（命中安全红线或高风险缺陷，禁止自动合入）**"
    elif (
        gate["tier"] == "TIER_A_CANDIDATE"
        and ai["verdict"] == "AUTO_MERGE"
        and int(ai["risk_score"]) <= 4
        and not (ai.get("blocking_issues") or [])
        and not has_hold
    ):
        decision = "AUTO_QUEUE"
        if delay_hours <= 0:
            badge = "🟢 **自动审批放行（安全硬门禁 + 字节码 + AI 审查无重大问题，立即自动合入并发版）**"
        else:
            badge = f"🟢 **已自动批准入队（冷静期 `{delay_hours:g}` 小时后无 `/hold` 将自动合入并发版）**"
    else:
        decision = "MANUAL_SIGNOFF"
        badge = "🟡 **待维护者确认（检出需关注问题、处于评审等待中或触碰受保护配置，可评论指令或直接点 Merge 合入发版）**"

    now_ts = int(time.time())
    eta_str = dt.datetime.fromtimestamp(now_ts + int(delay_hours * 3600), tz=dt.timezone.utc).strftime(
        "%Y-%m-%d %H:%M UTC"
    )
    meta_json = json.dumps(
        {
            "pr": pr,
            "sha": gate["head_sha"],
            "decision": decision,
            "provider": ai.get("provider", ""),
            "queued_at": now_ts,
            "delay_hours": delay_hours,
        },
        separators=(",", ":"),
    )

    findings_md = "\n".join(f"- {item}" for item in (ai.get("findings") or [])) or "- 未发现明显异常"
    blocking_list = list(gate.get("hard_blocks") or []) + list(ai.get("blocking_issues") or [])
    manual_list = list(gate.get("manual_reasons") or [])

    extra_blocks_md = ""
    if blocking_list:
        extra_blocks_md += "\n### ❌ 阻塞问题\n" + "\n".join(f"- {x}" for x in blocking_list) + "\n"
    if manual_list:
        extra_blocks_md += "\n### ℹ️ 转人工确认原因\n" + "\n".join(f"- {x}" for x in manual_list) + "\n"

    body = f"""{COMMENT_MARKER}
{ f"<!-- automerge-meta: {meta_json} -->" }
## 🤖 XHS SaveFix 云端自动审查报告 · PR #{pr}

- **综合结论**：{badge}
- **目标提交**：`{gate['head_sha'][:12]}`（作者 `@{gate['author']}` · `+{gate['additions']} / -{gate['deletions']}` · `{gate['changed_files']}` 个文件）
- **机械门禁分级**：`{gate['tier']}`
- **AI 语义评审**：`{ai['verdict']}`（风险分 `{ai['risk_score']}/10` · 引擎 `{ai['provider']}`）
  > {ai['summary']}

### 1️⃣ 确定性安全硬门禁 & `.class` 字节码常量池扫描
{gate['checks_markdown']}

### 2️⃣ AI 深度审查发现
{findings_md}
{extra_blocks_md}
---
**维护者快捷方式**（仅仓库 Owner 生效）：
- 直接点击 GitHub 页面绿色 **`Merge pull request`** 按钮：合并后将自动升版、正式签名打包并全渠道发版
- `/approve-release`（或 `/approve-release 1.4.1`）：评论指令立即合入并自动发版
- `/approve-merge`：仅合入 `main` 暂不发版
- `/hold`：挂起并取消自动合入{f"（预计自动合入时间：`{eta_str}`）" if (decision == "AUTO_QUEUE" and delay_hours > 0) else ""}
"""

    if args.dry_run:
        print("=== DRY RUN REVIEW REPORT ===")
        print(body)
        write_gh_output(args.github_output, {"decision": decision, "merge_now": "false"})
        return 0

    ensure_labels(repo)
    upsert_review_comment(repo, pr, body)

    if state == "OPEN":
        if decision == "AUTO_QUEUE":
            set_pr_labels(
                repo,
                pr,
                add=["automerge:pending"],
                remove=["needs-human-signoff", "automerge:blocked"],
            )
            apr = run_gh(
                [
                    "pr",
                    "review",
                    str(pr),
                    "-R",
                    repo,
                    "--approve",
                    "-b",
                    f"自动审查通过：无重大安全或崩溃隐患，自动批准合入 (commit `{gate['head_sha'][:10]}`)",
                ],
                check=False,
            )
            if apr.returncode == 0:
                print(f"PR #{pr} approved via GitHub Review API")
            else:
                sys.stderr.write(f"Notice: gh pr review --approve returned {apr.returncode}: {apr.stderr.strip()}\n")
        elif decision == "BLOCKED":
            set_pr_labels(
                repo,
                pr,
                add=["automerge:blocked"],
                remove=["automerge:pending", "needs-human-signoff"],
            )
        elif decision == "DRAFT":
            set_pr_labels(
                repo,
                pr,
                add=[],
                remove=["automerge:pending", "automerge:blocked", "needs-human-signoff"],
            )
        else:
            set_pr_labels(
                repo,
                pr,
                add=["needs-human-signoff"],
                remove=["automerge:pending", "automerge:blocked"],
            )

    notify_webhook(
        f"[XHS SaveFix] PR #{pr} 自动审查: {decision}",
        f"标题: {gate['title']}\n作者: @{gate['author']} (+{gate['additions']}/-{gate['deletions']})\n"
        f"AI评审: {ai['verdict']} ({ai['risk_score']}/10) - {ai['summary']}\n链接: {pr_url}",
    )

    merge_now = "true" if (state == "OPEN" and decision == "AUTO_QUEUE" and delay_hours <= 0) else "false"
    write_gh_output(
        args.github_output,
        {"decision": decision, "merge_now": merge_now, "approved_pr": str(pr)},
    )
    return 0


def owner_placed_hold(repo: str, pr: int, owner: str) -> bool:
    res = run_gh(["api", "--paginate", f"repos/{repo}/issues/{pr}/comments?per_page=100"], check=False)
    if res.returncode != 0:
        return False
    for c in reversed(parse_paginated_json_list(res.stdout)):
        if (c.get("user") or {}).get("login") == owner:
            txt = (c.get("body") or "").strip()
            if txt.startswith("/unhold"):
                return False
            if txt.startswith("/hold"):
                return True
    return False


def find_automerge_meta(repo: str, pr: int) -> dict | None:
    res = run_gh(["api", "--paginate", f"repos/{repo}/issues/{pr}/comments?per_page=100"], check=False)
    if res.returncode != 0:
        return None
    for c in reversed(parse_paginated_json_list(res.stdout)):
        body = c.get("body") or ""
        if COMMENT_MARKER in body:
            m = META_RE.search(body)
            if m:
                try:
                    return json.loads(m.group(1))
                except Exception:
                    return None
    return None


def pr_touches_release_code(repo: str, pr: int) -> bool:
    res = run_gh(["api", "--paginate", f"repos/{repo}/pulls/{pr}/files?per_page=100"], check=False)
    if res.returncode != 0:
        return True
    for f in parse_paginated_json_list(res.stdout):
        fn = f.get("filename") or ""
        if fn.startswith("app/") or fn.startswith("stubs/") or fn == "build.sh":
            return True
    return False


def cmd_sweep(args: argparse.Namespace) -> int:
    repo = args.repo
    owner = repo.split("/")[0]
    prs = json.loads(
        run_gh(
            [
                "pr",
                "list",
                "-R",
                repo,
                "--state",
                "open",
                "--label",
                "automerge:pending",
                "--json",
                "number,title,author,headRefOid,mergeable,isDraft,labels,statusCheckRollup",
            ]
        ).stdout
    )
    merged: list[int] = []
    merged_needs_release = False
    now_ts = int(time.time())

    for pr_obj in prs:
        num = int(pr_obj["number"])
        if pr_obj.get("isDraft"):
            print(f"PR #{num}: still draft, skipping")
            continue
        head_sha = pr_obj.get("headRefOid", "")
        labels = {lb["name"] for lb in (pr_obj.get("labels") or [])}
        if "automerge:hold" in labels or owner_placed_hold(repo, num, owner):
            print(f"PR #{num}: held by owner, skipping")
            set_pr_labels(repo, num, add=["automerge:hold"], remove=["automerge:pending"])
            continue

        meta = find_automerge_meta(repo, num)
        if not meta or meta.get("decision") != "AUTO_QUEUE":
            print(f"PR #{num}: missing valid AUTO_QUEUE metadata, removing pending label")
            set_pr_labels(repo, num, add=["needs-human-signoff"], remove=["automerge:pending"])
            continue

        if meta.get("sha") != head_sha:
            print(f"PR #{num}: head SHA changed ({meta.get('sha')} -> {head_sha}), invalidating approval")
            set_pr_labels(repo, num, add=["needs-human-signoff"], remove=["automerge:pending"])
            continue

        delay_sec = float(meta.get("delay_hours", args.delay_hours)) * 3600
        elapsed = now_ts - int(meta.get("queued_at", now_ts))
        if elapsed < delay_sec:
            left_min = int((delay_sec - elapsed) / 60)
            print(f"PR #{num}: cooling period active ({left_min} min remaining)")
            continue

        mergeable_state = resolve_mergeable(repo, num, pr_obj.get("mergeable", ""))
        if mergeable_state != "MERGEABLE":
            print(f"PR #{num}: mergeable={mergeable_state}, skipping until clean")
            continue

        checks = pr_obj.get("statusCheckRollup") or []
        pr_check_ok = any(
            (c.get("name") == "版本一致性 + APK 完整编译验签" or "编译" in str(c.get("name", "")))
            and str(c.get("conclusion", "")).upper() == "SUCCESS"
            for c in checks
        )
        if not pr_check_ok:
            print(f"PR #{num}: pr-check conclusion is not SUCCESS, skipping")
            continue

        if args.dry_run:
            print(f"[DRY-RUN] Would auto-merge PR #{num} ({head_sha[:10]})")
            continue

        touches_code = pr_touches_release_code(repo, num)
        pr_author = ((pr_obj.get("author") or {}).get("login") or "").strip()
        coauthor = build_coauthor_trailer(pr_author)
        merge_cmd = [
            "pr",
            "merge",
            str(num),
            "-R",
            repo,
            "--merge",
            "--match-head-commit",
            head_sha,
        ]
        if coauthor:
            merge_cmd.extend(["--body", coauthor])
        mres = run_gh(merge_cmd, check=False)
        if mres.returncode == 0:
            print(f"Auto-merged PR #{num} (touches_code={touches_code})!")
            set_pr_labels(repo, num, add=[], remove=["automerge:pending", "needs-human-signoff"])
            merged.append(num)
            if touches_code:
                merged_needs_release = True
            notify_webhook(
                f"[XHS SaveFix] 已自动审批合入 PR #{num}",
                f"{pr_obj.get('title')}\n"
                + ("正在自动递增版本并打包发布 Release…" if touches_code else "纯文档更新，无需重发 APK。"),
            )
        else:
            sys.stderr.write(f"WARN: merge PR #{num} failed: {mres.stderr}\n")

    write_gh_output(
        args.github_output,
        {
            "do_release": "true" if (merged and merged_needs_release) else "false",
            "merged_prs": ",".join(str(x) for x in merged),
            "target_version": "",
        },
    )
    return 0


def cmd_command(args: argparse.Namespace) -> int:
    repo = args.repo
    owner = repo.split("/")[0]
    actor = args.actor.strip()
    pr = int(args.pr)
    body = args.comment.strip()

    if actor != owner:
        print(f"Ignoring command from non-owner @{actor}")
        write_gh_output(args.github_output, {"do_release": "false", "merged_prs": "", "target_version": ""})
        return 0

    first_line = body.splitlines()[0].strip() if body else ""
    parts = first_line.split()
    cmd = parts[0].lower() if parts else ""

    ensure_labels(repo)

    if cmd == "/hold":
        set_pr_labels(repo, pr, add=["automerge:hold"], remove=["automerge:pending"])
        run_gh(["pr", "comment", str(pr), "-R", repo, "-b", "⏸️ 已收到 `/hold`，已取消本 PR 的无人值守自动合入。"])
        write_gh_output(args.github_output, {"do_release": "false", "merged_prs": "", "target_version": ""})
        return 0

    if cmd == "/unhold":
        set_pr_labels(repo, pr, add=[], remove=["automerge:hold"])
        run_gh(["pr", "comment", str(pr), "-R", repo, "-b", "▶️ 已解除 `/hold` 挂起状态。"])
        write_gh_output(args.github_output, {"do_release": "false", "merged_prs": "", "target_version": ""})
        return 0

    if cmd in ("/approve-merge", "/approve-release"):
        target_ver = parts[1].lstrip("vV") if (cmd == "/approve-release" and len(parts) >= 2) else ""
        pr_info = json.loads(
            run_gh(["pr", "view", str(pr), "-R", repo, "--json", "state,headRefOid,author"]).stdout
        )
        if pr_info.get("state") != "OPEN":
            run_gh(["pr", "comment", str(pr), "-R", repo, "-b", f"⚠️ PR 当前状态为 `{pr_info.get('state')}`，无需重复合入。"])
            write_gh_output(args.github_output, {"do_release": "false", "merged_prs": "", "target_version": ""})
            return 0

        head_sha = pr_info["headRefOid"]
        run_gh(
            ["pr", "review", str(pr), "-R", repo, "--approve", "-b", f"维护者指令 `{cmd}` 批准合入"],
            check=False,
        )
        pr_author = ((pr_info.get("author") or {}).get("login") or "").strip()
        coauthor = build_coauthor_trailer(pr_author)
        merge_cmd = ["pr", "merge", str(pr), "-R", repo, "--merge", "--match-head-commit", head_sha]
        if coauthor:
            merge_cmd.extend(["--body", coauthor])
        mres = run_gh(merge_cmd, check=False)
        if mres.returncode != 0:
            run_gh(
                [
                    "pr",
                    "comment",
                    str(pr),
                    "-R",
                    repo,
                    "-b",
                    f"❌ 自动合入失败（可能存在代码冲突）：\n```\n{mres.stderr.strip()[:500]}\n```",
                ]
            )
            return 1

        set_pr_labels(
            repo,
            pr,
            add=[],
            remove=["automerge:pending", "needs-human-signoff", "automerge:hold", "automerge:blocked"],
        )
        if cmd == "/approve-release":
            run_gh(
                [
                    "pr",
                    "comment",
                    str(pr),
                    "-R",
                    repo,
                    "-b",
                    f"✅ 已合入 `main`（commit `{head_sha[:10]}`），正在自动打包签名并发布新版 Release…",
                ]
            )
            write_gh_output(
                args.github_output,
                {"do_release": "true", "merged_prs": str(pr), "target_version": target_ver},
            )
        else:
            run_gh(
                [
                    "pr",
                    "comment",
                    str(pr),
                    "-R",
                    repo,
                    "-b",
                    f"✅ 已合入 `main`（commit `{head_sha[:10]}`）。未触发立即发版；后续可在 Actions -> Release 一键统一发版。",
                ]
            )
            write_gh_output(args.github_output, {"do_release": "false", "merged_prs": str(pr), "target_version": ""})
        return 0

    write_gh_output(args.github_output, {"do_release": "false", "merged_prs": "", "target_version": ""})
    return 0


def main() -> int:
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="subcmd", required=True)

    p_rev = sub.add_parser("review")
    p_rev.add_argument("--repo", required=True)
    p_rev.add_argument("--pr", type=int, required=True)
    p_rev.add_argument("--gate-json", required=True)
    p_rev.add_argument("--ai-json", required=True)
    p_rev.add_argument("--delay-hours", default="0")
    p_rev.add_argument("--dry-run", action="store_true")
    p_rev.add_argument("--github-output", default="")

    p_swp = sub.add_parser("sweep")
    p_swp.add_argument("--repo", required=True)
    p_swp.add_argument("--delay-hours", default="0")
    p_swp.add_argument("--dry-run", action="store_true")
    p_swp.add_argument("--github-output", default="")

    p_cmd = sub.add_parser("command")
    p_cmd.add_argument("--repo", required=True)
    p_cmd.add_argument("--pr", type=int, required=True)
    p_cmd.add_argument("--actor", required=True)
    p_cmd.add_argument("--comment", required=True)
    p_cmd.add_argument("--github-output", default="")

    args = ap.parse_args()
    if args.subcmd == "review":
        return cmd_review(args)
    if args.subcmd == "sweep":
        return cmd_sweep(args)
    if args.subcmd == "command":
        return cmd_command(args)
    return 2


if __name__ == "__main__":
    sys.exit(main())
