#!/usr/bin/env bash
export LANG=C.UTF-8 LC_ALL=C.UTF-8
set -e
export JAVA_HOME="$HOME/workspace/android-build/tools/jdk-17.0.21.1+2"
export PATH="$JAVA_HOME/bin:$PATH"
BT="$HOME/workspace/android-build/sdk-manual/build-tools/android-14"
AJAR="$HOME/workspace/android-build/sdk-manual/platforms/android-34/android.jar"
APP="$HOME/workspace/android-build/gravador-sapo"
OUT="$APP/build"
rm -rf "$OUT"; mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/gen"
"$BT/aapt2" compile --dir "$APP/res" -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/app-unsigned.apk" -I "$AJAR" --manifest "$APP/AndroidManifest.xml" "$OUT/res.zip" --min-sdk-version 26 --target-sdk-version 34 --java "$OUT/gen"
javac -encoding UTF-8 -source 8 -target 8 -classpath "$AJAR" -d "$OUT/classes" $(find "$APP/src" "$OUT/gen" -name '*.java')
"$BT/d8" --lib "$AJAR" --min-api 26 --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')
(cd "$OUT/dex" && zip -q "$OUT/app-unsigned.apk" classes.dex)
"$BT/zipalign" -f 4 "$OUT/app-unsigned.apk" "$OUT/app-aligned.apk"
# Reaproveita a chave oficial já usada nos outros apps, sem copiar a senha pra cá
eval "$(grep -E '^(KS|KS_PASS)=' "$HOME/workspace/android-build/corrida-samurai/build.sh")"
mkdir -p "$HOME/workspace/your_files"
"$BT/apksigner" sign --ks "$KS" --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" --out "$HOME/workspace/your_files/Frogg v0.10.apk" "$OUT/app-aligned.apk"
"$BT/apksigner" verify --print-certs "$HOME/workspace/your_files/Frogg v0.10.apk" | head -3
"$BT/aapt2" dump badging "$HOME/workspace/your_files/Frogg v0.10.apk" | head -6
ls -lh "$HOME/workspace/your_files/Frogg v0.10.apk"
