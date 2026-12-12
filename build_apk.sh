#!/usr/bin/env bash
set -euo pipefail

PROJ="/home/vscode/netpulse-android"
SDK="/usr/lib/android-sdk"
ANDROID_JAR="$SDK/platforms/android-23/android.jar"
BUILD_TOOLS="$(ls -d "$SDK"/build-tools/* | head -n 1)"
AAPT2="$BUILD_TOOLS/aapt2"
DX="$BUILD_TOOLS/dx"
ZIPALIGN="$BUILD_TOOLS/zipalign"
APKSIGNER="$BUILD_TOOLS/apksigner"

KEYSTORE="$PROJ/netpulse-release.keystore"
KEY_ALIAS="netpulse"
KEY_PASS="NetPulse2026!"

OUT_APK="/home/vscode/NetPulse_Pro.apk"

echo "[1/7] Cleaning build directory..."
rm -rf "$PROJ/build"
mkdir -p "$PROJ/build/res_compiled" "$PROJ/build/gen" "$PROJ/build/obj" "$PROJ/build/apk"

echo "[2/7] Generating keystore (if missing)..."
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -v \
    -keystore "$KEYSTORE" \
    -alias "$KEY_ALIAS" \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$KEY_PASS" -keypass "$KEY_PASS" \
    -dname "CN=NetPulse Pro, OU=Mobile, O=NetPulse, L=Local, ST=Local, C=IQ"
fi

echo "[3/7] Compiling resources with aapt2..."
"$AAPT2" compile --dir "$PROJ/res" -o "$PROJ/build/res_compiled/resources.zip"

echo "[4/7] Linking resources and assets into base APK..."
"$AAPT2" link \
  -o "$PROJ/build/apk/unaligned.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$PROJ/AndroidManifest.xml" \
  --java "$PROJ/build/gen" \
  -A "$PROJ/assets" \
  "$PROJ/build/res_compiled/resources.zip"

echo "[5/7] Compiling Java sources (Java 8 bytecode)..."
JAVA_FILES=$(find "$PROJ/src" "$PROJ/build/gen" -name "*.java")
javac -source 1.8 -target 1.8 -encoding UTF-8 \
  -bootclasspath "$ANDROID_JAR" \
  -d "$PROJ/build/obj" \
  $JAVA_FILES

echo "[6/7] Converting bytecode to Dalvik DEX with dx..."
"$DX" --dex --output="$PROJ/build/apk/classes.dex" "$PROJ/build/obj"

echo "[7/7] Packaging, zipaligning, signing, and verifying APK..."
python3 - "$PROJ/build/apk/unaligned.apk" "$PROJ/build/apk/classes.dex" <<'PY'
import sys, zipfile
apk_path, dex_path = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(apk_path, "a", compression=zipfile.ZIP_DEFLATED) as zf:
    zf.write(dex_path, "classes.dex")
PY

"$ZIPALIGN" -f -p 4 "$PROJ/build/apk/unaligned.apk" "$PROJ/build/apk/aligned.apk"

"$APKSIGNER" sign \
  --ks "$KEYSTORE" \
  --ks-key-alias "$KEY_ALIAS" \
  --ks-pass "pass:$KEY_PASS" \
  --key-pass "pass:$KEY_PASS" \
  --out "$OUT_APK" \
  "$PROJ/build/apk/aligned.apk"

"$APKSIGNER" verify --verbose "$OUT_APK"
ls -lh "$OUT_APK"
echo "BUILD SUCCESS: $OUT_APK"
