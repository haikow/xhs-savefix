#!/usr/bin/env bash
# CI / 本地共用：同步 README 与单 APK Release 到 LSPosed 官方模块仓库 Xposed-Modules-Repo/com.chekayo.xhssavefix
# 用法: tools/ci/market_sync.sh <tag> <versionName> <apk_path> <release_notes.md> <summary>
set -euo pipefail

TAG="$1"
VN="$2"
APK="$3"
NOTES="$4"
SUMMARY="$5"
MARKET="Xposed-Modules-Repo/com.chekayo.xhssavefix"
PROJ="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

[[ -f "$APK" ]] || { echo "ERROR: APK not found: $APK" >&2; exit 1; }
[[ -f "$NOTES" ]] || { echo "ERROR: release notes not found: $NOTES" >&2; exit 1; }

gh_retry() {
  for i in 1 2 3 4 5; do
    out=$(gh api "$@" 2>/dev/null) && { echo "$out"; return 0; }
    sleep $((i * 2))
  done
  echo "GH_API_FAILED: $*" >&2
  return 1
}

# 1. 同步主仓库 README.md 到市场仓库（将相对链接转换为指向主仓库的绝对链接）
if [[ -f "$PROJ/README.md" ]]; then
  gh_retry "repos/$MARKET/contents/README.md" > /tmp/xhs_market_readme.json
  rc=0
  python3 - "$PROJ/README.md" "$VN" <<'PY' > /tmp/xhs_market_put.json || rc=$?
import base64, json, pathlib, re, sys
src_path, vn = pathlib.Path(sys.argv[1]), sys.argv[2]
meta = json.load(open("/tmp/xhs_market_readme.json", encoding="utf-8"))
old_text = base64.b64decode(meta["content"]).decode("utf-8")
text = src_path.read_text(encoding="utf-8")
text = text.replace("(../../issues/", "(https://github.com/haikow/xhs-savefix/issues/")
text = text.replace("(逆向分析与思路.md)", "(https://github.com/haikow/xhs-savefix/blob/main/逆向分析与思路.md)")
text = text.replace("(app/src/main/java/com/chekayo/xhssavefix/)", "(https://github.com/haikow/xhs-savefix/tree/main/app/src/main/java/com/chekayo/xhssavefix)")
text = text.replace("(app/src/main/java/", "(https://github.com/haikow/xhs-savefix/blob/main/app/src/main/java/")
if text == old_text:
    sys.exit(10)
payload = {
    "message": f"docs: sync README for v{vn}",
    "content": base64.b64encode(text.encode("utf-8")).decode("ascii"),
    "sha": meta["sha"],
}
print(json.dumps(payload, ensure_ascii=False))
PY
  if [[ "$rc" -eq 0 ]]; then
    gh_retry -X PUT "repos/$MARKET/contents/README.md" --input /tmp/xhs_market_put.json >/dev/null
    echo "Market README synced for v${VN}"
  elif [[ "$rc" -eq 10 ]]; then
    echo "Market README already up to date"
  else
    echo "WARN: Market README sync failed (rc=$rc), continuing release upload" >&2
  fi
  rm -f /tmp/xhs_market_readme.json /tmp/xhs_market_put.json
fi

# 2. 创建或更新市场仓库 Release（单 APK 资产铁律）
if ! gh release view "$TAG" -R "$MARKET" >/dev/null 2>&1; then
  gh release create "$TAG" -R "$MARKET" \
    -t "v${VN} · ${SUMMARY}" \
    -F "$NOTES"
fi

uploaded=0
for i in 1 2 3 4 5; do
  if gh release upload "$TAG" -R "$MARKET" --clobber "$APK"; then
    uploaded=1
    echo "Market release uploaded: $MARKET @ $TAG"
    break
  fi
  sleep $((i * 2))
done
if [[ "$uploaded" -ne 1 ]]; then
  echo "ERROR: Market APK upload failed after retries" >&2
  exit 1
fi
