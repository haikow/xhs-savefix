#!/usr/bin/env python3
"""单一真源版本递增脚本（本地 CLI 与 GitHub Actions 网页一键发版共用，借鉴 FeishuKit）。

原子更新以下 3 处版本基准：
  1. app/src/main/AndroidManifest.xml                       (versionCode, versionName)
  2. app/src/main/java/com/chekayo/xhssavefix/UpdatePrompt.java (MODULE_VERSION, MODULE_VERSION_CODE)
  3. version.json                                           (versionCode, versionName, summary, changelog, downloads)
"""

from __future__ import annotations

import argparse
import json
import pathlib
import re
import subprocess
import sys

REPO_SLUG = "haikow/xhs-savefix"
MARKET_SLUG = "Xposed-Modules-Repo/com.chekayo.xhssavefix"
TG_CHANNEL_URL = "https://t.me/xhssavefix"
SEMVER_RE = re.compile(r"^(\d+)\.(\d+)\.(\d+)$")
TAG_RE = re.compile(r"^(\d+)-(\d+\.\d+\.\d+)$")


def read_current_manifest(root: pathlib.Path) -> tuple[int, str]:
    mf = (root / "app/src/main/AndroidManifest.xml").read_text(encoding="utf-8")
    m_vc = re.search(r'android:versionCode="(\d+)"', mf)
    m_vn = re.search(r'android:versionName="([^"]+)"', mf)
    if not m_vc or not m_vn:
        raise RuntimeError("无法从 AndroidManifest.xml 解析当前版本号")
    return int(m_vc.group(1)), m_vn.group(1).strip()


def scan_git_tags(root: pathlib.Path) -> tuple[int, str, set[str], set[str]]:
    res = subprocess.run(
        ["git", "-C", str(root), "tag", "-l"],
        capture_output=True,
        text=True,
        check=False,
    )
    max_vc = 0
    latest_tag = ""
    tags: set[str] = set()
    vns: set[str] = set()
    if res.returncode == 0:
        for raw in res.stdout.splitlines():
            t = raw.strip()
            if not t:
                continue
            tags.add(t)
            m = TAG_RE.match(t)
            if not m:
                continue
            vc, vn = int(m.group(1)), m.group(2)
            vns.add(vn)
            if vc > max_vc:
                max_vc = vc
                latest_tag = t
    return max_vc, latest_tag, tags, vns


def compute_next_vn(cur_vn: str, req_vn: str) -> str:
    req = req_vn.strip().lstrip("vV").strip()
    if not req:
        m = SEMVER_RE.match(cur_vn)
        if not m:
            raise ValueError(f"当前版本号 {cur_vn} 非标准 x.y.z，请显式指定 --version")
        return f"{int(m.group(1))}.{int(m.group(2))}.{int(m.group(3)) + 1}"
    if not SEMVER_RE.match(req):
        raise ValueError(f"新版本号格式非法: {req!r}（需为 x.y.z，如 1.3.0）")
    return req


def auto_collect_changelog(root: pathlib.Path, since_tag: str) -> tuple[str, str]:
    items: list[str] = []
    seen: set[str] = set()

    # 1. 优先提取合并提交中的 PR 标题（GitHub Merge pull request #N 的正文首行即完整 PR 标题）
    merge_cmd = ["git", "-C", str(root), "log", "--merges", "--pretty=format:%b%x00"]
    merge_cmd.extend([f"{since_tag}..HEAD"] if since_tag else ["-n", "5"])
    m_res = subprocess.run(merge_cmd, capture_output=True, text=True, check=False)
    if m_res.returncode == 0 and m_res.stdout:
        for block in m_res.stdout.split("\x00"):
            for raw_ln in block.splitlines():
                ln = raw_ln.strip()
                if not ln or ln.lower().startswith("co-authored-by:"):
                    continue
                if ln not in seen:
                    seen.add(ln)
                    items.append(ln)
                break

    # 2. 补充非合并提交摘要（过滤发版提交与冗余文档微调）
    cmd = ["git", "-C", str(root), "log", "--no-merges", "--pretty=format:%s"]
    cmd.extend([f"{since_tag}..HEAD"] if since_tag else ["-n", "10"])
    res = subprocess.run(cmd, capture_output=True, text=True, check=False)
    if res.returncode == 0:
        for line in res.stdout.splitlines():
            s = line.strip()
            if not s or s.startswith("chore(release):"):
                continue
            if s not in seen:
                seen.add(s)
                items.append(s)

    if not items:
        items = ["常规稳定性与兼容性维护更新"]
    summary = re.sub(r"^(?:feat|fix|perf|refactor|chore|docs)(?:\([^)]*\))?:\s*", "", items[0], flags=re.I).strip()[:60] or items[0][:60]
    changelog = " ".join(f"· {it}" for it in items[:8])
    return summary, changelog


def normalize_changelog(raw: str) -> str:
    parts = [p.strip().lstrip("·-• ").strip() for p in re.split(r"[｜|\n]+|(?=·)", raw) if p.strip().lstrip("·-• ").strip()]
    return " ".join(f"· {p}" for p in parts)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=".")
    ap.add_argument("--version", default="", help="目标版本号（如 1.3.0；留空自动末位 +1）")
    ap.add_argument("--vc", type=int, default=0, help="目标 versionCode（默认自动 +1）")
    ap.add_argument("--summary", default="", help="简短标题摘要")
    ap.add_argument("--changelog", default="", help="更新说明（多条可用 ｜ 或 · 分隔；留空自动汇总 commit）")
    ap.add_argument("--github-output", default="", help="写入 GITHUB_OUTPUT 文件路径")
    args = ap.parse_args()

    root = pathlib.Path(args.root).resolve()
    cur_vc, cur_vn = read_current_manifest(root)
    max_tag_vc, latest_tag, existing_tags, existing_vns = scan_git_tags(root)

    next_vc = args.vc if args.vc > 0 else max(cur_vc, max_tag_vc) + 1
    next_vn = compute_next_vn(cur_vn, args.version)
    tag = f"{next_vc}-{next_vn}"
    if tag in existing_tags or next_vn in existing_vns:
        raise RuntimeError(f"目标版本 {tag} 已存在于历史 git tag 中")

    if args.changelog.strip():
        changelog = normalize_changelog(args.changelog)
        summary = args.summary.strip() or changelog.split("·")[1].strip()[:60]
    else:
        auto_sum, auto_cl = auto_collect_changelog(root, latest_tag)
        summary = args.summary.strip() or auto_sum
        changelog = auto_cl

    # 1. AndroidManifest.xml
    mf_path = root / "app/src/main/AndroidManifest.xml"
    mf = mf_path.read_text(encoding="utf-8")
    mf_new, n1 = re.subn(r'android:versionCode="\d+"', f'android:versionCode="{next_vc}"', mf, count=1)
    mf_new, n2 = re.subn(r'android:versionName="[^"]+"', f'android:versionName="{next_vn}"', mf_new, count=1)
    if n1 != 1 or n2 != 1:
        raise RuntimeError("更新 AndroidManifest.xml 版本号失败")
    mf_path.write_text(mf_new, encoding="utf-8")

    # 2. UpdatePrompt.java
    up_path = root / "app/src/main/java/com/chekayo/xhssavefix/UpdatePrompt.java"
    up = up_path.read_text(encoding="utf-8")
    up_new, n3 = re.subn(
        r'(MODULE_VERSION\s*=\s*)"[^"]+"',
        rf'\g<1>"{next_vn}"',
        up,
        count=1,
    )
    up_new, n4 = re.subn(
        r'(MODULE_VERSION_CODE\s*=\s*)\d+',
        rf'\g<1>{next_vc}',
        up_new,
        count=1,
    )
    if n3 != 1 or n4 != 1:
        raise RuntimeError("更新 UpdatePrompt.java MODULE_VERSION 失败")
    up_path.write_text(up_new, encoding="utf-8")

    # 3. version.json（fastly / ghproxy 前置，避免国内直连 cdn.jsdelivr.net 超时）
    ghproxy_rel = f"https://ghproxy.net/https://github.com/{REPO_SLUG}/releases/download/{tag}/xhs-savefix-{next_vn}.apk"
    cdn_fastly = f"https://fastly.jsdelivr.net/gh/{REPO_SLUG}@{tag}/dist/xhs-savefix-{next_vn}.apk"
    cdn_main = f"https://cdn.jsdelivr.net/gh/{REPO_SLUG}@{tag}/dist/xhs-savefix-{next_vn}.apk"
    ver_data = {
        "versionCode": next_vc,
        "versionName": next_vn,
        "summary": summary,
        "changelog": changelog,
        "channel": TG_CHANNEL_URL,
        "downloads": [
            cdn_fastly,
            ghproxy_rel,
            cdn_main,
            TG_CHANNEL_URL,
            f"https://github.com/{REPO_SLUG}/releases/latest",
            f"https://github.com/{MARKET_SLUG}/releases/latest",
        ],
        "download": cdn_fastly,
    }
    (root / "version.json").write_text(
        json.dumps(ver_data, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )

    print(f"Bumped version -> v{next_vn} (versionCode {next_vc}, tag {tag})")
    if args.github_output:
        with open(args.github_output, "a", encoding="utf-8") as out:
            out.write(f"tag={tag}\n")
            out.write(f"vc={next_vc}\n")
            out.write(f"vn={next_vn}\n")
            out.write(f"summary={summary}\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
