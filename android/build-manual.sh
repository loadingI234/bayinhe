#!/bin/bash
# 手动流水线：Gradle daemon 在本机无法通信时使用
set -e
export JAVA_HOME=$HOME/workspace/tools/jdk17
export PATH=$JAVA_HOME/bin:$PATH
SDK=$HOME/workspace/tools/android-sdk
BT=$SDK/build-tools/34.0.0
AJAR=$SDK/platforms/android-34/android.jar
APP=$(cd "$(dirname "$0")" && pwd)/app
OUT=$APP/build/manual
rm -rf "$OUT"; mkdir -p "$OUT/res" "$OUT/gen" "$OUT/classes"

echo "== aapt2 compile =="
$BT/aapt2 compile --dir "$APP/src/main/res" -o "$OUT/res.zip"
echo "== aapt2 link =="
$BT/aapt2 link -o "$OUT/resources.ap_" -I "$AJAR" \
  --manifest "$APP/src/main/AndroidManifest.xml" \
  -A "$APP/src/main/assets" \
  --java "$OUT/gen" \
  --min-sdk-version 23 --target-sdk-version 34 --version-code 1 --version-name 1.0 \
  "$OUT/res.zip"

echo "== kotlinc =="
$HOME/workspace/tools/kotlinc/bin/kotlinc -J-Xmx3072m \
  -classpath "$AJAR" -jvm-target 17 -include-runtime \
  -d "$OUT/classes.jar" \
  $(find "$APP/src/main/java" -name '*.kt') $(find "$OUT/gen" -name '*.java')

echo "== d8 =="
mkdir -p "$OUT/dex"
$BT/d8 --lib "$AJAR" --min-api 23 --output "$OUT/dex" "$OUT/classes.jar"

echo "== package =="
cd "$OUT"
cp resources.ap_ unsigned.apk
cd dex && zip -q ../unsigned.apk classes.dex && cd ..
$BT/zipalign -f 4 unsigned.apk aligned.apk
if [ ! -f "$HOME/workspace/tools/debug.keystore" ]; then
  keytool -genkeypair -keystore "$HOME/workspace/tools/debug.keystore" -storepass android \
    -alias androiddebugkey -keypass android -dname "CN=Android Debug,O=Android,C=US" \
    -keyalg RSA -keysize 2048 -validity 10000
fi
$BT/apksigner sign --ks "$HOME/workspace/tools/debug.keystore" --ks-pass pass:android \
  --out "$OUT/bayinhe-debug.apk" aligned.apk
$BT/apksigner verify "$OUT/bayinhe-debug.apk"
ls -la "$OUT/bayinhe-debug.apk"
echo BUILD_OK
