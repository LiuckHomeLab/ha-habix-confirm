#!/usr/bin/env bash
# Build APK senza Gradle: aapt2 + javac + d8 + zipalign + apksigner.
#
# Toolchain e chiave di firma stanno fuori dal repo (mai pubblicati):
#   HABIX_TOOLCHAIN  cartella con jdk/ e android-sdk/ (default ./toolchain)
#   HABIX_KEYSTORE   keystore di firma (default ./habix-confirm-prototype.keystore)
# La versione si legge da app/src/main/AndroidManifest.xml; l'output è
# habix-confirm-<versione>.apk nella radice del repo. Dopo la build,
# aggiorna app-version.json (versione, URL APK, SHA-256) per il canale
# di aggiornamento in-app.
set -euo pipefail
cd "$(dirname "$0")"
TOOLCHAIN="${HABIX_TOOLCHAIN:-$PWD/toolchain}"
KEYSTORE="${HABIX_KEYSTORE:-$PWD/habix-confirm-prototype.keystore}"
export JAVA_HOME="$TOOLCHAIN/jdk"
export PATH="$JAVA_HOME/bin:$PATH"
BT="$TOOLCHAIN/android-sdk/build-tools/34.0.0"
ANDROID_JAR="$TOOLCHAIN/android-sdk/platforms/android-34/android.jar"
VERSION="$(grep -o 'android:versionName="[^"]*"' app/src/main/AndroidManifest.xml | cut -d'"' -f2)"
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
# ATTENZIONE: cambiare chiave rompe aggiornamento in-app e abbinamento
# (Android rifiuta APK con firma diversa sopra l'app installata).
if [ ! -f "$KEYSTORE" ]; then
  "$JAVA_HOME/bin/keytool" -genkeypair -keystore "$KEYSTORE" \
    -alias habix-confirm -keyalg RSA -keysize 2048 -validity 3650 \
    -storepass habix-prototype -keypass habix-prototype \
    -dname "CN=Habix Confirm Prototype" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$KEYSTORE" \
  --ks-pass pass:habix-prototype --key-pass pass:habix-prototype \
  --out "$PWD/habix-confirm-$VERSION.apk" "$OUT/aligned.apk"
"$BT/apksigner" verify --print-certs "$PWD/habix-confirm-$VERSION.apk"
"$BT/aapt2" dump badging "$PWD/habix-confirm-$VERSION.apk" | sed -n "1,3p"
ls -lh "$PWD/habix-confirm-$VERSION.apk"
sha256sum "$PWD/habix-confirm-$VERSION.apk"
