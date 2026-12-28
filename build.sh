#!/usr/bin/env bash
# 小红书 SaveFix LSPosed 模块构建(纯 Java,无 native)。
set -euo pipefail
PROJ="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BUILD="$PROJ/build"
die() { echo "ERROR: $*" >&2; exit 1; }

# 校验 AndroidManifest.xml、UpdatePrompt.java 与 version.json 三处版本号一致,防止发版漏改
MANIFEST="$PROJ/app/src/main/AndroidManifest.xml"
UPDATE_PROMPT="$PROJ/app/src/main/java/com/chekayo/xhssavefix/UpdatePrompt.java"
VER_JSON="$PROJ/version.json"
MANIFEST_VN="$(sed -n '/android:versionName="/{s/.*android:versionName="\([^"]*\)".*/\1/p;q;}' "$MANIFEST")"
MANIFEST_VC="$(sed -n '/android:versionCode="/{s/.*android:versionCode="\([0-9][0-9]*\)".*/\1/p;q;}' "$MANIFEST")"
PROMPT_VN="$(sed -n '/MODULE_VERSION[[:space:]]*=[[:space:]]*"/{s/.*MODULE_VERSION[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p;q;}' "$UPDATE_PROMPT")"
PROMPT_VC="$(sed -n '/MODULE_VERSION_CODE[[:space:]]*=[[:space:]]*[0-9]/{s/.*MODULE_VERSION_CODE[[:space:]]*=[[:space:]]*\([0-9][0-9]*\).*/\1/p;q;}' "$UPDATE_PROMPT")"
JSON_VN="$(sed -n '/"versionName"[[:space:]]*:[[:space:]]*"/{s/.*"versionName"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p;q;}' "$VER_JSON")"
JSON_VC="$(sed -n '/"versionCode"[[:space:]]*:[[:space:]]*[0-9]/{s/.*"versionCode"[[:space:]]*:[[:space:]]*\([0-9][0-9]*\).*/\1/p;q;}' "$VER_JSON")"
[[ -n "$MANIFEST_VN" && -n "$MANIFEST_VC" ]] || die "failed to parse version from $MANIFEST"
[[ -n "$PROMPT_VN" && -n "$PROMPT_VC" ]] || die "failed to parse MODULE_VERSION from $UPDATE_PROMPT"
[[ -n "$JSON_VN" && -n "$JSON_VC" ]] || die "failed to parse version from $VER_JSON"
if [[ "$MANIFEST_VN" != "$PROMPT_VN" || "$MANIFEST_VC" != "$PROMPT_VC" ]]; then
  die "version mismatch: AndroidManifest.xml ($MANIFEST_VN / $MANIFEST_VC) != UpdatePrompt.java ($PROMPT_VN / $PROMPT_VC)"
fi
if [[ "$MANIFEST_VN" != "$JSON_VN" || "$MANIFEST_VC" != "$JSON_VC" ]]; then
  die "version mismatch: AndroidManifest.xml ($MANIFEST_VN / $MANIFEST_VC) != version.json ($JSON_VN / $JSON_VC)"
fi
echo "Version = $MANIFEST_VN (versionCode $MANIFEST_VC)"

# JDK
JDKHOME="${JAVA_HOME:-}"
if [[ -z "$JDKHOME" || ! -x "$JDKHOME/bin/javac" ]]; then
  command -v javac >/dev/null || die "JDK not found"
  JDKHOME="$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")"
fi
export JAVA_HOME="$JDKHOME"; JAVAC="$JDKHOME/bin/javac"; KEYTOOL="$JDKHOME/bin/keytool"
echo "JDK = $JDKHOME"

# SDK / build-tools / android.jar
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
[[ -d "$SDK" ]] || for c in "$HOME/Library/Android/sdk" "$HOME/Android/Sdk" /opt/android-sdk; do [[ -d "$c" ]] && SDK="$c" && break; done
[[ -d "$SDK" ]] || die "Android SDK not found (set ANDROID_HOME)"
BT="$(ls -d "$SDK"/build-tools/*/ 2>/dev/null | sort -V | tail -1)"; BT="${BT%/}"
D8="$BT/d8"; AAPT2="$BT/aapt2"; ZIPALIGN="$BT/zipalign"; APKSIGNER="$BT/apksigner"
ANDROID_JAR="$(ls "$SDK"/platforms/*/android.jar 2>/dev/null | sort -V | tail -1)"
[[ -f "$ANDROID_JAR" ]] || die "android.jar not found"
echo "SDK = $SDK  BT = $BT"

# Keystore
KS="${KEYSTORE:-$PROJ/debug.keystore}"
if [[ ! -f "$KS" ]]; then
  "$KEYTOOL" -genkeypair -v -keystore "$KS" -storepass android -alias androiddebugkey \
    -keypass android -keyalg RSA -keysize 2048 -validity 10000 -dname 'CN=Debug,O=Debug,C=US' >/dev/null 2>&1
fi

rm -rf "$BUILD"; mkdir -p "$BUILD/stubs" "$BUILD/app"

echo "== 1. javac stubs =="
find "$PROJ/stubs" -name '*.java' > "$BUILD/stub.list"
"$JAVAC" --release 8 -d "$BUILD/stubs" @"$BUILD/stub.list"

echo "== 2. javac module =="
find "$PROJ/app/src/main/java" -name '*.java' > "$BUILD/src.list"
"$JAVAC" -g -encoding UTF-8 --release 8 -cp "$BUILD/stubs:$ANDROID_JAR" -d "$BUILD/app" @"$BUILD/src.list"

echo "== 3. d8 -> classes.dex =="
find "$BUILD/app" -name '*.class' > "$BUILD/cls.list"
"$D8" --min-api 22 --no-desugaring --output "$BUILD" @"$BUILD/cls.list"

echo "== 4. aapt2 compile + link =="
"$AAPT2" compile --dir "$PROJ/app/src/main/res" -o "$BUILD/res.zip"
"$AAPT2" link -o "$BUILD/app-unsigned.apk" -I "$ANDROID_JAR" \
  --manifest "$PROJ/app/src/main/AndroidManifest.xml" \
  -A "$PROJ/app/src/main/assets" \
  --min-sdk-version 22 --target-sdk-version 34 "$BUILD/res.zip"

echo "== 5. 塞入 classes.dex =="
( cd "$BUILD" && zip -q -X "$BUILD/app-unsigned.apk" classes.dex )

echo "== 6. zipalign =="
"$ZIPALIGN" -p -f 4 "$BUILD/app-unsigned.apk" "$BUILD/app-aligned.apk"

echo "== 7. apksigner sign =="
"$APKSIGNER" sign --ks "$KS" --ks-pass pass:android --ks-key-alias androiddebugkey \
  --key-pass pass:android --out "$PROJ/xhs-savefix.apk" "$BUILD/app-aligned.apk"

echo "== DONE =="
APK_SIZE="$(stat -f%z "$PROJ/xhs-savefix.apk" 2>/dev/null || stat -c%s "$PROJ/xhs-savefix.apk")"
echo "APK = $PROJ/xhs-savefix.apk  size=$(( APK_SIZE / 1024 ))KB"
