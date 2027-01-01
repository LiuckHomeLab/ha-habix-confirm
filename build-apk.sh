#!/usr/bin/env bash
# Build APK senza Gradle: aapt2 + javac + d8 + zipalign + apksigner.
#
# Toolchain e chiave di firma stanno fuori dal repo (mai pubblicati):
#   HABIX_TOOLCHAIN  cartella con jdk/ e android-sdk/ (default ./toolchain)
#   HABIX_KEYSTORE   keystore di firma (default ./habix-confirm-prototype.keystore)
#   HABIX_APK_OUT    percorso APK finale (default ./habix-confirm-<versione>.apk);
#                    utile per build di prova senza toccare l'APK pubblicato
# La versione si legge da app/src/main/AndroidManifest.xml. Dopo una
# build di release, aggiorna app-version.json (versione, URL APK,
# SHA-256) per il canale di aggiornamento in-app. Le build prototipo
# non pubblicate (es. 0.5.13 Android Auto) NON aggiornano
# app-version.json: il canale resta sull'ultima versione pubblicata.
#
# Librerie Maven senza Gradle (tools/car_build.py):
#   Android Auto (Car App Library app + app-projected, versione
#   fissata, override HABIX_CAR_VERSION) e' sempre inclusa: il
#   codice auto sta nei sorgenti principali. AAR/JAR scaricati da
#   Maven Google / Maven Central in cache locale .car-cache/
#   (HABIX_CAR_CACHE), mai committata, SHA-1 verificato.
# Habix Citofono / Firebase Messaging (opzionale):
#   Se google-services.json e' presente (./google-services.json,
#   app/google-services.json oppure $HABIX_GOOGLE_SERVICES_JSON),
#   Firebase Messaging entra nello stesso grafo di risoluzione di
#   Android Auto (dipendenze condivise una volta sola), genera le
#   risorse google-services e il sorgente app/src/fcm viene
#   compilato in piu'. Senza quel file: niente Firebase nell'APK,
#   niente push, resto dell'app invariato.
#   google-services.json, .car-cache/ e .firebase-cache/ non vanno
#   committati.
set -euo pipefail
cd "$(dirname "$0")"
TOOLCHAIN="${HABIX_TOOLCHAIN:-$PWD/toolchain}"
KEYSTORE="${HABIX_KEYSTORE:-$PWD/habix-confirm-prototype.keystore}"
export JAVA_HOME="$TOOLCHAIN/jdk"
export PATH="$JAVA_HOME/bin:$PATH"
BT="$TOOLCHAIN/android-sdk/build-tools/34.0.0"
ANDROID_JAR="$TOOLCHAIN/android-sdk/platforms/android-34/android.jar"
VERSION="$(grep -o 'android:versionName="[^"]*"' app/src/main/AndroidManifest.xml | cut -d'"' -f2)"
APK_OUT="${HABIX_APK_OUT:-$PWD/habix-confirm-$VERSION.apk}"
OUT="$PWD/build"
rm -rf "$OUT" && mkdir -p "$OUT/classes" "$OUT/dex"

GOOGLE_SERVICES="${HABIX_GOOGLE_SERVICES_JSON:-}"
if [ -z "$GOOGLE_SERVICES" ] && [ -f "$PWD/google-services.json" ]; then
  GOOGLE_SERVICES="$PWD/google-services.json"
fi
if [ -z "$GOOGLE_SERVICES" ] && [ -f "$PWD/app/google-services.json" ]; then
  GOOGLE_SERVICES="$PWD/app/google-services.json"
fi

CAR_ARGS=(
  --main-manifest app/src/main/AndroidManifest.xml
  --out "$OUT/libraries"
  --cache "${HABIX_CAR_CACHE:-$PWD/.car-cache}"
  --app-id it.habix.confirm
  --car-version "${HABIX_CAR_VERSION:-1.4.0}"
  --messaging-version "${HABIX_FIREBASE_MESSAGING_VERSION:-24.1.2}"
)
if [ -n "$GOOGLE_SERVICES" ]; then
  echo "Firebase: google-services.json presente ($GOOGLE_SERVICES), includo FCM"
  CAR_ARGS+=(
    --google-services "$GOOGLE_SERVICES"
    --fcm-fragment app/src/fcm/AndroidManifest.fragment.xml
  )
else
  echo "Firebase: google-services.json assente, build senza FCM (push citofono non attiva)"
fi
python3 tools/car_build.py "${CAR_ARGS[@]}"
# shellcheck disable=SC1091
. "$OUT/libraries/inputs.sh"
MANIFEST="$LIB_MANIFEST"

"$BT/aapt2" compile --dir app/src/main/res -o "$OUT/res.zip"
RES_ZIPS=("$OUT/res.zip")
if [ -n "$LIB_RES_DIRS" ]; then
  IFS=':' read -ra _res_dirs <<< "$LIB_RES_DIRS"
  _i=0
  for _dir in "${_res_dirs[@]}"; do
    _i=$((_i + 1))
    "$BT/aapt2" compile --dir "$_dir" -o "$OUT/res-lib-$_i.zip"
    RES_ZIPS+=("$OUT/res-lib-$_i.zip")
  done
fi
LINK_ARGS=(-o "$OUT/base.apk" -I "$ANDROID_JAR"
  --manifest "$MANIFEST" --java "$OUT/gen")
if [ -n "$LIB_PACKAGES" ]; then
  LINK_ARGS+=(--extra-packages "$LIB_PACKAGES" --auto-add-overlay)
fi
"$BT/aapt2" link "${LINK_ARGS[@]}" "${RES_ZIPS[@]}"

find app/src/main/java "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
if [ -n "$GOOGLE_SERVICES" ]; then
  find app/src/fcm/java -name '*.java' >> "$OUT/sources.txt"
fi
"$JAVA_HOME/bin/javac" -encoding UTF-8 -source 8 -target 8 \
  -classpath "$ANDROID_JAR:$LIB_JARS" \
  -d "$OUT/classes" @"$OUT/sources.txt"

D8_INPUTS=()
while IFS= read -r _class; do D8_INPUTS+=("$_class"); done \
  < <(find "$OUT/classes" -name '*.class')
IFS=':' read -ra _jars <<< "$LIB_JARS"
D8_INPUTS+=("${_jars[@]}")
"$BT/d8" --lib "$ANDROID_JAR" --min-api 28 --output "$OUT/dex" \
  "${D8_INPUTS[@]}"

cp "$OUT/base.apk" "$OUT/unsigned.apk"
(cd "$OUT/dex" && zip -q "$OUT/unsigned.apk" classes*.dex)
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
  --out "$APK_OUT" "$OUT/aligned.apk"
"$BT/apksigner" verify --print-certs "$APK_OUT"
"$BT/aapt2" dump badging "$APK_OUT" | sed -n "1,3p"
ls -lh "$APK_OUT"
sha256sum "$APK_OUT"
