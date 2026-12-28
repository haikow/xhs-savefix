#!/usr/bin/env bash
# CI / 本地共用：电报群发布话题推送公告 + 上传正式签名 APK + 自动撤旧置顶并置顶新版本（参考 FeishuKit tg_publish.sh）
# 用法: bash tools/ci/tg_publish.sh <apk_path> <announce_html_path>
# 环境变量:
#   TG_BOT_TOKEN : 必填（CI 从 secret 注入，本地支持 ~/.xhssavefix_tg_token 或 ~/.fucklark_tg_token）
#   TG_CHAT_ID   : 必填（群组 chat_id，如 -100xxxxxxxxxx，本地支持 ~/.xhssavefix_tg_chat）
#   TG_THREAD_ID : 可选（话题群「版本发布」话题 ID，本地支持 ~/.xhssavefix_tg_thread）
#   TG_PROXY     : 可选（本地如 socks5h://127.0.0.1:7897）
set -euo pipefail

APK="${1:?用法: $0 <apk_path> <notes.html>}"
NOTES="${2:?用法: $0 <apk_path> <notes.html>}"
[[ -f "$APK" && -f "$NOTES" ]] || { echo "ERROR: APK 或公告文件不存在" >&2; exit 1; }

TOK="${TG_BOT_TOKEN:-$(cat "$HOME/.xhssavefix_tg_token" 2>/dev/null || cat "$HOME/.fucklark_tg_token" 2>/dev/null || true)}"
CHAT="${TG_CHAT_ID:-$(cat "$HOME/.xhssavefix_tg_chat" 2>/dev/null || true)}"
THREAD="${TG_THREAD_ID:-$(cat "$HOME/.xhssavefix_tg_thread" 2>/dev/null || true)}"

[[ -n "$TOK" && -n "$CHAT" ]] || { echo "Notice: TG_BOT_TOKEN 或 TG_CHAT_ID 未配置，跳过电报群推送"; exit 0; }

API="https://api.telegram.org/bot${TOK}"
CURL=(curl -sS --connect-timeout 20 --retry 5 --retry-delay 3)
[[ -n "${TG_PROXY:-}" ]] && CURL+=(-x "$TG_PROXY")

THREAD_ARGS=()
THREAD_FORM=()
if [[ -n "$THREAD" && "$THREAD" != "0" ]]; then
  THREAD_ARGS=(--data-urlencode "message_thread_id=${THREAD}")
  THREAD_FORM=(-F "message_thread_id=${THREAD}")
fi

# 1. 若发布话题处于“已关闭(防灌水)”状态，管理员 Bot 可直接发送或临时打开再关闭确保稳妥
if [[ -n "$THREAD" && "$THREAD" != "0" ]]; then
  "${CURL[@]}" -X POST "$API/reopenForumTopic" -d "chat_id=${CHAT}" -d "message_thread_id=${THREAD}" >/dev/null 2>&1 || true
fi

# 2. 撤旧置顶
OLD_PIN="$("${CURL[@]}" "$API/getChat?chat_id=${CHAT}" | python3 -c "import sys,json;print(json.load(sys.stdin).get('result',{}).get('pinned_message',{}).get('message_id',''))" 2>/dev/null || true)"
if [[ -n "$OLD_PIN" ]]; then
  "${CURL[@]}" -X POST "$API/unpinChatMessage" -d "chat_id=${CHAT}" -d "message_id=${OLD_PIN}" >/dev/null || true
  echo "Unpinned previous message: $OLD_PIN"
fi

# 2. 发送发布公告 HTML
MSG_ID="$("${CURL[@]}" -X POST "$API/sendMessage" \
  --data-urlencode "chat_id=${CHAT}" \
  "${THREAD_ARGS[@]}" \
  --data-urlencode "parse_mode=HTML" \
  --data-urlencode "disable_web_page_preview=true" \
  --data-urlencode "text@${NOTES}" | python3 -c "import sys,json;print(json.load(sys.stdin)['result']['message_id'])")"

# 3. 上传 APK 附件（附 SHA-256）
if command -v shasum >/dev/null 2>&1; then
  APK_SHA="$(shasum -a 256 "$APK" | awk '{print $1}')"
else
  APK_SHA="$(sha256sum "$APK" | awk '{print $1}')"
fi
CAP_FILE="/tmp/xhs_tg_cap_$$.txt"
printf '📦 %s ｜ Android 5.1+ ｜ LSPosed\nSHA-256: %s' "$(basename "$APK")" "$APK_SHA" > "$CAP_FILE"
"${CURL[@]}" -X POST "$API/sendDocument" \
  -F "chat_id=${CHAT}" \
  "${THREAD_FORM[@]}" \
  -F "caption=<${CAP_FILE}" \
  -F "document=@${APK};type=application/vnd.android.package-archive" >/dev/null
rm -f "$CAP_FILE"

# 4. 置顶新版本公告并重新关闭「更新看这」话题防刷屏
"${CURL[@]}" -X POST "$API/pinChatMessage" \
  -d "chat_id=${CHAT}" \
  -d "message_id=${MSG_ID}" \
  -d "disable_notification=true" >/dev/null || true

if [[ -n "$THREAD" && "$THREAD" != "0" ]]; then
  "${CURL[@]}" -X POST "$API/closeForumTopic" -d "chat_id=${CHAT}" -d "message_thread_id=${THREAD}" >/dev/null 2>&1 || true
fi

echo "TG_OK chat=${CHAT} thread=${THREAD:-none} msg=${MSG_ID}"
