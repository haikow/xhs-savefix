#!/usr/bin/env bash
# 生成小红书 SaveFix 电报群发版公告 HTML（参考 FeishuKit gen_tg_notes.sh）
# 用法: bash tools/ci/gen_tg_notes.sh <tag>
set -euo pipefail
TAG="$1"
VN="${TAG#*-}"
PROJ="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

python3 - "$PROJ/version.json" "$VN" "$TAG" <<'PY'
import html, json, sys
ver_path, vn, tag = sys.argv[1:4]
v = json.load(open(ver_path, encoding="utf-8"))
chg = v.get("changelog", "")
items = "\n".join("· " + html.escape(seg.strip()) for seg in chg.split("·") if seg.strip())

print(f"🍠 <b>XHS SaveFix · 小红书增强模块 v{html.escape(vn)}</b>\n")
if v.get("summary"):
    print(f"✨ <b>{html.escape(v['summary'])}</b>\n")
print(items + "\n")
print("📱 <b>核心能力</b>：解除禁存限制 ｜ 图文/实况/视频无水印保存 ｜ CDN 原图直下 ｜ 长按批量保存")
print("🔧 <b>食用方法</b>：覆盖安装 APK → LSPosed 启用并勾选 <code>com.xingin.xhs</code> → 强停重启小红书")
print("💬 <b>官方群组</b>：https://t.me/xhssavefix")
print(f"🐙 <b>GitHub</b>：https://github.com/haikow/xhs-savefix/releases/tag/{html.escape(tag)}")
PY
