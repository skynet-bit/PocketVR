#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/android-sdk}}"
PLATFORM_VER="${ANDROID_PLATFORM_VER:-35}"
BUILD_TOOLS_VER="${ANDROID_BUILD_TOOLS_VER:-}"

if [[ -z "$BUILD_TOOLS_VER" ]]; then
    if [[ -d "$SDK_ROOT/build-tools" ]]; then
        BUILD_TOOLS_VER="$(ls -1 "$SDK_ROOT/build-tools" | sort -V | tail -n 1)"
    fi
fi

ANDROID_JAR="$SDK_ROOT/platforms/android-$PLATFORM_VER/android.jar"
if [[ ! -f "$ANDROID_JAR" ]]; then
    LATEST_PLAT="$(ls -1 "$SDK_ROOT/platforms" | sort -V | tail -n 1)"
    ANDROID_JAR="$SDK_ROOT/platforms/$LATEST_PLAT/android.jar"
fi

BT="$SDK_ROOT/build-tools/$BUILD_TOOLS_VER"
AAPT2="$BT/aapt2"
D8="$BT/d8"
ZIPALIGN="$BT/zipalign"
APKSIGNER="$BT/apksigner"

for tool in "$AAPT2" "$D8" "$ZIPALIGN" "$APKSIGNER" javac keytool; do
    if ! command -v "$tool" >/dev/null 2>&1 && [[ ! -x "$tool" ]]; then
        echo "ERROR: Required tool not found: $tool" >&2
        exit 1
    fi
done

echo "==> Building PocketVR APK"
echo "    SDK:         $SDK_ROOT"
echo "    Platform:    $ANDROID_JAR"
echo "    Build-tools: $BT"

BUILD_DIR="$ROOT_DIR/build/apk"
DIST_DIR="$ROOT_DIR/dist"
SRC_MAIN="$ROOT_DIR/android/app/src/main"
MANIFEST="$SRC_MAIN/AndroidManifest.xml"
RES_DIR="$SRC_MAIN/res"
JAVA_DIR="$SRC_MAIN/java"

rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR/compiled_res" "$BUILD_DIR/gen" "$BUILD_DIR/classes" "$BUILD_DIR/dex" "$DIST_DIR"

# 1. Compile Android resources
echo "==> [1/6] Compiling resources (aapt2 compile)"
"$AAPT2" compile --dir "$RES_DIR" -o "$BUILD_DIR/compiled_res/res.zip"

# 2. Link resources & generate R.java + base APK
echo "==> [2/6] Linking resources (aapt2 link)"
"$AAPT2" link \
    -o "$BUILD_DIR/PocketVR-unaligned.apk" \
    -I "$ANDROID_JAR" \
    --manifest "$MANIFEST" \
    --java "$BUILD_DIR/gen" \
    --auto-add-overlay \
    "$BUILD_DIR/compiled_res/res.zip"

# 3. Compile Java sources + generated R.java
echo "==> [3/6] Compiling Java sources (javac)"
find "$JAVA_DIR" "$BUILD_DIR/gen" -name "*.java" > "$BUILD_DIR/sources.txt"
javac \
    --release 11 \
    -encoding UTF-8 \
    -classpath "$ANDROID_JAR" \
    -d "$BUILD_DIR/classes" \
    @"$BUILD_DIR/sources.txt"

# 4. Dex bytecode using d8
echo "==> [4/6] Dexing classes (d8)"
mapfile -t CLASS_FILES < <(find "$BUILD_DIR/classes" -name "*.class")
"$D8" \
    --release \
    --min-api 26 \
    --lib "$ANDROID_JAR" \
    --output "$BUILD_DIR/dex" \
    "${CLASS_FILES[@]}"

# Add classes.dex to APK
(
    cd "$BUILD_DIR/dex"
    zip -q -u "$BUILD_DIR/PocketVR-unaligned.apk" classes.dex
)

# 5. Zipalign
echo "==> [5/6] Aligning APK (zipalign)"
"$ZIPALIGN" -f 4 "$BUILD_DIR/PocketVR-unaligned.apk" "$BUILD_DIR/PocketVR-aligned.apk"

# 6. Sign debug APK
KEYSTORE="${KEYSTORE_PATH:-$BUILD_DIR/debug.keystore}"
if [[ ! -f "$KEYSTORE" ]]; then
    keytool -genkeypair -v \
        -keystore "$KEYSTORE" \
        -storepass android \
        -keypass android \
        -alias pocketvrdebug \
        -keyalg RSA \
        -keysize 2048 \
        -validity 10000 \
        -dname "CN=PocketVR Debug,O=PocketVR,C=US" >/dev/null 2>&1
fi

OUT_APK="$DIST_DIR/PocketVR-debug.apk"
echo "==> [6/6] Signing APK (apksigner)"
"$APKSIGNER" sign \
    --ks "$KEYSTORE" \
    --ks-pass pass:android \
    --key-pass pass:android \
    --ks-key-alias pocketvrdebug \
    --out "$OUT_APK" \
    "$BUILD_DIR/PocketVR-aligned.apk"

"$APKSIGNER" verify --verbose "$OUT_APK" | head -n 5
echo "==> SUCCESS: $OUT_APK ($(du -h "$OUT_APK" | cut -f1))"
