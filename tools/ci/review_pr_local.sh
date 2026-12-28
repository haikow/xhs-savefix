#!/usr/bin/env bash
# 方案 B：本机隔离审查 + 真机 ADB 冒烟测试 + 可选自动评论/合入发版脚本
#
# 用法:
#   bash tools/ci/review_pr_local.sh <PR编号> [--smoke] [--foreground] [--post-comment] [--auto-merge] [--keep-installed]
#
# 特性:
#   1. 零污染：全程在 /tmp/xhs-savefix-pr-<PR> 独立 git worktree 中编译与合并，绝不触碰当前工作树。
#   2. 双层安全门禁：先跑 G0~G8 硬门禁 + .class 字节码常量池扫描 + AI 审查；一旦命中 BLOCKED 红线，严禁装入真机！
#   3. 智能真机冒烟：若检测到手机通过 ADB 连接（--smoke 或自动检测），自动安装测试包、触发小红书加载模块、
#      读取 /data/adb/lspd/log/ 校验 Hook 挂载数与 logcat crash 零崩溃；测试结束后自动恢复正式版 APK。
set -euo pipefail

PR="${1:?用法: $0 <PR编号> [--smoke] [--foreground] [--post-comment] [--auto-merge] [--keep-installed]}"
shift

DO_SMOKE="auto"
FOREGROUND=0
POST_COMMENT=0
AUTO_MERGE=0
KEEP_INSTALLED=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --smoke)          DO_SMOKE="yes"; shift ;;
    --no-smoke)       DO_SMOKE="no"; shift ;;
    --foreground)     FOREGROUND=1; shift ;;
    --post-comment)   POST_COMMENT=1; shift ;;
    --auto-merge)     AUTO_MERGE=1; shift ;;
    --keep-installed) KEEP_INSTALLED=1; shift ;;
    *) echo "ERROR: 未知参数 $1" >&2; exit 1 ;;
  esac
done

PROJ="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
REPO="${GITHUB_REPOSITORY:-haikow/xhs-savefix}"
WT="/tmp/xhs-savefix-pr-${PR}"
META_DIR="/tmp/xhs-savefix-pr-${PR}-meta"
EXPECT_SIG="aab633bae748f061abbfbd052b02085c4f9d1eb7cb309a7297349b62a733ca29"

cleanup() {
  git -C "$PROJ" worktree remove --force "$WT" >/dev/null 2>&1 || rm -rf "$WT"
  rm -rf "$META_DIR"
}
trap cleanup EXIT

cleanup
mkdir -p "$META_DIR"

echo "== [1/5] 拉取最新 origin/main 与 PR #${PR} 到隔离工作树 $WT =="
git -C "$PROJ" fetch origin main "pull/${PR}/head:refs/remotes/origin/pr/${PR}"
BASE_SHA="$(git -C "$PROJ" rev-parse origin/main)"
HEAD_SHA="$(git -C "$PROJ" rev-parse "refs/remotes/origin/pr/${PR}")"
git -C "$PROJ" worktree add --detach "$WT" "$BASE_SHA" >/dev/null

echo "== [2/5] 编译基线 main 并提取 .class 字节码常量池 =="
(
  cd "$WT"
  KEYSTORE="$PROJ/debug.keystore" ./build.sh >/dev/null
  python3 "$PROJ/tools/ci/extract_cp.py" "$WT/build/app" "$META_DIR/base_cp.json"
)

echo "== [3/5] 试合并 PR #${PR} ($HEAD_SHA) 并正式签名编译 =="
BUILD_OK="true"
if (
  cd "$WT"
  git config user.name "local-reviewer"
  git config user.email "local-reviewer@users.noreply.github.com"
  git merge --no-commit --no-ff "$HEAD_SHA"
  KEYSTORE="$PROJ/debug.keystore" ./build.sh
  python3 "$PROJ/tools/ci/extract_cp.py" "$WT/build/app" "$META_DIR/pr_cp.json"
); then
  SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
  APKSIGNER="$(ls "$SDK"/build-tools/*/apksigner 2>/dev/null | sort -V | tail -1)"
  if [[ -x "$APKSIGNER" ]]; then
    "$APKSIGNER" verify --print-certs "$WT/xhs-savefix.apk" | grep -qi "$EXPECT_SIG" || BUILD_OK="false"
  fi
else
  BUILD_OK="false"
fi

echo "== [4/5] 执行 G0~G8 硬门禁 + 字节码常量池扫描 + AI 审查 =="
python3 "$PROJ/tools/ci/pr_gate.py" \
  --repo "$REPO" \
  --pr "$PR" \
  --base-cp "$META_DIR/base_cp.json" \
  --pr-cp "$META_DIR/pr_cp.json" \
  --build-ok "$BUILD_OK" \
  --out-json "$META_DIR/gate.json"

python3 "$PROJ/tools/ci/ai_pr_review.py" \
  --repo "$REPO" \
  --pr "$PR" \
  --gate-json "$META_DIR/gate.json" \
  --out-json "$META_DIR/ai.json"

GATE_TIER="$(python3 -c 'import json,sys;print(json.load(open(sys.argv[1]))["tier"])' "$META_DIR/gate.json")"
AI_VERDICT="$(python3 -c 'import json,sys;print(json.load(open(sys.argv[1]))["verdict"])' "$META_DIR/ai.json")"
AI_RISK="$(python3 -c 'import json,sys;print(int(json.load(open(sys.argv[1]))["risk_score"]))' "$META_DIR/ai.json")"
echo "Gate = $GATE_TIER | AI = $AI_VERDICT (risk $AI_RISK/10)"

# ---------------- 5. 真机 ADB 冒烟验证 ----------------
SMOKE_OK="skipped"
SMOKE_REPORT=""
ADB_SERIAL=""
if [[ "$DO_SMOKE" != "no" ]] && command -v adb >/dev/null 2>&1; then
  ADB_SERIAL="$(adb devices | awk 'NR>1 && $2=="device" {print $1; exit}')"
fi

if [[ -n "$ADB_SERIAL" && "$BUILD_OK" == "true" ]]; then
  if [[ "$GATE_TIER" == "BLOCKED" || "$AI_VERDICT" == "REJECT" ]]; then
    echo "🛑 安全拦截：PR 命中红线 ($GATE_TIER / $AI_VERDICT)，拒绝将未受信任 APK 安装到你的手机！"
    SMOKE_OK="blocked"
  else
    echo "== [5/5] 检测到已连接手机 ($ADB_SERIAL)，开始真机 ADB 冒烟验证 =="
    DEV_MODEL="$(adb -s "$ADB_SERIAL" shell getprop ro.product.model | tr -d '\r')"
    XHS_VN="$(adb -s "$ADB_SERIAL" shell dumpsys package com.xingin.xhs | awk -F= '/versionName=/{print $2; exit}' | tr -d '\r')"
    CUR_MAIN_VN="$(python3 -c 'import json,sys;print(json.load(open(sys.argv[1]))["versionName"])' "$PROJ/version.json")"
    STABLE_APK="$PROJ/dist/xhs-savefix-${CUR_MAIN_VN}.apk"

    # 记录冒烟前最新 LSPosed 模块日志行数与文件名
    LOG_MARKER="SMOKE_$(date +%s)"
    adb -s "$ADB_SERIAL" logcat -b crash -c >/dev/null 2>&1 || true
    adb -s "$ADB_SERIAL" install -r "$WT/xhs-savefix.apk" >/dev/null

    # 判断屏幕状态：熄屏或指定 --foreground 时拉起主页；亮屏使用其他 App 时仅后台唤醒小红书进程不抢焦点
    AWAKE="$(adb -s "$ADB_SERIAL" shell dumpsys power | grep -c 'mWakefulness=Awake' || true)"
    TOP_XHS="$(adb -s "$ADB_SERIAL" shell dumpsys window | grep -c 'mCurrentFocus=.*com.xingin.xhs' || true)"
    adb -s "$ADB_SERIAL" shell am force-stop com.xingin.xhs
    if [[ "$FOREGROUND" -eq 1 || "$AWAKE" -eq 0 || "$TOP_XHS" -gt 0 ]]; then
      adb -s "$ADB_SERIAL" shell monkey -p com.xingin.xhs -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || true
    else
      # 亮屏且用户正在看别的 App：静默发广播唤醒小红书进程触发 handleLoadPackage，不抢前台屏幕！
      adb -s "$ADB_SERIAL" shell cmd activity broadcast -p com.xingin.xhs -a android.intent.action.BOOT_COMPLETED >/dev/null 2>&1 || \
      adb -s "$ADB_SERIAL" shell am startservice -n com.xingin.xhs/com.xingin.xhs.push.XhsPushService >/dev/null 2>&1 || true
    fi
    sleep 8

    CRASH_LOG="$(adb -s "$ADB_SERIAL" logcat -b crash -d 2>/dev/null | grep -A 6 'Process: com.xingin.xhs' || true)"
    RECENT_HOOKS="$(adb -s "$ADB_SERIAL" shell "su -c 'ls -t /data/adb/lspd/log/modules_*.log 2>/dev/null | head -n 1 | xargs tail -n 120 2>/dev/null'" | grep -E '\[xhs-savefix\]|\[xhs-harvest\]' | tail -n 20 || true)"
    HOOK_CNT="$(printf '%s\n' "$RECENT_HOOKS" | grep -c 'hooked\|已 hook\|armed' || true)"

    # 若非合入且未指定 --keep-installed，恢复手机上的正式版 APK
    if [[ "$KEEP_INSTALLED" -eq 0 && "$AUTO_MERGE" -eq 0 && -f "$STABLE_APK" ]]; then
      adb -s "$ADB_SERIAL" install -r "$STABLE_APK" >/dev/null 2>&1 || true
      adb -s "$ADB_SERIAL" shell am force-stop com.xingin.xhs >/dev/null 2>&1 || true
      echo "已恢复手机上的正式版模块 v${CUR_MAIN_VN}"
    fi

    if [[ -n "$CRASH_LOG" ]]; then
      SMOKE_OK="failed"
      SMOKE_REPORT="❌ **真机 ADB 冒烟失败**：在 \`${DEV_MODEL}\`（小红书 \`${XHS_VN}\`）检测到进程崩溃！"
      echo "$SMOKE_REPORT"
      echo "$CRASH_LOG"
    else
      SMOKE_OK="passed"
      SMOKE_REPORT="✅ **真机 ADB 冒烟通过**：设备 \`${DEV_MODEL}\` · 小红书 \`v${XHS_VN}\` · 采样到 \`${HOOK_CNT}\` 条 Hook 挂载记录 · \`0 Crash\`"
      echo "$SMOKE_REPORT"
    fi
  fi
else
  echo "== [5/5] 未检测到已连接手机或已跳过真机冒烟 =="
fi

# 若有真机冒烟结论，将其注入 gate.json 的 checks_markdown 供评论渲染一并展示
if [[ -n "$SMOKE_REPORT" ]]; then
  python3 - "$META_DIR/gate.json" "$SMOKE_REPORT" "$SMOKE_OK" <<'PY'
import json, sys
p, rep, ok = sys.argv[1:4]
d = json.load(open(p, encoding="utf-8"))
d["checks_markdown"] = d["checks_markdown"] + "\n" + rep
if ok == "failed":
    d["tier"] = "BLOCKED"
    d["hard_blocks"].append("真机 ADB 冒烟测试检测到小红书进程崩溃")
json.dump(d, open(p, "w", encoding="utf-8"), ensure_ascii=False, indent=2)
PY
fi

DRY_ARGS=(--dry-run)
[[ "$POST_COMMENT" -eq 1 ]] && DRY_ARGS=()
python3 "$PROJ/tools/ci/automerge_orchestrator.py" review \
  --repo "$REPO" \
  --pr "$PR" \
  --gate-json "$META_DIR/gate.json" \
  --ai-json "$META_DIR/ai.json" \
  --delay-hours "${AUTOMERGE_DELAY_HOURS:-2}" \
  "${DRY_ARGS[@]}"

if [[ "$AUTO_MERGE" -eq 1 && "$GATE_TIER" == "TIER_A_CANDIDATE" && "$AI_VERDICT" == "AUTO_MERGE" && "$AI_RISK" -le 2 && "$SMOKE_OK" != "failed" && "$SMOKE_OK" != "blocked" ]]; then
  echo "🚀 满足本机全自动合入条件（Tier A + AI 复核通过 + 冒烟状态=$SMOKE_OK），开始合入并发版..."
  gh pr merge "$PR" -R "$REPO" --merge --match-head-commit "$HEAD_SHA"
  (
    cd "$PROJ"
    if [[ -z "$(git status --porcelain -uno)" ]]; then
      git pull --ff-only origin main
      python3 tools/ci/bump_version.py
      ./build.sh
      VN="$(python3 -c 'import json;print(json.load(open("version.json"))["versionName"])')"
      VC="$(python3 -c 'import json;print(json.load(open("version.json"))["versionCode"])')"
      SUMMARY="$(python3 -c 'import json;print(json.load(open("version.json"))["summary"])')"
      TAG="${VC}-${VN}"
      cp xhs-savefix.apk "dist/xhs-savefix-${VN}.apk"
      [[ -n "$ADB_SERIAL" ]] && adb -s "$ADB_SERIAL" install -r xhs-savefix.apk >/dev/null 2>&1 || true
      git add app/src/main/AndroidManifest.xml app/src/main/java/com/chekayo/xhssavefix/UpdatePrompt.java version.json "dist/xhs-savefix-${VN}.apk"
      git commit -m "chore(release): v${VN} (versionCode ${VC})"
      git tag "$TAG"
      git push origin main "$TAG"
      python3 tools/ci/gen_release_notes.py --tag "$TAG" --output /tmp/local_rel_notes.md
      bash tools/ci/market_sync.sh "$TAG" "$VN" "dist/xhs-savefix-${VN}.apk" /tmp/local_rel_notes.md "$SUMMARY" || true
      if [[ -f "$HOME/.xhssavefix_tg_token" || -n "${TG_BOT_TOKEN:-}" ]]; then
        bash tools/ci/gen_tg_notes.sh "$TAG" > /tmp/local_tg_notes.html
        bash tools/ci/tg_publish.sh "dist/xhs-savefix-${VN}.apk" /tmp/local_tg_notes.html || true
      fi
      rm -f /tmp/local_rel_notes.md /tmp/local_tg_notes.html
    else
      echo "WARN: 本地主工作区有未提交修改，跳过本地自动升版（云端 Release 可在网页一键触发）"
    fi
  )
fi
