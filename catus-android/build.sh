#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@21}"
export PATH="$JAVA_HOME/bin:$PATH"
sdk="${ANDROID_HOME:-$PWD/../.tools/sdk}"
bt="$sdk/build-tools/36.0.0"
jar="$sdk/platforms/android-36/android.jar"
out="$PWD/build/app"
mkdir -p "$out" "$PWD/../.tools/home"
tmp=$(mktemp -d "$out/work.XXXXXXXX")
trap 'rm -rf "$tmp"' EXIT
mkdir "$tmp"/{gen,classes,dex}
sources=(src/io/catusdrop/app/*.java)
manifest=AndroidManifest.xml
"$bt/aapt2" compile --dir res -o "$tmp/res.zip"
"$bt/aapt2" link -I "$jar" --manifest "$manifest" --java "$tmp/gen" -o "$tmp/raw.apk" "$tmp/res.zip"
javac -J-Dfile.encoding=UTF-8 -encoding UTF-8 -source 8 -target 8 -Xlint:-options -bootclasspath "$jar:$bt/core-lambda-stubs.jar" -d "$tmp/classes" "${sources[@]}" "$tmp"/gen/io/catusdrop/*/R.java
"$JAVA_HOME/bin/jar" cf "$tmp/source.jar" -C "$tmp/classes" .
"$bt/d8" --lib "$jar" --min-api 28 --output "$tmp/dex" "$tmp/source.jar"
(cd "$tmp/dex" && zip -q "$tmp/raw.apk" classes.dex)
"$bt/zipalign" -p -f 4 "$tmp/raw.apk" "$tmp/aligned.apk"
if [[ -n "${CATUS_KEYSTORE:-}" ]]; then
  : "${CATUS_PASSWORD_FILE:?Provide the path to the signing password file}"
  sign_args=(--ks "$CATUS_KEYSTORE" --ks-pass "file:$CATUS_PASSWORD_FILE")
else
  key="$PWD/../.tools/home/catus-debug.jks"
  if [[ ! -f "$key" ]]; then
    umask 077
    keytool -genkeypair -keystore "$key" -storepass android -keypass android -alias androiddebugkey -keyalg RSA -keysize 3072 -validity 10000 -dname "CN=Android Debug"
  fi
  sign_args=(--ks "$key" --ks-pass pass:android)
fi
"$bt/apksigner" sign "${sign_args[@]}" --out "$out/Catus.apk" "$tmp/aligned.apk"
"$bt/apksigner" verify "$out/Catus.apk"
echo "$out/Catus.apk"
