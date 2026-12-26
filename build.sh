#!/usr/bin/env bash
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "$0")" && pwd)"
SDK_DIR="${ANDROID_HOME:-/opt/android-sdk}"
BUILD_TOOLS="${BUILD_TOOLS_DIR:-$SDK_DIR/build-tools/35.0.0}"
PLATFORM_JAR="${PLATFORM_JAR_PATH:-$SDK_DIR/platforms/android-35/android.jar}"

VERSION_NAME="${VERSION_NAME:-1.1.0}"
VERSION_CODE="${VERSION_CODE:-10100}"

SRC_DIR="$PROJECT_DIR/app/src/main/java"
RES_DIR="$PROJECT_DIR/app/src/main/res"
MANIFEST="$PROJECT_DIR/app/src/main/AndroidManifest.xml"

OUT_DIR="$PROJECT_DIR/build"
GEN_DIR="$OUT_DIR/gen"
OBJ_DIR="$OUT_DIR/obj"
DEX_DIR="$OUT_DIR/dex"
RES_ZIP="$OUT_DIR/compiled_res.zip"
UNALIGNED_APK="$OUT_DIR/app-unaligned.apk"
ALIGNED_APK="$OUT_DIR/app-aligned.apk"
FINAL_APK="$OUT_DIR/FlashNotify.apk"

KEYSTORE="${KEYSTORE_PATH:-$PROJECT_DIR/debug.keystore}"
KEYSTORE_PASS="${KEYSTORE_PASS:-android}"
KEY_ALIAS="${KEY_ALIAS:-androiddebugkey}"
KEY_PASS="${KEY_PASS:-android}"

rm -rf "$OUT_DIR"
mkdir -p "$GEN_DIR" "$OBJ_DIR" "$DEX_DIR"

echo "==> 1/6 Compiling resources with aapt2 (v$VERSION_NAME / code $VERSION_CODE)..."
"$BUILD_TOOLS/aapt2" compile --dir "$RES_DIR" -o "$RES_ZIP"

echo "==> 2/6 Linking resources and generating R.java..."
"$BUILD_TOOLS/aapt2" link \
    -o "$UNALIGNED_APK" \
    -I "$PLATFORM_JAR" \
    --manifest "$MANIFEST" \
    --java "$GEN_DIR" \
    --min-sdk-version 23 \
    --target-sdk-version 35 \
    --version-code "$VERSION_CODE" \
    --version-name "$VERSION_NAME" \
    --auto-add-overlay \
    "$RES_ZIP"

echo "==> 3/6 Compiling Java sources..."
mapfile -t JAVA_FILES < <(find "$SRC_DIR" "$GEN_DIR" -name "*.java" | sort)
javac \
    --release 11 \
    -encoding UTF-8 \
    -cp "$PLATFORM_JAR" \
    -d "$OBJ_DIR" \
    "${JAVA_FILES[@]}"

echo "==> 4/6 Converting bytecode to DEX with d8..."
mapfile -t CLASS_FILES < <(find "$OBJ_DIR" -name "*.class" | sort)
"$BUILD_TOOLS/d8" \
    --min-api 23 \
    --lib "$PLATFORM_JAR" \
    --output "$DEX_DIR" \
    "${CLASS_FILES[@]}"

echo "==> 5/6 Packaging and aligning APK..."
cp "$DEX_DIR/classes.dex" "$OUT_DIR/classes.dex"
(cd "$OUT_DIR" && zip -q -j "$UNALIGNED_APK" classes.dex)
"$BUILD_TOOLS/zipalign" -f -p 4 "$UNALIGNED_APK" "$ALIGNED_APK"

echo "==> 6/6 Signing APK..."
if [[ ! -f "$KEYSTORE" ]]; then
    keytool -genkeypair \
        -keystore "$KEYSTORE" \
        -storepass "$KEYSTORE_PASS" \
        -keypass "$KEY_PASS" \
        -alias "$KEY_ALIAS" \
        -keyalg RSA \
        -keysize 2048 \
        -validity 10000 \
        -dname "CN=FlashNotify,O=Android,C=EG" >/dev/null 2>&1
fi

"$BUILD_TOOLS/apksigner" sign \
    --ks "$KEYSTORE" \
    --ks-pass "pass:$KEYSTORE_PASS" \
    --key-pass "pass:$KEY_PASS" \
    --ks-key-alias "$KEY_ALIAS" \
    --out "$FINAL_APK" \
    "$ALIGNED_APK"

echo "==> Verifying APK..."
"$BUILD_TOOLS/apksigner" verify --verbose "$FINAL_APK" | head -n 10
ls -lh "$FINAL_APK"
