#!/bin/bash
set -euo pipefail

app="$(cd "$(dirname "$0")/.." && pwd)"
apk="$app/build/app/Catus.apk"
build_tools="${ANDROID_HOME:-$app/../.tools/sdk}/build-tools/36.0.0"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@21}"
export PATH="$JAVA_HOME/bin:$PATH"

fail() {
  printf 'APK check failed: %s\n' "$1" >&2
  exit 1
}

[[ -f $apk ]] || fail "missing $apk (run catus-android/build.sh first)"
"$build_tools/apksigner" verify "$apk"

badging=$("$build_tools/aapt2" dump badging "$apk")
grep -q "^package: name='io[.]catusdrop[.]app' " <<< "$badging" ||
  fail 'expected package io.catusdrop.app'
grep -q "^application-label:'Catus Drop'$" <<< "$badging" ||
  fail 'expected application label Catus Drop'

if grep -q '^application-debuggable' <<< "$badging"; then
  fail 'debuggable APK'
fi
permissions=$("$build_tools/aapt2" dump permissions "$apk")
media_permissions='READ_MEDIA_[A-Z_]+|(READ|WRITE|MANAGE)_EXTERNAL_STORAGE|ACCESS_MEDIA_LOCATION|MANAGE_MEDIA|RECORD_AUDIO|CAMERA'
if grep -Eq "android[.]permission[.]($media_permissions)'" <<< "$permissions"; then
  fail 'unexpected media permission'
fi

manifest=$("$build_tools/aapt2" dump xmltree --file AndroidManifest.xml "$apk")
if grep -Eq 'E: instrumentation([[:space:]]|$)|A: .*:testOnly[^=]*=(true|\(type 0x12\)0x(0*1|ffffffff))([[:space:]]|$)' <<< "$manifest"; then
  fail 'test instrumentation or testOnly flag in manifest'
fi

if ! awk '
  /E: / {
    indent = match($0, /[^ ]/)
    if (filter && indent <= filter) {
      if (share && exported && send && multiple && category && video && audio) found = 1
      filter = 0
    }
    if (activity && indent <= activity) activity = 0
    if ($0 ~ /E: activity([[:space:]]|$)/) {
      activity = indent
      share = exported = 0
    }
    if (activity && $0 ~ /E: intent-filter([[:space:]]|$)/) {
      filter = indent
      send = multiple = category = video = audio = 0
    }
    element = $2
  }
  activity && !filter && element == "activity" {
    if ($0 ~ /:name[^=]*="(io[.]catusdrop[.]app[.]|[.])?ShareActivity"/) share = 1
    if ($0 ~ /:exported[^=]*=(true|\(type 0x12\)0x(0*1|ffffffff))([[:space:]]|$)/) exported = 1
  }
  filter {
    if (element == "action" && $0 ~ /:name[^=]*="android[.]intent[.]action[.]SEND"/) send = 1
    if (element == "action" && $0 ~ /:name[^=]*="android[.]intent[.]action[.]SEND_MULTIPLE"/) multiple = 1
    if (element == "category" && $0 ~ /:name[^=]*="android[.]intent[.]category[.]DEFAULT"/) category = 1
    if (element == "data" && $0 ~ /:mimeType[^=]*="audio\/\*"/) audio = 1
    if (element == "data" && $0 ~ /:mimeType[^=]*="video\/\*"/) video = 1
  }
  END { exit !(found || (filter && share && exported && send && multiple && category && video && audio)) }
' <<< "$manifest"; then
  fail 'ShareActivity must accept single and multiple audio and video shares'
fi

[[ $(grep -c 'mimeType.*="image/[*]"' <<< "$manifest") == 2 ]] ||
  fail 'both Mac shares must accept images'
entries=$(unzip -Z1 "$apk")
if grep -Eiq '(^|/)(config[.]json|tests?|fixtures?|simulation|androidTest)(/|$)|[.](mp4|m4a|aac|mp3|wav|class|java)$' <<< "$entries"; then
  fail 'configuration or test files packaged in APK'
fi

dex=$("$build_tools/dexdump" "$apk")
grep -q 'Class descriptor' <<< "$dex" || fail 'missing DEX classes'
if grep -Eq "Class descriptor[[:space:]]*: 'L((io/catusdrop/sender|android/test|androidx/test)/|[^']*/(SimulatedConnection|[^/'$]*(Test|Tests|Fixture))([$;]))" <<< "$dex"; then
  fail 'test classes packaged in APK'
fi

if grep -Eq '开始直连|直连到 Mac？' "$app/src/io/catusdrop/app/DirectShareActivity.java"; then
  fail 'unexpected direct transfer confirmation'
fi
printf 'APK checks passed: %s\n' "$apk"
