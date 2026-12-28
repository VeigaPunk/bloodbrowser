#!/bin/bash
# Builds a signed APK without Gradle, from an Android jar with its resources and R8:
#   ANDROID_JAR=... R8_JAR=... KEYSTORE=... KEYSTORE_PASSWORD=... android/build.sh OUT.apk
# RESOURCES_JAR may name an older jar for an aapt2 that cannot read the newest.
# Needs aapt2, zipalign, apksigner, zip and a JDK. Run engine/fetch.sh before.
set -euo pipefail
cd "$(dirname "$0")/.."
apk=$(realpath -m "$1")
work=out/apk
main=android/app/src/main
value() { sed -n "s/.*$1 '\{0,1\}\([^']*\)'\{0,1\}$/\1/p" android/app/build.gradle | head -1; }
rm -rf "$work"
mkdir -p "$work"/{gen,classes,dex,tree} "$(dirname "$apk")"

sed "s/<manifest /<manifest package=\"$(value applicationId)\" /" "$main/AndroidManifest.xml" > "$work/AndroidManifest.xml"
aapt2 compile --dir "$main/res" -o "$work/res.zip"
aapt2 link -o "$work/base.apk" -I "${RESOURCES_JAR:-$ANDROID_JAR}" --manifest "$work/AndroidManifest.xml" --java "$work/gen" -A out/assets --auto-add-overlay \
  --min-sdk-version "$(value minSdk)" --target-sdk-version "$(value targetSdk)" --version-code "$(value versionCode)" --version-name "$(value versionName)" "$work/res.zip"

find "$main/java" core/src "$work/gen" -name '*.java' > "$work/sources"
javac -nowarn -proc:none --release 17 -d "$work/classes" -cp "$ANDROID_JAR" @"$work/sources" 2>&1 | grep -v '^Note' || true
java -cp "$R8_JAR" com.android.tools.r8.D8 --release --min-api "$(value minSdk)" --lib "$ANDROID_JAR" --output "$work/dex" $(find "$work/classes" -name '*.class')

cp "$work"/dex/*.dex "$work/tree/"
cp -r core/resources/. "$work/tree/"
for abi in ${ABIS:-arm64-v8a x86_64}; do mkdir -p "$work/tree/lib/$abi"; cp out/jniLibs/"$abi"/* "$work/tree/lib/$abi/"; done
(cd "$work/tree" && zip -qr9 ../base.apk .)
zipalign -f 4 "$work/base.apk" "$work/aligned.apk"
apksigner sign --ks "$KEYSTORE" --ks-pass env:KEYSTORE_PASSWORD --v1-signing-enabled false --v2-signing-enabled true --v3-signing-enabled true --out "$apk" "$work/aligned.apk"
apksigner verify --print-certs "$apk" | head -3
ls -l "$apk"
