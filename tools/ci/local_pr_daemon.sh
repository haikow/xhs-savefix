#!/usr/bin/env bash
# 方案 B：本机 Mac 定时巡检守护脚本（当手机插在电脑上时自动完成真机 ADB 冒烟 + 更新 PR 报告 + Tier A 自动合入）
#
# 用法:
#   bash tools/ci/local_pr_daemon.sh --once              # 立即巡检一轮所有未测 Open PR
#   bash tools/ci/local_pr_daemon.sh --install-launchd   # 注册 macOS 后台定时巡检（每 20 分钟一次）
#   bash tools/ci/local_pr_daemon.sh --uninstall-launchd # 卸载 macOS 后台定时巡检
set -euo pipefail

PROJ="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
REPO="${GITHUB_REPOSITORY:-haikow/xhs-savefix}"
PLIST="$HOME/Library/LaunchAgents/com.chekayo.xhssavefix.prdaemon.plist"
LABEL="com.chekayo.xhssavefix.prdaemon"
STATE_FILE="$HOME/.xhssavefix_reviewed_commits"
LOCK_FILE="/tmp/xhssavefix_prdaemon.lock"
LOG_FILE="$HOME/.xhssavefix_prdaemon.log"

ACTION="${1:---once}"

if [[ "$ACTION" == "--install-launchd" ]]; then
  mkdir -p "$HOME/Library/LaunchAgents"
  cat <<EOF > "$PLIST"
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Label</key>
  <string>${LABEL}</string>
  <key>ProgramArguments</key>
  <array>
    <string>/bin/bash</string>
    <string>${PROJ}/tools/ci/local_pr_daemon.sh</string>
    <string>--once</string>
  </array>
  <key>EnvironmentVariables</key>
  <dict>
    <key>PATH</key>
    <string>/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin:${HOME}/Library/Android/sdk/platform-tools</string>
  </dict>
  <key>StartInterval</key>
  <integer>1200</integer>
  <key>RunAtLoad</key>
  <false/>
  <key>StandardOutPath</key>
  <string>${LOG_FILE}</string>
  <key>StandardErrorPath</key>
  <string>${LOG_FILE}</string>
</dict>
</plist>
EOF
  launchctl unload "$PLIST" >/dev/null 2>&1 || true
  launchctl load "$PLIST"
  echo "✅ 已注册并启动本机无人值守巡检守护: $PLIST (每 20 分钟自动巡检一次，日志: $LOG_FILE)"
  exit 0
fi

if [[ "$ACTION" == "--uninstall-launchd" ]]; then
  launchctl unload "$PLIST" >/dev/null 2>&1 || true
  rm -f "$PLIST"
  echo "✅ 已卸载本机无人值守巡检守护"
  exit 0
fi

# 并发锁（超过 45 分钟视为僵尸锁自动清理）
if [[ -f "$LOCK_FILE" ]]; then
  NOW="$(date +%s)"
  LOCK_TS="$(cat "$LOCK_FILE" 2>/dev/null || echo 0)"
  if (( NOW - LOCK_TS < 2700 )); then
    echo "上一轮巡检仍在运行中，跳过本轮"
    exit 0
  fi
fi
date +%s > "$LOCK_FILE"
trap 'rm -f "$LOCK_FILE"' EXIT

touch "$STATE_FILE"
ADB_CONNECTED="$(adb devices 2>/dev/null | awk 'NR>1 && $2=="device" {print $1; exit}' || true)"
MODE_KEY="${ADB_CONNECTED:+with_adb}${ADB_CONNECTED:-no_adb}"

PRS="$(gh pr list -R "$REPO" --state open --json number,headRefOid --jq '.[] | "\(.number)|\(.headRefOid)"' 2>/dev/null || true)"
if [[ -z "$PRS" ]]; then
  echo "[$(date '+%F %T')] 无待审 Open PR"
  exit 0
fi

while IFS='|' read -r PR_NUM HEAD_SHA; do
  [[ -n "$PR_NUM" && -n "$HEAD_SHA" ]] || continue
  RECORD="${PR_NUM}:${HEAD_SHA}:${MODE_KEY}"
  # 若此前在无手机时审过，而现在插上了手机，会自动补跑一次真机 ADB 冒烟并更新报告！
  if grep -qxF "$RECORD" "$STATE_FILE" || grep -qxF "${PR_NUM}:${HEAD_SHA}:with_adb" "$STATE_FILE"; then
    continue
  fi
  echo "[$(date '+%F %T')] 开始本机巡检 PR #${PR_NUM} (${HEAD_SHA:0:10}, mode=${MODE_KEY})..."
  if bash "$PROJ/tools/ci/review_pr_local.sh" "$PR_NUM" --smoke --post-comment; then
    echo "$RECORD" >> "$STATE_FILE"
  fi
done <<< "$PRS"
