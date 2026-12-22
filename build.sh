#!/bin/bash
# Builds CarHome.apk (budget-headunit-launcher) without Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner.
set -euo pipefail
cd "$(dirname "$0")"

SDK="${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}"
BT="$SDK/build-tools/37.0.0"
JAR="$SDK/platforms/android-29/android.jar"
[ -f "$JAR" ] || { echo "Missing $JAR — install platforms;android-29"; exit 1; }
[ -x "$BT/aapt2" ] || { echo "Missing $BT — install build-tools;37.0.0"; exit 1; }

rm -rf build && mkdir -p build/gen build/classes build/dex

echo "1/5 resources"
"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -I "$JAR" --manifest AndroidManifest.xml --java build/gen \
  --min-sdk-version 23 --target-sdk-version 29 --version-code 11 --version-name 1.1.0 \
  -o build/unsigned.apk build/res.zip

echo "2/5 compile"
javac --release 8 -Xlint:-options -nowarn -encoding UTF-8 -classpath "$JAR" -d build/classes \
  $(find src build/gen -name '*.java')

echo "3/5 dex"
"$BT/d8" --release --min-api 23 --lib "$JAR" --output build/dex $(find build/classes -name '*.class')
(cd build/dex && zip -q ../unsigned.apk classes.dex)

echo "4/5 align"
"$BT/zipalign" -f -p 4 build/unsigned.apk build/aligned.apk

echo "5/5 sign"
# The signing key stays private (keystore/ is git-ignored). Without the same key, updates won't
# install over an existing copy. Password: keystore/password.txt or $CARHOME_KS_PASS.
KS=keystore/carhome.jks
if [ ! -f "$KS" ]; then
  echo "No signing key at $KS. Create one (keep both files private and backed up):"
  echo "  mkdir -p keystore && (umask 077; openssl rand -base64 24 | tr -d '/+=\\n' > keystore/password.txt)"
  echo "  keytool -genkeypair -keystore $KS -storepass \"\$(cat keystore/password.txt)\" -alias carhome -keyalg RSA -keysize 3072 -validity 10000 -dname CN=budget-headunit-launcher"
  exit 1
fi
PASS="${CARHOME_KS_PASS:-$(cat keystore/password.txt)}"
PASS_ENV="$PASS" "$BT/apksigner" sign --ks "$KS" --ks-pass env:PASS_ENV --out CarHome.apk build/aligned.apk
"$BT/apksigner" verify CarHome.apk
ls -lh CarHome.apk
