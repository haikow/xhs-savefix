#!/usr/bin/env python3
"""从 version.json + GitHub releases/generate-notes API 生成含完整贡献者与 PR 列表的 Release 正文。"""

from __future__ import annotations

import argparse
import json
import os
import pathlib
import re
import subprocess
import sys

TAG_RE = re.compile(r"^(\d+)-(\d+\.\d+\.\d+)$")


def find_previous_tag(root: pathlib.Path, current_tag: str) -> str:
    m_cur = TAG_RE.match(current_tag)
    cur_vc = int(m_cur.group(1)) if m_cur else None
    res = subprocess.run(
        ["git", "-C", str(root), "tag", "-l"],
        capture_output=True,
        text=True,
        check=False,
    )
    candidates: list[tuple[int, str]] = []
    if res.returncode == 0:
        for line in res.stdout.splitlines():
            t = line.strip()
            if not t or t == current_tag:
                continue
            m = TAG_RE.match(t)
            if m:
                vc = int(m.group(1))
                if cur_vc is None or vc < cur_vc:
                    candidates.append((vc, t))
    if not candidates:
        return ""
    candidates.sort(key=lambda x: x[0])
    return candidates[-1][1]


def fetch_github_generated_notes(repo: str, tag: str, prev_tag: str) -> str:
    cmd = [
        "gh",
        "api",
        "-X",
        "POST",
        f"repos/{repo}/releases/generate-notes",
        "-f",
        f"tag_name={tag}",
        "--jq",
        ".body",
    ]
    if prev_tag:
        cmd.extend(["-f", f"previous_tag_name={prev_tag}"])
    # tag 在 bump 模式下可能尚未推送到远端，指定 target_commitish=main 兜底
    cmd.extend(["-f", "target_commitish=main"])
    res = subprocess.run(cmd, capture_output=True, text=True, check=False)
    if res.returncode == 0 and res.stdout.strip():
        return res.stdout.strip()
    return ""


def sanitize_non_user_mentions(text: str) -> str:
    """防止更新说明中的 @main / @master / @SerializedName 等技术词汇被 GitHub 误识别为贡献者账号。"""
    # 仅处理不在反引号内的 @word
    parts = text.split("`")
    for i in range(0, len(parts), 2):
        parts[i] = re.sub(r"(?<![A-Za-z0-9_/])@([A-Za-z0-9_-]+)", r"`@\1`", parts[i])
    return "`".join(parts)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=".")
    ap.add_argument("--repo", default=os.environ.get("GITHUB_REPOSITORY", "haikow/xhs-savefix"))
    ap.add_argument("--tag", required=True)
    ap.add_argument("--prev-tag", default="")
    ap.add_argument("--output", required=True)
    args = ap.parse_args()

    root = pathlib.Path(args.root).resolve()
    ver = json.loads((root / "version.json").read_text(encoding="utf-8"))
    cl = sanitize_non_user_mentions(ver.get("changelog", ""))
    bullets = "\n".join("- " + seg.strip() for seg in cl.split("·") if seg.strip())

    prev_tag = args.prev_tag.strip() or find_previous_tag(root, args.tag)
    gen_notes = fetch_github_generated_notes(args.repo, args.tag, prev_tag)

    lines = [
        "## 更新内容\n",
        bullets + "\n",
        "## 安装说明\n",
        "1. 下载 APK 安装（签名与历史版本严格一致，可直接覆盖安装）",
        "2. 在 LSPosed 中启用模块并勾选作用域 `com.xingin.xhs`",
        "3. 强制停止小红书后重新打开生效\n",
    ]
    if gen_notes:
        lines.append(gen_notes + "\n")
    lines.append("---\n")
    lines.append(f"*模块版本 v{ver['versionName']} (versionCode {ver['versionCode']}) · tag `{args.tag}`*\n")

    pathlib.Path(args.output).write_text("\n".join(lines), encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
