#!/bin/bash
# Build Nada♪ APK tanpa Gradle: aapt2 + javac + d8 + zipalign + apksigner
set -e
cd "$(dirname "$0")"

export JAVA_HOME="$HOME/workspace/tools/jdk17"
export PATH="$JAVA_HOME/bin:$PATH"
SDK="$HOME/workspace/tools/android-sdk"
BT="$SDK/build-tools/34.0.0"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"
OUT="$HOME/workspace/musik-minimalis/Nada.apk"

rm -rf build
mkdir -p build/gen build/classes build/dex
python3 minify_index.py ../index.html assets/index.html

"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -o build/nada-unsigned.apk \
  -I "$ANDROID_JAR" \
  --manifest AndroidManifest.xml \
  build/res.zip \
  --java build/gen \
  -A assets

find src build/gen -name '*.java' > build/sources.txt
javac -encoding UTF-8 -source 8 -target 8 -bootclasspath "$ANDROID_JAR" \
  -d build/classes @build/sources.txt

"$BT/d8" --lib "$ANDROID_JAR" --min-api 24 --output build/dex \
  $(find build/classes -name '*.class')

cd build/dex && zip -q ../nada-unsigned.apk classes.dex && cd ../..

"$BT/zipalign" -f 4 build/nada-unsigned.apk build/nada-aligned.apk

if [ ! -f nada.keystore ]; then
  keytool -genkeypair -keystore nada.keystore -alias nada \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass ${KEYSTORE_PASSWORD:?atur KEYSTORE_PASSWORD dulu} -keypass ${KEYSTORE_PASSWORD:?atur KEYSTORE_PASSWORD dulu} \
    -dname "CN=Airis, O=Nada, C=ID" >/dev/null 2>&1
fi

"$BT/apksigner" sign --ks nada.keystore --ks-pass pass:${KEYSTORE_PASSWORD:?atur KEYSTORE_PASSWORD dulu} \
  --key-pass pass:${KEYSTORE_PASSWORD:?atur KEYSTORE_PASSWORD dulu} --out "$OUT" build/nada-aligned.apk

"$BT/apksigner" verify "$OUT"
"$BT/aapt2" dump badging "$OUT" | head -8
ls -lh "$OUT"
# Nama file berversi wajib: NamaApp-vX.Y.apk (aturan Julius 2026-12-15)
VER=$(grep -o 'android:versionName="[^"]*"' "$(dirname "$0")/AndroidManifest.xml" | head -1 | cut -d'"' -f2)
BASE=$(basename "$OUT" .apk)
cp "$OUT" "$(dirname "$OUT")/${BASE}-v${VER}.apk"
ls -lh "$(dirname "$OUT")/${BASE}-v${VER}.apk"
echo BUILD-OK
