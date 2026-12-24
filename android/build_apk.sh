#!/usr/bin/env bash
set -euo pipefail

# Build reproducible signed debug APK using Android SDK tools (zero Maven downloads).
DIR="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-/opt/android-sdk}"
BUILD_TOOLS="${SDK}/build-tools/35.0.0"
PLATFORM_JAR="${SDK}/platforms/android-35/android.jar"
OUT="${DIR}/build"
DIST="${DIR}/dist"
KEYSTORE="${OUT}/debug.keystore"

rm -rf "${OUT}" "${DIST}"
mkdir -p "${OUT}/compiled_res" "${OUT}/gen" "${OUT}/classes" "${OUT}/dex" "${DIST}"

echo "[1/6] Compiling resources with aapt2..."
"${BUILD_TOOLS}/aapt2" compile --dir "${DIR}/res" -o "${OUT}/compiled_res.zip"

echo "[2/6] Linking APK skeleton & generating R.java..."
"${BUILD_TOOLS}/aapt2" link \
  -o "${OUT}/unsigned-base.apk" \
  -I "${PLATFORM_JAR}" \
  --manifest "${DIR}/AndroidManifest.xml" \
  --java "${OUT}/gen" \
  -A "${DIR}/assets" \
  --auto-add-overlay \
  "${OUT}/compiled_res.zip"

echo "[3/6] Compiling Java sources..."
mapfile -t JAVA_FILES < <(find "${DIR}/src" "${OUT}/gen" -name "*.java")
javac -source 1.8 -target 1.8 \
  -bootclasspath "${PLATFORM_JAR}:${BUILD_TOOLS}/core-lambda-stubs.jar" \
  -classpath "${PLATFORM_JAR}" \
  -d "${OUT}/classes" \
  "${JAVA_FILES[@]}"

echo "[4/6] Converting bytecode to DEX with d8..."
mapfile -t CLASS_FILES < <(find "${OUT}/classes" -name "*.class")
"${BUILD_TOOLS}/d8" --lib "${PLATFORM_JAR}" --min-api 24 --output "${OUT}/dex" "${CLASS_FILES[@]}"

echo "[5/6] Packaging & zipaligning APK..."
cp "${OUT}/unsigned-base.apk" "${OUT}/unaligned.apk"
(cd "${OUT}/dex" && zip -q -u "${OUT}/unaligned.apk" classes.dex)
"${BUILD_TOOLS}/zipalign" -f -p 4 "${OUT}/unaligned.apk" "${OUT}/aligned.apk"

echo "[6/6] Signing APK with debug keystore..."
keytool -genkeypair -v -keystore "${KEYSTORE}" -storepass android -alias androiddebugkey \
  -keypass android -keyalg RSA -keysize 2048 -validity 10000 \
  -dname "CN=Project Ultron,O=LocalDev,C=IN" >/dev/null 2>&1

"${BUILD_TOOLS}/apksigner" sign \
  --ks "${KEYSTORE}" \
  --ks-pass pass:android \
  --ks-key-alias androiddebugkey \
  --key-pass pass:android \
  --out "${DIST}/Project-Ultron-v6.6.0.apk" \
  "${OUT}/aligned.apk"

"${BUILD_TOOLS}/apksigner" verify --print-certs "${DIST}/Project-Ultron-v6.6.0.apk" | head -5
ls -lh "${DIST}/Project-Ultron-v6.6.0.apk"
echo "BUILD COMPLETE: ${DIST}/Project-Ultron-v6.6.0.apk"
