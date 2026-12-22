#!/usr/bin/env bash
# Build APK senza Gradle: aapt2 + javac + d8 + zipalign + apksigner.
set -euo pipefail
cd "$(dirname "$0")"
export JAVA_HOME="$PWD/toolchain/jdk"
export PATH="$JAVA_HOME/bin:$PATH"
BT="$PWD/toolchain/android-sdk/build-tools/34.0.0"
ANDROID_JAR="$PWD/toolchain/android-sdk/platforms/android-34/android.jar"
OUT="$PWD/build"
rm -rf "$OUT" && mkdir -p "$OUT/classes" "$OUT/dex"

"$BT/aapt2" compile --dir app/src/main/res -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/base.apk" -I "$ANDROID_JAR" \
  --manifest app/src/main/AndroidManifest.xml \
  --java "$OUT/gen" "$OUT/res.zip"

find app/src/main/java "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
"$JAVA_HOME/bin/javac" -encoding UTF-8 -source 8 -target 8 -classpath "$ANDROID_JAR" \
  -d "$OUT/classes" @"$OUT/sources.txt"

"$BT/d8" --lib "$ANDROID_JAR" --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class')

cp "$OUT/base.apk" "$OUT/unsigned.apk"
(cd "$OUT/dex" && zip -q "$OUT/unsigned.apk" classes.dex)
"$BT/zipalign" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

# Chiave di firma prototipo: generata localmente, mai pubblicata.
# Per la distribuzione Habix va sostituita con la chiave definitiva custodita.
if [ ! -f "$PWD/habix-confirm-prototype.keystore" ]; then
  "$JAVA_HOME/bin/keytool" -genkeypair -keystore "$PWD/habix-confirm-prototype.keystore" \
    -alias habix-confirm -keyalg RSA -keysize 2048 -validity 3650 \
    -storepass habix-prototype -keypass habix-prototype \
    -dname "CN=Habix Confirm Prototype" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$PWD/habix-confirm-prototype.keystore" \
  --ks-pass pass:habix-prototype --key-pass pass:habix-prototype \
  --out "$PWD/habix-confirm-0.1.2.apk" "$OUT/aligned.apk"
"$BT/apksigner" verify --print-certs "$PWD/habix-confirm-0.1.2.apk" | head -3
ls -lh "$PWD/habix-confirm-0.1.2.apk"
