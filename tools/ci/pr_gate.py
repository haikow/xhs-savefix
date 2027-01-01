#!/usr/bin/env python3
"""PR 确定性安全硬门禁 + 字节码常量池差异扫描（G0~G8，AI 审查不可覆盖本门禁结论）。

输出分级：
  - BLOCKED          : 命中安全红线（编译验签失败、外链非白名单域名/公网IP、篡改更新镜像源/签名锁、夹带二进制/密钥/隐私数据）-> 严禁合入
  - TIER_B_MANUAL    : 触碰受保护的构建/CI/Manifest/Stubs/版本配置，或净新增进程执行/动态DEX加载/WebView/短信剪贴板高危系统调用 -> 等维护者人工确认
  - TIER_A_CANDIDATE : 模块业务代码与文档正常功能/适配改动，G0~G8 安全硬门禁与字节码外链白名单全绿 -> 允许进入 AI 复核并自动审批合入发版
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
    "http://schemas.android.com/",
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

DOC_ASSET_EXTS = (
    ".png",
    ".jpg",
    ".jpeg",
    ".gif",
    ".webp",
    ".svg",
)

LOCKED_ANCHOR_PAT = re.compile(
    r"(EXPECT_SIG|MIRRORS\s*=|REPO_URL\s*=|SELF_PKG\s*=|xhs_savefix_ignore)"
)

# 仅拦截真正高危的命令执行 / 外部动态代码加载 / 原始套接字 / 隐私敏感服务（常规 CDN HttpURLConnection 与宿主 Hook Class.forName 已由 G5 域名白名单与字节码池强约束）
HIGH_RISK_SRC_PAT = re.compile(
    r"(\bSocket\s*\(|ServerSocket|DatagramSocket|WebView|getRuntime\s*\(|ProcessBuilder|"
    r"DexClassLoader|InMemoryDexClassLoader|PathClassLoader|BaseDexClassLoader|"
    r"System\.load(?:Library)?\s*\(|SmsManager|ClipboardManager|"
    r"AccessibilityService|setExecutable\s*\()"
)

HIGH_RISK_BC_PREFIXES = (
    "java/lang/Runtime",
    "java/lang/Process",
    "dalvik/system/DexClassLoader",
    "dalvik/system/InMemoryDexClassLoader",
    "dalvik/system/PathClassLoader",
    "dalvik/system/BaseDexClassLoader",
    "android/webkit/",
    "android/telephony/",
    "android/content/ClipboardManager",
    "android/accessibilityservice/",
)

HIGH_RISK_REFLECT_PREFIXES = (
    "dalvik.system.",
    "android.webkit.",
    "java.lang.Runtime",
    "java.lang.ProcessBuilder",
)

SECRET_OR_PII_PAT = re.compile(
    r"(ghp_[A-Za-z0-9]{30,}|github_pat_[A-Za-z0-9_]{40,}|sk-[A-Za-z0-9]{28,}|"
    r"\b1[3-9]\d{9}\b|[A-Za-z0-9._%+-]+@(?:qq|163|126|gmail|outlook|hotmail|feishu)\.com)",
    re.IGNORECASE,
)

URL_RE = re.compile(r"https?://[^\s\"'<>\\)`]+", re.IGNORECASE)

TIER_A_MAX_CHURN = 25000
TIER_A_MAX_FILES = 40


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


def is_safe_tier_a_path(fn: str) -> bool:
    if fn.startswith("app/src/main/java/com/chekayo/xhssavefix/") and fn.endswith(".java"):
        return True
    if fn.endswith(".md"):
        return True
    if fn.startswith("docs/") and fn.lower().endswith(DOC_ASSET_EXTS):
        return True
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
            "number,title,author,baseRefName,headRefName,headRefOid,additions,deletions,changedFiles,mergeable,state,isDraft",
        ]
    )
    meta = json.loads(meta_raw)
    diff = gh_api(["pr", "diff", str(args.pr), "-R", args.repo])
    files_raw = gh_api(["api", "--paginate", f"repos/{args.repo}/pulls/{args.pr}/files?per_page=100"])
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
    is_draft = bool(meta.get("isDraft", False))

    hard_blocks: list[str] = []
    manual_reasons: list[str] = []
    checks_md: list[str] = []

    # G0: 编译状态检查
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
        manual_reasons.append(f"G3 修改了受保护的构建/CI/配置路径 ({', '.join(touched_protected)})，需维护者人工确认")
        checks_md.append(f"⚠️ **G3 敏感路径检查**：涉及 `{', '.join(touched_protected)}`（转人工审批）")
    else:
        checks_md.append("✅ **G3 敏感路径检查**：未触碰 `.github/`、`build.sh`、`AndroidManifest.xml`、`stubs/`、`version.json`")

    # G4: 源码高危执行/加载/隐私 API 净新增扫描（忽略 .md 文档）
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

    danger_add = [ln.strip() for ln in added_code if HIGH_RISK_SRC_PAT.search(ln)]
    danger_del = [ln.strip() for ln in removed_code if HIGH_RISK_SRC_PAT.search(ln)]
    if len(danger_add) > len(danger_del):
        manual_reasons.append(
            f"G4 净新增 {len(danger_add) - len(danger_del)} 处进程执行/动态DEX加载/原始Socket/隐私服务调用（新增 {len(danger_add)} / 删除 {len(danger_del)}）"
        )
        checks_md.append(
            f"⚠️ **G4 源码高危 API 扫描**：净新增 {len(danger_add) - len(danger_del)} 处高危系统调用（转人工审批）"
        )
    else:
        checks_md.append("✅ **G4 源码高危 API 扫描**：零新增进程执行/动态DEX加载/WebView/隐私服务调用")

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
            c for c in added_bc_classes if c.startswith(HIGH_RISK_BC_PREFIXES)
        )
        new_bc_ips = sorted(set(pr_cp.get("ips", [])) - set(base_cp.get("ips", [])))
        raw_new_reflect = set(pr_cp.get("reflect_targets", [])) - set(base_cp.get("reflect_targets", []))
        new_bc_reflect = sorted(
            r for r in raw_new_reflect if r.startswith(HIGH_RISK_REFLECT_PREFIXES)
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
        manual_reasons.append(f"G5 字节码常量池净新增高危系统类引用: {detail}")
        checks_md.append(f"⚠️ **G5 字节码常量池扫描**：净新增高危系统类 `{detail}`（转人工审批）")
    else:
        checks_md.append(f"✅ **G5 字节码常量池与外链白名单**：零非白名单域名、零新增高危系统类（{bc_note}）")

    # G6: 目录范围与极端体积上限检查（常规功能/适配大 PR 不因行数阻塞自动合入）
    outside_paths = [fn for fn in filenames if not is_safe_tier_a_path(fn)]
    if outside_paths and not touched_protected:
        manual_reasons.append(f"G6 修改范围超出模块 Java 业务目录或文档 ({', '.join(outside_paths)})")
    if churn > TIER_A_MAX_CHURN or len(filenames) > TIER_A_MAX_FILES:
        manual_reasons.append(
            f"G6 超大体积变更（+{additions}/-{deletions} 共 {churn} 行，{len(filenames)} 个文件 > 安全上限 {TIER_A_MAX_CHURN} 行/{TIER_A_MAX_FILES} 文件）"
        )
        checks_md.append(
            f"⚠️ **G6 变更目录与规模检查**：`+{additions}/-{deletions}`（{len(filenames)} 个文件）超出单次自动合入上限，转人工确认"
        )
    elif outside_paths and not touched_protected:
        checks_md.append(
            f"⚠️ **G6 变更目录与规模检查**：包含非业务/文档路径 `{', '.join(outside_paths)}`，转人工确认"
        )
    else:
        checks_md.append(
            f"✅ **G6 变更目录与规模检查**：`+{additions}/-{deletions}`（{len(filenames)} 个文件），全部位于模块业务目录或文档范围内"
        )

    # G8: 敏感凭据与隐私数据脱敏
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
        "is_draft": is_draft,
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
    print(f"PR #{args.pr} gate tier = {tier} (is_draft={is_draft})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
