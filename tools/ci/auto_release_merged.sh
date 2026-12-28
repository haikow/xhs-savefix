#!/usr/bin/env bash
# 自动合入 PR 后的无人值守发版流水线：
# 拉取最新 main -> 自动递增版本号 -> 正式密钥签名编译 + SHA-256 指纹强校验 -> 回写 dist/ 与 tag -> 生成含贡献者名单的 Release 并回帖通知 PR
set -euo pipefail

TARGET_VERSION="${1:-}"
MERGED_PRS="${2:-}"
EXPECT_SIG="aab633bae748f061abbfbd052b02085c4f9d1eb7cb309a7297349b62a733ca29"

[[ -n "${GH_TOKEN:-}" ]] || { echo "ERROR: GH_TOKEN is required" >&2; exit 1; }
[[ -n "${KS_B64:-}" ]] || { echo "ERROR: KEYSTORE_BASE64 secret 未配置，拒绝临时密钥发版" >&2; exit 1; }

AUTH_B64="$(printf 'x-access-token:%s' "$GH_TOKEN" | base64 | tr -d '\n')"
git_auth() {
  git -c "http.https://github.com/.extraheader=AUTHORIZATION: basic ${AUTH_B64}" "$@"
}

echo "== 1. 同步刚合入 PR 后的最新 main 分支 =="
git_auth fetch origin main --tags
git checkout -B main origin/main

echo "== 2. 准备 Android SDK 与正式签名库 =="
SDKM="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
[[ -x "$SDKM" ]] || SDKM="$(find "$ANDROID_HOME/cmdline-tools" -name sdkmanager | head -1)"
yes | "$SDKM" --licenses >/dev/null 2>&1 || true
"$SDKM" "build-tools;34.0.0" "platforms;android-34" >/dev/null

printf '%s' "$KS_B64" | base64 -d > /tmp/release.keystore
chmod 600 /tmp/release.keystore
export KEYSTORE=/tmp/release.keystore

echo "== 3. 单一真源自动递增版本号 =="
OUT_META="/tmp/auto_bump_out.txt"
rm -f "$OUT_META"
python3 tools/ci/bump_version.py --version "$TARGET_VERSION" --github-output "$OUT_META"
TAG="$(grep '^tag=' "$OUT_META" | cut -d= -f2-)"
VN="$(grep '^vn=' "$OUT_META" | cut -d= -f2-)"
VC="$(grep '^vc=' "$OUT_META" | cut -d= -f2-)"
SUMMARY="$(grep '^summary=' "$OUT_META" | cut -d= -f2-)"

echo "== 4. 构建并强校验正式签名指纹 =="
./build.sh
CERT_INFO="$("$ANDROID_HOME/build-tools/34.0.0/apksigner" verify --print-certs xhs-savefix.apk)"
echo "$CERT_INFO"
if ! echo "$CERT_INFO" | grep -qi "$EXPECT_SIG"; then
  echo "ERROR: APK 签名指纹与历史正式指纹 ($EXPECT_SIG) 不符，中止发版！" >&2
  exit 1
fi
cp xhs-savefix.apk "xhs-savefix-${VN}.apk"
mkdir -p dist
cp xhs-savefix.apk "dist/xhs-savefix-${VN}.apk"

echo "== 5. 回写版本变更 + dist 镜像包并推送 tag =="
git config user.name "github-actions[bot]"
git config user.email "41898282+github-actions[bot]@users.noreply.github.com"
git add app/src/main/AndroidManifest.xml \
        app/src/main/java/com/chekayo/xhssavefix/UpdatePrompt.java \
        version.json
git add -f "dist/xhs-savefix-${VN}.apk"
git commit -m "chore(release): v${VN} (versionCode ${VC})"
git tag "$TAG"
git_auth push origin HEAD:refs/heads/main
git_auth push origin "refs/tags/${TAG}"

echo "== 6. 生成含贡献者名单的 Release Notes 并发布 =="
python3 tools/ci/gen_release_notes.py --tag "$TAG" --output release_notes.md
cat release_notes.md

if ! gh release view "$TAG" -R "$GITHUB_REPOSITORY" >/dev/null 2>&1; then
  gh release create "$TAG" -R "$GITHUB_REPOSITORY" \
    -t "v${VN} · ${SUMMARY}" \
    -F release_notes.md
fi

uploaded=0
for i in 1 2 3 4 5; do
  if gh release upload "$TAG" -R "$GITHUB_REPOSITORY" --clobber "xhs-savefix-${VN}.apk"; then
    uploaded=1
    break
  fi
  sleep $((i * 2))
done
[[ "$uploaded" -eq 1 ]] || { echo "ERROR: Release APK upload failed" >&2; exit 1; }
curl -fsSL "https://purge.jsdelivr.net/gh/${GITHUB_REPOSITORY}@main/version.json" || true
echo ""

if [[ -n "${MARKET_PAT:-}" ]]; then
  GH_TOKEN="$MARKET_PAT" bash tools/ci/market_sync.sh \
    "$TAG" "$VN" "xhs-savefix-${VN}.apk" release_notes.md "$SUMMARY"
fi

if [[ -n "${TG_BOT_TOKEN:-}" && -n "${TG_CHAT_ID:-}" ]]; then
  bash tools/ci/gen_tg_notes.sh "$TAG" > tg_announce.html
  bash tools/ci/tg_publish.sh "xhs-savefix-${VN}.apk" tg_announce.html
fi

REL_URL="https://github.com/${GITHUB_REPOSITORY}/releases/tag/${TAG}"
if [[ -n "$MERGED_PRS" ]]; then
  IFS=',' read -ra PR_ARR <<< "$MERGED_PRS"
  for p in "${PR_ARR[@]}"; do
    [[ -n "$p" ]] || continue
    gh pr comment "$p" -R "$GITHUB_REPOSITORY" \
      -b "🚀 新版本 **v${VN}**（tag \`${TAG}\`）已自动打包签名并发布：${REL_URL}" || true
  done
fi
