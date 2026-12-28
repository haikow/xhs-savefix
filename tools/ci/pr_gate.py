#!/usr/bin/env python3
"""PR 确定性安全硬门禁 + 字节码常量池差异扫描（G1~G8，AI 审查不可覆盖本门禁结论）。

输出分级：
  - BLOCKED          : 命中红线（外链非白名单域名、篡改更新镜像源/签名锁、夹带二进制/密钥/隐私数据）-> 严禁合入
  - TIER_B_MANUAL    : 合法但需人工确认（改动 > 180 行、触碰构建/CI/Manifest/Stubs、或净新增网络/反射高危 API）-> 等 /approve-merge 或 /approve-release
  - TIER_A_CANDIDATE : 小型纯业务代码改动且 G1~G8 全绿、零新增敏感字节码引用 -> 允许进入 AI 复核 + 无人值守自动合入队列
"""

from __future__ import annotations

import argparse
import json
import pathlib
import re
import subprocess
import sys
import urllib.parse

ALLOWED_HOST_SUFFIXES = (
    ".xiaohongshu.com",
    "xiaohongshu.com",
    ".xhscdn.com",
    "xhscdn.com",
)
ALLOWED_URL_PREFIXES = (
    "https://github.com/haikow/xhs-savefix",
    "https://raw.githubusercontent.com/haikow/xhs-savefix/",
    "https://cdn.jsdelivr.net/gh/haikow/xhs-savefix",
    "https://fastly.jsdelivr.net/gh/haikow/xhs-savefix",
    "https://ghproxy.net/https://raw.githubusercontent.com/haikow/xhs-savefix/",
    "https://ghproxy.net/https://github.com/haikow/xhs-savefix/",
    "https://gh-proxy.com/raw.githubusercontent.com/haikow/xhs-savefix/",
    "https://github.com/Xposed-Modules-Repo/com.chekayo.xhssavefix",
    "https://t.me/xhssavefix",
    "http://ns.adobe.com/",
    "http://ns.google.com/",
    "http://www.w3.org/",
)

FORBIDDEN_EXTS = (
    ".jks",
    ".keystore",
    ".pk8",
    ".pem",
    ".p12",
    ".x509",
    ".so",
    ".dex",
    ".apk",
    ".idsig",
    ".jar",
    ".class",
    ".ndjson",
    ".manifest.json",
    ".i64",
    ".idb",
)

PROTECTED_PREFIXES = (
    ".github/",
    "build.sh",
    "tools/",
    "app/src/main/AndroidManifest.xml",
    "app/src/main/assets/",
    "app/src/main/res/",
    "stubs/",
    "dist/",
    "version.json",
)

LOCKED_ANCHOR_PAT = re.compile(
    r"(EXPECT_SIG|MIRRORS\s*=|REPO_URL\s*=|SELF_PKG\s*=|xhs_savefix_ignore)"
)

DANGER_SRC_PAT = re.compile(
    r"(HttpURLConnection|HttpsURLConnection|openConnection\s*\(|new\s+URL\s*\(|java\.net\.URL|"
    r"Socket\s*\(|ServerSocket|DatagramSocket|WebView|getRuntime\s*\(|ProcessBuilder|"
    r"DexClassLoader|InMemoryDexClassLoader|PathClassLoader|BaseDexClassLoader|"
    r"System\.load(?:Library)?\s*\(|Class\.forName\s*\(|SmsManager|ClipboardManager|"
    r"DownloadManager|AccessibilityService|setExecutable\s*\()"
)

SENSITIVE_BC_PREFIXES = (
    "java/net/",
    "javax/net/",
    "java/lang/Runtime",
    "java/lang/Process",
    "dalvik/system/",
    "android/webkit/",
    "android/telephony/",
    "android/content/ClipboardManager",
)

SECRET_OR_PII_PAT = re.compile(
    r"(ghp_[A-Za-z0-9]{30,}|github_pat_[A-Za-z0-9_]{40,}|sk-[A-Za-z0-9]{28,}|"
    r"\b1[3-9]\d{9}\b|[A-Za-z0-9._%+-]+@(?:qq|163|126|gmail|outlook|hotmail|feishu)\.com)",
    re.IGNORECASE,
)

URL_RE = re.compile(r"https?://[^\s\"'<>\\)`]+", re.IGNORECASE)

TIER_A_MAX_CHURN = 180
TIER_A_MAX_FILES = 4


def gh_api(args: list[str]) -> str:
    for attempt in range(5):
        res = subprocess.run(["gh", *args], capture_output=True, text=True, check=False)
        if res.returncode == 0:
            return res.stdout
    raise RuntimeError(f"gh command failed: {' '.join(args)}")


def is_url_allowed(url: str) -> bool:
    u = url.strip().rstrip(".,;\"'")
    for pref in ALLOWED_URL_PREFIXES:
        if u.startswith(pref):
            return True
    try:
        parsed = urllib.parse.urlparse(u)
        host = (parsed.hostname or "").lower()
        if not host:
            return False
        return any(host == s or (s.startswith(".") and host.endswith(s)) for s in ALLOWED_HOST_SUFFIXES)
    except Exception:
        return False


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--repo", required=True)
    ap.add_argument("--pr", type=int, required=True)
    ap.add_argument("--base-cp", default="")
    ap.add_argument("--pr-cp", default="")
    ap.add_argument("--build-ok", default="true")
    ap.add_argument("--out-json", required=True)
    args = ap.parse_args()

    meta_raw = gh_api(
        [
            "pr",
            "view",
            str(args.pr),
            "-R",
            args.repo,
            "--json",
            "number,title,author,baseRefName,headRefName,headRefOid,additions,deletions,changedFiles,mergeable,state",
        ]
    )
    meta = json.loads(meta_raw)
    diff = gh_api(["pr", "diff", str(args.pr), "-R", args.repo])
    files_raw = gh_api(["api", "--paginate", f"repos/{args.repo}/pulls/{args.pr}/files?per_page=100"])
    # gh api --paginate may concatenate JSON arrays if multiple pages; parse safely
    decoder = json.JSONDecoder()
    idx = 0
    files: list[dict] = []
    s = files_raw.strip()
    while idx < len(s):
        obj, end = decoder.raw_decode(s, idx)
        if isinstance(obj, list):
            files.extend(obj)
        idx = end
        while idx < len(s) and s[idx].isspace():
            idx += 1

    filenames = [f["filename"] for f in files]
    additions = int(meta.get("additions", 0))
    deletions = int(meta.get("deletions", 0))
    churn = additions + deletions

    hard_blocks: list[str] = []
    manual_reasons: list[str] = []
    checks_md: list[str] = []

    # 0. 编译状态检查
    if args.build_ok.lower() != "true":
        hard_blocks.append("APK 编译或签名校验失败（详见 `pr-check` 构建日志）")
        checks_md.append("❌ **G0 编译验签**：未通过")
    else:
        checks_md.append("✅ **G0 编译验签**：APK 编译、签名与三方版本号一致性通过")

    # G1: 核心更新源与签名锁保护
    diff_changed_lines = [
        ln
        for ln in diff.splitlines()
        if (ln.startswith("+") or ln.startswith("-"))
        and not ln.startswith("+++")
        and not ln.startswith("---")
    ]
    locked_hits = [ln[:120] for ln in diff_changed_lines if LOCKED_ANCHOR_PAT.search(ln)]
    if locked_hits:
        hard_blocks.append("G1 触碰了受保护的核心更新源镜像链 / 仓库地址 / 包名或签名指纹锁")
        checks_md.append("❌ **G1 更新源与签名锁保护**：检测到改动 `" + locked_hits[0] + "`")
    else:
        checks_md.append("✅ **G1 更新源与签名锁保护**：未改动更新镜像源与签名指纹锚点")

    # G2: 密钥 / 二进制 / 采集产物拦截
    bad_bins = [fn for fn in filenames if fn.lower().endswith(FORBIDDEN_EXTS)]
    if bad_bins:
        hard_blocks.append(f"G2 包含禁止提交的密钥/二进制/采集文件: {', '.join(bad_bins)}")
        checks_md.append(f"❌ **G2 二进制与密钥拦截**：发现 `{', '.join(bad_bins)}`")
    else:
        checks_md.append("✅ **G2 二进制与密钥拦截**：无 `.apk/.dex/.so/.keystore/.ndjson` 等文件")

    # G3: 构建 / CI / Manifest / Stubs 路径保护
    touched_protected = [fn for fn in filenames if fn.startswith(PROTECTED_PREFIXES)]
    if touched_protected:
        # 区分高危构建/CI脚本 vs stubs/manifest：若外部 PR 改了 .github/workflows 或 tools/ci 直接升级为需人工严审
        manual_reasons.append(f"G3 修改了构建/配置/桩路径 ({', '.join(touched_protected)})，需维护者人工确认")
        checks_md.append(f"⚠️ **G3 敏感路径检查**：涉及 `{', '.join(touched_protected)}`（转人工审批）")
    else:
        checks_md.append("✅ **G3 敏感路径检查**：未触碰 `.github/`、`build.sh`、`AndroidManifest.xml`、`stubs/`")

    # G4: 源码危险 API 净新增扫描（忽略 .md 文档）
    added_code: list[str] = []
    removed_code: list[str] = []
    cur_file = ""
    for ln in diff.splitlines():
        if ln.startswith("+++ b/"):
            cur_file = ln[6:].strip()
            continue
        if ln.startswith("--- a/"):
            continue
        if cur_file.endswith(".md"):
            continue
        if ln.startswith("+"):
            added_code.append(ln[1:])
        elif ln.startswith("-"):
            removed_code.append(ln[1:])

    danger_add = [ln.strip() for ln in added_code if DANGER_SRC_PAT.search(ln)]
    danger_del = [ln.strip() for ln in removed_code if DANGER_SRC_PAT.search(ln)]
    if len(danger_add) > len(danger_del):
        manual_reasons.append(
            f"G4 净新增 {len(danger_add) - len(danger_del)} 处网络/反射/进程/动态加载敏感调用（新增 {len(danger_add)} / 删除 {len(danger_del)}）"
        )
        checks_md.append(
            f"⚠️ **G4 源码高危 API 扫描**：净新增 {len(danger_add) - len(danger_del)} 处敏感调用（转人工审批）"
        )
    else:
        checks_md.append("✅ **G4 源码高危 API 扫描**：无净新增网络/进程/动态加载调用")

    # G5: 源码新增 URL + 编译后 .class 字节码常量池对比
    src_urls = set()
    for ln in added_code:
        for u in URL_RE.findall(ln):
            src_urls.add(u)
    bad_src_urls = sorted(u for u in src_urls if not is_url_allowed(u))

    bad_bc_urls: list[str] = []
    new_bc_sensitive_classes: list[str] = []
    new_bc_ips: list[str] = []
    new_bc_reflect: list[str] = []

    base_cp_path = pathlib.Path(args.base_cp) if args.base_cp else None
    pr_cp_path = pathlib.Path(args.pr_cp) if args.pr_cp else None
    if base_cp_path and pr_cp_path and base_cp_path.is_file() and pr_cp_path.is_file() and not touched_protected:
        base_cp = json.loads(base_cp_path.read_text(encoding="utf-8"))
        pr_cp = json.loads(pr_cp_path.read_text(encoding="utf-8"))

        added_bc_urls = set(pr_cp.get("urls", [])) - set(base_cp.get("urls", []))
        bad_bc_urls = sorted(u for u in added_bc_urls if not is_url_allowed(u))

        added_bc_classes = set(pr_cp.get("classes", [])) - set(base_cp.get("classes", []))
        new_bc_sensitive_classes = sorted(
            c for c in added_bc_classes if c.startswith(SENSITIVE_BC_PREFIXES)
        )
        new_bc_ips = sorted(set(pr_cp.get("ips", [])) - set(base_cp.get("ips", [])))
        new_bc_reflect = sorted(
            set(pr_cp.get("reflect_targets", [])) - set(base_cp.get("reflect_targets", []))
        )
        bc_note = f"已对比编译后 `.class` 常量池（base {base_cp.get('class_count')} vs PR {pr_cp.get('class_count')} 类）"
    else:
        bc_note = "源码级 URL 扫描完成（因触碰构建脚本或未提供常量池产物，跳过字节码信任对比）"
        if not touched_protected and args.build_ok.lower() == "true":
            manual_reasons.append("G5 缺少字节码常量池对比产物，降级为人工确认")

    all_bad_urls = sorted(set(bad_src_urls) | set(bad_bc_urls))
    if all_bad_urls or new_bc_ips:
        detail = ", ".join(all_bad_urls + new_bc_ips)
        hard_blocks.append(f"G5 检测到非白名单外部域名/URL 或硬编码公网 IP: {detail}")
        checks_md.append(f"❌ **G5 字节码与外链白名单**：拦截非白名单地址 `{detail}`")
    elif new_bc_sensitive_classes or new_bc_reflect:
        detail = ", ".join(new_bc_sensitive_classes + new_bc_reflect)
        manual_reasons.append(f"G5 字节码常量池净新增敏感类引用: {detail}")
        checks_md.append(f"⚠️ **G5 字节码常量池扫描**：净新增敏感类 `{detail}`（转人工审批）")
    else:
        checks_md.append(f"✅ **G5 字节码常量池与外链白名单**：零非白名单域名、零新增敏感系统类（{bc_note}）")

    # G6: 变更规模与目录范围分流
    only_safe_paths = all(
        fn.startswith("app/src/main/java/com/chekayo/xhssavefix/") or fn.endswith(".md")
        for fn in filenames
    )
    if not only_safe_paths:
        manual_reasons.append("G6 修改范围超出模块 Java 业务目录或文档")
    if churn > TIER_A_MAX_CHURN or len(filenames) > TIER_A_MAX_FILES:
        manual_reasons.append(
            f"G6 改动规模较大（+{additions}/-{deletions} 共 {churn} 行，{len(filenames)} 个文件 > 无人值守阈值 {TIER_A_MAX_CHURN} 行/{TIER_A_MAX_FILES} 文件）"
        )
        checks_md.append(
            f"⚠️ **G6 变更规模分流**：`+{additions}/-{deletions}`（{len(filenames)} 个文件）超过无人值守小修补阈值，归入 Tier B 人工一键审批"
        )
    else:
        checks_md.append(
            f"✅ **G6 变更规模分流**：`+{additions}/-{deletions}`（{len(filenames)} 个文件），符合轻量改动范围"
        )

    # G7 & G8: 敏感凭据与隐私数据脱敏
    pii_hits = []
    for ln in added_code:
        m = SECRET_OR_PII_PAT.search(ln)
        if m:
            pii_hits.append(m.group(0))
    if pii_hits:
        hard_blocks.append("G8 检测到疑似硬编码密钥/手机号/个人邮箱，请脱敏后重提")
        checks_md.append("❌ **G8 凭据与隐私脱敏**：命中敏感模式（已隐藏具体值）")
    else:
        checks_md.append("✅ **G8 凭据与隐私脱敏**：无硬编码 Token / 手机号 / 私人邮箱")

    if hard_blocks:
        tier = "BLOCKED"
    elif manual_reasons:
        tier = "TIER_B_MANUAL"
    else:
        tier = "TIER_A_CANDIDATE"

    result = {
        "pr": args.pr,
        "title": meta.get("title", ""),
        "author": meta.get("author", {}).get("login", ""),
        "head_sha": meta.get("headRefOid", ""),
        "base_ref": meta.get("baseRefName", ""),
        "additions": additions,
        "deletions": deletions,
        "changed_files": len(filenames),
        "filenames": filenames,
        "tier": tier,
        "hard_blocks": hard_blocks,
        "manual_reasons": manual_reasons,
        "checks_markdown": "\n".join(checks_md),
    }
    out_p = pathlib.Path(args.out_json)
    out_p.parent.mkdir(parents=True, exist_ok=True)
    out_p.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"PR #{args.pr} gate tier = {tier}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
